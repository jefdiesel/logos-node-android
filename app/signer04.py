"""The LEZ 0.4 signer: the names project's LEZ 0.4 command line (`names`, built bare for Android: libnames04.so),
for PUBLIC sends on our LEZ 0.4. Android app only; see android/NAMES04.md.

What it does, and nothing else:
- Makes a new recovery phrase for a phone that wants its own LEZ 0.4 wallet ([new_phrase]): 32 bytes from the OS
  (`secrets`) as a 24-word BIP-39 English phrase, exactly as the desktop makes its own (LEZ `SeedHolder::new_mnemonic`:
  32 bytes, `Mnemonic::from_entropy`), so it restores on the desktop too. It is handed to the page once and kept
  nowhere; the page shows it, has two of its words typed back, then restores from it like a typed phrase.
- Restores the phone's LEZ 0.4 accounts from a recovery phrase: the phone's own new one, or the one of the person's
  desktop Names Wallet (the same accounts, names and NFTs) (`names module restore`, the desktop's own restore, the
  phrase on standard input). The phrase is held in memory for that one call: never in argv, the environment, a file, a log, an
  event or a reply. What `names` prints while restoring is dropped except its last line (the account ids, as JSON).
  Only once, on a phone with no LEZ 0.4 wallet yet; never over one.
- Sends from those accounts, one job at a time, `names` started with fixed arguments: native LEZ to an account, a
  public key or an LNS name; an NFT made ready to receive (InitializeHolding) and sent; an LNS name's free NFT
  claimed (`names deed claim`). All public. Nothing private: a phone has no prover.
- Registers an LNS name for the phone's own first account (public): `names register <name> --owner Public/<first>
  --wait` (commit, then the reveal at least 15 minutes later, with the name's deposit), then publishes that account on
  the name (`set-account`) and points the name at this phone (`profile --set blockchain=… --set msg=…`: the node
  wallet's address and the messaging address), so it can be paid and messaged. One job; if the app stops part way it
  is offered again ("Continue"), and `names` resumes the same commitment (it keeps it in names.json for 24 hours).
- Asks the LEZ 0.4 faucet (`bridge_faucet` on our proxy) for free test LEZ, once per wallet.
- Forwards the calls of `names` to the network over HTTPS (it can't check TLS outside an app's Java runtime, the same
  android/NAMES04.md "HTTPS and the rate limit"), at a secret path, only the methods it needs, paced with every other
  call this app makes there (the proxy allows 50 requests per 10 s per address).

The keys stay in this module's wallet folder (`.lez04-wallet` in the app's data folder, 0700, files 0600), written by
`names` itself. This module never reads them. Of what
`names` prints, only fixed progress texts and fixed error texts (allowlists below), account ids and a public key ever
reach a reply, a log or the page.
"""
import hashlib
import hmac
import http.client
import json
import os
import re
import secrets
import shutil
import subprocess
import threading
import time
import urllib.parse

B58_ID = r"[1-9A-HJ-NP-Za-km-z]{32,44}"
ID_RE = re.compile(r"\A" + B58_ID + r"\Z")
HEX64_RE = re.compile(r"\A[0-9a-f]{64}\Z")
PQ_TEXT_KEYS = ("msg.pq.1", "msg.pq.2", "msg.pq.3", "msg.pq.4")
PQ_PIECE_LENS = (395, 395, 395, 394)
B64U_RE = re.compile(r"\A[A-Za-z0-9_-]+\Z")
NAME_RE = re.compile(r"\A(?!-)[a-z0-9-]{1,32}(?<!-)\Z")
AMOUNT_RE = re.compile(r"\A[0-9]{1,39}\Z")
ANSI_RE = re.compile(rb"\x1b\[[0-9;]*m")
U128 = (1 << 128) - 1
PHRASE_WORDS = (12, 24)
RESTORED = 16                    # public accounts a restore brings back (`names module restore`'s default, as the desktop)

# The locked-name list: `names deed claim` proves the name's tier with it (the registry checks the proof). `names`
# would download it itself, but its HTTPS client can't check certificates outside an app's Java runtime; so it is
# fetched here, once, and checked against its pinned sha256 before `names` is told where it is (`names` then checks it
# rebuilds to the root the registry commits to). The release asset of logos-names' shortlist-9778bed4.
SHORTLIST_URL = "https://github.com/jefdiesel/logos-names/releases/download/shortlist-9778bed4/shortlist.bin"
SHORTLIST_SHA256 = "ab03310848df6618943e81cf48e6c592fe2d8721de480906053dc295d5432a97"
SHORTLIST_SIZE = 60892524
SHORTLIST_REDIRECT_HOSTS = (".githubusercontent.com",)

# Methods `names` may call through the forwarder (every one also on our LEZ 0.4 proxy's allowlist), nothing that changes
# anything but sendTransaction. The emulator test's proxy passes only these
# (tests/names04_emulator_e2e.sh), so a method the tool needs and this list lacks fails that run.
RPC_METHODS = {"sendTransaction", "getFeeState", "checkHealth", "getBlock", "getBlockRange", "getLastBlockId",
               "getAccountBalance", "getTransaction", "getAccountsNonces", "getAccountView", "getProofsAndRoot",
               "getAccount", "getProgramIds", "getChannelId", "getZoneId"}
RPC_MAX = 2 * 1048576            # one request from `names`
RPC_REPLY_MAX = 16 * 1048576     # one answer (a program's bytecode comes in segments of 96 KiB, as JSON numbers)
RPC_BATCH_MAX = 20               # the proxy's own cap on a batch
PACE = float(os.environ.get("LEZ04_PACE_SECONDS", "0.25"))   # at most 4 requests a second from this app: 40 in 10 s

# How long one run of `names` in a job may take: a send waits for its block (the wallet polls 5 rounds of 12 s by the
# config below), a claim may first fetch the 61 MB list, a registration waits 15 minutes between its commit and reveal
# and may try the reveal again (each step of a job has its own limit).
JOB_TIMEOUT = {"send": 10 * 60, "nft_init": 10 * 60, "nft_send": 10 * 60, "claim": 30 * 60, "register": 60 * 60, "entries": 10 * 60}
# The name's id prefix in `names address`, and what `names` prints for a name.
LNS_ID_RE = re.compile(r"^(?:base_)?id\s+([0-9a-f]{64})\s*$", re.M)     # `names address`: "id" before 0.19, "base_id" since
# A public account's id from what Receive gives (a public key, or for a LEZ version with key rotation its initial key): by the
# profile's LEZ version, lez04.public_id_raw (lez-versions.json `public_id`).
WALLET_CONFIG = {"gas_limit": 2000000, "fee_headroom_blocks": 5, "seq_block_poll_max_amount": 100, "seq_poll_max_retries": 5,
                 "seq_poll_timeout": "12s", "seq_tx_poll_max_blocks": 5}

_N = r"([0-9]{1,40})"
_NAME = r"([a-z0-9-]{1,32})"
_ID = "(" + B58_ID + ")"
# What may be shown of `names` output: a line that matches one of these, shown as the fixed text beside it (with only
# the captured digits, name or account). Everything else it prints is dropped.
PROGRESS = [
    (re.compile(r"\ATransaction hash is [0-9a-f]{64}\Z"), "sent; waiting for a block"),
    (re.compile(r"\ATransaction is included in block " + _N + r"\Z"), "in block {0}"),
    (re.compile(r"\Asubmitted [0-9a-f]{64}\Z"), "sent; waiting for a block"),
    (re.compile(r"\Aapplied in block " + _N + r"\Z"), "in block {0}"),
    (re.compile(r"\Apaid in block " + _N + r"\Z"), "in block {0}"),                       # `pay --public`
    (re.compile(r"\Apaying " + _N + r" to " + _NAME + r"\b.{0,80}\Z"), "paying {1}"),
    (re.compile(r"\Aclaiming the deed of " + _NAME + r" \(free\).{0,120}\Z"), "claiming {0}'s NFT"),
    (re.compile(r"\Areading the registry's bytecode from the chain\Z"), "reading the LNS registry from the network"),
    (re.compile(r"\Areading the NFT program deeds are minted on's bytecode from the chain\Z"), "reading the NFT program from the network"),
    (re.compile(r"\AThis computer can't check (?:the|the NFT) call first.{0,200}\Z"), "sending it with its fixed fee cap"),
    (re.compile(r"\Amaking (?:Public/)?" + _ID + r" ready for .{0,80}\Z"), "making {0} ready for the collection"),
    (re.compile(r"\Asending the NFT of .{0,80} from (?:Public/)?" + _ID + r" to .{0,120}\Z"), "sending the NFT"),
    (re.compile(r"\Anew account Public/" + _ID + r"\Z"), "a new account: {0}"),
    (re.compile(r"\A" + _NAME + r"\S{0,8} takes a deposit of " + _N + r",.{0,120}\Z"), "{0} takes a deposit of {1}, given back if you release it"),
    (re.compile(r"\Astep 1 of 2: committing to " + _NAME + r"\b.{0,40}\Z"), "step 1 of 2: committing to {0}"),
    (re.compile(r"\Aresuming the commitment to " + _NAME + r"\b.{0,40}\Z"), "going on with the commitment to {0} made earlier"),
    (re.compile(r"\Awaiting ([0-9]{1,6})s before revealing.{0,80}\Z"), "waiting {0} s before step 2 (the commitment must be 15 minutes old)"),
    (re.compile(r"\Astep 2 of 2: registering " + _NAME + r"\b.{0,120}\Z"), "step 2 of 2: registering {0}"),
    (re.compile(r"\A" + _NAME + r"\S{0,8} is registered\Z"), "{0} is registered"),
    (re.compile(r"\Athe (?:commitment|reveal) did not land.{0,200}\(attempt ([0-9]) of ([0-9])\)\Z"), "trying again (attempt {0} of {1})"),
]
TX_RE = re.compile(rb"\A\s*(?:Transaction hash is|submitted) ([0-9a-f]{64})\s*\Z")
ERRORS = [
    (re.compile(r"\b" + _NAME + r" already has a deed"), "{0} already has its NFT."),
    (re.compile(r"\b" + _NAME + r"\S{0,8} is locked \(one to four characters, or on the reserved list\): only the registry's admin"),
     "{0} is locked (one to four characters, or on the reserved list): only the registry's admin can register it. Pick another name."),
    (re.compile(r"\b" + _NAME + r" is locked"), "{0} is locked (one to four characters, or reserved), so it has no NFT."),
    (re.compile(r"this wallet does not hold " + _NAME), "None of this wallet's accounts holds {0}."),
    (re.compile(r"\b" + _NAME + r" is not registered"), "{0} isn't registered on this network."),
    (re.compile(r"\b" + _NAME + r"\S{0,8} is already registered"), "{0} is taken: someone holds it already. Pick another name."),
    (re.compile(r"\b" + _NAME + r"\S{0,8} was not registered"), "{0} was not registered. Try again: the deposit is taken only when it is."),
    (re.compile(r"(?:Public/)?" + _ID + r" holds " + _N + r", less than the " + _N + r" that registering"),     # (the tool prints the bare id)
     "Public/{0} holds {1}, less than the {2} deposit the name takes. Add test LEZ first: nothing was sent."),
    (re.compile(r"Public/" + _ID + r" holds " + _N + r"; this takes " + _N + r", and about " + _N + r" more is held"),
     "Public/{0} holds {1}; this takes {2}, and about {3} more is held for the fee while it runs. Add test LEZ first."),
    (re.compile(r"Public/" + _ID + r" holds " + _N + r"; about " + _N + r" is held for the fee"),
     "Public/{0} holds {1}; about {2} is held for the fee while this runs. Add test LEZ to it first."),
    (re.compile(r"fees are too high right now"), "The network's fees are too high right now. Try again later."),
    (re.compile(r"has never been used on this chain"), "That name's account has never been used on this network, so it can't be paid publicly yet."),
    (re.compile(r"has no public account set"), "That name has no public account to pay."),
    (re.compile(r"That account isn't ready for this collection"), "That account isn't ready for this collection: it has to receive a holding first."),
    (re.compile(r"That account already holds an NFT of this collection"), "That account already holds an NFT of this collection."),
    (re.compile(r"tied to another collection under this NFT program"), "That account is tied to another collection under this NFT program; use another account."),
    (re.compile(r"is a collection's definition"), "That account is a collection's definition; it can't hold an NFT."),
    (re.compile(r"holds no NFT to send"), "This account holds no NFT to send."),
    (re.compile(r"would be sending to itself"), "That is the account the NFT is in already."),
    (re.compile(r"is already ready for"), "That account is ready for this collection already."),
    (re.compile(r"NFT state can't be read"), "That account's NFT state can't be read, so it isn't used."),
    (re.compile(r"is not a deployed program|not the one deeds are pinned to"), "The NFT program isn't on this network as expected, so nothing was sent."),
    (re.compile(r"Insufficient|insufficient|not enough", re.I), "The account doesn't hold enough for this and its fee."),
    (re.compile(r"was included in block " + _N + r" but its changes were not"), "It was included in block {0} but didn't take effect."),
    (re.compile(r"was not included in a block|not applied"), "The network didn't include it in a block in time. Check before trying again."),
    (re.compile(r"did not accept the transaction"), "The network didn't accept it."),
    (re.compile(r"locked-name list"), "The list of locked names couldn't be used. Try again."),
    (re.compile(r"failed to read|isn't answering|error sending request|connection|timed out", re.I), "The network didn't answer. Try again."),
]
ERROR_OTHER = "It stopped with an error this app doesn't show. Check the account's balance, then try again."
# When a transaction went out and its answer was lost (the network didn't answer in time, answered with an error page,
# or the job stopped after sending): it may be on the network. The person checks before pressing again, as a second
# press makes a new transaction (a send would then pay twice). LEZ 0.4 has no Activity list on the phone: what shows a
# send is the balance; an NFT or a name's NFT, Collectibles.
UNSURE = {"send": "It may have been sent. Check this account's balance before you try again.",
          "other": "It may have been sent. Check NFTs before you try again.",
          "register": "It stopped part way, and the last step may have gone through. Tap Continue: it reads the network "
                      "first and goes on from where it is (the deposit is taken once)."}
