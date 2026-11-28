# The LEZ 0.4 account made from the wallet's own keys (for an independent key review)

Status: written 2026-11-28 on branch `wallet-04-fix`, not shipped. The project rule is that anything touching keys
gets an independent review (a fresh reviewer, not given the author's reasoning) before it ships. This file is the
brief for that review: what is derived, from what, with which labels, and why it can't leak the Logos key. The code
is in `app/signer04.py` (search for `DERIVE_LABEL`), the wiring in `app/server.py` (`keystore_text`, the
`/api/wallet/lez04` and `/api/wallet/lez04/derive` routes), the page in `app/net04/sign04.js`, and the tests in
`tests/sign04_test.py` (section "the LEZ 0.4 account made from this wallet's own keys") and `tests/sign04_ui.mjs`.

## Why

Jef, 2026-11-28: the Wallet showed the Logos coins and, under them, "Set up your LEZ 0.4 wallet" ("why? it has a
wallet"). He chose to have the phone's LEZ 0.4 account made automatically from the wallet's existing keys, with no
second recovery phrase, so that the app backup brings back both.

There is no recovery phrase behind the Logos coins. The node's `init-config` writes random keys to `keystore.yaml`, and
only the app backup (which holds that file) brings them back. A LEZ 0.4 account, on the other hand, is made by the
`names` tool from a BIP-39 phrase (`names module restore`). So the derivation goes: node secret → BIP-39 entropy →
phrase → the existing restore path.

## What is derived, from what

1. **Input:** the `LeaderFunding` secret in the node's `keystore.yaml` (block `secret_keys:`, line
   `  LeaderFunding: !Zk <64 hex>`). This is the wallet's "Main" key, the one that holds the Logos coins. The hex is
   decoded as written, giving 32 bytes. `keystore_leader_secret()` reads only lines inside the `secret_keys` block,
   takes exactly one `LeaderFunding` line (none, or two, gives no secret), and refuses files over 64 KiB. The public
   key line of the same name in `public_keys:` is never taken. The tests' stand-in writes bare hex with no `!Zk` tag,
   and both forms are accepted.
2. **Entropy:** `HKDF-SHA256(IKM = that secret, salt = empty (RFC 5869: 32 zero bytes), info = "names-wallet/lez04/v1",
   L = 32)`. This uses `hkdf_sha256()`, built on Python's stdlib `hmac`/`hashlib`. It is checked against RFC 5869 test
   cases 1 and 3, and the pinned vectors below were checked against OpenSSL (`openssl kdf -kdfopt digest:SHA256
   -kdfopt hexkey:<secret> -kdfopt info:names-wallet/lez04/v1 HKDF`) when they were written.
3. **Phrase:** the 32 bytes as a 24-word BIP-39 English phrase (`phrase_from_entropy`, the same encoder that "Create
   a new account" uses, already checked against the published BIP-39 vectors and the list's SHA-256).
4. **Accounts:** that phrase goes, on standard input, into the same `Signer04.restore()` a typed phrase uses
   (`names module restore`, the desktop's own restore). It derives the LEZ accounts the way the desktop does (16
   public, first = this phone's). The `names` tool writes the LEZ keys to `<data>/.lez04-wallet/storage.json` (0600 in
   a 0700 folder). `wallet-lez04.json` gets `"derived": true`.

Pinned vectors (`tests/sign04_test.py`; the inputs are public test values, never a real key):

| secret (32 bytes) | entropy | first words |
|---|---|---|
| `00 01 02 … 1f` | `ff7e4393…c811ea97` | `youth velvet top valley …` |
| `ff` × 32 | `4379af1a…a3090851` | `drop sniff shop abuse …` |

## When it runs

- **By itself:** on `GET /api/wallet/lez04` with an unlocked session (the Wallet polls it while it shows). It starts
  `Signer04.auto_derive()` on a background thread, once at a time and at most every 10 minutes. It runs only when:
  the signer is in the build, there is no LEZ 0.4 wallet (`ready()` false and no `storage.json`), and the person
  hasn't removed one (no `wallet-lez04-noauto`). The page shows "Making this phone's LEZ account from this wallet's
  keys…" meanwhile. The environment switch `LEZ04_AUTO=0` turns it off; the UI test harness uses it, and the app never
  sets it.
- **Pressed:** "Make it from this wallet's keys", the first choice on the "Add a LEZ 0.4 account" card
  (`POST /api/wallet/lez04/derive`, unlocked session). The card shows only when the account couldn't be made by itself
  (no `keystore.yaml` yet: the node never started) or after a Remove. A press clears the `noauto` mark.
- **Never over another wallet:** `restore()` refuses when this phone already has LEZ 0.4 accounts (a phrase typed or
  made here, a backup's, or a restore that stopped part way). Such a wallet is kept as it is and shown as "Its own
  recovery phrase, made separately". The tests check that the files and the state are unchanged, byte for byte.
- **Remove** (PIN typed again) deletes the LEZ keys as before and writes `wallet-lez04-noauto`, so the account is not
  made again by itself.

## Why it can't leak the Logos key

- **One way only.** The LEZ keys come from HKDF output, and HKDF (HMAC-SHA256) can't be reversed. Holding the LEZ
  phrase, the LEZ keys or `storage.json` doesn't give the `LeaderFunding` secret. Going the other way does work: the
  Logos secret gives the LEZ account, which is the point.
- **Its own label.** The info string `names-wallet/lez04/v1` is used for nothing else. A future derivation for
  anything else gets another label, and a new LEZ scheme gets `v2`. The Logos key itself is never used to sign anything
  on LEZ, nor passed to the `names` tool. The tests check the tool's argv, environment and standard input never carry
  the secret.
- **Never kept or shown.** The derived phrase lives in memory for one call (variables set to `None` straight after),
  and the secret likewise. Neither is written to a file, an event, a log or a reply. The page never sees the phrase.
  The tests search every byte of the data folder, the events and the replies for the raw secret, its hex and the
  phrase, both through the signer and through the app's routes.
- **Read only where needed.** `keystore_text()` reads the key file on the signer's background thread, only behind an
  unlocked session, and only for this.

What it does change: **whoever has the Logos `LeaderFunding` secret also has this LEZ account.** Before, the LEZ wallet
could have its own phrase, kept apart. A leak of `keystore.yaml` (or of an app backup and its password) now gives both.
On a phone they already sit side by side in the app's private storage and in the same backup, so the exposure is the
same file as before.

## Review 1 (2026-11-28): what changed

The first independent review said "ship after fixes". Each fix below has a test in `tests/sign04_test.py` ("the
review's fixes") or `tests/sign04_ui.mjs`:

- **M1:** a backup restore holds the signer's change lock (`Signer04.hold`, waiting up to 30 s) from its checks until
  the key file and the LEZ 0.4 wallet are both settled. If a LEZ 0.4 change is still running (a send, an account being
  made), the restore refuses with nothing changed. `set_aside` now answers `"moved"`, `"none"` or `"busy"`, never one
  `False` for two meanings.
- **M2:** `derive()` takes the change lock *before* it reads the key file (it takes a reader, not the text), and
  checks again under the lock that there is no wallet. A swap during a restore is therefore wholly before or wholly
  after any derivation, and an account can't be made from keys that are about to be replaced.
- **S3:** the `derived` mark goes into the backup's LEZ 0.4 part and comes back with it. A restored derived account
  still says what brings it back, and is still set aside if a later backup replaces its keys.
- **S4:** the key file is swapped first; only then is the old account set aside and the backup's LEZ wallet put in.
  If the swap fails, the LEZ 0.4 wallet is exactly as it was.
- **Also:**
  - The earlier accounts (`.lez04-earlier/`, their keys) go into the app backup (`lez04_earlier`) and come back on
    another phone, each once and never over anything.
  - Remove on a derived account says "Make it from this wallet's keys" brings it back, not "Use a recovery phrase".
  - After a Remove, a backup without a LEZ wallet says how to make one from the restored keys.
  - An account set aside twice (made again from the same keys) is listed once, with both copies kept.

## Review 2 (2026-11-28): what changed

Each fix has a test in `tests/sign04_test.py` ("review 2") or `tests/embedded_test.py`:

- **M1:** the set-aside after a key swap no longer depends on the key list read before. When `show_config()` failed
  (`current = []`), the swap used to skip it. Now it always runs. It keeps a wallet made from the keys now in place
  (its `derived_from` equals the new file's public `LeaderFunding`) and never deletes.
- **M2:** `set_aside` no longer moves files one by one and lists them last. It writes the wallet's facts into its own
  folder, then lists the entry, then moves the whole folder in **one** rename. A stop before the rename leaves the keys
  as this phone's, and the listed entry is ignored because `earlier()` only shows entries whose keys are in place. A
  stop after it leaves only the facts file. A new wallet starts from fresh facts (`fresh_facts`), so no old name or
  registration carries over. The steps after the swap are wrapped: a failure is said in the reply, and the swap
  stands.
- **S3:** the browser counts as use only on the person's touches (`onUserInteraction`, at most every 3 s). Its timer
  only says "visible", so the idle auto-lock still runs while the browser just sits in front.
- **S4:** backup entries' times are bounded (no `OverflowError`).
- **S5:** a derived wallet records `derived_from` (the key file's public `LeaderFunding`). The Wallet is told whether
  that matches the keys in place (`derived_current`). Remove of an account made from keys that are no longer this
  phone's sets it aside rather than deleting it (it couldn't be made again here).
- **Notes:**
  - Earlier accounts are shown newest first, each once, up to 8 (the backup carries the newest 8 entries).
  - A second set-aside copy of the same account is listed, so both copies are backed up.

**Known limit, linkability:** the Wallet reads this phone's LEZ account, its earlier accounts and the watched
addresses in the same refresh. That is one `getAccount` request each, but from the same IP in the same few seconds,
so the RPC operator (today ours, `lez.nameswallet.app`) can link them as one person's. This is no worse than the
watched addresses, which already work that way. Reading the earlier accounts on their own schedule would not hide the
IP. A private read needs a relay or a light client, and is not on the phone yet.

## For the reviewer: open questions

1. **Moving to a new phone with a backup (built, Jef 2026-11-28).** A backup can only be restored once the node has
   made its own keys, so the new phone's Wallet may already have made a LEZ account from those new keys. When a backup
   then replaces the node's keys (`server.restore_backup`, only when the key list really changes), a LEZ wallet marked
   `derived` is moved aside whole: `<data>/.lez04-earlier/<time>/` (the wallet folder and `wallet-lez04.json`, 0700),
   listed in `wallet-lez04-earlier.json` (public account ids only). It is never deleted. It is still read and shown on
   the Wallet, with its balance, as "Earlier LEZ account (made before your backup was restored)", view-only. The
   backup's LEZ wallet then becomes this phone's; if the backup has none, a new one is made from the restored keys. A
   wallet made separately is never moved. `Signer04.set_aside`; tests in `tests/sign04_test.py` (new phone + backup,
   backup without a LEZ wallet, separately-made wallet untouched). Two points for the reviewer: it runs just before
   the key file is swapped, so if the swap then failed, the old keys would remake the same account (deterministic). And
   there's no way yet to send from an earlier account (it would need its keys made active again).
2. **Which secret.** `LeaderFunding` was chosen because it is the key that holds the coins ("Main") and never changes
   for the life of a node. If a later node release rotates or renames it, the LEZ account would change. Should the
   choice be pinned to `public_keys.LeaderFunding`, so a mismatch can be detected?
3. **The desktop.** The phrase is never shown, so this LEZ account can't be opened in the desktop Names Wallet except
   through an app backup. Is a "Show this account's recovery phrase" (secured screen, PIN) wanted later?
4. **Byte order.** The secret's hex is used as written in the file. It is a field element (`!Zk`). If the node ever
   writes it in another form (say, another byte order or a different tag), parsing must not quietly give another
   account. Today a different tag gives no secret at all, and the card then shows instead.
