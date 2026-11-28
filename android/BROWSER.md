# LNS Browser (Android)

Names Wallet includes a locked-down LNS browser for opening `lns://` sites on the phone.
Open it from the **Browser** tab in the bottom navigation bar.

## What it does

- **Address bar**: accepts `lns://name/path` as well as plain `name`, `@name`, `lns:name`, or `name.lez`.
- **Navigation**: Back, Forward, Reload/Stop, and a button to return to the wallet. Single-page view (no tabs).
- **Name resolution**: resolves names directly on the app's configured LEZ 0.4 network (`app/lez04.json`, overridden by `files/wallet/wallet-net04-config.json`). The name's identifier and decryption key are derived on the phone with Argon2id; the name itself is never sent to the RPC.
- **Byte sources** (every blob, root and folder lists included, by its CID, in this order):
  1. your own Logos Storage node, if you set one in the wallet's **Settings > Browser > Advanced: own Storage node (optional)** (its API address, `https://…/api/storage/v1`, or `http://127.0.0.1:<port>/api/storage/v1` on the phone; port 8080 is refused): `<api>/data/<cid>/network/stream`, then `<api>/data/<cid>`;
  2. the public gateway's raw route, `https://<name>.lnsweb.online/.lns/raw/<cid>`: the stored bytes unchanged, for CIDs in that name's current tree only (not asked when the record says `gateway=off`);
  3. otherwise the file is refused.
  The gateway is a byte source only: its bytes are checked exactly like the Storage node's. Its sanitized pages (`https://<name>.lnsweb.online/<path>`) are never fetched; their bytes never match the pinned hash.
- **Verification before display**: every file (root list/manifest, subfolder lists, HTML pages, stylesheets, images, and fonts) is checked against the SHA-256 hash pinned in the LNS record returned by your LEZ RPC before it is parsed or shown. Any tampered file, missing `cid.sha256`, missing entry hash, malformed folder list/manifest, or bare `cid://` address is refused with a plain error and never shown.
- **Verification badge**:
  - **Verified**: every file matched the SHA-256 hash in the LNS record returned by your LEZ RPC.
  - **On chain**: the page was stored directly in the LNS record returned by your LEZ RPC.
  - **Unverified**: verification failed or loading stopped; no unverified content is shown.
  - Hidden on the home screen and on names with no site. Tapping the badge opens copyable details (address, status, LEZ RPC host, source, CID, SHA-256).
- **No-site privacy rule**: an unregistered name, a registered name with no site, an expired name past its 30-day grace period, and a `gateway=off` site (when no Storage node is configured) all show the same single line: `There's no site at lns://NAME`.

## WebView lock-down

Verified pages are rendered in a locked-down Android `WebView`, in the browser's own process (`:browser`) with its own WebView folder, apart from the wallet (`:wallet`: keys, server, app key cookie):

- **JavaScript is off** (`javaScriptEnabled = false`), and an HTML sanitizer also strips `<script>`, `<iframe>`, `<object>`, `<embed>`, `<meta http-equiv>`, and `on*=` attributes while injecting a strict `Content-Security-Policy` (`script-src 'none'; connect-src 'none'; object-src 'none'; frame-src 'none'`).
- **No network access from the page**: a verified page is opened at its address on the synthetic origin `https://lns-site.invalid/` (`loadUrl`, never a `data:` URL), and `shouldInterceptRequest` answers that one main-frame request with the verified HTML it holds. It serves only hash-verified non-script files from the active site for everything else and blocks every other request (any other top-level load, external websites, trackers, `127.0.0.1`, `file://`, `content://`); inline `data:` images are decoded by the WebView without a request.
- **No storage or local file access**: `domStorageEnabled = false`, `databaseEnabled = false`, `allowFileAccess = false`, `allowContentAccess = false`, `LOAD_NO_CACHE`, cookies off. Because pages never load on `127.0.0.1`, the wallet server's `app_key` cookie is never sent to site content.
- **Links**:
  - Same-site links and other `lns://` links open inside this browser.
  - External `https://` links show a confirmation dialog with the full URL before opening in the phone's web browser (with an option to copy the link or cancel).
  - `http://`, `cid://`, `javascript:`, `data:`, `file:`, `content:`, `intent:`, `mailto:`, localhost, and private IP links are blocked.

## Accessibility

- All buttons and fields have TalkBack labels (`contentDescription`) and meet 48dp touch targets.
- Text uses `sp` units and the WebView updates `textZoom` to match Android's system font scaling.
- No-site messages, error messages, home text, and verification details are selectable and copyable.
- Colours follow the wallet's warm cream / dark ink / orange palette with no green or blue.

## Emulator test

`tests/browser_emulator_e2e.sh` (CI: `android-app.yml`, job `browser-e2e`) installs the APK on an emulator, reads the screen back (uiautomator), and reads the page the WebView shows over its devtools socket (`tests/browser_devtools.py`: the document's text; uiautomator sees no text in a WebView with JavaScript off). It runs on API 30 (an old WebView) and API 35 (a newer one) with the debug APK, and on API 35 with the `e2e` build: the release build type (not debuggable), signed with the debug key, devtools on, CI only, never shipped. Cases: `lns://helloworld` on our LEZ 0.4 (an on-chain page) opens with **On chain** and its own text; real `lns://web` (a Storage site) opens **Verified** with no Storage node, from the gateway's raw route, and its own text; an unregistered name shows the one no-site line; then, against `tests/browser_fixture.py` (a stand-in LEZ 0.4 RPC, Storage node and gateway raw route, made with argon2-cffi and cryptography, not with the app's code), `lns://fixsite` opens **Verified** with the right bytes and is refused with one byte changed, `lns://fixraw` (only on the stand-in raw route) opens **Verified** and is refused when one byte of its raw page is changed, `fixnosite` (registered, no site) and `fixnobody` (unregistered) show identical screens, and every control has a TalkBack label. Screens, UI dumps, page text and logcat are in the job's `browser-e2e-*` artifacts.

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

## In the app, and its colours (0.5.35)

- **X goes back to the open wallet.** While the browser shows, it tells the wallet every 3 s that the app is in use
  (`WalletLock.report(..., "browsing")` → `server.native_visibility("browsing")`, through the wallet process's
  provider; it never opens a locked wallet). So browsing longer than the wallet's one-minute leave grace, or its idle
  auto-lock, doesn't lock it. Leaving the app from the browser (Home, the screen off) reports "hidden", and the
  wallet's minute starts as it would from its own screen. Before this, X after a minute of browsing landed on the lock
  screen (Jef, 2026-11-28).
- **Colours:** `BrowserPalette` (light and dark), checked by `BrowserPaletteTest` for WCAG AA. Each text colour on each
  surface is at least 4.5:1, and a field's border 3:1. The two dialogs (verification details, external link) draw with
  it: card background, ink text, buttons in the accent text colour. Before, the system dialog theme put orange
  buttons on dark grey, about 3:1.

