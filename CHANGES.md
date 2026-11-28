# Changes

## Android 0.5.31 (versionCode 42)

- **LNS Browser (`android/BROWSER.md`)**:
  - Added a locked-down LNS Browser screen (`BrowserActivity`) reachable from the **Browser** tab in the Android app's main navigation bar.
  - Accepts `lns://name/path`, `lns:name`, `@name`, `name.lez`, and plain `name`, with Back, Forward, Reload/Stop, and copyable verification details.
  - Resolves LNS names on the app's configured LEZ 0.4 RPC (`lez04.json` / `wallet-net04-config.json`) with on-device Argon2id derivation and AES-256-GCM record/page decryption.
  - Fetches site files from an optional Logos Storage node (port 8080 refused) or from `https://<name>.lnsweb.online/` as a byte source only, and verifies every file's SHA-256 against the on-chain hash/folder list (`lns-links/1`)/manifest (`lns-site-manifest` v1) before parsing or displaying.
  - Refuses unverified or tampered files, missing `cid.sha256`, unpinned folder entries, and bare `cid://` URLs with plain errors; shows the identical single line `There's no site at lns://NAME` for unregistered names, names with no site, expired names, and `gateway=off` without a Storage node.
  - Renders verified HTML in a locked-down `WebView` (JavaScript off, no DOM storage/cookies/file/content access, zero network egress via `shouldInterceptRequest` on `https://lns-site.invalid/`, `lns://` links handled in-browser, `https://` links confirmed via dialog).
  - Logos Storage: files come from `<api>/data/<cid>/network/stream`, where the Storage node setting is the API address (`…/api/storage/v1`, added if left out). The LEZ RPC reply cap now fits an 80 KiB on-chain page (the RPC sends state as a JSON array of numbers).
  - Known limit: the public gateway rewrites HTML, CSS and SVG, so without a Storage node only on-chain pages open; Storage sites are refused (their bytes never match the pinned hash).
  - The browser runs in its own process (`:browser`) with its own WebView folder, not in the wallet's: a site never shares a process, cookies or cache with the wallet, and a wallet server crash can't close the browser.
  - Emulator test `tests/browser_emulator_e2e.sh` (job `browser-e2e`): a real on-chain site on our LEZ 0.4, a tampered file refused next to the same file accepted, the no-site line, TalkBack labels.
  - Added TalkBack labels on all controls, system font-scale support (`sp` + WebView `textZoom`), selectable/copyable status and verification text, and JVM unit tests (`LnsUrlTest`, `LnsVerificationTest`, `LnsLinkInterceptionTest`).
