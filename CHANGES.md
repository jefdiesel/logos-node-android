# Changes

## 0.5.72 (web app 0.9.58): a Map tab. Not released

- Map: the names people put on the world map, over streets shared on LEZ, and OpenStreetMap's if you say yes. View only.
- It opens where the phone is, if you allow location. "Open lns://" shows only for a name that has a site.

## 0.5.71 (web app 0.9.58): faster sends when the name service is down. Release candidate, 25 December 2026

- A message no longer waits twice for a name service that doesn't answer: it goes to the saved address after about 5 seconds.
- Looking up a name no longer holds up the screen: its slow calculation runs in a worker.

## 0.5.70 (web app 0.9.57): Your computer. Release candidate, 24 December 2026

- Settings > Your computer: connect this phone to Names in Basecamp with a QR code, see the balances the computer
  allows, and ask it to send. Each payment is approved on the computer. Needs Names 0.25.1 there.
- "Open node" on Your computer when the messaging node is off, as on the Messages page.
- The messaging node comes back by itself after an app update or a forced close, also when the
  blockchain node is off (a phone restart is meant to work the same way and is not tested yet). Before, its switch stayed on while it said "Off".

## 0.5.69 (web app 0.9.56): trial build, not released

- Node 0.4.4 (was 0.4.2): upstream's fix for a memory leak in Blend that made the node's memory keep climbing
  (logos-blockchain #4428). The only other change upstream is the version number; same patches (0002 + 0003 + 0004,
  "gate"), built by native-build run 50098832890.

## 0.5.68 (web app 0.9.56): trial build, not released

Watch:
- Saved wallets: **Save** on a result keeps that name (or address) in a **Saved** list at the top of Watch; tap one to
  look it up, ✕ to remove it. Up to 50, on this phone only (never in the wallet backup).
