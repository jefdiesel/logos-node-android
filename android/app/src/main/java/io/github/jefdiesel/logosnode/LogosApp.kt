package io.github.jefdiesel.logosnode

import android.app.Application
import android.content.Context
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * The app runs in two processes. The main one holds the node's service and the Node screen. The
 * ":wallet" one holds the wallet screen and the wallet server (Python), so that nothing that goes
 * wrong in the wallet can take the node down. The LNS browser has a third, ":browser", with its own
 * WebView folder (cookies, cache), so a site never shares a process or a WebView profile with the wallet.
 */
class LogosApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val proc = getProcessName()
        if (proc.endsWith(WalletServer.PROCESS_SUFFIX)) WalletServer.start(this)
        // before any WebView in this process: two processes may not share one WebView folder
        if (proc.endsWith(BROWSER_PROCESS_SUFFIX)) android.webkit.WebView.setDataDirectorySuffix("browser")
    }

    companion object {
        const val BROWSER_PROCESS_SUFFIX = ":browser"
    }
}

object WalletServer {
    /** The embedded wallet's port. The Linux Terminal route uses 8090, so both fit on one phone. */
    const val PORT = 18190
    const val URL = "http://127.0.0.1:$PORT/"
    const val PROCESS_SUFFIX = ":wallet"
    private const val TAG = "LogosWallet"
    @Volatile private var started = false

    /**
     * The app key (android/LOCAL-APIS.md): 32 random bytes made once per wallet process, given to server.py
     * (APP_KEY) and to this app's own WebView as the cookie [APP_KEY_COOKIE], never written to a file or a log.
     * Any app on the phone can connect to 127.0.0.1:[PORT]; without this cookie server.py answers it only
     * with the page's public files.
     */
    val appKey: String = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    const val APP_KEY_COOKIE = "app_key"

    /** The cookie as the WebView is given it: this host only, all paths, not readable by the page's scripts. */
    fun appKeyCookie() = "$APP_KEY_COOKIE=$appKey; Path=/; HttpOnly; SameSite=Strict"

    /** What went wrong starting the wallet in this process, for the wallet screen; null if nothing. */
    @Volatile var problem: String? = null

    fun dataDir(context: Context) = File(context.filesDir, "wallet")

    /** files/wallet/wallet-app.log: what the app did to start the wallet, and any error in full. */
    fun logFile(context: Context) = File(dataDir(context), "wallet-app.log")

