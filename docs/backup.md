# Wallet backup

## What the backup file is

Your node's wallet keys are kept in one file on the phone, `keystore.yaml`, next to the node's
settings (`~/node/run/keystore.yaml`, or `/root/node/run/keystore.yaml` inside the Termux Ubuntu).
Whoever has that file controls the coins on those keys.

There is no seed phrase in this wallet: the key file holds several independent keys, not keys derived
from one seed, so the backup file is what takes a seed phrase's place.

**In the Android app, your one backup brings back both networks.** The phone's LEZ 0.4 account is made
automatically from this wallet's own keys (one way: the LEZ keys can't give back the Logos key; see
`android/KEY-DERIVATION.md`), so restoring the backup's key file restores the Logos coins and that LEZ
account together. A LEZ account you made separately (its own recovery phrase) is in the backup too, and is
kept apart: the app never replaces it. On a new phone, the app may already have made a LEZ account from
that phone's own keys before you restore; restoring then keeps it, moved aside and still shown with its
balance as "Earlier LEZ account (made before your backup was restored)", and the backup's becomes the
phone's.

**Back up wallet** in the web app saves an encrypted copy of that file, named
`logos-node-wallet-backup-YYYYMMDD.json`. It goes to the phone's Downloads folder.

- The file is locked with the **backup password** you chose when you made it. Your PIN is not used for it.
  It must be at least 8 characters. Longer is safer: anyone who gets the file can try passwords against it
  without limit, so 12 or more characters, or four random words, is a better choice. **Show** lets you see
  what you type; while it is shown you type it once, otherwise twice.
- Anyone who has the file *and* the password controls the wallet. Keep the two apart.
- If the password is lost, the file can't be opened. Nobody can recover it, including this app.
- Move the file off the phone, for example to a USB stick or a computer you trust. A backup that only lives
  on the phone is lost with the phone.
- The file also lists the wallet's public addresses, unencrypted, so you can see which wallet a file belongs to.

## Restoring in the app

Restoring **replaces the node's keys** with the ones in the backup. Any coins on the keys the node has now
are only reachable through those keys. If they hold anything, back them up first.

In the unlocked wallet, tap **Restore from a backup file** and choose the file. The app shows the
addresses written on the file next to the wallet's current ones, and says plainly if the current keys
have never been backed up. Enter the backup password and your PIN, tick the box, and tap **Replace the keys**.

Before it changes anything, the app opens the file and has the node itself check the key file in it.
It only goes ahead if the node accepts it and reports the same addresses as the file. It then keeps the
old key file next to the new one as `keystore.yaml.replaced-<date and time>` (only you can read it),
puts the new one in place and restarts the node:

- Android Linux Terminal: the app restarts the node itself.
- Termux: the app can't restart the node there. It tells you to press Ctrl-C where the node runs and
  start it again with `~/logos-node`.

If the backup holds a messaging key (version 2, made with messages turned on), restoring puts that key
back too, so your name's published `msg` entry keeps reaching this device without a new
`names set-text`. From 0.9.0 it also brings back your chats: profiles, nicknames and private notes always,
and the message history if the backup was made with **Include message history** ticked (up to 1 MB,
newest first), and the connection to your computer (Settings, Your computer), if the phone had one. Restored messages are added to what the phone already has, each once; restored sent
messages are never sent again. App versions before 0.9.0 restore the keys from a 0.9 backup and leave the
chats out, but only if the file is under 64 KiB, so for an older app make the backup without history. Your PIN, fingerprint unlock and the app's event log stay as they are. The history starts tracking the
restored keys from that moment. If the file holds the keys already in use, nothing changes.

## Restoring by hand

You don't need the app for this, so you never depend on it to get your keys back.

You need Python 3 and the `cryptography` package (`pip install cryptography`) on the machine where you
open the file. On the phone's Linux Terminal that is `sudo apt install python3-cryptography`.

1. Get the opener, `tools/decrypt-backup.py` from this repository:

   ```sh
   curl -fsSLO https://raw.githubusercontent.com/jefdiesel/logos-node-android/main/tools/decrypt-backup.py
   ```

