# Changes

## Android 0.5.31 (versionCode 42)

- **LNS Browser (`android/BROWSER.md`)**:
  - Added a locked-down LNS Browser screen (`BrowserActivity`) reachable from the **Browser** tab in the Android app's main navigation bar.
  - Accepts `lns://name/path`, `lns:name`, `@name`, `name.lez`, and plain `name`, with Back, Forward, Reload/Stop, and copyable verification details.
  - Resolves LNS names on the app's configured LEZ 0.4 RPC (`lez04.json` / `wallet-net04-config.json`) with on-device Argon2id derivation and AES-256-GCM record/page decryption.
  - Fetches site files from an optional Logos Storage node (port 8080 refused) or from `https://<name>.lnsweb.online/` as a byte source only, and verifies every file's SHA-256 against the on-chain hash/folder list (`lns-links/1`)/manifest (`lns-site-manifest` v1) before parsing or displaying.
  - Refuses unverified or tampered files, missing `cid.sha256`, unpinned folder entries, and bare `cid://` URLs with plain errors; shows the identical single line `There's no site at lns://NAME` for unregistered names, names with no site, expired names, and `gateway=off` without a Storage node.
  - Renders verified HTML in a locked-down `WebView` (JavaScript off, no DOM storage/cookies/file/content access, zero network egress via `shouldInterceptRequest` on `https://lns-site.invalid/`, `lns://` links handled in-browser, `https://` links confirmed via dialog).
  - Added TalkBack labels on all controls, system font-scale support (`sp` + WebView `textZoom`), selectable/copyable status and verification text, and JVM unit tests (`LnsUrlTest`, `LnsVerificationTest`, `LnsLinkInterceptionTest`).