UNSURE_RESTARTED = "The app stopped while this was being sent. "
UNSURE_KEEP = 24 * 3600          # how long, after the app stopped part way, the page says so

TEXT = {
    "busy": "Wait until the send that is running now has finished.",
    "not_ready": "Add a LEZ 0.4 account first (Wallet, under LEZ 0.4).",
    "no_tool": "The LEZ 0.4 signer isn't in this build of the app.",
    "phrase": "A recovery phrase is 12 to 24 words, in lowercase letters, with spaces between them.",
    "have_wallet": "This phone already has LEZ 0.4 accounts, so nothing was restored or changed.",
    "stuck": "An earlier restore on this phone didn't finish, so its keys are still here. Remove the LEZ 0.4 accounts from "
             "this phone (below), then restore again.",
    "none_here": "This phone has no LEZ 0.4 accounts to remove.",
    "no_node_keys": "This wallet's keys aren't here yet: start the node once (Settings → Node), then try again.",
    "restore_failed": "The accounts couldn't be restored from that phrase. Nothing was kept. Check the words and try again.",
    "faucet_once": "This wallet already got its free test LEZ: once per wallet.",
    "name": "An LNS name is 5 to 32 characters: lowercase letters a-z, digits and inner hyphens. Shorter names are locked.",
    "have_name": "This phone already has its LNS name.",
    "no_entries": "Nothing to point the name at yet: the node's address and the messaging address are both unknown.",
    "pair": "That address and public key don't belong together. Copy them again from the person's Receive.",
    "unused": "That account has never been used on this network, so it can only be paid by its public key. Ask for the key "
              "(Receive shows it), or pay their LNS name.",
    "to": "Send to an account (Public/… or its ID), a public key (64 hexadecimal characters), or an LNS name.",
    "amount": "Enter an amount above 0, in whole units (digits only).",
    "unreachable": "Can't reach LEZ 0.4 right now. Nothing was sent. Try again.",
    "no_signer": "This app has no signer for %s yet, so it can't send there. Balances and names are still read.",
    "no_job": "This can't be done on %s from this app yet. Nothing was sent.",
    "taken": "%s is taken: another account holds it. Pick another name. Nothing was sent.",
    "deed_program": "This network's name NFT program isn't the one this app's signer claims on, so the claim wasn't sent.",
}


class Refused(Exception):
    """A job refused before anything was sent; `text` says why, plainly."""

    def __init__(self, text):
        super().__init__(text)
        self.text = text


class Pacer:
    """At most one request every `gap` seconds, for every caller together (the network counts them per address)."""

    def __init__(self, gap):
        self.gap, self.lock, self.next = gap, threading.Lock(), 0.0

    def wait(self):
        with self.lock:
            now = time.monotonic()
            at = max(now, self.next)
            self.next = at + self.gap
        if at > now:
            time.sleep(at - now)


def clean_line(line):
    """One line of `names` output as it may be shown: the fixed text of a known progress line, else None."""
    s = ANSI_RE.sub(b"", line if isinstance(line, bytes) else line.encode()).decode("utf-8", "replace").strip()
    for pattern, shown in PROGRESS:
        m = pattern.fullmatch(s)
        if m:
            return shown.format(*m.groups())
    return None


def error_text(lines):
    """What went wrong, as one of the fixed ERRORS texts, from the last `Error:` block `names` printed."""
    text = [ANSI_RE.sub(b"", l if isinstance(l, bytes) else l.encode()).decode("utf-8", "replace").strip() for l in lines]
    for i in range(len(text) - 1, -1, -1):
        if text[i].startswith("Error:"):
            block = " ".join(t for t in text[i:i + 12] if not t.startswith("Stack backtrace"))
            for pattern, shown in ERRORS:
                m = pattern.search(block)
                if m:
                    return shown.format(*m.groups())
            return ERROR_OTHER
    return "It stopped without saying why."


def phrase_ok(phrase):
    """The phrase in its one form (lowercase words, single spaces), or None. Never logged."""
    if not isinstance(phrase, str) or len(phrase) > 400:
        return None
    words = phrase.split()
    if not PHRASE_WORDS[0] <= len(words) <= PHRASE_WORDS[1] or not all(w.isascii() and w.isalpha() and w.islower() for w in words):
        return None
    return " ".join(words)


# The BIP-39 English word list (app/bip39/english.txt, its LICENSE beside it), checked against the list's published
# SHA-256 before any phrase is made from it.
BIP39_SHA256 = "2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda"
BIP39_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "bip39", "english.txt")
_bip39 = []


def bip39_words():
    """The 2048 words, read and checked once; raises if the file isn't the published list."""
    if not _bip39:
        with open(BIP39_FILE, "rb") as f:
            raw = f.read()
        if hashlib.sha256(raw).hexdigest() != BIP39_SHA256:
            raise ValueError("the BIP-39 word list isn't the published one")
        words = raw.decode("ascii").split()
        if len(words) != 2048:
            raise ValueError("the BIP-39 word list doesn't have 2048 words")
        _bip39.extend(words)
    return _bip39