2. Open the backup. It asks for the backup password and writes `keystore.yaml` into the current folder:

   ```sh
   python3 decrypt-backup.py logos-node-wallet-backup-20261111.json
   ```

   "wrong password, or the file has been changed or damaged" means exactly that. Nothing is written.
   `--check` only opens it and says what it holds (the node's keys, the messaging key, chats, the LNS name
   account), writing nothing: a way to prove a backup before relying on it.
   A version 2 backup also writes `messaging-key.json` beside it: this device's messaging key. Keep it
   private; delete it once you no longer need it.

3. Stop the node, put the file next to the node's settings, and start the node again.

   Android Linux Terminal:

   ```sh
   sudo systemctl stop logos-node
   mv ~/node/run/keystore.yaml ~/node/run/keystore.yaml.old    # only if there is one
   cp keystore.yaml ~/node/run/keystore.yaml && chmod 600 ~/node/run/keystore.yaml
   sudo systemctl start logos-node
   ```

   Termux: stop the node with Ctrl-C, then:

   ```sh
   proot-distro login ubuntu
   mv /root/node/run/keystore.yaml /root/node/run/keystore.yaml.old    # only if there is one
   cp /path/to/keystore.yaml /root/node/run/keystore.yaml && chmod 600 /root/node/run/keystore.yaml
   exit
   ~/logos-node
   ```

   On another machine, put `keystore.yaml` in the same folder as the node's `user_config.yaml` and start the node.

4. Open the web app. The wallet shows the restored addresses once the node has synced. Delete the
   decrypted `keystore.yaml` copy you made in step 2, since it is not encrypted.

## The format, for other tools

The file is JSON:

| field | meaning |
|---|---|
| `format`, `version` | `"logos-node-wallet-backup"`, `1`, or `2` when the backup also holds the messaging key |
| `created` | when it was made, UTC |
| `addresses` | the wallet's public keys with their labels (not secret) |
| `kdf` | `{"name": "scrypt", "n": 65536, "r": 8, "p": 1, "dklen": 32, "salt": base64}` |
| `cipher` | `{"name": "chacha20-poly1305", "nonce": base64 (12 bytes), "aad": "logos-node-wallet-backup v1"}` (`v2` for version 2) |
| `ciphertext` | base64 of the ChaCha20-Poly1305 (RFC 8439) ciphertext followed by its 16-byte tag |

The key is scrypt of the password's UTF-8 bytes, exactly as typed, with the parameters above. The
associated data is the ASCII text `logos-node-wallet-backup v1` (or `v2`). The decrypted text is a JSON object
`{"keystore.yaml": "<the file's text>"}`. In version 2 it also has
`"messaging_key": {"version": 2, "seed": "<64 hex>", "secret": "<64 hex>", "public": "<64 hex>", "name": "<your LNS name>"}`:
this device's messaging identity. `seed` is an Ed25519 seed (from 0.9.0); `secret` and `public` are the
X25519 key pair made from it (the public key is the "messaging address", the value a name's `msg` entry
holds). A key made before 0.9.0 has no `seed` and no `version`. The app writes version 2 only when
messages are turned on; otherwise the file is exactly version 1. It restores both.

From 0.9.0 a version 2 backup can also hold `"chat": {"store", "inbox", "outbox", "truncated"}`:
`store` is the profiles, notes and conversations as the app keeps them, encrypted under a key made from
the messaging secret (HKDF-SHA256, info `logos-node/chat/v1/store`, XChaCha20-Poly1305: base64 of a 24-byte
nonce and the ciphertext, associated data `logos-node/chat/v1/store`); `inbox` is incoming messages as they
came off the network (sealed to the messaging key, in the Names message format); `outbox` is sent messages
as encrypted copies (the same key, associated data `logos-node/chat/v1/copy`). So the history in a backup
opens only with the messaging key that is in the same backup.

**How safe the chats are on the phone.** The messaging key is stored on the phone like the node's own keys
(a file only the app can read). The chats are encrypted with a key made from it, so they are unreadable
without it, and the app shows them only to an unlocked page; but anyone who can read the app's files can
read the key file too. The app's own code never decrypts them: that happens in the page.
