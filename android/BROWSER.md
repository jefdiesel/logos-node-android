# LNS Browser (Android)

Names Wallet includes a locked-down LNS browser for opening `lns://` sites on the phone.
Open it from the **Browser** tab in the bottom navigation bar.

## What it does

- **Address bar**: accepts `lns://name/path` as well as plain `name`, `@name`, `lns:name`, or `name.lez`.
- **Navigation**: Back, Forward, Reload/Stop, and a button to return to the wallet. Single-page view (no tabs).
- **Name resolution**: resolves names directly on the app's configured LEZ 0.4 network (`app/lez04.json`, overridden by `files/wallet/wallet-net04-config.json`). The name's identifier and decryption key are derived on the phone with Argon2id; the name itself is never sent to the RPC.
- **Byte sources**:
  - If you configure a Logos Storage node in **Storage node settings** (its API address, `https://…/api/storage/v1`, or `http://127.0.0.1:<port>/api/storage/v1` on the phone; port 8080 is refused), the browser fetches files by CID from that node first (`<api>/data/<cid>/network/stream`).
  - Otherwise, it fetches from the public gateway (`https://<name>.lnsweb.online/`) as a **byte source only**.
  - **Known limit:** the public gateway rewrites HTML, CSS and SVG (it strips scripts and adds its banner), so those files never match the pinned hash and are refused. Without a Storage node only on-chain pages open; a Storage site (`cid`) needs a Storage node.
- **Verification before display**: every file (root list/manifest, subfolder lists, HTML pages, stylesheets, images, and fonts) is checked against the SHA-256 hash pinned in the LNS record returned by your LEZ RPC before it is parsed or shown. Any tampered file, missing `cid.sha256`, missing entry hash, malformed folder list/manifest, or bare `cid://` address is refused with a plain error and never shown.
- **Verification badge**:
  - **Verified**: every file matched the SHA-256 hash in the LNS record returned by your LEZ RPC.
  - **On chain**: the page was stored directly in the LNS record returned by your LEZ RPC.
  - **Unverified**: verification failed or loading stopped; no unverified content is shown.
  - Hidden on the home screen and on names with no site. Tapping the badge opens copyable details (address, status, LEZ RPC host, source, CID, SHA-256) and Storage node settings.
- **No-site privacy rule**: an unregistered name, a registered name with no site, an expired name past its 30-day grace period, and a `gateway=off` site (when no Storage node is configured) all show the same single line: `There's no site at lns://NAME`.

## WebView lock-down

Verified pages are rendered in a locked-down Android `WebView`, in the browser's own process (`:browser`) with its own WebView folder, apart from the wallet (`:wallet`: keys, server, app key cookie):

- **JavaScript is off** (`javaScriptEnabled = false`), and an HTML sanitizer also strips `<script>`, `<iframe>`, `<object>`, `<embed>`, `<meta http-equiv>`, and `on*=` attributes while injecting a strict `Content-Security-Policy` (`script-src 'none'; connect-src 'none'; object-src 'none'; frame-src 'none'`).
- **No network access from the page**: pages are loaded on the synthetic origin `https://lns-site.invalid/`. `shouldInterceptRequest` serves only hash-verified non-script files from the active site and blocks every other request (external websites, trackers, `127.0.0.1`, `file://`, `content://`).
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

`tests/browser_emulator_e2e.sh` (CI: `android-app.yml`, job `browser-e2e`) installs the debug APK on an API 30 emulator and reads the screen back: `lns://helloworld` on our LEZ 0.4 (an on-chain page) opens with **On chain**; an unregistered name on that chain shows the one no-site line; then, against `tests/browser_fixture.py` (a stand-in LEZ 0.4 RPC and Storage node made with argon2-cffi and cryptography, not with the app's code), `lns://fixsite` opens **Verified** with the right bytes and is refused with one byte changed (same name, same path), `fixnosite` (registered, no site) and `fixnobody` (unregistered) show identical screens, and every control has a TalkBack label. Screens, UI dumps and logcat are in the job's `browser-e2e` artifact.

## Test page list

Use this checklist when building and testing on an emulator or phone (in addition to the JVM unit tests `./gradlew testDebugUnitTest`):

| # | Test case | Input / setup | Expected result |
|---|---|---|---|
| 1 | Plain name input | Type `alice` (or `@Alice` / `alice.lez`) and tap **Go** | Normalizes to `lns://alice`, resolves via LEZ 0.4 RPC. |
| 2 | Multi-file `lns-links/1` site (with Storage node) | Configure a reachable Logos Storage node; open a valid `lns-links/1` site with HTML, CSS, image, and subfolder (`docs/guide.html`) | Root list, subfolder list, HTML, CSS, and image all SHA-256 verify; page renders with styles and images; badge reads **Verified**. |
| 3 | Single-file site via gateway byte source | No Storage node; open a single-file site whose gateway response matches `cid.sha256` byte-for-byte | Page renders; badge reads **Verified**; verification details show `Public gateway (byte source)`. |
| 4 | Gateway-modified HTML refused | No Storage node; open a site where the gateway rewrites HTML / adds a banner so SHA-256 differs from on-chain pin | Refused with a plain SHA-256 mismatch error; badge reads **Unverified**; modified HTML is never shown. |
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