    /** files/wallet/server-crash.log: written by logos_embed.py if server.py stops with an error. */
    fun crashFile(context: Context) = File(dataDir(context), "server-crash.log")

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        thread(name = "wallet-start") {
            val t0 = System.currentTimeMillis()
            try {
                dataDir(app).mkdirs()
                log(app, "starting the wallet (app ${BuildConfig.VERSION_NAME}, web app ${BuildConfig.WEB_APP_VERSION})")
                val files = NodeFiles(app)
                files.mkdirs()
                files.linkBinary()
                val web = extractWebApp(app)
                if (!Python.isStarted()) Python.start(AndroidPlatform(app))
                log(app, "Python started in ${System.currentTimeMillis() - t0} ms")
                val env = JSONObject(
                    mapOf(
                        "APP_PORT" to PORT.toString(),
                        // every request but the page's public files needs it (the WebView's cookie)
                        "APP_KEY" to appKey,
                        "APP_DATA" to dataDir(app).path,
                        // with node patch 0002 the API is a Unix socket and must not answer on TCP (NodeApi)
                        "NODE_API" to (if (NodeApi.onSocket) "unix:${files.apiSocket.path}" else "http://127.0.0.1:${NodeFiles.API_PORT}"),
                        "NODE_BIN" to files.launcher.path,
                        "NODE_CFG" to files.config.path,
                        // the node's service restarts the node when it exits, so stopping it is a restart
                        "NODE_RESTART_CMD" to "pkill -TERM -f '${files.launcher.name} ${files.config.name}'",
                        // the web app's Android mode (0.7.6): no self-update or restart, the app's
                        // fingerprint check instead of passkeys, and the page's texts for the app
                        "APP_EMBEDDED" to "android",
                        // the Android app's own version, shown beside the wallet's (Settings > About)
                        "ANDROID_APP_VERSION" to BuildConfig.VERSION_NAME,
                        // the LEZ signer of the version table's default version (android/NAMES04.md); the signers of
                        // other LEZ versions are beside it, named in app/lez-versions.json, picked per network profile.
                        // server.py offers LEZ sends and Your name only if one exists. No RISC0_* variable is ever set.
                        "NAMES04_BIN" to File(app.applicationInfo.nativeLibraryDir, "libnames04.so").path,
                    )
                ).toString()
                Python.getInstance().getModule("logos_embed").callAttr("start", web.path, env)
                log(app, "server.py started from ${web.path}")
                watchMessaging(app)
            } catch (e: Throwable) {
                fail(app, "the wallet did not start: $e", e)
                return@thread
            }
            watchPortState(app)
            // say in the log whether it came up, and if not, why
            val until = System.currentTimeMillis() + 60_000
            while (!ours() && System.currentTimeMillis() < until) Thread.sleep(250)
            if (ours()) {
                log(app, "the wallet answers on $URL, ${System.currentTimeMillis() - t0} ms after starting")
            } else {
                val crash = crashFile(app).takeIf { it.exists() }?.readText()?.trim()?.lines()?.lastOrNull()
                fail(app, "the wallet does not answer on $URL after 60 s (${lastConnectError ?: "no answer"})" +
                    (crash?.let { "; server.py stopped with: $it" } ?: ""), null)
            }
        }
    }

    /**
     * Tells the web app where the messaging node is: server.set_waku_api(url) while it runs, (None) while
     * it doesn't (web app 0.8.0; older ones get the WAKU_API environment variable instead). The node
     * service, in the main process, writes files/waku/state.txt. Applied at once when the wallet starts,
     * whatever the state, then within a second of every change, so the web app subscribes promptly.
     * Never reads the node's messages itself: only server.py does.
     */
    private fun watchMessaging(context: Context) {
        val mf = MessagingFiles(File(context.filesDir, "waku"))
        val state = mf.state
        thread(name = "wallet-waku-api", isDaemon = true) {
            var last: Boolean? = null
            while (true) {
                val running = try { state.readText().trim() == "running" } catch (_: Exception) { false }
                if (running != last) {
                    try {
                        val taken = Python.getInstance().getModule("logos_embed")
                            .callAttr("set_waku_api", if (running) mf.wakuApi else null)?.toBoolean() ?: false
                        log(context, (if (running) "messaging node on: set_waku_api(${mf.wakuApi})" else "messaging node off: set_waku_api(None)") +
                            if (taken) "" else " was refused")
                    } catch (e: Exception) {
                        log(context, "couldn't tell the web app about the messaging node: $e")
                    }
                    last = running
                }
                Thread.sleep(1000)
            }
        }
    }

    private fun fail(context: Context, message: String, e: Throwable?) {
        problem = message
        log(context, "ERROR " + message + (e?.let { "\n" + Log.getStackTraceString(it) } ?: ""))
        Log.e(TAG, message, e)
    }

    @Synchronized
    fun log(context: Context, message: String) {
        Log.i(TAG, message)
        try {
            val f = logFile(context)
            f.parentFile?.mkdirs()
            if (f.length() > 256 * 1024) f.renameTo(File(f.path + ".1"))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$time $message\n")
        } catch (_: Exception) {
        }
    }

    /** files/wallet/server-state.txt: "<pid of the wallet process> ours|taken|down", for the Node screen. */
    fun stateFile(context: Context) = File(dataDir(context), "server-state.txt")

    /** In the wallet process: every 3 s, whether the port is its own server's, another program's, or free. */
    private fun watchPortState(context: Context) = thread(name = "wallet-port-state", isDaemon = true) {
        var last = ""
        while (true) {
            val state = when {
                ours() -> "ours"
                listening() -> "taken"
                else -> "down"
            }
            if (state != last) {
                try { stateFile(context).writeText("${android.os.Process.myPid()} $state\n") } catch (_: Exception) {}
                if (state == "taken") log(context, "another program answers on 127.0.0.1:$PORT; the wallet waits for the port")
                last = state
            }
            Thread.sleep(3000)
        }
    }

    /** What the wallet process last wrote to [stateFile], if that process still runs. */
    private fun recordedState(context: Context): String? = try {
        val (pid, state) = stateFile(context).readText().trim().split(' ', limit = 2)
        val alive = File("/proc/$pid/cmdline").readText().substringBefore('\u0000').endsWith(PROCESS_SUFFIX)
        if (alive) state else null
    } catch (_: Exception) {
        null
    }

    /** For the Node screen (another process): the wallet's state, from its port, its process and its log. */
    fun describe(context: Context): String {
        if (listening()) {
            return if (recordedState(context) == "ours") "Wallet: answering on 127.0.0.1:$PORT"
            else "Wallet: another program answers on 127.0.0.1:$PORT, so the wallet can't open there until that port is free"
        }
        val last = try {
            logFile(context).readLines().lastOrNull { it.isNotBlank() && !it.startsWith(" ") && !it.startsWith("\t") }
        } catch (_: Exception) {
            null
        }
        return if (last != null && last.contains("ERROR")) {
            "Wallet: did not start. ${last.substringAfter("ERROR ").take(300)}\n(full error: files/wallet/wallet-app.log)"
        } else {
            "Wallet: not running (it starts when the app's wallet screen opens)"
        }
    }

    /**
     * Whether the wallet on [PORT] is this process's own server.py: it says so in-process (logos_embed.serving)
     * and the port answers. Another app could take the port first and answer on it; the page, the app key
     * cookie and the native bridge must never go to it (android/LOCAL-APIS.md).
     */
    fun ours(): Boolean = serving() && listening()

    /** In the wallet process: its own server.py holds the port and serves it (logos_embed.serving). */
    fun serving(): Boolean = try {
        com.chaquo.python.Python.getInstance().getModule("logos_embed").callAttr("serving")?.toBoolean() ?: false
    } catch (_: Exception) {
        false
    }

    /** In the wallet process: something answers on the port, but not this process's server.py. */
    fun portTaken(): Boolean = !serving() && listening()

    @Volatile var lastConnectError: String? = null

    /** Whether the server answers on its port. */
    fun listening(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 1000) }
        lastConnectError = null
        true
    } catch (e: Exception) {
        lastConnectError = e.toString()
        false
    }

    /**
     * Copies assets/webapp (the repository's app/ folder at build time) to files/webapp, fresh for
     * every installed build, so server.py finds index.html and names/ beside it as on Linux.
     */
    private fun extractWebApp(context: Context): File {
        val dir = File(context.filesDir, "webapp")
        val stamp = File(dir, ".installed-build")
        val build = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        if (stamp.exists() && stamp.readText() == build) return dir
        dir.deleteRecursively()
        copyAssets(context, "webapp", dir)
        stamp.writeText(build)
        return dir
    }

    private fun copyAssets(context: Context, path: String, to: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            to.parentFile?.mkdirs()
            context.assets.open(path).use { input -> to.outputStream().use { input.copyTo(it) } }
            return
        }
        to.mkdirs()
        for (child in children) copyAssets(context, "$path/$child", File(to, child))
    }
}
