package io.github.jefdiesel.logosnode

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * Whether the wallet is unlocked, for the app's screens outside the page. The answer is the wallet server's own:
 * server.native_unlocked() (through logos_embed), which is true only while server.py holds an open session, made by
 * a PIN or fingerprint unlock and ended by its lock rules (Lock now, idle, leaving, fingerprints changed). Nothing
 * the page sends sets it, and there is no HTTP route to it.
 *
 * server.py runs in the wallet's process (":wallet"), the Node screen in the main one, so the Node screen asks
 * through [Provider], a content provider that runs in the wallet's process and is not exported (only this app's own
 * processes can call it). Any failure (the wallet's process starting, Python not up, an exception) answers "locked".
 */
object WalletLock {
    private const val TAG = "LogosWalletLock"
    private const val METHOD = "unlocked"
    private const val VISIBILITY = "visibility"
    private const val GATE_TICKETS = "gate_tickets"
    private const val GATE_UNWRAP = "gate_unwrap"
    private const val GATE_NEW_HOLDER_KEY = "gate_new_holder_key"
    private const val KEY = "unlocked"
    private const val KEY_JSON = "json"
    private const val LOCKED_JSON = """{"status":"locked"}"""

    fun authority(context: Context) = "${context.packageName}.walletlock"

    /** In the wallet's process: the server's answer. False on any failure. */
    fun inProcess(): Boolean = try {
        com.chaquo.python.Python.isStarted() &&
            com.chaquo.python.Python.getInstance().getModule("logos_embed").callAttr("native_unlocked")?.toBoolean() == true
    } catch (e: Exception) {
        Log.w(TAG, "native_unlocked failed: ${e.javaClass.simpleName}")
        false
    }

    /** From any of this app's processes: asks [Provider]. Blocks; call it off the main thread. False on any failure. */
    fun ask(context: Context): Boolean = try {
        context.contentResolver.call(Uri.parse("content://${authority(context)}"), METHOD, null, null)
            ?.getBoolean(KEY, false) == true
    } catch (e: Exception) {
        Log.w(TAG, "couldn't ask the wallet: ${e.javaClass.simpleName}")
        false
    }

    /**
     * From the Node screen: the app's screen is still in front ("visible", while it shows) or went away ("hidden",
     * Home or the screen off), as WalletActivity reports it for itself (server.native_visibility, LeaveReport). So the
     * Node screen counts as being in the app: only the idle auto-lock applies while it shows, and leaving the app from
     * it starts the minute. "visible" never reopens a locked wallet. Blocks; off the main thread. Failures are ignored.
     */
    fun report(context: Context, state: String, onlyIfRunning: Boolean = false) {
        if (state != "visible" && state != "hidden" && state != "browsing") return
        // (the LNS browser, in its own process: never start the wallet's process just to tell it something; with no
        // wallet process there is no open wallet to keep open; the browser e2e checks the browser starts no other)
        if (onlyIfRunning && !walletRunning(context)) return
        try {
            context.contentResolver.call(Uri.parse("content://${authority(context)}"), VISIBILITY, state, null)
        } catch (e: Exception) {
            Log.w(TAG, "couldn't tell the wallet $state: ${e.javaClass.simpleName}")
        }
    }

    /** Whether the wallet's own process (":wallet") is running now (this app's processes only). */
    fun walletRunning(context: Context): Boolean = try {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        am?.runningAppProcesses?.any { it.processName == context.packageName + ":wallet" } == true
    } catch (_: Exception) {
        false
    }

    /**
     * From the LNS Browser (:browser process): local ticket lookup for a gated collection.
     * Decrypt-only IPC through [Provider] (not exported, UID-checked). Never logs keys or ticket wraps.
     */
    fun gateTickets(context: Context, collectionHex: String): String =
        callGateProvider(context, GATE_TICKETS, collectionHex)

    /**
     * From the LNS Browser (:browser process): decrypt-only epoch key unwrap for a gated site.
     * Works only while the wallet is unlocked; fails closed as locked on any IPC or startup error.
     * Never logs request payloads, wraps, or unwrapped keys.
     */
    fun gateUnwrap(context: Context, requestJson: String): String =
        callGateProvider(context, GATE_UNWRAP, requestJson)

    /**
     * From the LNS Browser (:browser process): derives a fresh unlinkable ML-KEM-768 public holder key
     * for receiving/buying a ticket in [collectionHex]. Works only while the wallet is unlocked.
     */
    fun gateNewHolderKey(context: Context, collectionHex: String): String =
        callGateProvider(context, GATE_NEW_HOLDER_KEY, collectionHex)

    // (never starts the wallet's process: with no wallet process there is no open wallet, so the answer is "locked";
    // the browser e2e checks the browser starts no other process)
    private fun callGateProvider(context: Context, method: String, arg: String): String = if (!walletRunning(context)) LOCKED_JSON else try {
        context.contentResolver.call(Uri.parse("content://${authority(context)}"), method, arg, null)
            ?.getString(KEY_JSON) ?: LOCKED_JSON
    } catch (e: Exception) {
        Log.w(TAG, "gate provider call ($method) failed: ${e.javaClass.simpleName}")
        LOCKED_JSON
    }

    /** In the wallet's process: server.native_visibility(state). */
    private fun visibilityInProcess(state: String) = try {
        if (com.chaquo.python.Python.isStarted()) {
            com.chaquo.python.Python.getInstance().getModule("logos_embed").callAttr("native_visibility", state)
        }
        Unit
    } catch (e: Exception) {
        Log.w(TAG, "native_visibility failed: ${e.javaClass.simpleName}")
    }

    private fun gateInProcess(fn: String, arg: String): String = try {
        if (!com.chaquo.python.Python.isStarted()) {
            LOCKED_JSON
        } else {
            com.chaquo.python.Python.getInstance().getModule("logos_embed").callAttr(fn, arg)?.toString() ?: LOCKED_JSON
        }
    } catch (e: Exception) {
        Log.w(TAG, "$fn failed: ${e.javaClass.simpleName}")
        LOCKED_JSON
    }

    /** Runs in the wallet's process (android:process=":wallet", exported=false in the manifest). */
    class Provider : ContentProvider() {
        override fun onCreate() = true

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            // not exported, so only this app's uid gets here; checked again anyway
            val ours = Binder.getCallingUid() == Process.myUid()
            if (ours && method == VISIBILITY && (arg == "visible" || arg == "hidden" || arg == "browsing")) {
                visibilityInProcess(arg)
                return Bundle()
            }
            if (ours && arg != null) {
                when (method) {
                    GATE_TICKETS -> return Bundle().apply { putString(KEY_JSON, gateInProcess("native_gate_tickets", arg)) }
                    GATE_UNWRAP -> return Bundle().apply { putString(KEY_JSON, gateInProcess("native_gate_unwrap", arg)) }
                    GATE_NEW_HOLDER_KEY -> return Bundle().apply { putString(KEY_JSON, gateInProcess("native_gate_new_holder_key", arg)) }
                }
            }
            return Bundle().apply { putBoolean(KEY, ours && method == METHOD && inProcess()) }
        }

        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }
}