- A transaction the watched wallet signed now says "Signed by this wallet" (was "You signed": it's usually not yours).
- Kotlin tests: 370.

## 0.5.67 (web app 0.9.56): trial build, not released

Watch: an account with file-storage transactions (about 300 KB each, with their data) said "Can't read this answer":
20 at once came to 4 MB, over the reply cap.

- Recent activity is now newest first (the indexer keeps an account's list oldest first) and read one transaction at a
  time, each capped at 2 MiB; one over the cap shows as "Too big to show here". The end of the list is found from the
  account's nonce. "Show more" goes on to older ones.
- If the activity can't be read, the balance still shows, with "Couldn't read recent activity."
- Kotlin tests: 368.

## 0.5.66 (web app 0.9.56): trial build, not released

LEZ reader (Node screen, off by default): LEZ's own indexer runs on the phone and rebuilds every LEZ account and its
transactions from the phone's own node. Nothing is sent anywhere; the Watch screen will read from it.

- The indexer (LEZ v0.4.1 `indexer_service`, in-process executor, RPC on 127.0.0.1 only) is a third bundled binary,
  `liblezindexer.so`, pinned by sha256 in `android/lez-indexer.properties`.
- It reads the node through a read-only relay in the app: GET only, chain paths only, a new secret at every start
  (basic auth), so other apps on the phone can't use it to reach the node.
- Reads 500 slots of Logos chain at a time: the indexer gives up on a node request after 30 s.
- The LEZ channel id comes from the network profile (`lez_channel_id` in `app/lez04.json`).
- The indexer picks its own RPC port (`--port 0`) and the app reads it from the indexer's log: no bind-and-close race.
- Known limit: the indexer's RPC is on 127.0.0.1, so other apps on the phone could query it (public chain data only).

Watch (Settings, next to Connections; wallet unlocked only): type an LNS name or a LEZ address and see its LEZ
balance, tokens, how many times it was used and its recent activity, with the LEZ block the reader has reached. Every
answer comes from the phone's own LEZ reader; the screen says "Nothing was sent anywhere." The last 10 lookups stay on
this phone only (never in the wallet backup).

- Kotlin tests: 365 (27 new).

## 0.5.65 (web app 0.9.56)

A name whose record points straight at one big PDF (lns://lan-03) now opens in the PDF viewer. 0.5.64 still loaded it as a page and refused it at the 8 MiB page cap; the Browser now reads the file's manifest first and sends a PDF over 8 MiB (up to 64 MiB) to the viewer.

## 0.5.64 (web app 0.9.56)

The LNS Browser opens PDFs stored on LEZ (lns://lan-03, a 26.6 MB issue, was refused at the 8 MB cap and WebView has no PDF viewer).

- A PDF frame or link in a page becomes an "Open PDF" card; a page that is only a PDF opens the viewer at once.
- The viewer is Android's own PdfRenderer: pages drawn as they scroll into view, pinch zoom, a page counter, the app's look.
- PDFs up to 64 MiB are written to a cache file piece by piece and checked against the file's hash before they open
  (things shown inside a page keep the 8 MiB cap); on mobile data it asks before more than 10 MB; progress and Cancel.
- Kotlin tests: 338 (16 new).

## 0.5.63 (web app 0.9.56)

Messaging reconnects as fast as the node after a network change (seen on the 4a: about 5 minutes before).

- A paired phone's newly found address is dialed at once and alone: a slow dial to its old address (up to 35 s)
  no longer holds it back, and old addresses aren't sent in the same request.
- The messaging node restarts when the phone moves to another network (a hotspot to home Wi-Fi), so it doesn't
  keep using the network it left; a stop during start-up no longer leaves the old runner going.
- The notification and Node screen say "running: 1 peer" instead of the messaging library's health word
  ("Disconnected") while a paired phone is connected.
- Kotlin tests: 322 (6 new).

## 0.5.62 (web app 0.9.56)

Paired phones find each other again after either one changes network (hotspot to home Wi-Fi and back).

- Each phone announces itself on the local network (Android NSD, `_logosmesh._udp`) and looks for its paired
  phones there, only on its own hotspot, a joined hotspot or a Wi-Fi marked private, and only in Mesh only or Bridge.
- Dial order: addresses found on this network in the last 10 minutes, then the joined hotspot's gateway, then the
  addresses from the pairing QR. Found addresses are saved next to the QR ones (old pairing files still load).
- A paired phone that isn't connected is tried again every 60 s; Connections shows "Found <name> on this network".
- Kotlin tests: 316 (10 new in MeshDiscoveryTest).

## 0.5.61 (web app 0.9.56)

Emulator journey loop (tests/android-journeys, rounds 0–3): all seven journeys pass, plain-words audit 0 findings.

- Set up LEZ: on a phone whose node hasn't made its keys yet, "Create new" leads and "Make it from this wallet's
  keys" is hidden; no red line before anything is pressed (`node_keys` in the view).
- A new LEZ wallet's balance is read at once (it used to wait for the next 30 s read, over a minute of "Updating…");
  the page asks every 3 s, for at most 90 s, while the account hasn't been read.
- Shorter words: the PIN, backup, restore, bridge, Browser, Node and About texts are 25 words or fewer; no "LEZ 0.4"
  or "Testnet" in body text, the LNS name page shows the address short; Receive drops the note about the key.
- tests/android-journeys: drives the debug app on an emulator (first-run, receive, faucet-and-send, menus, messages,
  connections, node), a plain-words audit, REPORT.md for fixers; scripts/build-debug.sh.

### wallet-plain

- LEZ wallet in plain words (owner: "mumbo jumbo", "too much blabber"): addresses show short (`72ct…1gp3`); full
  addresses, keys and transactions only under a closed "Details"; no "LEZ 0.4" on the Wallet (Settings and "About this
  LEZ account" keep it); no paragraphs about the network, one quiet "Test" tag on the card.
- The account card: the LEZ balance big first, other tokens as rows (a small "test" tag on demo ones), "Updated 1:29
  PM", the address short with Copy, and the phone's LNS name if it has one.
- No LEZ wallet yet: "Set up LEZ" leads (from this wallet's keys / Create new / Restore with a phrase); Send and
  Receive are hidden until there is a wallet. If making it by itself failed, the reason is one line on the card.
- Receive: the QR code first and big, drawn whenever Receive is open (one line instead of a blank if it can't be),
  "Show this to the sender, or copy it.", the address short (and the LNS name), one Copy.
- Send in steps: To ("Name or address", Scan; "To 72ct…1gp3 ✓" / "To alice"), Amount ("You have …", Max), Review
  ("Send 12 LEZ to alice?", Confirm / Cancel: a name is looked up and the server checks the send first), then
  "Sent 12 LEZ to alice. Confirmed." Errors in plain words (an unused address, not enough for the fee).
- Server: `POST /api/wallet/lez04/send` takes `check: true` (validate only, nothing sent, no event logged; a name
  nobody holds is refused: "No one has the name …"); the job keeps the
  transaction hash and block (`job.tx`, `job.block`); the view says why the automatic setup failed (`auto_error`).
- Fixed: the LEZ Receive button and the NFTs' Receive card shared one id, so "Receive an NFT" hid the LEZ Receive
  button (no Receive, no QR code). The button is `#n4-receive` now.
- The Wallet reads the LEZ wallet's state alongside the balances, not after them.

## Android 0.5.60 (versionCode 71), web app 0.9.55

- Messages: sends that older versions marked "Not sent" only because the messaging node never answered (it restarts
  on every network change) now show "Sent? Not confirmed" with "Send again", like new ones. Real errors stay "Not sent".
- Connect to a phone: after a reconnect the screen says "Done. You can leave this screen." once, instead of asking the
  other phone to scan again.

## Android 0.5.59 (versionCode 70), web app 0.9.54

- One way to connect two phones: "Connect to a phone" (Connections) replaces Pair a new device, Start hotspot, Scan its
  code and Reconnect. Both phones show their code and scan the other's; the code decides: it carries the other phone's
  network → join it; both on one private network → connect there; an ordinary Wi-Fi → asks once if it is yours; a phone
  paired before → it just reconnects.
- The host side is one switch under Bridge: "Let nearby phones connect to this one" (starts or stops the phone's
  network; kept by the node's service, picked up after a restart, off after 30 min with no paired phone).
- "This phone's name" on Connections (default: the model). Sent in the pairing code (the same `dev` field, so codes from
  0.5.57/0.5.58 still read); the joining phone shows "Pixel8's network" / "Connected to Pixel8", the Wi-Fi name
  (AndroidShare_…) only under Details. A nickname set on this phone still wins. Android 16's SDK can't rename the
  hotspot itself.

## Android 0.5.58 (versionCode 69), web app 0.9.53

- Node screen restyled like Connections: height card (or "Last known: block N" while starting), State / Nodes connected /
  New blocks a minute, one Start/Stop button, Mobile mode, details closed. Snapshot dialogs and the camera question too.
- Pairing: closing the screen while rejoining an already-paired phone's hotspot keeps the connection (it used to drop
  back to the house Wi-Fi).

## Android 0.5.57 (versionCode 68), web app 0.9.52

- Connections and Pair a device restyled like the app (light/dark, cards, top bar). Order: mode, paired devices, the
  chosen mode's card (hotspot only under Bridge, joining under Mesh only), Pair a new device, status last.
- Each paired device: "Connected now" / "Paired, not connected", Node and Messaging each connected or not; optional
  nickname (Rename / Remove), shown everywhere; status in plain words ("Blockchain node: 116 nodes (1 nearby: Pixel8)").
- Pairing shows the steps left; "Scan their code" sits above the QR code. Pairing codes carry the phone model: both
  phones need 0.5.57.
- QR scanner: a reticle with the purpose on top, green corners + "Got it" + a tick on a read, torch, Cancel.
- Chat: no safety-code prompt in new chats; a quiet "Compare safety code" button in the profile.
- Native Node screen shows the last known block and the state at once while the node starts or re-checks.
- After a restart or update the host starts its hotspot again and the joiner rejoins; a host restart needs one new scan
  (Android gives each hotspot a new name and password).

## Android 0.5.56 (versionCode 67), web app 0.9.51

- **LEZ Send is laid out as the Logos Send**: it opens right under the Send / Receive buttons, To has a **Scan** button
  ("Scanning…" while the scanner is open), then Amount, Send and one short line ("Public, on the LEZ 0.4 test network.").
  A scan fills To only with a LEZ account (another phone's LEZ Receive code: the account and its key); a Logos address,
  a messaging address, this phone's own account or anything else gets one plain line and To stays as it was.
- NFT Send has the same Scan (the account only, never the key). The NFT details are drawn again every 30 s and when the
  app comes back from the scanner; an open Send sheet now keeps what was typed or scanned (it used to close, emptied).
- Where the LEZ account came from, "Private: not on this phone yet" and Remove moved under "About this LEZ account"
  (closed) at the bottom.
- A scanned LEZ 0.4.1 Receive code (66-hex key) is read as a LEZ account; only the rc3 form (64-hex) was before.
- **Chat Send with no internet (local mesh)**: when the name service can't be reached (or doesn't answer within 5 s),
  a contact with a saved (pinned) address is sent to that address, and one line on the composer says so ("Couldn't
  reach the name service. Sent to android's saved address."). It stays post-quantum (v2): the saved chats keep each
  contact's full post-quantum key next to the pin (used only if it hashes to the pinned hash); with none kept yet the
  line adds "without the post-quantum layer this time". A contact with nothing saved is never sent to offline:
  "Not sent: …" says why. A changed address still needs accepting. The own name's link is kept from the last reading,
  so offline messages still come from the name (not a nameless address). The Send button never waits on a name
  lookup, "Sending…" shows at once, and a send that fails always says why on the composer. Name reads in the
  background (unknown senders, requests, queued-send checks) give up after 5 s as well, so a name service that never
  answers can't hold up syncing or a send's result.
- **One chat per person**: a messaging address (scanned, typed or pasted in New chat) that is the address saved
  for a named contact opens that contact's chat ("Open chat with android") instead of starting a second one; a
  message from that address with no name (their phone couldn't read the name service) lands in the named chat; and
  a chat already forked that way is merged into the named chat on the next sync (nickname and note kept), from the
  saved address alone, so it works with no internet. A forked chat blocked as an address, while the name isn't, is
  left for the user.
- **"Sent? Not confirmed" instead of a false "Not sent"**: a send the messaging node never answers for (its runner
  restarted, as on a mesh at each network change) is no longer marked failed after 150 s. It shows grey "Sent? Not
  confirmed" with "Send again" (the receiver keeps the same message once), and turns to sent once that person writes
  in the chat after it (by when it arrived here, not the other phone's clock). Only a real error from the network
  shows red "Not sent".

## Android 0.5.55 (versionCode 66)

- **Hotspot mesh works on the joining phone**: Android does not make a joined private hotspot the default network, so
  separate child processes couldn't reach peers on it. When joined to a peer hotspot, the app now binds the blockchain
  node and the messaging runner to that hotspot (`libmeshbind.so`), restarts them so they pick up the network (waiting
  for them to answer again before pairing dials), and treats a joined peer hotspot as unmetered so messaging runs on it
  without mobile data. Online mode keeps the same configs and process environment as before.
- **Messaging connects after the first pair**: a paired device's valid messaging id from a scanned QR now goes into the
  messaging peer gate right away instead of waiting to be seen connected first, so messaging can connect after pairing;
  `(not checked)` stays a label on Connections until that device is seen connected.

## Android 0.5.54 (versionCode 65)

- **Local mesh (test build)**: new Connections screen with three modes: Online (as before), Mesh only (no internet; the
  node and messaging talk only to paired devices) and Bridge (internet, plus paired local devices). Pairing by QR over a
  local Wi-Fi hotspot; a name or messaging id from a QR shows "not checked" until that device is seen connected.
- Ships the gated node build (`gate`: patches 0002 + 0003 + 0004, peer gate off by default) and the gated messaging runner
  (`/admin/v1/peer-gate`, `/admin/v1/peers`). Online mode writes the same configs as 0.5.53.
- Changing to or from Mesh only restarts the node; the restart waits while the wallet is busy and says why.

## Android 0.5.53 (versionCode 64)

- **ChunkTech format v2**: the browser reads v2 files (whole-file zstd, pieces up to 448 KiB) as well as v1, from the old
  lez-chunk program `G6P3us…` and the new lean program `Gh1qTE…` (both listed in `app/lez04.json`). Pieces are checked
  against the Merkle root before decompressing, decompression stops at the recorded size, and the file's SHA-256 is
  checked after. zstd-jni 1.5.7-12 (newer releases need compileSdk 37).
- RPC reply cap 512 KiB → 1 MiB (a full 448 KiB piece did not fit); the 8 MiB file cap also checks `original_size`.
- Tests: `LezChunkV2Test` (spec vectors, refusals) and the real testnet v2 file as an offline fixture; live check
  (LIVE_LEZ=1) loads it by CID.

## Android 0.5.52 (versionCode 63)

- **Pages without a background are readable in the dark theme**: the browser drew its own dark background behind every
  page, so a site that sets no background (the ChunkTech folder test `lns://foldertest1205`) showed black text on black.
  Pages now sit on white, as in any browser.
- **Live check covers a whole folder site**: `LiveLezSitesTest` opens `foldertest1205` from LEZ alone and loads its front
  page, `style.css` and `about/`.

## Android 0.5.51 (versionCode 62), web app 0.9.50

- **Sites on names with LEZ 0.4 private keys open again** (`lns://roykeane` said "There's no site"): the browser's own name
  lookup refused any profile whose viewing public key is longer than 1024 bytes, and LEZ 0.4's keys are 1184 (ML-KEM-768), so
  it saw no records at all. The limit is now 4096 (the whole sealed record stays capped at 12 KiB). Test with a 1184-byte key.
- **A failing ChunkTech file always says why**: pieces load four at a time, and a piece skipped after another failed could
  report "Cancelled." instead of the real reason, depending on timing. Now the first real failure is always the one shown.
- **The ChunkTech program is named in the network settings** (`lez_chunk` in lez04.json), so every ChunkTech file is checked to
  come from that program.

## Android 0.5.50 (versionCode 61), web app 0.9.49

- **ChunkTech sites open in the LNS Browser** (`lns://roykeane`), the same as any other site: a ChunkTech (lez-chunk) CID is just another kind of CID, so a ChunkTech site can be a whole folder of pages and files (even mixed with Storage files), and each ChunkTech file is read
  straight from LEZ with `getTransaction` and checked all the way (the CID pins the manifest transaction, the manifest's Merkle
  root and SHA-256 pin every piece and the whole file), never through the gateway. Such a `cid` needs no `cid.sha256`; Storage
  sites keep every rule they had. A bare `z…` ChunkTech CID or `cid://<CID>` typed in the address bar opens the file too, as in
  the Basecamp browser 0.5.4. The page says it came from LEZ. Limits as in Basecamp: 8 MiB, 128 pieces. Tested on the real
  manifest of `roykeane` (LEZ v0.4.1's public transaction layout).
- **Signer: Names 0.19.18** (was 0.19.13), signer-build run 47515016060.
- **Node 0.4.2** (patches 0002 + 0003): peak memory while catching up under 1 GB instead of about 8 GB, and a restart while
  catching up takes about 8.5 min instead of about 30 (Logos's release notes). Same database as 0.4.0, so no new sync.

## Android 0.5.49 (versionCode 60), web app 0.9.48

- **The phone's node starts again**: node 0.4.0 looked up the phone's DNS servers through Java, which a node running as
  its own process doesn't have, so it stopped at every start ("android context was not initialized"). Node patch 0003
  gives it fixed public DNS servers (Cloudflare and Google) on Android; nothing else changes. The node is from
  native-build run 47406528566 (patches 0002 + 0003, patch-set id c04283df67ad9cb7), and every build check now
  requires both patches.

## Android 0.5.48 (versionCode 59), web app 0.9.48

- **More than one name on the phone**: every name the phone's account holds whose messages don't come here yet has
  **Use <name> for messages on this phone** on its card: it points that name here (account, Logos address, messaging and
  post-quantum keys, one change). Before, only the phone's own name could be pointed (Jef: `jef` showed its NFT but
  "not activated for messages").

## Android 0.5.47 (versionCode 58), web app 0.9.47

- **Messages send (fixed for real)**: 0.5.46 wrote the fleet's entry nodes as `entry-nodes`, which the messaging library
  (v0.40.0-rc.3) refuses, so the runner stopped at once; it is `entryNodes`. Tested on the Pixel: with it the node gets 6
  peers and its messages reach the Mini on the recipient's inbox topic; without it, "Failed to publish message with relay".
- A name pointed at this phone before post-quantum messages (its `msg` matches, no `msg.pq.*`) is no longer shown as
  done: Your name says the post-quantum key is missing and offers **Point it at this phone**, which adds it in one change.

## Android 0.5.46 (versionCode 57), web app 0.9.46

- **Messages send again**: the messaging node gets the logos.test fleet's current entry nodes (their keys rotated
  2026-11-27; the node's built-in preset still had the old ones, so every send ended "Unable to send within retry
  time window").
- **Post-quantum messages (Names Messages v2, hybrid X25519 + ML-KEM-768)**: messages to a name that publishes
  `msg.pq.1`..`msg.pq.4` are sealed with hybrid X25519 + ML-KEM-768 (FIPS 203, vendored from `@noble/post-quantum`
  0.7.1 and `@noble/hashes` 2.4.0 `sha3.js`), derived deterministically from the existing 32-byte messaging seed
  so nothing new is stored and backups need no change. Messages to names without a v2 key or to nameless
  addresses continue using v1, and the app opens both (`0x01` and `0x02`).
- **Publishing and pinning**: registering a name and **Use \<name\> for messages** / **Point it at this phone**
  publish `msg` together with `msg.pq.1`..`msg.pq.4` in one `profile` transaction (validated on the server for
  base64url and 395/395/395/394 lengths). Trust on first use now pins `(msg, sha256(ek))` so a change to either
  stops sending as "address changed"; a conversation's **Details** shows **Post-quantum: on** when the last
  message each way was v2. The server's per-message payload cap is raised from 16 KiB to 18 KiB for the largest
  v2 padding class (17,033 bytes).
- **Test vectors**: added `tools/msg-v2-vectors.mjs` and v2/v1 vector checks in `tests/msg_v2_test.mjs` for
  parity with Basecamp.

## Android 0.5.45 (versionCode 56), web app 0.9.45

- A name handed to this phone is recognised: Names 0.19.13 prints a name's id as `base_id <hex>` (it was `id <hex>`),
  so the check read nothing and Your name tried to register `android` afresh (the tool refused it as taken, nothing sent).
- The faucet's answer cut off no longer says "isn't answering": it may have paid (it answers after its block).

## Android 0.5.44 (versionCode 55), web app 0.9.44

- **Get free test LEZ works on the official testnet**: the faucet is ours (`https://lez.nameswallet.app/official`,
  as the LNS page uses; the profile had none, so the app asked the official RPC, which has no faucet), and the phone's
  account is named by its 66-hex initial key (`initial key <hex>`), the form LEZ 0.4.1 prints and the faucet takes.

## Android 0.5.43 (versionCode 54), web app 0.9.43

- **Register and point names on the official testnet** (Jef: "register a name errors saying can't be done on 0.4.1"):
  the v0.4.1 signer is Names 0.19.13 (logos-names `bc1b41f`, LEZ v0.4.1, LNS registry v8), with `register` and
  `entries` on, as rc3 had. It waits for a slow chain by blocks, not a flat 120 s.
- **A name handed to this phone becomes its name** (Jef: "we sent android there"): Your name with a name this phone's
  account already holds adopts it and only points it here (its account, Logos address and messaging address); one held
  by another account is refused before anything is sent. Messages then sends under it.
- A watched name says "Watching only: another account holds it", under "Names" (it was listed under "Names you hold").
- Settings shows "App 0.5.43 · wallet 0.9.43" (Jef: "doesn't say 0.5.42 anywhere").

## Android 0.5.41 (versionCode 52), web app 0.9.41

- **Get LEZ from your Logos node** (Jef: "from logos to lez bridge"): a card under LEZ moves Logos coins from this
  phone's node wallet into this wallet's LEZ v0.4.1 account, made exactly as `names bridge <amount> --to <account>
  --from-key <key> --node <url>` makes it (`app/bridge04.py`): whole notes of the key (the least that covers the
  amount; at most 30 per deposit, so ~46M at a time with ~1.6M notes), `POST /channel/deposit` on the phone's own
  node to the channel the profile's RPC reports (zone checked), the account named by its initial key (checked to give
  the account before anything is sent), fee cap 100,000 from the key's other coins.
- Amount and key, then "Show the plan" (notes, what moves, the fee cap, the account; nothing sent), then Deposit.
  Every press says at once what it is doing. Deposits stay listed until LEZ shows them (the deposit's receipt
  account, or the balance rising by what was deposited): "On its way", then "Arrived". A deposit whose answer was lost
  says it may still arrive, and the key's notes stay spoken for, so it is never sent twice.
- The deposit rules are per LEZ version in `lez-versions.json` (`bridge_deposit`; none on rc3). The ETH bridge stays
  hidden.

## Android 0.5.40 (versionCode 51), web app 0.9.40

- **Logos blockchain node 0.4.0** (the Eras hard fork activates at epoch 17, 2026-12-07 15:10 UTC; 0.3.x nodes stop
  following the chain there). The app ships 0.4.0 with patch 0002 (the API on a private Unix socket) rebased onto it;
  the Linux and Termux installs download 0.4.0. Patch 0001 (fast replay of the node's own blocks) doesn't apply to 0.4.0
  and is set aside (`native/patches/not-rebased`).
- **After the update the node syncs the chain again from the start** (0.4.0 keeps its blocks in a new database,
  `state/db-v2`, and doesn't read 0.3's `state/db`): about an hour. The Wallet says so ("The node was updated and is
  syncing the chain again…"), not an error. Once the node is Online the earlier database is removed, which frees its
  space.

## Android 0.5.39 (versionCode 50), web app 0.9.39

- **The official Logos LEZ v0.4.1 testnet is the one network the app ships with** (Jef): `https://testnet.lez.logos.co/`,
  its zone pinned (`52a0e231…1bcb`), the LNS v8 registry (`7UDc3BkL…TB3U`) and its NFT program (`7vU4ESwY…3po`).
  Our rc3 bridge test network is no longer offered (it stays reachable by entering its RPC in Settings → Network);
  the tests keep its coverage on a test-only profile (`tests/fixtures/profiles/rc3-bridge.json`, `tests/fixture_app.py`).
- **No bridge on this network, so no bridged-token list and no message about one.** A profile without
  `bridge_program` reads balances only.
- **LNS v8 names:** the vendored resolver (`app/names/names.js`, logos-names c16c1ef) reads tiered slot ids and one-level
  subnames (`alice.eth` is now a name, not an error) for Messages and sending to a name.
- **The LEZ v0.4.1 signer is pinned** (signer-build run 46513814336, `libnames041.so`): restore, send, send to a key and
  pay on v0.4.1, signed with the zone. Its NFT and name jobs (NFT send, the name NFT claim, Your name) say plainly
  that they can't be done on LEZ 0.4.1. A v0.4.1 wallet has its own folder (`.lez04-wallet-v0.4.1`); the rc3 wallet
  stays where it was.
- An override in Settings → Network for another RPC no longer inherits the shipped chain's chain id and zone pins;
  wallets and backups from before LEZ versions existed are the first version's (rc3), not the new default's.
- **The LNS Browser reads LNS v8**: a name's record and page at its tiered slot, the v8 record layout (falling back to
  the bare id for registries from before tiers). `lns://helloworld` and `lns://web` open from the official testnet.
- Known limit: the NFTs tab's LNS name card still reads the rc3 (v7 deed) record layout, so on the official network a
  name's card says it isn't registered. Next: port it to v8.

## Android 0.5.38 (versionCode 49), web app 0.9.38

- **The last balance shows at once after an update or a restart** (Jef): each row's last-read balance is kept with its
  time (`wallet-last-balances.json`, given only to an unlocked page, cleared when a backup replaces the keys). It shows
  straight away with "Updated 12:03, refreshing…" under it until a fresh read lands. With nothing ever read, the slot is
  empty and the line says "Updating…". When the network or node is down, the line names the problem with the time of
  the last read.
- **The browser says who could see which site you opened.** Verification details now has a plain line for each byte
  source that delivered any file of the page shown: "Fetched through the LNS gateway: it can see which site you
  opened" and "Fetched directly: connected peers can see which site you opened" (your own Storage node fetches
  without Mix). Both show if both were used; a page served only from the phone's verified cache shows neither.
- **The browser no longer starts the wallet's process.** It tells the wallet it is in front only when the wallet's
  process is already running. The browser e2e caught this: since 0.5.35 a browser opened on its own started the
  wallet process. Settings > Names also reads again after 10 s, as well as at once and after 3 s.
- **Hidden balances look the same on every row:** the same "••••••" at the balance's size. Loading never goes in the
  balance slot; it is said on the small line under it, so hidden + loading shows the mask and "Updating…". TalkBack
  says "balance hidden".

## Android 0.5.37 (versionCode 48), web app 0.9.37

- **"Add a name" only when you hold none** (Jef): the card and the gear's dot now use the same list Settings > Names
  shows, on every registry. Before, they checked only this phone's LEZ 0.4 name, so they showed while Names listed
  `android`. If the list hasn't been read yet, there's no card.
- **Token rows never end on "—":**
  - "0" when the account holds nothing.
  - "…" (read as "loading") only while the balance is being read.
  - Otherwise a plain line: "Can't reach the network", "Can't reach the node", "Node stopped" or "No LEZ account yet".
  - A balance read before stays shown while the network is unreachable.

## Android 0.5.36 (versionCode 47), web app 0.9.36

- **Token rows** (Jef): the icon on the left, the name above, the balance big and wide under it, with no unit after
  the number and no network line. TalkBack reads each row as, say, "LEZ, balance 1,000,000".
- **NFTs by collection:**
  - Each collection has a header with its name and count, then a grid of tiles. An LNS name's tile is its card, drawn
    on the phone; any other NFT is a plain tile with its name.
  - Tapping a tile opens its details (the text, Send, Claim); "‹ All NFTs" goes back.
  - Receiving, the collections list and the NFT programs are under "More".
  - Nothing is fetched from outside.
- **Names in Settings:** Settings > Names holds this phone's name and the names you hold. While there is no name, a
  dismissible card on the Wallet says "Add a name so people can pay you by name" and the gear shows a dot.
- **LNS browser video and audio** (merged from `browser-video`):
  - Tap to play; nothing is downloaded before the tap.
  - Every file is checked against the site's record before it plays.
  - A size cap applies (Settings > Browser), and on mobile data the browser asks first. That question is drawn in the
    browser's AA palette.
- **Backup password:** the rule shows up front, with a live count. The repeat says at once if it doesn't match. Save
  stays off until everything is right.

## Android 0.5.35 (versionCode 46), web app 0.9.35

- **The node starts by itself again** (`AutoStart.kt`, `android/README.md` "Starting by itself"): after an app update,
  after the phone restarts, and when the wallet is opened, if the person had it running (Start/Stop are remembered
  in `files/node/node-wanted.txt`). Before this, an update stopped the node and nothing started it until Start was
  pressed on the Node screen. Never on a fresh install. JVM test `AutoStartTest`; CI checks the receiver isn't
  exported and the one new permission (`RECEIVE_BOOT_COMPLETED`).
- **The Wallet's node line says what is happening**: "Starting the blockchain node: re-checking N saved blocks,
  usually under a minute", or "The blockchain node is stopped… Start it in Settings → Node", in place of "Waiting
  for the node to start".
- **The LEZ 0.4 account is made from the wallet's own keys** (Jef: one wallet; `android/KEY-DERIVATION.md`): by itself,
  the first time the unlocked Wallet reads LEZ 0.4, from the node's `LeaderFunding` secret (HKDF-SHA256, label
  `names-wallet/lez04/v1`, one way) to a 24-word phrase and the ordinary restore. An app backup restores both. A LEZ
  wallet made separately is never replaced; Remove stops it being remade by itself; "Make it from this wallet's keys"
  on the card. A backup that replaces the node's keys sets the account made from the old keys aside (kept, shown as
  "Earlier LEZ account (made before your backup was restored)", never deleted). RFC 5869 and pinned vectors (checked against OpenSSL) in `sign04_test`. **Needs the independent key
  review before it ships.**
- **LEZ is a row under Tokens** next to the Logos coins, with its balance and "LEZ 0.4, a separate test network";
  picking it shows the LEZ 0.4 part in place of Logos' Send / Receive / Activity.
- **Key review 1 fixes** (`android/KEY-DERIVATION.md`, "Review 1"):
  - A backup restore waits for a running LEZ 0.4 change, else refuses with nothing changed.
  - The restore swaps the key file first, then sets the old account aside.
  - Making the account reads the keys only under the lock.
  - Backups carry the "derived" mark and the earlier accounts.
  - Remove texts fit a derived account.
- **Key review 2 fixes** (`android/KEY-DERIVATION.md`, "Review 2"):
  - The set-aside always runs after a key swap, and keeps a wallet made from the keys now in place.
  - It lists first, then moves in one rename.
  - The LEZ steps after a swap report their failures.
  - New wallets start from fresh facts.
  - The browser counts only touches as use.
  - `derived_from` is recorded: Remove of an account from replaced keys sets it aside.
  - Earlier accounts show newest first.
- **"History starts here" is gone** from Logos' Activity. With nothing else to show, it says "No activity yet".
- **Browser: X goes back to the open wallet**, not the lock screen (the browser counts as being in the app).
- **WCAG AA contrast, light and dark:**
  - The browser's dialogs (verification details, external link) draw in its own palette.
  - `BrowserPaletteTest` checks every pair. `tests/contrast_ui.mjs` measures every wallet screen in both themes (all
    pass).
- **LEZ 0.4 wording**: "Add a LEZ 0.4 account" (was "Set up your LEZ 0.4 wallet"), and one line saying LEZ 0.4 is a
  separate test network from the Logos coins, with its own account. `sign04_ui` fails if "set up your wallet"
  shows on the Wallet.

## Android 0.5.34 (versionCode 45), web app 0.9.34

- **LNS Browser: Storage sites open without a Storage node.** Every blob (root, folder lists, files) is fetched by
  CID: from your own Storage node if you set one, else from the public gateway's raw route
  (`https://<name>.lnsweb.online/.lns/raw/<cid>`, the stored bytes unchanged), else refused. Every blob is still
  checked against the hash in the name's on-chain record before it is used. The gateway's sanitized pages are never
  fetched any more (their bytes never matched, so `lns://web` was refused with "sha256 mismatch").
- **LNS Browser: pages show on current WebViews.** The verified page is now opened at its
  `https://lns-site.invalid/...` address and served from memory by `shouldInterceptRequest`, not through
  `loadDataWithBaseURL`'s `data:` URL, which current WebViews send to `shouldInterceptRequest` too, where it was
  refused (every page, `lns://helloworld` included, showed "Webpage not available ... ERR_HTTP_RESPONSE_CODE_FAILURE").
  Inline `data:` images are left to the WebView.
- **Settings > Browser > Advanced: own Storage node (optional).** Moved out of the browser's start page, which now
  just says every file is checked against the on-chain hash.
- **Emulator test:** checks the page's own text (over devtools), not just the badge; real `lns://web` opens
  Verified from the raw route; a tampered raw response is refused; runs on API 30 and 35, and on API 35 also with
  the release build type (`e2e`: not debuggable, debug-signed, CI only).

## Android 0.5.33 (versionCode 44)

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
