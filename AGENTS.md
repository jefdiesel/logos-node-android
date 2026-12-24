# AGENTS.md

A short guide for developers (and coding agents) working in this repository.

## What this is

Names Wallet: a Logos blockchain node, a wallet and end-to-end encrypted messages, running on an Android
phone. Unofficial community work, testnet only.

- `app/`: the web app. `server.py` (Python, no third-party packages) serves the wallet page `index.html`,
  talks to the node and the messaging node, and keeps the wallet's and the chats' files. `messages/` is the
  Messages screen (`messages.js`) and its model (`chat-core.js`); `msg-crypto.js` and the `noble-*` folders
  are vendored (see `app/messages/VENDORED.txt`); `messages.js` also draws the bar (Wallet | Messages, and in the
  Android app Wallet | Messages | Browser) and the Wallet's Tokens | NFTs switch. Menus (2026-12-09): one main
  Settings behind the gear, top right of every screen (Connections, Node, Network, Your computer, Security, Backup & restore,
  Updates, Appearance, About; `ST_GROUPS` in `index.html`, a group's `scope` says whose it is); each page has its own
  settings from a labelled row at its end (Wallet settings: Names, Hide balances; Messages settings), ending in "All
  settings"; Browser settings are native, inside the Browser (`BrowserSettingsScreen.kt`): its gear opens a small menu,
  Browser settings or All settings (main Settings, back in the wallet as an activity result). Connections (the local
  mesh) is a Settings row opening `ConnectionsActivity`, no longer a button on the Node screen. Connections, Connect to a
  phone (`MeshPairActivity`) and the Node screen draw in the app's look (`AppLook.kt`: BrowserPalette, light/dark from the page's
  Appearance via `files/appearance.txt`); the Node screen's cards (height or "Last known: block N", one status line,
  State / Nodes connected / New blocks a minute) take their words from `NodeScreenText.kt`, its log and build lines
  sit under a closed Details; their words are in `MeshText.kt`, the per-mode cards in `MeshCards` (hosting a hotspot only
  under Bridge). Connecting is one flow (Connect to a phone): what the scanned code holds decides join / connect here /
  reconnect (`ConnectPlan` in `MeshText.kt`); the host side is one switch under Bridge, "Let nearby phones connect to
  this one", owned by the service (`MeshRuntime.letNearbyPhonesConnect`). Phone names: "This phone's name" on
  Connections (`files/mesh/phone-name.txt`, default the model) is sent as `dev` in the pairing code (`PhoneName`); the
  other phone shows it ("Pixel8's network"), never the Wi-Fi name except under Details; nicknames are
  `PairedDevice.label` (fallback: LNS claim, then the sent `dev` name). After an app restart `MeshResume.kt` + `files/mesh/resume.json` restart the host's hotspot (new
  name: the other phone scans once) or rejoin the saved hotspot (joiner); `files/mesh/live.json` feeds Settings >
  Connections' line. The scanner (`ScanActivity`) takes a purpose (`ScanPurpose`; the page calls `scanQrFor`). In the app, Settings >
  Node opens the native Node screen at once (the node icon still opens the web Node page); the Node screen's "Mobile
  mode" button comes back to the web Settings > Node page, where Mobile mode lives (a result to WalletActivity). The app is LEZ 0.4 only (LEZ 0.3 was taken out in web app 0.9.33): name
  lookups (Messages, sending to a name) read the LNS registry on LEZ 0.4 (`lns_registry` in `lez04.json`) through
  `/api/names/rpc` (getAccountView only). `lez04.py` (with its settings in `lez04.json`) and `net04/net04.js` are
  the Wallet's LEZ 0.4 part, below the Logos coins (Android only): read-only balances, read by the server from an
  outside endpoint, never on the money path;
  `<data>/wallet-net04-config.json` overrides `lez04.json` (for example `rpc_url`, or `config_account`, which
  is otherwise derived from `bridge_program`); Settings > Network writes `rpc_url` + `chain_id` there only when
  that RPC reports that chain id. `net04/nft.js` is the NFTs screen (the Wallet's NFTs view): NFTs of the
  watched accounts under the NFT programs the person lists, and the LNS name card, drawn on the phone with the
  bundled fonts in `net04/fonts/` (OFL, see its `VENDORED.txt`); an LNS name's NFT is read from the name's record
  (`lez04.read_deed`, following the names project's LNS name NFT ("deed") design, live on our LEZ 0.4).
  `signer04.py` (with `net04/sign04.js`) is the LEZ 0.4 signer (Android only, with `libnames04.so`; see
  `android/NAMES04.md`): the account made by itself from the node wallet's own keys (`android/KEY-DERIVATION.md`;
  key changes there need an independent review), the phone's own wallet (a new phrase) or the desktop's accounts
  restored from its recovery phrase, then public sends (To, Amount, a Review step that checks with `send` `check: true`, Confirm), NFT receive and send, "Claim NFT (free)" on an LNS name, and the faucet; its own wallet
  folder and forwarder. `net04/name04.js` is Wallet settings > Names: an LNS name registered for the phone's own LEZ 0.4
  account (the signer's register job). Without the signer, LEZ 0.4 is view-only. `release.json` lists every file and its sha256: the in-app updater uses it.
- `android/`: the Android app (Kotlin) that runs the node, the messaging node and `server.py` (in embedded
  Python), and shows the page in a WebView. Read `android/README.md` first.
- `native/`: builds the blockchain node for Android from its source, with the patches in `native/patches/`.
- `messaging/`: the messaging (Waku) node runner and its configs. See `messaging/README.md`.
- `install.sh`, `install-termux.sh`: install the node and the web app on Linux (Android's Terminal app) or
  in Termux. See `README.md`.
- `tests/`: the tests and their stand-ins (a fake node, a fake messaging network, fake LNS signer). CI runs
  them from `.github/workflows/install-test.yml`, about 25 steps; a few are listed below. `tools/`:
  `release.py`, `decrypt-backup.py`, `msg-peer.mjs`.
- `docs/`: user-facing notes (`messages.md`, `backup.md`, `updating.md`, `sync-on-a-phone.md`,
  `start-from-a-synced-database.md`).

## Branches

- `main` (the default branch): the Linux and Termux install, and the web app. When every CI job passes on
  `main`, the `promote` job moves `release` to that commit.
- `release`: what installed web apps update from. Only CI moves it; never push to it.
- `android-app`: the Android app's line (the APK the phone runs). Work branches start from it and merge
  back after review.
- Other branches are work in progress or older lines.

## Building

Everything is built in CI. Nothing needs to be built on a laptop.

- `.github/workflows/android-app.yml`: the debug APK. It takes the node, the messaging library and the LEZ 0.4
  signer from earlier CI runs pinned in `android/node.properties`, `android/messaging-run.txt` with
  `android/messaging.sha256`, and the LEZ signers pinned in `app/lez-versions.json` (one per LEZ version
  that has one, read by `tools/lez-signers.py`), checks each against its sha256, runs the
  unit tests and checks the APK. The APK is a workflow artifact only. It also checks the release variant
  compiles, isn't debuggable, and is never packaged without the release key.
  It also builds the `e2e` APK (the release build type, not debuggable, signed with the public debug key, WebView
  devtools on; CI only, never shipped) and runs the LNS Browser's emulator test (`tests/browser_emulator_e2e.sh`,
  with `tests/browser_fixture.py`, `tests/browser_devtools.py`, which reads the page's text, and `tests/browser_cdp.py`,
  which taps on and reads the video player; the job makes its clip with ffmpeg) on API 30 and 35 with
  the debug APK and on API 35 with the `e2e` APK (`android/BROWSER.md`, "Emulator test").
- **Live check before every release candidate** (Jef, 2026-12-05): `LIVE_LEZ=1 gradle -p android -PnodeVariant=api :app:testDebugUnitTest --tests '*LiveLezSitesTest*'` (on the MacBook through `~/logos/laptop-build.sh`). It runs the browser's own code, name → record → profile → cid → bytes, against real names on the official testnet (roykeane = a ChunkTech image read from LEZ, chunktech). Skipped without `LIVE_LEZ=1`, so CI never depends on the testnet. Both must pass before an APK is called a release candidate.
- `scripts/build-release.sh`: the release APK (not debuggable, signed with the owner's own key from
  `LOGOS_RELEASE_*`), built and checked on the owner's computer, never in CI (`android/NAMES04.md`, "The release
  build"). On the MacBook only through `~/logos/laptop-build.sh`.
- `.github/workflows/native-build.yml`: the blockchain node for Android arm64 (and Linux arm64).
- `.github/workflows/waku-build.yml`: the messaging library and its runner.
- `.github/workflows/names04-build.yml`: the LEZ 0.4 `names` for Android arm64, built bare, and its emulator test.
- `.github/workflows/install-test.yml`: the installers on clean arm64 Linux machines, and the web app's
  tests (below).

To build the APK on a computer (from `android/README.md`, "Building"): JDK 17, Android SDK platform 36
and build-tools 36.0.0, Gradle 8.14. Copy the node binary to
`android/app/src/main/jniLibs/arm64-v8a/liblogosnode.so`, then in `android/`:

```sh
gradle --no-daemon assembleDebug -PnodeVersion=0.3.4 -PnodeSha256=<sha256 of the binary>
```

## Tests

Some of the tests, as examples (the full list is the `run:` lines in `install-test.yml`). They need Python 3
and Node.js (22 or later); a few need more, as noted.

```sh
python3 tests/crypto_test.py              # the app's ChaCha20-Poly1305 against RFC 8439
python3 tests/autolock_test.py            # auto-lock
python3 tests/embedded_test.py            # inside the Android app (APP_EMBEDDED=android)
python3 tests/app_key_test.py             # the app key: every route refused without it
python3 tests/messaging_socket_test.py    # the messaging node over its Unix socket
python3 tests/net04_test.py              # the LEZ 0.4 reader, apart from the money path; the network entry
python3 tests/nft04_test.py              # NFTs: NFT states, holdings, an LNS name's NFT from its record
python3 tests/sign04_test.py             # the LEZ 0.4 signer: restore from the phrase, sends, NFTs, the claim, Your name, the faucet
CHROME=/path/to/chrome node tests/sign04_ui.mjs  # the LEZ wallet's set up, Send (Review step) and Receive at 360 px, and no raw address/key or "LEZ 0.4" in view (SHOTS=<folder> for screenshots)
node tests/nft04_test.mjs                 # the LNS name card: size rule, line breaks, what it draws
CHROME=/path/to/chrome node tests/nft04_ui.mjs   # the NFTs screen at 360 px in headless Chrome
CHROME=/path/to/chrome node tests/menus_ui.mjs   # the menus: the bar, Tokens | NFTs, main Settings, Wallet settings, Back, lock restore
CHROME=/path/to/chrome node tests/contrast_ui.mjs  # WCAG AA text contrast, every screen, light and dark (tests/contrast_check.mjs)
node tests/chat_test.mjs                  # chats: 1:1, history, key changes, backup and restore
node tests/msg_v2_test.mjs                # Requests, padding, safety codes, store and inbox safety
node tests/msg_hostile_test.mjs           # hostile sender names never stop the chats
CHROME=/path/to/chrome node tests/chat_ui.mjs   # the Messages screen in headless Chrome
node tests/remote_core_test.mjs           # Names Remote: pairing, requests, late and doubled frames, restarts
python3 tests/messaging_remote_test.py    # Names Remote: its frames are never messages (server.py)
node tests/remote_peer_test.mjs           # Names Remote: the command-line phone, tools/remote-peer.mjs
CHROME=/path/to/chrome node tests/remote_ui.mjs  # Settings > Your computer in headless Chrome
```

- `chat_test.mjs`, `msg_v2_test.mjs` and `chat_ui.mjs` take `PORT_SHIFT=<n>` to move their ports when the
  defaults are busy (`msg_hostile_test.mjs` uses none).
- `NAMES_MSG_CRYPTO=<the names project's built msg-crypto.js>` adds checks against the names project's
  own build (CI downloads it; see `install-test.yml`).
- Some steps need the real node or old app folders (`wallet_test.py`, `update_test.py`, `upgrade_test.py`):
  run them as `install-test.yml` does.
- The shipped profile (`app/lez04.json`) is the official LEZ v0.4.1 testnet only. Tests of rc3 behaviour (the bridge
  test network's tokens, the rc3 signer's NFT and name jobs) run on a copy of `app/` with a test-only profile:
  `tests/fixture_app.py` with `tests/fixtures/profiles/rc3-bridge.json` (net04, nft04, sign04, `ui_app.py`,
  `fake_chain04.py`). `tests/lez_versions_test.py` checks the shipped profile itself.
- A change to any file in `app/` needs `python3 tools/release.py write` (or `bump <version>` for a release),
  and `python3 tools/release.py check` must pass.

### Names Remote (Settings > Your computer)

The phone paired with Names in Basecamp by a QR code: it sees the balances the computer allows and asks for payments
that are approved on the computer. The contract both halves follow is `REMOTE-V1.md` in the names project
(`docs/remote/`); don't change the wire format on one side only. In `app/remote/`:

- `remote-crypto.js`: the frames, the QR offer, the link key and the six digits, pinned by `tests/remote_vectors.json`.
  The digits need the computer's `pair.check`: none is shown before it, only the first one counts, and nothing connects
  without the person's "It's the same code" (`confirm`), whichever of it and the accept comes first.
- `remote-core.js`: everything else without a page (injected storage, transport, clock, random). Rules to keep: a
  payment is saved before its frame goes out and goes out once; after that only `status` is asked; what can't be found
  out is "unknown", never "not sent", with no second try offered; an older `at` never wins; a frame counts only with
  the link key and the paired computer's key. A payment belongs to the computer it was asked of (`sends[].computer`):
  only that one is asked about it, can answer for it, or is blocked by it; it goes on when that computer is linked
  again. `refused` counts only as a payment's first answer. Balance questions: one a minute, 20 an hour, because
  payments share the computer's 30 an hour with them.
- `remote-ui.js`: the screen, started by `messages.js`. Refresh and Ask to send read the waiting frames first (`catchUp`). Its state (link key included) is `remote` in the encrypted
  saved chats, so it is also in a wallet backup.
- `server.py` keeps frames (first byte 0x10) in `inbox["frames"]`, never in `inbox["items"]`: nothing that counts,
  sorts, drops, notifies or backs up messages sees them. Routes: `/api/messages/remote/inbox`, `/done`, `/send`.
- `POST /api/messages/remote/send` answers `"sent": false` only where the node's code refuses before it hands anything on
  (400, 404, 413, 429, and the runner's own 503 "busy" on its socket); every other failure is `null`, "nobody knows".
- `tools/remote-peer.mjs`: the same phone on the command line, to test against a real Basecamp (its top lines say how).
  Scripts pass `--yes-same-code`; otherwise it asks on the terminal.
- On a phone that already has the app, test with a copy under its own id: an install under the real id replaces the app
  in every profile. In a throwaway copy of the source give the debug build an `applicationIdSuffix` and change the three
  fixed ports (`LogosApp.kt` `PORT`, `Messaging.kt` `TCP_PORT` and `DISCV5_UDP_PORT`), then `adb install --user <id>`.

### Android journeys (the real app on the emulator)

`tests/android-journeys/` drives the debug app on the Mac mini's emulator (`emulator-5554`, AVD logos35; see
`/Volumes/exos162/logos/dev/emu/README.md` there) from the MacBook, and writes a report to fix bugs from. The page
goes over WebView DevTools (an adb forward on the Mini plus an ssh tunnel); the native screens (Connections, the pair
screen, Node, Browser) go over `uiautomator dump`, `input` and `screencap`. One round, from the MacBook:

```sh
tests/android-journeys/loop.sh round-1                  # build debug APK, install, run all journeys, report
SKIP_BUILD=1 tests/android-journeys/loop.sh round-1b    # the same on the APK already installed
node tests/android-journeys/run.mjs --journey receive --out /Volumes/Bitcoin/logos-build/journeys/try-1   # one journey
```

- Journeys: `first-run`, `receive`, `faucet-and-send`, `menus`, `messages`, `connections`, `node` (`--journey all`).
  The report is `<out>/REPORT.md` (summary, each failure with expected/got, screenshot and a grep'd code location,
  the plain-words audit, ids used twice, page script errors) and `report.json`; screenshots in `shots/`, app logs in
  `logs/`. Outputs go on `/Volumes/Bitcoin/logos-build/journeys/`, never the internal disk.
- `fail` = the app; `error` = the runner (tunnel, adb); `blocked` = an outside limit (the faucet's daily one), not a bug. Exit 0 = pass or blocked, 1 = a step failed, 3 = the runner stopped. `first-run` wipes the app (`pm clear`); the others use the
  wallet that is there, or make one.
- `faucet-and-send` makes real testnet sends: one faucet grant and 1 LEZ to `--send-to` (default: an account the
  network has seen; a never-used account can only be paid by its key). Chat is never sent: the runner fails every
  request to `/api/messages/outbox` and never taps a chat's Send.
- Only ever `-s emulator-5554`: two real phones share that adb server. Never `adb kill-server`; the runner removes
  only its own forward.

## Rules

- **No real secrets in the repository**: no real keys, tokens, PINs, seeds or passwords, in files or commit
  messages. Throwaway test material is fine and is there on purpose: test vectors with fixed keys
  (`tests/msg_vectors.json`), fixed test PINs and passwords in the tests and in `install-test.yml`. Most tests
  make their own keys at run time.
- **`android/debug.keystore` is public on purpose.** It is the standard throwaway Android debug key,
  committed so every build has the same signature and installs over the previous one. It protects
  nothing and is not a release key.
- **The release key is never in the repository or in CI.** Only the four `LOGOS_RELEASE_*` variables point at
  it, on the owner's computer; the build refuses a key file inside the repository, and `.gitignore` ignores
  `*.jks`, `*.p12` and `*.keystore` (except the debug key).
- **Pins.** The APK uses binaries from pinned CI runs, each checked against a sha256:
  `android/node.properties` (the node: variant, version, commit, run and sha256s),
  `android/messaging-run.txt` and `android/messaging.sha256` (the messaging runner and library), and
  `app/lez-versions.json` (the LEZ signers, one per LEZ version: `signer.run` and `signer.sha256`). To change a pin, run the build workflow, then put the new
  run id and the sha256 from its `SHA256SUMS` in those files, in one commit, and let `android-app` check
  it. Never edit a sha256 by hand to make a check pass.
- **LEZ networks and versions are settings, not code.** The network profile is `app/lez04.json` (shipped; RPC URL,
  chain id and zone id pins, LEZ version, program ids, faucet, presets) with Settings → Network → Advanced over it
  (`wallet-net04-config.json`). Everything that differs between LEZ versions (identity RPCs, account-id and signing
  rules, the signer binary and the jobs it can do) is in `app/lez-versions.json`; `tests/lez_versions_test.py`
  fails if a chain host, program id, version or id prefix appears anywhere else. A new LEZ version: add its entry,
  run `tools/lez-vectors/gen.sh <tag>` on a build machine for its golden vectors, push (`signer-build.yml` builds
  its signer), test it against a chain of that version, then pin run + sha256. The default version stays the one
  of the chain the shipped profile points at. Never change `DERIVE_LABEL` or the HKDF derivation in `signer04.py`.
- **Never weaken the local-API auth.** In the Android app the node and the messaging node listen on private
  Unix sockets, and every request to the wallet server except the page's own public files needs the app key
  cookie (set by the app, `APP_KEY`). Wallet and messages requests also need the right Host (a POST, the
  right Origin too) and, for their data, an unlocked session (a few reads, like the lock state at
  `GET /api/wallet`, don't). One route is not behind the app key: `POST /lez04-rpc/<secret>`, the forwarder the app's
  `names` child (LEZ 0.4) uses, checked by its secret path and the Host instead. On Linux and in Termux there is no app key (`APP_KEY` unset): Host, Origin and
  the session are the checks, and the node's API is on TCP on 127.0.0.1. Read `android/LOCAL-APIS.md` before
  touching any of it.
- **Vendored code** is changed only by re-vendoring from its source, never edited in place (see the
  `VENDORED.txt` files).
- **Android limits apply to the app's own Python:** no hard links (the tests run the server with them
  refused: `tests/nolink_server.py`), no files outside the app's own folders, and no running programs from
  the data folders: only the native libraries bundled in the APK run (see `android/README.md`).
- Plain words in the user interface; keys are "messaging address", LNS names are bare like `alice`.

## Where the docs are

- `README.md`: what it is, installing on Linux or Termux, what works.
- `android/README.md`: the Android app, building, signing. `android/LOCAL-APIS.md`: the local APIs and
  their protection. `android/NAMES04.md`: the LEZ 0.4 signer and Your name. `android/KEY-DERIVATION.md`: the LEZ 0.4
  account made from the wallet's keys (brief for the key review). `android/BATTERY.md`: battery.
- `native/README.md`, `native/patches/README.md`: the node build and its patches.
- `messaging/README.md`: the messaging node.
- `docs/messages.md`: Messages (requests, safety codes, limits). `docs/backup.md`, `docs/updating.md`.
