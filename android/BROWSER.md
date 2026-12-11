# LNS Browser (Android)

Names Wallet includes a locked-down LNS browser for opening `lns://` sites on the phone.
Open it from the **Browser** tab in the bottom navigation bar.

## What it does

- **Address bar**: accepts `lns://name/path` as well as plain `name`, `@name`, `lns:name`, or `name.lez`.
- **Navigation**: Back, Forward, Reload/Stop, and a button to return to the wallet. Single-page view (no tabs).
- **Name resolution**: resolves names directly on the app's configured LEZ 0.4 network (`app/lez04.json`, overridden by `files/wallet/wallet-net04-config.json`). The name's identifier and decryption key are derived on the phone with Argon2id; the name itself is never sent to the RPC.
- **Byte sources** (every blob, root and folder lists included, by its CID, in this order):
  1. your own Logos Storage node, if you set one in the Browser's own **Browser settings > Advanced: own Storage node (optional)** (the Browser's gear, or its start screen) (its API address, `https://…/api/storage/v1`, or `http://127.0.0.1:<port>/api/storage/v1` on the phone; port 8080 is refused): `<api>/data/<cid>/network/stream`, then `<api>/data/<cid>`;
  2. the public gateway's raw route, `https://<name>.lnsweb.online/.lns/raw/<cid>`: the stored bytes unchanged, for CIDs in that name's current tree only (not asked when the record says `gateway=off`);
  3. otherwise the file is refused.
  The gateway is a byte source only: its bytes are checked exactly like the Storage node's. Its sanitized pages (`https://<name>.lnsweb.online/<path>`) are never fetched; their bytes never match the pinned hash.
- **Neither byte source is private.** The gateway's raw route sees the site's name and every CID asked for, so it can see which site you opened. Your own Storage node fetches with Storage's direct (non-Mix) transport, so the peers it is connected to can see which content it asked for. (Logos declined letting "private" Storage fetches ask connected peers, since that would leak intent; the desktop browser labels non-Mix fetches the same way.) The verification details say which was used for the page shown (`LnsFetchPath.kt`), one line per path that delivered any byte of that load (root, folder list, page, CSS, image, font or media), both lines if both were used:
  - `Fetched through the LNS gateway: it can see which site you opened`
  - `Fetched directly: connected peers can see which site you opened`

  Each navigation starts a fresh record. A file served from the phone's verified cache fetched nothing and adds no line, so a load served only from the cache (and an on-chain page) shows neither. Only answers with bytes count: a source asked that answered 404 or failed, and a media size probe, add no line.
