# Members-only pages (LNS gate v1) in the app's LNS browser

A site can keep folders for ticket holders only: its record says `gate=nft`, `gate.collection=<64 hex>` and
`gate.paths=members/`. The files in those folders are encrypted (everything on lns:// is public). Holding the
site's ticket NFT is all it takes: the browser asks the wallet to open the key and shows the page. No prompt, no
signature, nothing sent anywhere. The HTTPS gateway never unlocks; it shows a "Members only" notice.

## What the browser does (`LnsGate.kt`, `LnsVerifier.kt` `loadGatedFromLinks`)

1. A path under `gate.paths` goes through the gate; everything else (the public pages, `/assets/...`) loads as before.
   `lns-gate.ring` and `lns-gate.map` are never shown as pages.
2. It asks the wallet for its tickets in the collection (the wallet's local list; no chain read). Wallet not running
   or locked: "Unlock your wallet to open members-only pages on lns://NAME." No ticket: "Members only".
3. It fetches `/lns-gate.ring` (and its shard, by the ticket's serial) and checks its pinned SHA-256, then asks the
   wallet to open the ticket's ring entry and its `sealed` field. The newer key wins; at the ring's epoch it must
   match the ring's `head_commit`.
4. It fetches the folder's `lns-gate.map` and the file's ciphertext, checks each pinned SHA-256 first, then decrypts
   in memory. Subresources in the gated folder (a members-only stylesheet) go through the same map.
5. A ticket that has ended still opens what was published before it ended. When the page is newer than its key:
   "Your ticket ended on DATE. Renew to read new pages." A live ticket whose key is older than the page: "Waiting for
   next publish".

The wording matches the desktop Names Browser. Keys and plain text stay in memory only. The browser's copy is
dropped when the screen is trimmed or closed, and the wallet's copy when the wallet locks. The verified-file cache
on disk only ever holds ciphertext, because it only stores bytes matching their pinned hash. Buying and renewing are
not in the app yet: the panels link to the site's ticket page when its record gives one (`gate.listing`).

## The wallet side (`app/gate04.py`, `server.py` `native_gate_*`, `WalletLock.kt`)

Decrypt-only, reached by the app's own IPC, never over HTTP. It runs only while the wallet is unlocked and never
starts the wallet's process. Each ticket has its own ML-KEM-768 holder key, the FIPS 203 seed being
`SHA-512("lns-gate/v1/holder" || wallet_secret || collection_id || u64le(n))`, where `n` counts the wallet's holdings
in that collection. `restore_holdings` finds them again after a restore: it tries n = 0, 1, 2, … against the holder
keys on chain and stops after 20 misses in a row. `open_ticket` returns only the 32-byte content key, never the
holder secret key, the shared secret or the viewing key.

## Tests

- `python3 tests/gate04_test.py`: the wallet side (AES-GCM vectors, ML-KEM-768, wraps, the ring, the ended-ticket
  rule, the 20-miss restore), and the publisher's fixture opened by this wallet.
- `LnsGateTest` (`gradle testDebugUnitTest`): parsing, crypto vectors, and the publisher's fixture through the real
  loader in all four states. The plain text is never in the disk cache, and one changed byte is refused.
- `tests/browser_emulator_e2e.sh` case 10, on an emulator with the stand-in Storage node serving `fixgate`. Every
  build checks the public page and the locked panel. Debug builds also unlock the wallet through its page (not on API 30, where the wallet's arm64
  Python dies of SIGILL under the x86_64 image's ARM translation before it starts; that is said, not hidden) and check
  no ticket, the ended panel, a live ticket (the page with its encrypted stylesheet, no dialog, no plain text on disk
  or in logcat), one changed byte refused, and the locked panel again after a lock.

`tests/fixtures/gate-fixture-v1.json` is made by the real publisher (lns-gateway, branch `gate-v1`), never by this
app's code. Its secrets are SHA-256 hashes of public labels. To make it again:

    python3 tests/fixtures/gate-holder-keys.py tests/fixtures
    node tests/fixtures/make-gate-fixture.mjs <lns-gateway gate-v1 checkout> tests/fixtures
    mv tests/fixtures/fixture.json tests/fixtures/gate-fixture-v1.json; rm tests/fixtures/.holder-pks.json

## Known limits

- Video and audio in a gated folder don't play: the media player looks files up by their real names, which only the
  encrypted map holds.
- An ended ticket that still opens an older page shows that page without the "renew to read newer posts" banner.
- On a phone with no node keystore, the holder keys come from a seed file the wallet makes. A restore from the
  phrase can't find those keys again.
