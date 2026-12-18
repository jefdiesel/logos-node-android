package io.github.jefdiesel.logosnode

import java.io.IOException
import java.util.EnumSet

/**
 * Where one page load's bytes came from, for the browser's Verification details. Neither byte source is private:
 *
 * - the public gateway's raw route (`https://<name>.lnsweb.online/.lns/raw/<cid>`) sees the site's name and every CID
 *   asked for, so it can see which site you opened;
 * - your own Logos Storage node fetches with Storage's direct (non-Mix) transport, so the peers it is connected to can
 *   see which content it asked for.
 *
 * Logos declined letting "private" Storage fetches ask connected peers (it would leak intent), so, as in the desktop
 * browser, every non-Mix fetch is labelled. A [Load] is one navigation: [Recording] wraps both byte sources for that
 * navigation and marks a path each time it hands back bytes (root, folder list, page, CSS, image, font or media).
 * Marks never clear, so a path stays listed if any file of the load came over it. A file served from the verified
 * cache never reaches a source and marks nothing; a load served only from the cache gets no line.
 *
 * Only answers with bytes count. A source that was asked and answered 404 or failed, and a media size probe (a HEAD
 * of the gateway's raw route, or the Storage node's manifest call), mark nothing.
 */
object LnsFetchPath {
    enum class Path(val line: String) {
        OWN_NODE("Fetched directly: connected peers can see which site you opened"),
        GATEWAY("Fetched through the LNS gateway: it can see which site you opened"),
        LEZ("Fetched from LEZ: your LEZ RPC can see which transactions you asked for"),
    }

    /** One navigation's record. Safe to mark from any thread (the loader, WebView requests, media taps). */
    class Load {
        private val used: EnumSet<Path> = EnumSet.noneOf(Path::class.java)

        fun mark(path: Path) {
            synchronized(used) { used.add(path) }
        }

        fun paths(): Set<Path> = synchronized(used) { EnumSet.copyOf(used) }

        /** The plain lines for the details, own node first, then the gateway; empty when nothing was fetched. */
        fun lines(): List<String> = linesFor(paths())
    }

    fun linesFor(paths: Set<Path>): List<String> = Path.values().filter { it in paths }.map { it.line }

    /** [inner] unchanged (same label, same answers), marking [path] in [load] whenever it hands back bytes. */
    class Recording(
        private val inner: LnsVerifier.ByteSource,
        private val path: Path,
        private val load: Load,
    ) : LnsVerifier.ByteSource {
        override val label: String
            get() = inner.label

        override val isLezSource: Boolean
            get() = inner.isLezSource

        @Throws(IOException::class)
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? =
            inner.fetch(name, cid, maxBytes)?.also { load.mark(path) }

        @Throws(IOException::class)
        override fun fetchBlob(name: String, cid: String, maxBytes: Int): LnsVerifier.FetchedBlob? =
            inner.fetchBlob(name, cid, maxBytes)?.also { load.mark(path) }

        @Throws(IOException::class)
        override fun openStream(name: String, cid: String): LnsVerifier.BlobStream? =
            inner.openStream(name, cid)?.also { load.mark(path) }

        @Throws(IOException::class)
        override fun probeSize(name: String, cid: String): Long? = inner.probeSize(name, cid)
        override fun probeManifest(name: String, cid: String): LezChunk.Manifest? = inner.probeManifest(name, cid)
    }

    fun wrap(source: LnsVerifier.ByteSource?, path: Path, load: Load): LnsVerifier.ByteSource? =
        source?.let { Recording(it, path, load) }

    /** [inner] unchanged, marking [Path.LEZ] in [load] whenever a LEZ transaction returns bytes. */
    class RecordingTransactionFetcher(
        private val inner: LezChunk.TransactionFetcher,
        private val load: Load,
    ) : LezChunk.TransactionFetcher {
        @Throws(IOException::class)
        override fun fetchTransaction(txHashHex: String): ByteArray? =
            inner.fetchTransaction(txHashHex)?.also { load.mark(Path.LEZ) }
    }

    fun wrap(fetcher: LezChunk.TransactionFetcher?, load: Load): LezChunk.TransactionFetcher? =
        fetcher?.let { RecordingTransactionFetcher(it, load) }
}