- **Verification before display**: every file (root list/manifest, subfolder lists, HTML pages, stylesheets, images, and fonts) is checked against the SHA-256 hash pinned in the LNS record returned by your LEZ RPC before it is parsed or shown. Any tampered file, missing `cid.sha256`, missing entry hash, malformed folder list/manifest, or bare `cid://` address is refused with a plain error and never shown.
- **Verification badge**:
  - **Verified**: every file matched the SHA-256 hash in the LNS record returned by your LEZ RPC.
  - **On chain**: the page was stored directly in the LNS record returned by your LEZ RPC.
  - **Unverified**: verification failed or loading stopped; no unverified content is shown.
  - Hidden on the home screen and on names with no site. Tapping the badge opens copyable details (address, status, LEZ RPC host, source, CID, SHA-256, and where the load's bytes were fetched from).
- **No-site privacy rule**: an unregistered name, a registered name with no site, an expired name past its 30-day grace period, and a `gateway=off` site (when no Storage node is configured) all show the same single line: `There's no site at lns://NAME`.

## Video and audio

`LnsMedia.kt`, with the player in `BrowserActivity`. These are the rules, approved 2026-11-28:

- **Same-site files only.** A `<video>`/`<audio>` `src` (or, when the element has none, the first `<source src>`) must
  be a path of the site being shown, to a file with a media extension (`.mp4 .m4v .webm .ogv .mp3 .m4a .aac .oga .ogg
  .opus .wav .flac`). Anything else is not loaded and gets one line where the player would be: `http(s)://`, `//`,
  `data:`, `blob:`, `cid://`, `lns://`, and paths not in the tree.
- **Tap to play.** Every element is rebuilt from scratch with `controls` and `preload="none"`. `autoplay` (muted or
  not), `<track>`, fallback content and every other attribute are dropped. Kept: `width`, `height`, `loop`, `muted`,
  a same-site image `poster`, `id`, `class`, `style`, `title`, `aria-label`. The player gets `controlslist="nodownload"`
  (no download item in its menu). Nothing is downloaded until the person taps play.
- **The size, shown before playing.** A line under the player says, for example, "Video, 2.1 MB. Tap play to
  download it; it is checked against the site's hash before it plays." The size comes from the tree when a v1
  manifest pins it. Otherwise it is asked of the source as a hint: the Storage node's
  `<api>/data/<cid>/network/manifest` (`datasetSize`), or a HEAD of the gateway's raw route. If the size can't be
  found it says "size not known (up to 50 MB)".
- **A cap.** 50 MB (decimal) per file by default. Browser settings > Video and audio offers 10, 25, 50, 100 or
  200 MB, or Off; it is saved as `media_max_mb` in `lns-browser-settings.json`. A file known to be over the cap gets a
  line instead of a player. A download stops as soon as it passes the cap, whatever size the source declared, and
  nothing of it is kept. On a metered network (`isActiveNetworkMetered`) the browser asks "Download on mobile data?"
  before downloading more than 10 MB, or a file whose size isn't known.
- **Only checked bytes play.** On the tap, the player's first request waits while the file is downloaded in full
  (Storage node first, then the gateway's raw route, as for every file) into a temporary file in
  `cache/lns-media/`, hashed as it arrives. It is handed to the player only if its SHA-256 matches the hash pinned in
  the site's tree (and its length matches, when the tree pins one). Then every range request is answered from that
  checked copy: 206 with `Content-Range` (the WebView applies the range to the stream it is given), and 416 for a
  range past the end. A mismatch is refused with one line on the screen, "Video refused: it doesn't match the hash in
  the site's record.", and the player never gets a byte of it.
- **The phone's own decoders.** It plays through the WebView's own player (Android's MediaCodec). The app adds no
  media library.
- **No other way in.** The player's address is `https://lns-site.invalid/.lns-media/<token>/<file>`, with a random
  token for each page view. A plain request for a media file, or any request with a `Range` header outside a player,
  is refused, so an `<img>`, a stylesheet or a link naming the file starts no download.
- Limits: at most 16 media files per page. Checked copies for one page stay under max(2 × cap, 100 MB), and the least
  recently played go first. Copies are deleted when you leave the page or close the browser, and are never put in the
  shared verified cache.

## PDF documents

`LnsPdf.kt` and `PdfViewerScreen.kt`, inside `BrowserActivity`:

- **Frames stay stripped.** Same-site `<iframe>`, `<embed>`, and `<object>` tags pointing to `/.lez/<cid>` (a valid ChunkTech CID) or a same-site `.pdf` path are replaced by the sanitizer with a plain card (title, size once known, and an **Open PDF** button); all other frames stay stripped. A page whose only content is such a frame (like `lns://lan-03`) opens the viewer at once, with Back returning to the card. Direct links (`<a href="/.lez/<cid>">` or `…/file.pdf`) open the viewer too.
- **Streamed verification and 64 MiB cap.** In-page files stay capped at 8 MiB / 128 pieces; PDFs opened in the viewer allow up to 64 MiB and `LezChunk.MAX_PIECES` (4096 pieces). Pieces are written straight to a temporary file in `cache/lns-pdf/` as they arrive (never held in memory), verified against the Merkle root, pinned SHA-256, and `%PDF-` header, and only then cached by SHA-256 (oldest cached PDFs evicted beyond 200 MB). On mobile data the browser asks before fetching more than 10 MB, and shows progress with a Cancel button.
- **Native `PdfRenderer` viewer.** Opens only the verified cache file via `ParcelFileDescriptor` (never a URL), renders pages lazily as bitmaps into a bounded in-memory LRU cache while scrolling vertically, supports pinch zoom and a live page counter (`3 / 40`), and draws in `BrowserPalette` (light and dark).

## WebView lock-down

Verified pages are rendered in a locked-down Android `WebView`, in the browser's own process (`:browser`) with its own WebView folder, apart from the wallet (`:wallet`: keys, server, app key cookie):

- **JavaScript is off** (`javaScriptEnabled = false`), and an HTML sanitizer also strips `<script>`, `<iframe>`, `<object>`, `<embed>`, `<meta http-equiv>`, and `on*=` attributes while injecting a strict `Content-Security-Policy` (`script-src 'none'; connect-src 'none'; object-src 'none'; frame-src 'none'`).
- **No network access from the page**: a verified page is opened at its address on the synthetic origin `https://lns-site.invalid/` (`loadUrl`, never a `data:` URL), and `shouldInterceptRequest` answers that one main-frame request with the verified HTML it holds. It serves only hash-verified non-script files from the active site for everything else and blocks every other request (any other top-level load, external websites, trackers, `127.0.0.1`, `file://`, `content://`); inline `data:` images are decoded by the WebView without a request.
- **No storage or local file access**: `domStorageEnabled = false`, `databaseEnabled = false`, `allowFileAccess = false`, `allowContentAccess = false`, `LOAD_NO_CACHE`, cookies off. Because pages never load on `127.0.0.1`, the wallet server's `app_key` cookie is never sent to site content.
- **Links**:
  - Same-site links and other `lns://` links open inside this browser.
  - Links to an LNS site on the https gateway, `https://<name>.lnsweb.online/...` or `https://<name>.nameswallet.app/...`, open inside as `lns://<name>/...` (verified like any other), and so do such addresses typed in the address bar. Not for the gateway's reserved hosts (`lez`, `www` and the rest of lns-gateway's `RESERVED_LABELS`), the bare domains, or `/.lns/` paths (`LnsLinkPolicy.gatewayLinkToLns`).
  - External `https://` links show a confirmation dialog with the full URL before opening in the phone's web browser (with an option to copy the link or cancel).
  - `http://`, `cid://`, `javascript:`, `data:`, `file:`, `content:`, `intent:`, `mailto:`, localhost, and private IP links are blocked.

## Accessibility

- All buttons and fields have TalkBack labels (`contentDescription`) and meet 48dp touch targets.
- Text uses `sp` units and the WebView updates `textZoom` to match Android's system font scaling.
- No-site messages, error messages, home text, and verification details are selectable and copyable.
- Colours follow the wallet's warm cream / dark ink / orange palette with no green or blue.

## Emulator test

`tests/browser_emulator_e2e.sh` (CI: `android-app.yml`, job `browser-e2e`) installs the APK on an emulator, reads the screen back (uiautomator), and reads the page the WebView shows over its devtools socket (`tests/browser_devtools.py`: the document's text; uiautomator sees no text in a WebView with JavaScript off). It runs on API 30 (an old WebView) and API 35 (a newer one) with the debug APK, and on API 35 with the `e2e` build: the release build type (not debuggable), signed with the debug key, devtools on, CI only, never shipped. Video (`fixvideo`, `fixbigvideo`; the clip is made in CI with ffmpeg's test pattern, H.264 with its index at the
end, no audio): the same-site `<video autoplay muted>` is one tap-to-play player with its size shown. It has no
autoplay, its preload is none, and nothing is downloaded before the tap; an `<img>` naming the file starts nothing
either. An outside `<video>` is a line, not a player. After a real tap (`adb input tap`) the clip is downloaded,
checked and plays (`played`/`currentTime` read over devtools with JavaScript, in the test only), and seeking works.
With one byte of the clip changed, it is refused on screen and never plays. With the cap at 1 MB, a 2.5 MB file of
known size is a line instead of a player and is never downloaded. One of unknown size is cut off at the cap after
the tap, never plays, and nothing of it is kept. Cases: `lns://helloworld` on our LEZ 0.4 (an on-chain page) opens with **On chain** and its own text; real `lns://web` (a Storage site) opens **Verified** with no Storage node, from the gateway's raw route, and its own text; an unregistered name shows the one no-site line; then, against `tests/browser_fixture.py` (a stand-in LEZ 0.4 RPC, Storage node and gateway raw route, made with argon2-cffi and cryptography, not with the app's code), `lns://fixsite` opens **Verified** with the right bytes and is refused with one byte changed, `lns://fixraw` (only on the stand-in raw route) opens **Verified** and is refused when one byte of its raw page is changed, `fixnosite` (registered, no site) and `fixnobody` (unregistered) show identical screens, and every control has a TalkBack label. Screens, UI dumps, page text and logcat are in the job's `browser-e2e-*` artifacts.

## Test page list

Use this checklist when building and testing on an emulator or phone (in addition to the JVM unit tests `./gradlew testDebugUnitTest`):

| # | Test case | Input / setup | Expected result |
|---|---|---|---|
| 1 | Plain name input | Type `alice` (or `@Alice` / `alice.lez`) and tap **Go** | Normalizes to `lns://alice`, resolves via LEZ 0.4 RPC. |
| 2 | Multi-file `lns-links/1` site (with Storage node) | Configure a reachable Logos Storage node; open a valid `lns-links/1` site with HTML, CSS, image, and subfolder (`docs/guide.html`) | Root list, subfolder list, HTML, CSS, and image all SHA-256 verify; page renders with styles and images; badge reads **Verified**. |
| 3 | Storage site via the gateway's raw route | No Storage node; open `lns://web` | Every file comes from `https://web.lnsweb.online/.lns/raw/<cid>` and matches; page renders with styles; badge reads **Verified**; verification details show `Public gateway (byte source)`. |
| 4 | Tampered raw response refused | No Storage node; a raw route that returns changed bytes for a pinned file | Refused with a plain SHA-256 mismatch error; badge reads **Unverified**; the changed bytes are never shown. |
| 5 | On-chain HTML page | Open a name with no `cid` and a sealed on-chain HTML page | Renders at `/` and `/index.html`; badge reads **On chain**; `/other` shows Page not found. |
| 6 | Unregistered name | Open `definitely-unregistered-test-name` | Single copyable line: `There's no site at lns://definitely-unregistered-test-name`. Badge hidden. |
| 7 | Registered name with no site | Open a registered name with no `cid` and no on-chain page | Identical single line: `There's no site at lns://NAME`. Badge hidden. |
| 8 | `gateway=off` without Storage node | Open a name with `gateway=off` and no Storage node configured | Identical single line: `There's no site at lns://NAME`. Zero gateway requests sent. Badge hidden. |
| 9 | Missing `cid.sha256` | Open a name whose record has `cid` but no `cid.sha256` | Refused immediately with plain error; badge reads **Unverified**; zero file fetches. |
| 10 | Bare `cid://` URL | Enter `cid://zDvZRwzm...` in address bar | Refused immediately with plain error; badge reads **Unverified**; zero network requests. |
| 11 | Tampered file | Serve altered bytes for a pinned file | Refused with SHA-256 mismatch error; badge reads **Unverified**; altered bytes never shown. |
| 12 | Cross-site `lns://` link & Back/Forward | Tap an `lns://other` link inside a verified page, then tap Back and Forward | Navigates inside the LNS browser; Back and Forward move through history; Android Back returns to Wallet from the first entry. |
| 13 | External `https://` link confirmation | Tap an `https://example.org` link inside a verified page | Confirmation dialog shows the full URL with **Open**, **Copy link**, and **Cancel**; never opens without confirmation. |
| 14 | Blocked scripts and external trackers | Open a verified test page containing `<script>`, `onclick=`, `<img src="https://example.org/p.png">`, `<img src="http://127.0.0.1:18190/api/wallet">`, and `<a href="javascript:alert(1)">` | Script does not run; external and `127.0.0.1` subresources are blocked (HTTP 403 in `shouldInterceptRequest`); `javascript:` link is blocked. |
| 15 | Accessibility (TalkBack & font scaling) | Turn on TalkBack and set Android Font size to Largest | Every control announces a clear label; address bar, status views, and WebView page text scale cleanly; error and verification details are selectable/copyable. |
| 16 | Video: tap to play | Open a site with `<video src="clip.mp4" autoplay muted>` | No autoplay; a player with the size under it; nothing downloaded until you tap play; after the tap, "Checking the video…" then it plays. |
| 17 | Video: tampered or too big | One byte of the clip changed; or a file over the cap (Browser settings) | "Video refused: it doesn't match the hash in the site's record." and it never plays; over the cap: a line instead of a player, or "Video not played: it is over this browser's … limit". |
| 18 | Video: outside file, mobile data | `<video src="https://example.org/a.mp4">`; a 20 MB clip on mobile data | The outside one is a line, never fetched. On mobile data you are asked "Download on mobile data?" before the download. |

## In the app, and its colours (0.5.35)

- **X goes back to the open wallet.** While the browser shows, it tells the wallet every 3 s that the app is still in
  front (`WalletLock.report(..., "visible")` → `server.native_visibility`, through the wallet process's provider; it
  never opens a locked wallet), so the wallet's one-minute leave grace doesn't run. Only touches count as use
  (`onUserInteraction` → "browsing", at most every 3 s), so the idle auto-lock still runs while the browser just sits
  in front (key review 2). Leaving the app from the browser (Home, the screen off) reports "hidden", and the
  wallet's minute starts as it would from its own screen. Before this, X after a minute of browsing landed on the lock
  screen (Jef, 2026-11-28).
- **Colours:** `BrowserPalette` (light and dark), checked by `BrowserPaletteTest` for WCAG AA. Each text colour on each
  surface is at least 4.5:1, and a field's border 3:1. The two dialogs (verification details, external link) draw with
  it: card background, ink text, buttons in the accent text colour. Before, the system dialog theme put orange
  buttons on dark grey, about 3:1.