def phrase_from_entropy(entropy):
    """BIP-39: entropy (16 to 32 bytes, a multiple of 4) and the first len/32 bits of its SHA-256, as words of 11 bits."""
    if not isinstance(entropy, (bytes, bytearray)) or len(entropy) not in (16, 20, 24, 28, 32):
        raise ValueError("entropy must be 16 to 32 bytes, a multiple of 4")
    words = bip39_words()
    bits = len(entropy) * 8
    n = (int.from_bytes(entropy, "big") << (bits // 32)) | (hashlib.sha256(entropy).digest()[0] >> (8 - bits // 32))
    count = (bits + bits // 32) // 11
    return " ".join(words[(n >> (11 * (count - 1 - i))) & 2047] for i in range(count))


def new_phrase():
    """A new 24-word recovery phrase from 32 bytes of the OS's randomness, as the desktop makes one. Never logged."""
    return phrase_from_entropy(secrets.token_bytes(32))


# ---- the LEZ 0.4 account made from this wallet's own keys (KEY-DERIVATION.md) ----
# Jef, 2026-11-28: one wallet, so the phone's LEZ 0.4 account comes from the node wallet's own secret, automatically,
# and the app backup (which holds keystore.yaml) brings both back. One way only: HKDF-SHA256 (RFC 5869) of the
# LeaderFunding secret (the "Main" key, the one holding the Logos coins) with its own label, to 32 bytes of BIP-39
# entropy, then the ordinary restore of those 24 words (`names module restore`). Nothing about the Logos key can be
# learnt from the LEZ keys (HKDF is one-way); the Logos key itself is never used to sign anything on LEZ.
DERIVE_LABEL = b"names-wallet/lez04/v1"
KEYSTORE_MAX = 65536
KEYSTORE_SECRET_RE = re.compile(r"^  LeaderFunding:\s*(?:!Zk\s+)?([0-9a-fA-F]{64})\s*$", re.M)


def hkdf_sha256(ikm, salt, info, length):
    """RFC 5869 HKDF with SHA-256: extract (salt empty = 32 zero bytes), then expand to `length` bytes."""
    if not 0 < length <= 255 * 32:
        raise ValueError("bad HKDF length")
    prk = hmac.new(salt or bytes(32), ikm, hashlib.sha256).digest()
    out, block = b"", b""
    for i in range(1, -(-length // 32) + 1):
        block = hmac.new(prk, block + info + bytes([i]), hashlib.sha256).digest()
        out += block
    return out[:length]


def keystore_leader_secret(text):
    """The LeaderFunding secret (32 bytes) from the node's keystore.yaml (`secret_keys:` → `LeaderFunding: !Zk <hex>`),
    or None. Only the `secret_keys` block is read, and only that one key in it; the hex is decoded as written."""
    if not isinstance(text, str) or len(text) > KEYSTORE_MAX:
        return None
    inside, found = False, []
    for line in text.splitlines():
        if line and not line[0].isspace():              # a top-level key: secret_keys starts its block, any other ends it
            inside = line.rstrip() == "secret_keys:"
            continue
        if inside:
            m = KEYSTORE_SECRET_RE.match(line)
            if m:
                found.append(m.group(1))
    return bytes.fromhex(found[0]) if len(found) == 1 else None


KEYSTORE_PUBLIC_RE = re.compile(r"^  LeaderFunding:\s*([0-9a-fA-F]{64})\s*$", re.M)


def keystore_leader_public(text):
    """The LeaderFunding PUBLIC key (lowercase hex) from the key file's `public_keys:` block, or None: what a derived
    LEZ 0.4 wallet records as `derived_from`, so the app can tell whether it was made from the keys in place now."""
    if not isinstance(text, str) or len(text) > KEYSTORE_MAX:
        return None
    inside, found = False, []
    for line in text.splitlines():
        if line and not line[0].isspace():
            inside = line.rstrip() == "public_keys:"
            continue
        if inside:
            m = KEYSTORE_PUBLIC_RE.match(line)
            if m:
                found.append(m.group(1).lower())
    return found[0] if len(found) == 1 else None


def derived_phrase(secret):
    """The 24 words of the LEZ 0.4 account made from the wallet's LeaderFunding secret. Never logged or kept."""
    if not isinstance(secret, (bytes, bytearray)) or len(secret) != 32:
        raise ValueError("the wallet secret must be 32 bytes")
    return phrase_from_entropy(hkdf_sha256(bytes(secret), b"", DERIVE_LABEL, 32))


def earlier_part_ok(parts):
    """Whether a backup's earlier LEZ 0.4 accounts have the expected form: at most 8, each a wallet part as
    backup_part_ok checks, with its time."""
    return (isinstance(parts, list) and 0 < len(parts) <= 8
            and all(isinstance(p, dict) and backup_part_ok(p) and type(p.get("at")) is int and 0 <= p["at"] < 2 ** 37
                    and (p.get("derived_from") is None or (isinstance(p["derived_from"], str) and HEX64_RE.fullmatch(p["derived_from"])))
                    for p in parts))


def backup_part_ok(part):
    """Whether a backup's LEZ 0.4 part has the expected form: the wallet file and names.json as JSON objects of at most
    1 MB, account ids, the first of them, and a public key or none."""
    try:
        return (isinstance(part, dict) and (part.get("lez_version") is None or isinstance(part["lez_version"], str) and len(part["lez_version"]) <= 24)
                and isinstance(part.get("storage"), str) and 0 < len(part["storage"]) <= Signer04.BACKUP_MAX
                and isinstance(json.loads(part["storage"]), dict)
                and (part.get("names") is None or (isinstance(part["names"], str) and len(part["names"]) <= Signer04.BACKUP_MAX
                                                   and isinstance(json.loads(part["names"]), dict)))
                and isinstance(part.get("accounts"), list) and 0 < len(part["accounts"]) <= 256
                and all(isinstance(a, str) and ID_RE.fullmatch(a) for a in part["accounts"])
                and part.get("main") in part["accounts"]
                and (part.get("public_key") is None or (isinstance(part["public_key"], str) and HEX64_RE.fullmatch(part["public_key"]))))
    except Exception:
        return False


def unsure_kind(kind):
    return "send" if kind == "send" else "register" if kind in ("register", "entries") else "other"


def public_id(key_hex, version=None):
    """The public account id (base58) of what Receive gives for an account (a 64-hex public key, or for a LEZ
    version with key rotation its 66-hex initial key), by `version` (a lez-versions.json entry or tag; None: the default)."""
    import lez04
    return lez04.b58encode(lez04.public_id_raw(key_hex, version))


def key_of(text, version=None):
    """`text` as a receive key of `version` (lowercase hex of its length), or None."""
    import lez04
    v = version if isinstance(version, dict) else lez04.version_entry(version)
    t = text.strip().lower() if isinstance(text, str) else ""
    return t if len(t) == v["receive_key_hex"] and re.fullmatch(r"[0-9a-f]+", t) else None


def pair_of(text, version=None):
    """"Public/<id> <key>" (this app's Receive gives an account and its key as one item, for a first payment):
    (id, key) when the key is that account's, False when it isn't, None for anything else."""
    if not isinstance(text, str):
        return None
    parts = text.strip().split()
    if len(parts) != 2 or not key_of(parts[1], version):
        return None
    acct = account_of(parts[0])
    if not acct:
        return None
    return (acct, parts[1].lower()) if public_id(parts[1].lower(), version) == acct else False


def account_of(text):
    """`Public/<id>` or a bare id, as the bare id, or None."""
    if not isinstance(text, str):
        return None
    t = text.strip()
    if t.startswith("Public/"):
        t = t[len("Public/"):]
    return t if ID_RE.fullmatch(t) else None


class Signer04:
    """`fetch(url, body, cap, total)` -> (status, bytes) is the app's outside fetch (HTTPS, no redirects, capped);
    `config()` the LEZ 0.4 settings (lez04.json with its override); `forward_url()` where `names` reaches the forwarder;
    `pacer` the one Pacer every call to the 0.4 network goes through; `event(name, **detail)` the app's event log."""

    def __init__(self, data_dir, bin_path, fetch, config, forward_url, pacer, event=lambda *a, **k: None, clock=time.time,
                 on_done=lambda kind: None):
        # bin_path: the signer for the version table's default LEZ version (a file), or the folder every signer is in;
        # the signer used is the profile's version's (`bin`)
        self.data_dir, self.bin_hint, self.fetch, self.config, self.forward_url = data_dir, bin_path, fetch, config, forward_url
        self.pacer, self.event, self.clock, self.on_done = pacer, event, clock, on_done
        # the wallet's files (home, state_file, unsure_file, shortlist, noauto_file, earlier_dir, earlier_file) are
        # per LEZ version (wallet_suffix): each version's signer keeps its own keys and facts, never another's
        self.secret = secrets.token_hex(16)
        self.lock = threading.Lock()                # guards self.job
        self.change = threading.Lock()              # one change at a time: a restore or a job
        self.job = {"kind": None, "state": "idle"}
        # the account made from this wallet's keys (derive): made by itself once, unless the person removed one
        # earlier LEZ 0.4 wallets set aside (never deleted) when a backup replaced the keys they were made from
        self.auto = {"running": False, "at": 0.0, "error": ""}
        self.faucet_info_cache = {"at": 0.0, "value": None}
        self.job_after_restart()

    # ---- the LEZ version of the profile in use, and its signer ----
    def version(self):
        """The profile's LEZ version (its lez-versions.json entry). Raises lez04.ProfileError."""
        import lez04
        return lez04.version_entry(self.config().get("lez_version"))

    def signer_path(self, v):
        """Where the signer of version `v` is: beside the one given at start, by the table's `signer.lib`. The given file
        itself is the first version's (it was the only signer before versions: lez04.first_version); None if `v` has no signer."""
        import lez04
        lib = (v.get("signer") or {}).get("lib")
        h = self.bin_hint
        if not h or not lib:
            return None
        if os.path.isdir(h):
            return os.path.join(h, lib)
        if os.path.basename(h) == lib or v["tag"] == lez04.first_version():
            return h
        return os.path.join(os.path.dirname(h), lib)

    def wallet_suffix(self):
        """The profile's version's `wallet_suffix` (lez-versions.json): "" for the wallet of the LEZ version the app first
        shipped with, the one it has always kept (.lez04-wallet, wallet-lez04.json: existing phones' accounts); its own
        for every other version, so a signer of one LEZ version never opens or rewrites another's key files (their
        formats differ). A profile whose version is unknown gets a folder of its own too (empty: it can't sign)."""
        try:
            sfx = self.version().get("wallet_suffix", "-unknown")
        except Exception:
            sfx = "-unknown"
        return sfx if isinstance(sfx, str) and re.fullmatch(r"(?:-[a-z0-9.-]{1,24})?", sfx) else "-unknown"

    home = property(lambda self: os.path.join(self.data_dir, ".lez04-wallet" + self.wallet_suffix()))
    state_file = property(lambda self: os.path.join(self.data_dir, "wallet-lez04%s.json" % self.wallet_suffix()))
    # a job whose transaction went out, until it ends
    unsure_file = property(lambda self: os.path.join(self.data_dir, "wallet-lez04%s-unsure.json" % self.wallet_suffix()))
    shortlist = property(lambda self: os.path.join(self.home, "cache", "shortlist-9778bed4.bin"))
    noauto_file = property(lambda self: os.path.join(self.data_dir, "wallet-lez04%s-noauto" % self.wallet_suffix()))
    earlier_dir = property(lambda self: os.path.join(self.data_dir, ".lez04-earlier" + self.wallet_suffix()))
    earlier_file = property(lambda self: os.path.join(self.data_dir, "wallet-lez04%s-earlier.json" % self.wallet_suffix()))

    def busy(self):
        """Whether a change (a restore or a job) is running: the network profile mustn't move under it."""
        if self.change.acquire(blocking=False):
            self.change.release()
            return False
        return True

    @property
    def bin(self):
        try:
            return self.signer_path(self.version())
        except Exception:
            return None

    def can(self, job):
        """None if the profile's LEZ version has a signer here that does `job` (lez-versions.json `signer.jobs`), else
        the plain reason it can't."""
        try:
            v = self.version()
        except Exception as e:
            return str(e)
        if not self.available():
            return TEXT["no_signer"] % v.get("label", v["tag"])
        if job not in ((v.get("signer") or {}).get("jobs") or []):
            return TEXT["no_job"] % v.get("label", v["tag"])
        pinned = (v.get("signer") or {}).get("deed_nft_program")
        if job == "claim" and pinned and self.config().get("deed_nft_program") not in (None, pinned):
            # `names deed claim` mints on the NFT program built into it, whatever the profile says
            return TEXT["deed_program"]
        return None

    # ---- files ----
    def available(self):
        b = self.bin
        return bool(b) and os.path.isfile(b) and os.access(b, os.X_OK)

    def state(self):
        try:
            with open(self.state_file) as f:
                d = json.load(f)
        except Exception:
            d = {}
        d = d if isinstance(d, dict) else {}
        accts = [a for a in d.get("accounts", []) if isinstance(a, str) and ID_RE.fullmatch(a)] if isinstance(d.get("accounts"), list) else []
        main = d.get("main") if isinstance(d.get("main"), str) and d.get("main") in accts else (accts[0] if accts else None)
        pk = d.get("public_key") if isinstance(d.get("public_key"), str) and HEX64_RE.fullmatch(d["public_key"]) else None
        faucet = d.get("faucet") if isinstance(d.get("faucet"), dict) else None
        name = d.get("name") if isinstance(d.get("name"), str) and NAME_RE.fullmatch(d["name"]) else None
        reg = d.get("registering")
        reg = {"name": reg["name"], "at": int(reg.get("at", 0)) if str(reg.get("at", "")).isdigit() else 0} \
            if isinstance(reg, dict) and isinstance(reg.get("name"), str) and NAME_RE.fullmatch(reg["name"]) else None
        return {"accounts": accts, "main": main, "public_key": pk, "faucet": faucet, "name": name, "registering": reg,
                "derived": d.get("derived") is True,
                "derived_from": d["derived_from"] if isinstance(d.get("derived_from"), str) and HEX64_RE.fullmatch(d["derived_from"]) else None}

    def save(self, **changes):
        d = self.state()
        d.update(changes)
        tmp = self.state_file + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(d, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, self.state_file)

    def storage(self):
        return os.path.join(self.home, "storage.json")

    def ready(self):
        st = self.state()
        return bool(st["main"]) and os.path.isfile(self.storage())

    def fresh_facts(self):
        """Before a new wallet's facts are written: whatever an earlier wallet left in wallet-lez04.json (its name, a
        registration in progress) goes, so nothing of it carries over (review 2). Only called where there are no keys."""
        for f in (self.state_file, self.state_file + ".tmp"):
            try:
                os.remove(f)
            except OSError:
                pass

    def lockdown(self):
        os.makedirs(self.home, mode=0o700, exist_ok=True)
        os.chmod(self.home, 0o700)
        for f in os.listdir(self.home):
            p = os.path.join(self.home, f)
            if os.path.isfile(p) and not os.path.islink(p):
                os.chmod(p, 0o600)

    def write_config(self, signing=False):
        """The wallet's config: the forwarder of this start (its secret changes each start) and the polling the
        emulator test ran with. `signing`: a job that signs: first the network must be the profile's chain (and zone),
        and for a LEZ version with zones the config pins the zone the app checked, so `names` signs for exactly that
        one (never the sequencer's word alone). Raises Refused with a plain text."""
        cfg = dict(WALLET_CONFIG, sequencer={"sequencer_addr": self.forward_url() + "/"})
        if signing:
            import lez04
            c = self.config()
            try:
                v = lez04.version_entry(c.get("lez_version"))
                # asked only when there is something to check or pin: a version with zones, or a pinned chain id
                # (an unpinned profile of a version without zones signs as it always has)
                ask = bool(v.get("zone_rpc") or c.get("chain_id") or c.get("zone_id"))
                ident = lez04.identity(lambda m, p: self.rpc(m, p), c, v) if ask else {"zone": None}
            except lez04.Mismatch as e:
                raise Refused(e.text + " Nothing was sent.")
            except lez04.ProfileError as e:
                raise Refused(str(e) + " Nothing was sent.")
            except Exception:
                raise Refused(TEXT["unreachable"])
            if ident["zone"]:
                cfg["zone_id"] = ident["zone"]
        tmp = os.path.join(self.home, "wallet_config.json.tmp")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(cfg, f, indent=2)
        os.replace(tmp, os.path.join(self.home, "wallet_config.json"))

    def env(self, extra=None):
        """The whole environment of `names`: its wallet folder, the forwarder, the registry. Nothing of this process's
        own environment goes along (no RISC0_* variable: the bare build sends public calls with fixed caps)."""
        c = self.config()
        e = {"PATH": "/system/bin:/usr/bin:/bin", "HOME": self.home, "TMPDIR": self.home, "LEE_WALLET_HOME_DIR": self.home,
             "LEE_WALLET_PASSWORD": "", "LOGOS_NAMES_RPC": self.forward_url(), "NO_COLOR": "1", "RUST_BACKTRACE": "0"}
        reg = c.get("lns_registry")
        if isinstance(reg, str) and ID_RE.fullmatch(reg):
            e["LOGOS_NAMES_PROGRAM"] = reg
        e.update(extra or {})
        return e

    # ---- the forwarder ----
    def forward(self, raw):
        """(http status, bytes or object) for one call of `names` to the network. A read refused for its rate (429) is
        tried again after a pause, at most twice; a send is never sent twice."""
        try:
            body = json.loads(raw)
        except Exception:
            return 400, {"error": "bad request"}
        calls = body if isinstance(body, list) else [body]
        if not calls or len(calls) > RPC_BATCH_MAX or not all(isinstance(c, dict) and isinstance(c.get("method"), str)
                                                              and c["method"] in RPC_METHODS for c in calls):
            return 403, {"error": "That method isn't forwarded."}
        url = self.config().get("rpc_url")
        if not isinstance(url, str) or not url:
            return 502, {"error": "no LEZ 0.4 network set"}
        sends = any(c["method"] == "sendTransaction" for c in calls)
        if sends:
            self.sent_out()
        for attempt in range(3):
            self.pacer.wait()
            try:
                code, data = self.fetch(url, body, RPC_REPLY_MAX, 60)
            except Exception:
                return 502, {"error": "LEZ 0.4 isn't answering."}      # (a send stays "may have been sent")
            if sends and refused(calls, code, data):
                self.sent_refused()
            if code != 429 or sends or attempt == 2:
                return code, data
            time.sleep(2.0 * (attempt + 1))
        return code, data

    # ---- a transaction that went out (for "it may have been sent") ----
    def sent_out(self):
        """A sendTransaction of the running job is going to the network: until its answer says it was refused, it
        may be on the network. Kept on disk too, so a job the app's end cut short is still said after a restart."""
        with self.lock:
            if self.job.get("state") != "running":
                return
            self.job["out"] = self.job.get("out", 0) + 1
            seen = {k: self.job.get(k) for k in ("kind", "to", "amount", "name", "account")}
        try:
            tmp = self.unsure_file + ".tmp"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w") as f:
                json.dump(dict(seen, at=self.clock()), f)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.unsure_file)
        except Exception:
            pass                                            # (the hold in memory still says it until the job ends)

    def sent_refused(self):
        with self.lock:
            if self.job.get("state") == "running":
                self.job["refused"] = self.job.get("refused", 0) + 1

    def job_unsure(self):
        with self.lock:
            return self.job.get("out", 0) > self.job.get("refused", 0)

    def job_after_restart(self):
        """At start: a job whose transaction went out when the app stopped is shown as "it may have been sent"
        (for a day), not as nothing."""
        try:
            with open(self.unsure_file) as f:
                u = json.load(f)
            if not isinstance(u, dict) or not 0 <= self.clock() - float(u.get("at", 0)) < UNSURE_KEEP:
                raise ValueError("old")
        except Exception:
            try:
                os.remove(self.unsure_file)
            except OSError:
                pass
            return
        kind = u.get("kind") if u.get("kind") in JOB_TIMEOUT else "send"
        shown = {k: u.get(k) if isinstance(u.get(k), str) and len(u.get(k)) <= 100 else "" for k in ("to", "amount", "name", "account")}
        self.job = dict(shown, kind=kind, state="failed", progress="", unsure=True, restarted=True, started=float(u["at"]),
                        finished=float(u["at"]), said="", error=UNSURE_RESTARTED + UNSURE[unsure_kind(kind)])

    def rpc(self, method, params, total=15, url=None):
        """One read of the 0.4 network (paced; `url`: another endpoint of the profile, the faucet's), its result, or raises."""
        url = url or self.config().get("rpc_url")
        self.pacer.wait()
        code, data = self.fetch(url, {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}, 1048576, total)
        reply = json.loads(data)
        if code != 200 or not isinstance(reply, dict) or reply.get("error") is not None or "result" not in reply:
            raise ValueError("no answer")
        return reply["result"]

    # ---- running `names` ----
    def run(self, args, stdin=None, timeout=120, extra_env=None):
        """(exit code, stdout bytes, stderr bytes) of one short run; stdin, if given, is written and closed."""
        self.lockdown()
        p = subprocess.run([self.bin] + args, env=self.env(extra_env), cwd=self.home, input=stdin,
                           stdin=None if stdin is not None else subprocess.DEVNULL, capture_output=True, timeout=timeout, umask=0o077)
        return p.returncode, p.stdout, p.stderr

    def restore(self, phrase, derived=False, held=False, derived_from=None):
        """(http status, reply). The accounts the desktop's phrase derives (`names module restore`: 16 public, as the
        desktop restores), on a phone with no LEZ 0.4 wallet yet. The phrase is in memory only, for this call.
        `held`: the caller holds self.change already (derive), so it isn't taken or let go here."""
        if not self.available():
            return 404, {"error": TEXT["no_tool"]}
        words = phrase_ok(phrase)
        phrase = None                                       # (the caller's copy goes when its request ends)
        if words is None:
            return 400, {"error": TEXT["phrase"]}
        why = self.can("restore")
        if why:
            words = None
            return 409, {"error": why}
        if not held and not self.change.acquire(blocking=False):
            words = None
            return 409, {"error": TEXT["busy"]}
        try:
            if self.ready():
                return 409, {"error": TEXT["have_wallet"]}
            if os.path.exists(self.storage()):              # a restore stopped after the keys were written: Remove, then again
                return 409, {"error": TEXT["stuck"], "stuck": True}
            self.lockdown()
            self.write_config()
            try:
                code, out, err = self.run(["module", "restore"], stdin=(words + "\n").encode(), timeout=300)
            except Exception:
                code, out, err = -1, b"", b""
            words = None
            last = ""          # the JSON line (it may follow the prompt on its line; its keys come sorted: moved, private, public)
            for line in reversed(out.decode("utf-8", "replace").splitlines()):
                at = line.find("{")
                if at >= 0 and '"public"' in line:
                    last = line[at:].strip()
                    break
            del out, err                                    # the prompt and whatever the wallet printed: dropped
            try:
                made = json.loads(last) if code == 0 else None
                public = [a for a in made.get("public", []) if isinstance(a, str) and ID_RE.fullmatch(a)]
            except Exception:
                public = []
            if not public:
                self.discard()
                return 502, {"error": TEXT["restore_failed"]}
            self.fresh_facts()                              # (nothing of an earlier wallet's facts carries over)
            self.save(accounts=public, main=public[0], public_key=None, faucet=None, derived=bool(derived),
                      derived_from=derived_from if derived else None)   # (one write)
            pk = self.public_key_of(public[0])
            if pk:
                self.save(public_key=pk)
            self.event("lez04 accounts restored from a recovery phrase", account=public[0], accounts=len(public))
            return 200, self.view()
        finally:
            self.lockdown()
            if not held:
                self.change.release()

    def new_phrase(self):
        """(http status, reply). A new recovery phrase for this phone's own LEZ 0.4 wallet, on a phone with none yet.
        Nothing is kept or made here: the page shows the phrase, has it confirmed, and restores from it
        ([restore]), so the wallet only exists once the person has seen the phrase. Never logged."""
        if not self.available():
            return 404, {"error": TEXT["no_tool"]}
        if self.ready():
            return 409, {"error": TEXT["have_wallet"]}
        if os.path.exists(self.storage()):
            return 409, {"error": TEXT["stuck"], "stuck": True}
        try:
            phrase = new_phrase()
        except Exception:
            return 500, {"error": "A new recovery phrase couldn't be made on this phone. Nothing was changed."}
        return 200, {"phrase": phrase, "words": 24}

    # ---- the account made from this wallet's own keys (KEY-DERIVATION.md) ----
    AUTO_RETRY = 600            # seconds between tries by itself (a tool that fails, keys not there yet)

    def derive(self, read_keystore, auto=False):
        """(http status, reply). This phone's LEZ 0.4 account made from the node wallet's LeaderFunding secret
        (derived_phrase), through the same restore as a typed phrase. Only on a phone with no LEZ 0.4 wallet: an
        account made separately (a phrase typed or made here, or from a backup) is never touched (restore refuses).
        `auto`: made by itself, so not after the person removed the accounts (noauto_file); a press clears that.
        `read_keystore()` gives the node's key file as text; it is called only once the change lock is held, so a
        backup restore swapping the key file (which holds the same lock: hold()) is either wholly before or wholly
        after it, never in between (review M2)."""
        if not self.available():
            return 404, {"error": TEXT["no_tool"]}
        if not self.change.acquire(blocking=False):
            return 409, {"error": TEXT["busy"]}
        try:
            if auto and os.path.exists(self.noauto_file):
                return 409, {"error": "removed on purpose"}
            if self.ready():
                return 409, {"error": TEXT["have_wallet"]}
            if os.path.exists(self.storage()):
                return 409, {"error": TEXT["stuck"], "stuck": True}
            text = read_keystore() if callable(read_keystore) else read_keystore
            secret, source = keystore_leader_secret(text), keystore_leader_public(text)
            text = None
            if secret is None:
                return 409, {"error": TEXT["no_node_keys"]}
            try:
                phrase = derived_phrase(secret)
            finally:
                secret = None
            code, obj = self.restore(phrase, derived=True, held=True, derived_from=source)
            phrase = None
        finally:
            self.change.release()
        if code == 200:
            try:
                os.remove(self.noauto_file)
            except OSError:
                pass
            self.event("lez04 account made from this wallet's keys", account=self.state()["main"], auto=bool(auto))
            obj = self.view()
        return code, obj

    def auto_derive(self, read_keystore):
        """Starts derive(auto=True) in the background when this phone has no LEZ 0.4 wallet, at most every AUTO_RETRY
        seconds, one at a time. `read_keystore()` gives the keystore's text (read on that thread). True if started."""
        if not self.available() or self.ready() or os.path.exists(self.storage()) or os.path.exists(self.noauto_file):
            return False
        now = self.clock()
        with self.lock:
            if self.auto["running"] or (self.auto["at"] and now - self.auto["at"] < self.AUTO_RETRY):
                return False
            self.auto.update(running=True, at=now, error="")

        def go():
            err = ""
            try:
                code, obj = self.derive(read_keystore, auto=True)
                err = "" if code == 200 else str(obj.get("error", ""))
            except Exception:
                err = "The LEZ 0.4 account couldn't be made from this wallet's keys."
            with self.lock:
                self.auto.update(running=False, error=err)
        threading.Thread(target=go, name="lez04-derive", daemon=True).start()
        return True

    def earlier_raw(self):
        """wallet-lez04-earlier.json as written (well-formed entries), oldest first, including an entry whose move
        hasn't happened (yet): set_aside lists first, then moves."""
        try:
            with open(self.earlier_file) as f:
                d = json.load(f)
        except Exception:
            return []
        return [e for e in d if isinstance(e, dict) and isinstance(e.get("account"), str) and ID_RE.fullmatch(e["account"])
                and isinstance(e.get("dir"), str) and re.fullmatch(r"[0-9TZb-]{15,40}", e["dir"])] if isinstance(d, list) else []

    def earlier_wallet(self, e):
        """The folder that holds an earlier entry's keys (storage.json), or None."""
        w = os.path.join(self.earlier_dir, e["dir"], "wallet")
        return w if os.path.isfile(os.path.join(w, "storage.json")) else None

    def earlier(self):
        """The LEZ 0.4 wallets set aside on this phone whose keys are in place: [{"account", "at", "dir", ...}],
        oldest first (public facts only). An account set aside twice (made again from the same keys) has two."""
        return [e for e in self.earlier_raw() if self.earlier_wallet(e)]

    def earlier_accounts(self, n=8):
        """The newest `n` earlier accounts, each once, newest first: what the Wallet reads and shows (as the backup
        carries the newest 8 entries)."""
        out = []
        for e in reversed(self.earlier()):
            if e["account"] not in out:
                out.append(e["account"])
        return out[:n]

    def write_earlier(self, lst):
        tmp = self.earlier_file + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(lst, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, self.earlier_file)

    def hold(self, timeout=30):
        """Takes the change lock for a caller that changes what a LEZ 0.4 wallet is made from (a backup restore
        swapping the node's key file), waiting up to `timeout` seconds; False if a change (a send, a derive) still
        runs then. The caller lets it go with self.change.release()."""
        return self.change.acquire(timeout=timeout)

    def earlier_part(self):
        """The earlier LEZ 0.4 accounts set aside on this phone, for the app's backup: each one's wallet files and
        facts (as backup_part), at most 8, oldest first. None if there are none."""
        out = []
        for e in self.earlier()[-8:]:
            d = os.path.join(self.earlier_dir, e["dir"])
            try:
                facts = os.path.join(d, "wallet", "wallet-lez04.json")          # (beside the keys; earlier layout: one up)
                st = json.load(open(facts if os.path.isfile(facts) else os.path.join(d, "wallet-lez04.json")))
                with open(os.path.join(d, "wallet", "storage.json"), "rb") as f:
                    storage = f.read().decode("utf-8")
                nf = os.path.join(d, "wallet", "names.json")
                names = open(nf, "rb").read().decode("utf-8") if os.path.isfile(nf) else None
                part = {"storage": storage, "names": names, "accounts": st.get("accounts"), "main": st.get("main"),
                        "public_key": st.get("public_key"), "derived": st.get("derived") is True, "at": int(e.get("at") or 0),
                        "derived_from": st.get("derived_from") if isinstance(st.get("derived_from"), str) and HEX64_RE.fullmatch(st["derived_from"]) else None}
                if backup_part_ok(part):
                    out.append(part)
            except Exception:
                continue
        return out or None

    def restore_earlier(self, parts):
        """Puts a backup's earlier LEZ 0.4 accounts back under .lez04-earlier/, each only if this phone doesn't list
        that account already (never over anything). Call with the change lock held. Returns how many were added."""
        have = {e["account"] for e in self.earlier()}
        st = self.state()
        added = []
        for p in parts if earlier_part_ok(parts) else []:
            if p["main"] in have or p["main"] == st["main"]:
                continue
            stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(p["at"])) + "-b"
            dest, n = os.path.join(self.earlier_dir, stamp), 1
            while os.path.exists(dest):
                n += 1
                dest = os.path.join(self.earlier_dir, "%s%d" % (stamp, n))
            try:
                os.makedirs(self.earlier_dir, mode=0o700, exist_ok=True)
                os.chmod(self.earlier_dir, 0o700)
                os.makedirs(os.path.join(dest, "wallet"), mode=0o700)
                for name, text in (("names.json", p.get("names")), ("storage.json", p["storage"])):
                    if text is None:
                        continue
                    fd = os.open(os.path.join(dest, "wallet", name), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                    with os.fdopen(fd, "wb") as f:
                        f.write(text.encode("utf-8"))
                fd = os.open(os.path.join(dest, "wallet", "wallet-lez04.json"), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(fd, "w") as f:
                    json.dump({"accounts": p["accounts"], "main": p["main"], "public_key": p.get("public_key"),
                               "derived": p.get("derived") is True, "derived_from": p.get("derived_from")}, f)
            except OSError:
                shutil.rmtree(dest, ignore_errors=True)
                continue
            added.append({"account": p["main"], "at": p["at"], "dir": os.path.basename(dest), "why": "from a backup"})
            have.add(p["main"])
        if added:
            lst = [e for e in self.earlier_raw() if self.earlier_wallet(e)] + added
            tmp = self.earlier_file + ".tmp"
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w") as f:
                json.dump(lst, f)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, self.earlier_file)
            self.event("lez04 earlier accounts restored from a backup", accounts=len(added))
        return len(added)

    def set_aside(self, why="backup", held=False, current_pk=None):
        """When a backup replaces the node's keys: this phone's LEZ 0.4 wallet, if it was made from the wallet's keys
        (`derived`) and not from the keys now in place (`current_pk`, the key file's public LeaderFunding; a wallet
        made from those stays), is moved aside whole into .lez04-earlier/<time>/wallet/ (kept, never deleted; its keys
        as `names` wrote them, 0600 in 0700 folders) so the backup's wallet (or one made from the restored keys)
        becomes this phone's. A wallet made separately is never moved. Returns "moved", "none" (nothing to move) or
        "busy" (a change runs; nothing was moved). `held`: the caller holds the change lock (hold()).
        Order, so a stop part way (the app killed, a full phone) never loses track of the keys (review 2): the wallet's
        facts are copied into its own folder, the entry is listed, then the whole folder moves in ONE rename. Until
        that rename, the listed entry has no keys at its place and isn't shown (earlier()); after it, it is."""
        if not held and not self.change.acquire(blocking=False):
            return "busy"
        try:
            st = self.state()
            if not (st["derived"] and st["main"] and os.path.isfile(self.storage())):
                return "none"
            if current_pk and st.get("derived_from") == current_pk:
                return "none"                               # made from the keys in place now: it stays this phone's
            stamp = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(self.clock()))
            dest = os.path.join(self.earlier_dir, stamp)
            n = 1
            while os.path.exists(dest):
                n += 1
                dest = os.path.join(self.earlier_dir, "%s-%d" % (stamp, n))
            os.makedirs(self.earlier_dir, mode=0o700, exist_ok=True)
            os.chmod(self.earlier_dir, 0o700)
            os.makedirs(dest, mode=0o700)
            # 1. the facts travel with the keys
            fd = os.open(os.path.join(self.home, "wallet-lez04.json"), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w") as f:
                json.dump({k: st.get(k) for k in ("accounts", "main", "public_key", "derived", "derived_from", "name")}, f)
                f.flush()
                os.fsync(f.fileno())
            # 2. listed (every copy, so each is in the backup; the Wallet shows an account once)
            self.write_earlier([e for e in self.earlier_raw() if self.earlier_wallet(e)]
                               + [{"account": st["main"], "at": int(self.clock()), "dir": os.path.basename(dest), "why": why}])
            # 3. one rename: the keys are either still this phone's, or set aside and listed
            os.replace(self.home, os.path.join(dest, "wallet"))
            # then the leftovers: the public locked-name list back, this phone's facts gone (a stop here leaves only
            # them; restore() starts from fresh facts anyway)
            os.makedirs(self.home, mode=0o700, exist_ok=True)
            try:
                os.replace(os.path.join(dest, "wallet", "cache"), os.path.join(self.home, "cache"))
            except OSError:
                pass
            for f in (self.state_file, self.unsure_file):
                try:
                    os.remove(f)
                except OSError:
                    pass
            with self.lock:
                self.auto.update(at=0.0, error="")          # (made again from the restored keys if the backup has none)
            self.event("lez04 earlier account set aside", account=st["main"], why=why)
            return "moved"
        finally:
            if not held:
                self.change.release()

    # ---- the app's encrypted backup ----
    BACKUP_MAX = 1048576

    def backup_part(self):
        """This phone's LEZ 0.4 wallet for the app's encrypted backup: the wallet file `names` keeps (storage.json, the
        keys), its names.json, and the public facts (the accounts, the first one). None when there is no wallet here;
        "busy" while a change runs (the files may be rewritten right then)."""
        if not self.ready():
            return None
        if not self.change.acquire(blocking=False):
            return "busy"
        try:
            st = self.state()
            with open(self.storage(), "rb") as f:
                storage = f.read().decode("utf-8")
            names_file = os.path.join(self.home, "names.json")
            names = None
            if os.path.isfile(names_file):
                with open(names_file, "rb") as f:
                    names = f.read().decode("utf-8")
            # which LEZ version's wallet this is (its key files' format is that version's): restored only into the same one
            part = {"lez_version": self.version()["tag"], "storage": storage, "names": names, "accounts": st["accounts"], "main": st["main"],
                    "public_key": st["public_key"], "name": st["name"], "derived": st["derived"], "derived_from": st["derived_from"]}
            return part if backup_part_ok(part) else None
        except Exception:
            return None
        finally:
            self.change.release()

    def restore_part(self, part, held=False):
        """Puts the LEZ 0.4 wallet from a backup in place. Never over another one. Returns (outcome, message):
        "added" (none was here: the backup's is in place), "same" (this phone has the same accounts: kept as they are),
        "kept" (other LEZ 0.4 accounts are here: nothing changed), "busy", or "unchecked" (the part is damaged)."""
        if not backup_part_ok(part):
            return "unchecked", "The LEZ 0.4 wallet in this backup couldn't be read, so it wasn't restored."
        import lez04
        try:
            here = self.version()
            theirs = lez04.version_entry(part.get("lez_version") or lez04.first_version())   # (a part from before versions: the first one)
        except Exception:
            return "kept", "The LEZ wallet in this backup is for a LEZ version this app doesn't know, so it wasn't restored."
        if theirs["tag"] != here["tag"]:
            return "kept", ("The LEZ wallet in this backup is for %s, and the network in use is %s, so it wasn't restored. "
                            "Switch Settings → Network to %s, then restore again." % (theirs["label"], here["label"], theirs["label"]))
        if not held and not self.change.acquire(blocking=False):
            return "busy", "The LEZ 0.4 wallet wasn't restored: a change to it is running. Restore again when it has finished."
        try:
            if self.ready():
                if self.state()["main"] == part["main"]:
                    return "same", "This phone already has the backup's LEZ 0.4 wallet."
                return "kept", ("This phone has other LEZ 0.4 accounts, so the backup's LEZ 0.4 wallet wasn't restored. Remove "
                                "them (Wallet, on LEZ 0.4), then restore again to bring it in.")
            if os.path.exists(self.storage()):
                return "kept", TEXT["stuck"]
            self.lockdown()
            for name, text in (("names.json", part.get("names")), ("storage.json", part["storage"])):   # the keys last
                if text is None:
                    continue
                path = os.path.join(self.home, name)
                fd = os.open(path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "wb") as f:
                    f.write(text.encode("utf-8"))
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(path + ".tmp", path)
            name = part.get("name") if isinstance(part.get("name"), str) and NAME_RE.fullmatch(part["name"]) else None
            # ("derived": it was made from the wallet keys in this same backup, so it is set aside like one made here
            # if a later backup replaces those keys, and says what brings it back; review S3)
            df = part.get("derived_from") if isinstance(part.get("derived_from"), str) and HEX64_RE.fullmatch(part["derived_from"]) else None
            self.fresh_facts()
            self.save(accounts=part["accounts"], main=part["main"], public_key=part.get("public_key"), faucet=None, name=name,
                      derived=part.get("derived") is True, derived_from=df)
            self.lockdown()
            self.event("lez04 wallet restored from a backup", account=part["main"], accounts=len(part["accounts"]))
            return "added", "The LEZ 0.4 wallet is back: this phone sends from Public/" + part["main"] + "."
        except Exception:
            self.discard()
            return "unchecked", "The LEZ 0.4 wallet couldn't be written. Nothing of it was kept."
        finally:
            if not held:
                self.change.release()

    def discard(self):
        """A restore that failed part way leaves no wallet behind (it held only what the phrase derives), nor a
        half-written copy of the keys (`storage.json.*.tmp`, from a write the wallet didn't finish)."""
        try:
            left = [f for f in os.listdir(self.home) if f.startswith("storage.json.") and f.endswith(".tmp")]
        except OSError:
            left = []
        for f in ["storage.json", "names.json", "names-wallet.lock"] + left:
            try:
                os.remove(os.path.join(self.home, f))
            except OSError:
                pass

    def remove(self, current_pk=None):
        """(http status, reply). Deletes this phone's LEZ 0.4 accounts: the keys made from the recovery phrase (the
        wallet folder, all but its cache of the public locked-name list) and what this app kept about them. The
        accounts themselves stay on the network and on the desktop; the phrase brings them back. Also the way out of
        a restore that stopped after the keys were written. The server asks for the PIN first. Never while a job runs.
        A wallet made from wallet keys that are no longer this phone's (`derived_from` isn't `current_pk`, the key
        file's public LeaderFunding now) can't be made again here, so Remove sets it aside instead of deleting it
        (kept, shown as an earlier account; review 2)."""
        if not self.change.acquire(blocking=False):
            return 409, {"error": TEXT["busy"]}
        try:
            st = self.state()
            # (also when the key file can't be read right now, current_pk None: never delete what can't be checked, as
            # the page says: server derived_current is False then too; review recheck)
            if st["derived"] and os.path.isfile(self.storage()) and st["derived_from"] and st["derived_from"] != current_pk:
                if self.set_aside("removed", held=True) == "moved":
                    with open(self.noauto_file, "w") as f:
                        f.write("removed\n")
                    self.event("lez04 accounts removed from this phone (kept aside: made from earlier wallet keys)")
                    return 200, dict(self.view(), kept_aside=True)
            if not os.path.exists(self.storage()) and not os.path.exists(self.state_file):
                return 409, {"error": TEXT["none_here"]}
            try:
                names = os.listdir(self.home)
            except OSError:
                names = []
            for f in names:
                if f == "cache":
                    continue
                p = os.path.join(self.home, f)
                if os.path.isdir(p) and not os.path.islink(p):
                    shutil.rmtree(p, ignore_errors=True)
                else:
                    try:
                        os.remove(p)
                    except OSError:
                        pass
            for p in (self.state_file, self.state_file + ".tmp", self.unsure_file, self.unsure_file + ".tmp"):
                try:
                    os.remove(p)
                except OSError:
                    pass
            gone = not os.path.exists(self.storage()) and not os.path.exists(self.state_file)
            with self.lock:
                self.job = {"kind": None, "state": "idle"}
            if not gone:
                return 500, {"error": "The accounts couldn't all be removed. Try again."}
            try:                                            # removed on purpose: not made again by itself (derive)
                with open(self.noauto_file, "w") as f:
                    f.write("removed\n")
            except OSError:
                pass
            self.event("lez04 accounts removed from this phone")
            return 200, self.view()
        finally:
            self.change.release()

    def initial_key_of(self, account):
        """The account's initial key (66 hex: its type byte, then the 32-byte commitment), as the LEZ wallet of versions
        with key rotation prints it (`wallet account get --keys`: "initial key <hex>"), or None. A bridge deposit names
        the account by it (app/bridge04.py)."""
        if not self.available() or not isinstance(account, str) or not ID_RE.fullmatch(account):
            return None
        try:
            code, out, _ = self.run(["wallet", "account", "get", "--account-id", "Public/" + account, "--keys"], timeout=60)
        except Exception:
            return None
        m = re.search(rb"^initial key ([0-9a-f]{66})\s*$", out, re.M) if code == 0 else None
        return m.group(1).decode() if m else None

    def public_key_of(self, account):
        """The account's public key (64 hex), as `names wallet account get --keys` prints it (pk only, for a public
        account), or None."""
        try:
            code, out, _ = self.run(["wallet", "account", "get", "--account-id", "Public/" + account, "--keys"], timeout=60)
        except Exception:
            return None
        m = re.search(rb"^pk ([0-9a-f]{64})\s*$", out, re.M) if code == 0 else None
        return m.group(1).decode() if m else None

    # ---- the view ----
    def view(self, channel=None):
        """`channel`: the LEZ 0.4 network's chain id as last read; a faucet grant on another chain (before a reset)
        doesn't count as used."""
        st = self.state()
        with self.lock:
            job = {k: self.job.get(k) for k in ("kind", "state", "progress", "error", "started", "finished", "name", "to",
                                                  "amount", "account", "said", "tx", "block")}
            job["unsure"] = bool(self.job.get("unsure"))
            job["restarted"] = bool(self.job.get("restarted"))
        f = st["faucet"] or {}
        if channel and f.get("channel") and f["channel"] != channel:
            f = {}                                          # the network was reset since: the faucet can be asked again
        return {"available": self.available(), "ready": self.ready(), "stored": os.path.exists(self.storage()),
                "account": st["main"], "public_key": st["public_key"], "accounts": st["accounts"], "job": job,
                "faucet": {"used": bool(f.get("ok")), "amount": f.get("amount"), "at": f.get("at")},
                "shortlist": os.path.isfile(self.shortlist), "name": st["name"], "registering": st["registering"],
                "derived": st["derived"], "deriving": bool(self.auto["running"]), "auto_off": os.path.exists(self.noauto_file),
                "auto_error": self.auto.get("error") or "",         # why it couldn't be made by itself (fixed texts)
                "earlier": [{"account": a} for a in self.earlier_accounts(8)]}    # (each once, newest first)

    # ---- jobs ----
    def start(self, kind, args, extra_env=None, before=None, gate=None, **shown):
        """Starts one job (refused while another runs). `before()` runs first on the job's thread (the shortlist).
        `args` is one run of `names`, or a list of steps [(args, extra_env, after)] run in turn until one fails;
        `after(ok)` runs after each step, on the job's thread."""
        why = self.can(gate or kind)
        if why:
            return 409, {"error": why}
        if not self.change.acquire(blocking=False):
            return 409, {"error": TEXT["busy"]}
        job = dict(kind=kind, state="running", progress="starting", error="", started=self.clock(), finished=None,
                   name="", to="", amount="", account="", said="", tx="", block="", out=0, refused=0)
        try:
            os.remove(self.unsure_file)                     # (an earlier job's "may have been sent": this one replaces it)
        except OSError:
            pass
        job.update(shown)
        with self.lock:
            self.job = job
        threading.Thread(target=self._run_job, args=(kind, args, extra_env, before), name="lez04-" + kind, daemon=True).start()
        return 200, self.view()

    def _set(self, **k):
        with self.lock:
            self.job.update(k)

    def _run_job(self, kind, args, extra_env, before):
        ok, tail, final = False, [], {"state": "failed", "error": "The signer didn't run."}
        try:
            if before is not None:
                why = before()
                if why:
                    final = {"state": "failed", "error": why}
                    return
            steps = args if args and isinstance(args[0], tuple) else [(args, extra_env, None)]
            new_account = None
            for step_args, step_env, after in steps:
                if step_args is None:                       # a step found to be done already
                    continue
                self.lockdown()
                try:
                    self.write_config(signing=True)
                except Refused as e:
                    final = {"state": "failed", "error": e.text}
                    return
                tail = []
                proc = subprocess.Popen([self.bin] + step_args, env=self.env(step_env), cwd=self.home, stdin=subprocess.DEVNULL,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, umask=0o077)
                timer = threading.Timer(JOB_TIMEOUT.get(kind, 600), proc.kill)
                timer.daemon = True
                timer.start()
                for line in proc.stdout:
                    tail = (tail + [line])[-40:]
                    shown = clean_line(line)
                    # the transaction's hash and its block, kept for the page's Details (public facts, never a key)
                    tx = TX_RE.search(ANSI_RE.sub(b"", line if isinstance(line, bytes) else line.encode()))
                    if tx:
                        self._set(tx=tx.group(1).decode())
                    if shown and shown.startswith("in block "):
                        self._set(block=shown[len("in block "):])
                    if shown:
                        m = re.match(r"a new account: (" + B58_ID + ")", shown)
                        if m:
                            new_account = m.group(1)
                        self._set(progress=shown)
                code = proc.wait(timeout=60)
                timer.cancel()
                ok = code == 0
                if after is not None:
                    try:
                        after(ok)
                    except Exception:
                        pass
                if not ok:
                    break
            if new_account:
                st = self.state()
                if new_account not in st["accounts"]:
                    self.save(accounts=st["accounts"] + [new_account])
                self._set(account=new_account)
            final = {"state": "done", "progress": "done"} if ok else {"state": "failed", "error": error_text(tail)}
            if ok:
                try:
                    self.on_done(kind)
                except Exception:
                    pass
            self.event("lez04 job ended", kind=kind, ok="yes" if ok else "no")
        except Exception:
            pass
        finally:
            tail = None
            # a transaction went out and nothing said it was refused: unless the tool saw it in a block (done, or in a
            # block without effect), it may be on the network
            # (a registration's own error is kept when the tool said what happened: it reads the chain before saying so,
            # and Continue goes on with the same commitment)
            said = kind in ("register", "entries") and final.get("error") not in (ERROR_OTHER, "It stopped without saying why.")
            if final.get("state") == "failed" and self.job_unsure() and not said and not final.get("error", "").startswith("It was included in block"):
                final = {"state": "failed", "error": UNSURE[unsure_kind(kind)], "unsure": True}
            try:
                self.lockdown()
            except Exception:
                pass
            try:
                os.remove(self.unsure_file)                 # (its end is in memory now, shown to the page)
            except OSError:
                pass
            with self.lock:                 # the job's end is shown and the next one allowed together
                self.job.update(final, finished=self.clock())
                self.change.release()

    def send(self, body):
        """Native LEZ from the main account: to `Public/<id>` (an account the network has seen), a 64-hex public key
        (any account), or an LNS name (its public account, `names pay --public`)."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        main = self.state()["main"]
        amount = str(body.get("amount", "")).replace(",", "").strip()
        if not AMOUNT_RE.fullmatch(amount) or not 0 < int(amount) <= U128:
            return 400, {"error": TEXT["amount"]}
        to = body.get("to")
        to = to.strip() if isinstance(to, str) else ""
        try:
            v = self.version()
        except Exception as e:
            return 409, {"error": str(e)}
        pair = pair_of(to, v)
        if pair is False:
            return 400, {"error": TEXT["pair"]}
        pk = pair[1] if pair else key_of(to, v)
        acct = account_of(to) if not pk else None
        name = to.lower().lstrip("@") if not pk and not acct and NAME_RE.fullmatch(to.lower().lstrip("@")) else None
        if acct == main:
            return 400, {"error": "That is this account. Send to another one."}
        if acct:
            try:
                seen = self.rpc("getAccount", [acct]) is not None
            except Exception:
                return 503, {"error": TEXT["unreachable"]}
            if not seen:
                return 409, {"error": TEXT["unused"], "unused": True}
            args = ["wallet", "auth-transfer", "send", "--from", "Public/" + main, "--to", "Public/" + acct, "--amount", amount]
            shown_to, job = "Public/" + acct, "send"
        elif pk:
            if pair and pair[0] == main:
                return 400, {"error": "That is this account. Send to another one."}
            # the flag naming a not-yet-used account by its key is the version's (--to-pk, --to-initial-key)
            args = ["wallet", "auth-transfer", "send", "--from", "Public/" + main, v["send_to_key_flag"], pk, "--amount", amount]
            shown_to, job = "Public/" + pair[0] if pair else "public key " + pk[:8] + "…" + pk[-4:], "send_to_key"
        elif name:
            args = ["pay", "--public", "--from=Public/" + main, "--", name, amount]
            shown_to, job = name, "pay"
        else:
            return 400, {"error": TEXT["to"]}
        why = self.can(job)
        if why:
            return 409, {"error": why}
        if body.get("check") is True:                       # the page's Review step: checked, nothing sent
            if name and self.name_known(name) is False:
                return 409, {"error": "No one has the name %s. Check the spelling." % name}
            return 200, {"check": True, "to": shown_to, "amount": amount, "kind": job}
        return self.start("send", args, to=shown_to, amount=amount, gate=job)

    def nft_init(self, body):
        """Receive: makes an account of this wallet ready for a collection (InitializeHolding). The main account when it
        holds nothing under that program yet, else a new account (paid by the main one)."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        program, definition = account_of(body.get("program")), account_of(body.get("definition"))
        if not program or not definition:
            return 400, {"error": "Give the NFT program and the collection, each by its account ID."}
        main = self.state()["main"]
        try:
            view = self.rpc("getAccountView", [{"account_id": main, "program_account_id": program}])
            used = bool(((view or {}).get("data") or {}).get("actor_states", {}).get(program))
        except Exception:
            return 503, {"error": TEXT["unreachable"]}
        args = ["--nft-program", program, "nft", "init", "--definition", definition]
        args += ["--new", "public", "--fee-payer", main] if used else ["--account", main]
        return self.start("nft_init", args, account="" if used else main, to=definition)

    def nft_send(self, body):
        """Sends the NFT one of this wallet's accounts holds (public to public); the main account pays when another
        one sends."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        st = self.state()
        program, frm = account_of(body.get("program")), account_of(body.get("from"))
        if not program or not frm or frm not in st["accounts"]:
            return 400, {"error": "That NFT isn't held by an account of this wallet."}
        to = body.get("to")
        to = to.strip() if isinstance(to, str) else ""
        acct = account_of(to)
        name = to.lower().lstrip("@") if not acct and NAME_RE.fullmatch(to.lower().lstrip("@")) else None
        if not acct and not name:
            return 400, {"error": "Send it to an account (Public/… or its ID) or an LNS name."}
        if acct == frm:
            return 400, {"error": "That is the account the NFT is in already."}
        args = ["--nft-program", program, "nft", "send", "--from", frm, "--to", "Public/" + acct if acct else name]
        if frm != st["main"]:
            args += ["--fee-payer", st["main"]]
        return self.start("nft_send", args, to="Public/" + acct if acct else name, account=frm)

    def claim(self, name, holder):
        """The free NFT of the LNS name `name`, held by `holder` (one of this wallet's accounts, read from the name's
        record): `names deed claim`, which finds the holder itself and pays the fee from it."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        if not isinstance(name, str) or not NAME_RE.fullmatch(name):
            return 400, {"error": "That isn't an LNS name."}
        if not 5 <= len(name) <= 32:
            return 400, {"error": name + " is locked (one to four characters), so it has no NFT."}
        if holder not in self.state()["accounts"]:
            return 409, {"error": "None of this wallet's accounts holds " + name + "."}
        return self.start("claim", ["deed", "claim", name], extra_env={"NAMES_SHORTLIST": self.shortlist},
                          before=self.fetch_shortlist, name=name, account=holder)

    # ---- the phone's own LNS name ----
    def name_id(self, name):
        """The name's 32-byte id, from `names address` (offline, no wallet, no network), or None."""
        try:
            code, out, _ = self.run(["address", name], timeout=60)
        except Exception:
            return None
        m = LNS_ID_RE.search(ANSI_RE.sub(b"", out).decode("utf-8", "replace")) if code == 0 else None
        return bytes.fromhex(m.group(1)) if m else None

    def held_here(self, name):
        """Whether the name's record on the network is held by this wallet's first account (True), held by someone
        else (False), or not there / unreadable (None). Checks the LNS v7/v8 tiered slot first, then the legacy bare id."""
        import lez04
        reg, main, nid = self.config().get("lns_registry"), self.state()["main"], self.name_id(name)
        if not isinstance(reg, str) or not ID_RE.fullmatch(reg) or not main or nid is None:
            return None
        try:
            slot = lez04.tiered_id(nid, lez04.price_tier_for_len(len(name)))
            acct = self.rpc("getAccountView", [{"account_id": lez04.record_address(reg, slot), "program_account_id": reg}])
            raw = (lez04.actor_states(acct) or {}).get(reg, b"")
            legacy, owner_id = False, slot
            if not raw:
                acct = self.rpc("getAccountView", [{"account_id": lez04.record_address(reg, nid), "program_account_id": reg}])
                raw = (lez04.actor_states(acct) or {}).get(reg, b"")
                legacy, owner_id = True, nid
            if not raw:
                return None
            return lez04.decode_record(raw, legacy=legacy)["owner"] == lez04.owner_tag(owner_id, main)
        except Exception:
            return None

    def name_known(self, name):
        """Whether the name has a record on the network (True), none (False), or it can't be told (None): Send's
        Review says "No one has the name" before anything is sent. The tiered slot first, then the legacy bare id."""
        import lez04
        reg, nid = self.config().get("lns_registry"), self.name_id(name)
        if not isinstance(reg, str) or not ID_RE.fullmatch(reg) or nid is None:
            return None
        try:
            for i in (lez04.tiered_id(nid, lez04.price_tier_for_len(len(name))), nid):
                acct = self.rpc("getAccountView", [{"account_id": lez04.record_address(reg, i), "program_account_id": reg}])
                if (lez04.actor_states(acct) or {}).get(reg, b""):
                    return True
            return False
        except Exception:
            return None

    def committed(self, name):
        """Whether `names` keeps a commitment to `name` (in names.json, until its reveal lands or 24 hours pass)."""
        try:
            with open(os.path.join(self.home, "names.json")) as f:
                return name in ((json.load(f) or {}).get("pending") or {})
        except Exception:
            return False

    def entry_steps(self, name, entries):
        """The steps that point `name` at this phone: its public account, then its `blockchain`, `msg`, and (when
        `msg` is present and all four pieces match the v2 shape) `msg.pq.1`..`msg.pq.4` entries, in one profile change."""
        main = self.state()["main"]
        sets = [x for k in ("blockchain", "msg") if entries.get(k) and HEX64_RE.fullmatch(entries[k]) for x in ("--set", k + "=" + entries[k])]
        if entries.get("msg") and HEX64_RE.fullmatch(entries["msg"]):
            pq_vals = [entries.get(k) for k in PQ_TEXT_KEYS]
            if all(isinstance(v, str) and len(v) == n and B64U_RE.fullmatch(v) for v, n in zip(pq_vals, PQ_PIECE_LENS)):
                for k, v in zip(PQ_TEXT_KEYS, pq_vals):
                    sets.extend(("--set", k + "=" + v))
        steps = [(["set-account", name, "Public/" + main], None, None)]
        if sets:
            steps.append((["profile", name] + sets, None, None))
        return steps

    def register(self, name, entries):
        """(http status, reply). Registers `name` for this wallet's first account (public; it pays the deposit and the
        fees), then points it at this phone (entry_steps). `entries`: {"blockchain": hex, "msg": hex}, either may be
        missing. Kept in the state file while it runs, so a registration the app's end cut short is offered again."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        name = name.strip().lower().lstrip("@") if isinstance(name, str) else ""
        if not NAME_RE.fullmatch(name) or not 5 <= len(name) <= 32:
            return 400, {"error": TEXT["name"]}
        st = self.state()
        if st.get("name"):
            return 409, {"error": TEXT["have_name"]}
        main = st["main"]
        if self.change.locked():
            return 409, {"error": TEXT["busy"]}
        reg = (st.get("registering") or {})
        reg = reg if reg.get("name") == name else {"name": name, "at": int(self.clock())}

        def registered(ok):
            if ok:
                self.save(name=name, registering=None)
            elif not self.committed(name):              # stopped before its commitment (taken, locked, short): nothing to go on with
                self.save(registering=None)
        # a name this phone's account holds already (a registration whose reveal landed before the app stopped, or a name
        # handed to this account): only the entries are left. One held by someone else: refused, nothing sent (0.9.43)
        held = self.held_here(name)
        if held is False:
            return 409, {"error": TEXT["taken"] % name}
        step = (None if held else ["register", name, "--owner", "Public/" + main, "--wait"], {"NAMES_SHORTLIST": self.shortlist}, registered)
        # kept from the press on (before the job's first send), so a registration the app's end cuts short is offered again
        self.save(registering=None if held else reg, **({"name": name} if held else {}))
        code, out = self.start("register", [step] + self.entry_steps(name, entries), before=self.fetch_shortlist, name=name, account=main)
        if code != 200 and not held and not st.get("registering"):
            self.save(registering=None)                     # (refused: nothing was started)
        return code, (dict(out, **{k: v for k, v in self.view().items() if k in ("name", "registering")}) if code == 200 else out)

    def point(self, entries, name=None):
        """(http status, reply). Points a name at this phone (its account, the node's address and the messaging address):
        the phone's own name by default (after a registration whose last steps failed, or a new messaging address), or
        `name`, any other name this phone's account holds (0.9.48: a name handed to the phone, e.g. a second one)."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        own = self.state().get("name")
        want = name.strip().lower().lstrip("@") if isinstance(name, str) and name.strip() else None
        if want and want != own:
            if not NAME_RE.fullmatch(want):
                return 400, {"error": TEXT["name"]}
            held = self.held_here(want)
            if held is not True:
                return 409, {"error": "This phone's account doesn't hold %s, so it can't point it here. Nothing was sent." % want
                             if held is False else "Couldn't read %s from the name service. Nothing was sent. Try again." % want}
            name = want
        else:
            name = own
        if not name:
            return 409, {"error": "Register a name first."}
        if not any(entries.get(k) for k in ("blockchain", "msg")):
            return 409, {"error": TEXT["no_entries"]}
        return self.start("entries", self.entry_steps(name, entries), name=name, account=self.state()["main"])

    # ---- the locked-name list (for a claim or a registration) ----
    def fetch_shortlist(self):
        """Makes sure the list is here and whole (None), or says why not. Runs on a job's thread."""
        if os.path.isfile(self.shortlist):
            return None
        self._set(progress="getting the list of locked names (61 MB, once)")
        os.makedirs(os.path.dirname(self.shortlist), mode=0o700, exist_ok=True)
        part = self.shortlist + ".part"
        try:
            got = download(SHORTLIST_URL, part, SHORTLIST_SIZE, SHORTLIST_REDIRECT_HOSTS,
                           lambda n: self._set(progress="getting the list of locked names (%d of 61 MB, once)" % (n // 1000000)))
            if got != SHORTLIST_SHA256:
                raise ValueError("wrong file")
            os.replace(part, self.shortlist)
            os.chmod(self.shortlist, 0o600)
            return None
        except Exception:
            try:
                os.remove(part)
            except OSError:
                pass
            return "The list of locked names couldn't be downloaded (61 MB, needed once). Nothing was sent. Try again."

    # ---- the faucet ----
    def faucet_info(self):
        c = self.faucet_info_cache
        if self.clock() - c["at"] < 60 and c["value"] is not None:
            return c["value"]
        try:
            c = self.config()
            r = self.rpc("bridge_faucetInfo", [], total=10, url=c.get("faucet_rpc_url") or c.get("rpc_url"))   # as faucet()
            v = {"amount": str(r.get("amount")) if isinstance(r, dict) and str(r.get("amount", "")).isdigit() else None,
                 "available": bool(r.get("available")) if isinstance(r, dict) else False}
        except Exception:
            v = {"amount": None, "available": None}
        c.update(at=self.clock(), value=v)
        return v

    def faucet(self):
        """(http status, reply). Asks the faucet once per wallet: [public key, null, the wallet's account], as the LNS
        page does; the faucet sends once its transfer is in a block (up to 2 minutes)."""
        if not self.ready():
            return 409, {"error": TEXT["not_ready"]}
        st = self.state()
        try:
            channel = self.rpc(self.version()["chain_rpc"], [], total=10)
            channel = channel if isinstance(channel, str) and len(channel) <= 128 else None
        except Exception:
            channel = None
        f = st["faucet"] or {}
        if f.get("ok") and (not channel or not f.get("channel") or f["channel"] == channel):
            return 409, {"error": TEXT["faucet_once"], "code": "already_used"}
        # a LEZ version with key rotation names a new account by its 66-hex initial key, as the faucet takes it
        # ("initial key <hex>" from `wallet account get --keys`); before, the 64-hex public key (0.9.44)
        if self.version().get("public_id") == "initial_key":
            pk = self.initial_key_of(st["main"])
        else:
            pk = st["public_key"] or self.public_key_of(st["main"])
            if pk and pk != st["public_key"]:
                self.save(public_key=pk)
        if not pk:
            return 502, {"error": "This account's public key couldn't be read. Try again."}
        c = self.config()
        url = c.get("faucet_rpc_url") or c.get("rpc_url")          # the profile's faucet; by default its RPC's
        self.pacer.wait()
        try:
            code, data = self.fetch(url, {"jsonrpc": "2.0", "id": 1, "method": "bridge_faucet", "params": [pk, None, st["main"]]}, 65536, 150)
            reply = json.loads(data)
        except Exception:
            # the faucet answers once its transfer is in a block, so a cut-off answer may still mean it paid
            return 503, {"error": "The faucet's answer didn't come back. It may still be sending: the balance shows it in a minute or two. Try again only if nothing arrives."}
        if code == 429:
            return 429, {"error": "Too many requests to LEZ 0.4 just now. Try again in a minute.", "code": "rate_limited"}
        res = reply.get("result") if isinstance(reply, dict) else None
        if code != 200 or not isinstance(res, dict):
            err = reply.get("error") if isinstance(reply, dict) else None
            msg = err.get("message") if isinstance(err, dict) and isinstance(err.get("message"), str) else ""
            return 502, {"error": "The faucet refused: " + plain(msg) if msg else "The faucet didn't give an answer."}
        if res.get("ok") is True:
            amount = str(res.get("amount")) if str(res.get("amount", "")).isdigit() else None
            self.save(faucet={"ok": True, "amount": amount, "at": int(self.clock()), "channel": channel})
            self.event("lez04 faucet paid", account=st["main"], amount=amount or "?")
            return 200, {"ok": True, "amount": amount, "account": st["main"]}
        codes = {"already_used", "already_today", "faucet_empty", "busy", "rate_limited", "bad_key"}
        c = res.get("code") if res.get("code") in codes else "refused"
        if c == "already_used":
            self.save(faucet={"ok": True, "amount": None, "at": int(self.clock()), "before": True, "channel": channel})
        return 409, {"error": plain(res.get("reason")) or "The faucet refused.", "code": c, "retry": res.get("retry") is True}


def refused(calls, code, data):
    """Whether the network's answer to a batch with sendTransaction says every transaction in it was refused: a 429
    (the proxy's rate limit: nothing was passed on) or a 200 whose answer to each sendTransaction is a JSON-RPC error.
    Anything else (an error page, no answer, an answer that doesn't read) may mean it went through."""
    if code == 429:
        return True
    if code != 200:
        return False
    try:
        reply = json.loads(data)
        replies = reply if isinstance(reply, list) else [reply]
        by_id = {json.dumps(r.get("id")): r for r in replies if isinstance(r, dict)}
        sends = [c for c in calls if c["method"] == "sendTransaction"]
        if len(calls) == 1 and len(replies) == 1:
            answers = [replies[0]]
        else:
            answers = [by_id.get(json.dumps(c.get("id"))) for c in sends]
        return bool(answers) and all(isinstance(a, dict) and a.get("error") is not None and a.get("result") is None for a in answers)
    except Exception:
        return False


def plain(text):
    """Someone else's sentence, as it may be shown: printable, at most 200 characters."""
    if not isinstance(text, str):
        return ""
    return "".join(ch for ch in text if ch.isprintable())[:200].strip()


def download(url, path, size, redirect_hosts, progress, total=900):
    """Downloads `url` to `path` (HTTPS only; at most one redirect, to a host ending in one of `redirect_hosts`; exactly
    `size` bytes or refused), and returns its sha256 (hex). TLS is checked with the default context."""
    import ssl
    end = time.monotonic() + total
    for hop in range(2):
        u = urllib.parse.urlsplit(url)
        if u.scheme != "https" or not u.hostname:
            raise ValueError("refused URL")
        conn = http.client.HTTPSConnection(u.hostname, u.port, timeout=30, context=ssl.create_default_context())
        try:
            conn.request("GET", u.path + ("?" + u.query if u.query else ""), headers={"User-Agent": "logos-node-app"})
            r = conn.getresponse()
            if r.status in (301, 302, 303, 307, 308) and hop == 0:
                loc = r.getheader("Location") or ""
                host = urllib.parse.urlsplit(loc).hostname or ""
                if not loc.startswith("https://") or not any(host.endswith(h) for h in redirect_hosts):
                    raise ValueError("redirected elsewhere")
                url = loc
                continue
            if r.status != 200:
                raise ValueError("HTTP %d" % r.status)
            h, n, last = hashlib.sha256(), 0, 0
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "wb") as f:
                while True:
                    if time.monotonic() > end:
                        raise TimeoutError("too slow")
                    piece = r.read(65536)
                    if not piece:
                        break
                    n += len(piece)
                    if n > size:
                        raise ValueError("too big")
                    h.update(piece)
                    f.write(piece)
                    if n - last >= 5000000:
                        last = n
                        progress(n)
            if n != size:
                raise ValueError("cut short")
            return h.hexdigest()
        finally:
            conn.close()
    raise ValueError("too many redirects")
