"""Getting LEZ from this phone's own Logos node: a deposit from the node wallet (the Logos Blockchain) into this
wallet's LEZ public account, made exactly as the names project's `names bridge <amount> --to <recipient> --from-key
<key> --node <url>` makes it (logos-names cli/src/main.rs `bridge`, basecamp-module/rust-lib/src/deposit.rs):

- The node spends whole notes of the key: the least that covers the amount (while no single note covers what is still
  needed, the largest; then the smallest that covers the rest), at most `max_notes` (30: the node signs at most 32
  items per transaction), so a little more than asked may move. Fewer notes than that can't cover it: bridge less.
- `POST <node>/channel/deposit` with {"tip": null, "deposit": {"channel_id", "inputs", "metadata"}, "change_public_key":
  key, "funding_public_keys": [key], "max_tx_fee": max_fee}; the fee is paid from the key's notes.
- The metadata names the account by its initial key: [1, 0] then the key's 33 bytes (`DepositRecipient::Identified(
  PublicAccountEvidence::Key(SigningKeyState))`). The key is checked to give this account before anything is sent: a
  deposit LEZ can't credit is never minted.
- The channel is the one the profile's RPC reports (`chain_rpc`), with the profile's zone checked (lez04.identity).
- LEZ credits the account once the Logos Blockchain block is final (minutes to hours). It is followed by the deposit's
  receipt account (the bridge program's PDA for the deposit's op id), and by the account's balance going up by what
  was deposited.

Everything that differs between LEZ versions is the version's `bridge_deposit` entry in lez-versions.json (None: no
bridge on that version). Nothing is sent while a deposit of the same key is still on its way (its notes are spoken
for), and the record of a deposit is written before the node is asked, so an app restart never sends it twice.
"""
import hashlib, json, os, re, secrets, threading, time

import lez04

KEY_RE = re.compile(r"\A[0-9a-f]{64}\Z")
FILE = "wallet-bridge04.json"
KEEP = 30
ON_WAY = ("sending", "sent", "unsure", "overdue")
FOLLOW_EVERY = float(os.environ.get("BRIDGE04_FOLLOW_SECONDS", "20"))
OVERDUE_AFTER = float(os.environ.get("BRIDGE04_OVERDUE_SECONDS", str(6 * 3600)))
STOP_AFTER = 72 * 3600                    # an overdue deposit is still looked for this long, then left as it is

TEXT = {
    "amount": "Enter an amount above 0, in whole units (like 1000000).",
    "key": "Choose which of this node's keys pays.",
    "not_key": "That isn't one of this node's wallet keys.",
    "no_account": "This phone has no LEZ account yet, so there is nothing to credit.",
    "no_bridge": "This LEZ network takes no deposits from the Logos node.",
    "no_initial_key": "This account's key couldn't be read, so a deposit couldn't name it. Nothing was sent. Try again.",
    "key_mismatch": "This account's key doesn't give this account, so a deposit wouldn't reach it. Nothing was sent.",
    "node": "Your Logos node isn't answering (it may still be starting or catching up). Nothing was sent.",
    "busy": "A deposit from this key is still on its way: its notes are spoken for. Wait until it arrives.",
    "changed": "The node's notes changed since the plan was shown. Look at the new plan, then deposit.",
    "short": "{n} note(s) of this key hold {total}, less than {amount}. One deposit spends at most {most} notes, so bridge "
             "less at a time.",
    "refused": "Your Logos node refused the deposit, so nothing moved: {why}",
    "unsure": "Your Logos node didn't answer, so it isn't known whether the deposit went out. It may still arrive: "
              "wait for it here before you try again.",
}


def amount_of(v):
    """A whole amount above 0 from what was typed ("1,000,000" or 1000000), or None."""
    t = str(v if v is not None else "").strip().replace(",", "").replace("_", "")
    if not re.fullmatch(r"[0-9]{1,30}", t) or int(t) <= 0:
        return None
    return int(t)


def pick_notes(notes, amount, most):
    """([note ids], total) a deposit of `amount` spends: as `names bridge` picks them (smallest first, ties by id; while
    no note covers what is still needed, the largest; then the smallest that covers it). Short of `amount` when
    `most` notes can't cover it."""
    notes = sorted(((str(i), int(v)) for i, v in notes.items()), key=lambda n: (n[1], n[0]))
    picked, total = [], 0
    while total < amount and len(picked) < most and notes:
        needed = amount - total
        at = next((k for k, (_, v) in enumerate(notes) if v >= needed), len(notes) - 1)
        i, v = notes.pop(at)
        total += v
        picked.append(i)
    return picked, total


def metadata(key66, rules):
    """The deposit's metadata for the version's rules: [1, 0] then the 33-byte initial key."""
    if rules.get("metadata") != "initial_key":
        raise ValueError("unknown deposit metadata form")
    raw = bytes.fromhex(key66)
    if len(raw) != 33 or raw[0] != 0:
        raise ValueError("not a Schnorr initial key")
    return bytes([1, 0]) + raw


def op_id(channel_hex, inputs, meta, rules):
    """The deposit's id on the Logos Blockchain: Blake2b-256(domain ‖ channel ‖ u8 count ‖ notes ‖ u32 length ‖
    metadata), or None for note ids that aren't 32 bytes."""
    try:
        notes = [bytes.fromhex(i) for i in inputs]
        channel = bytes.fromhex(channel_hex)
    except ValueError:
        return None
    if len(channel) != 32 or any(len(n) != 32 for n in notes) or len(notes) > 255:
        return None
    h = hashlib.blake2b(digest_size=32)
    h.update(rules["op_id_domain"].encode())
    h.update(channel)
    h.update(bytes([len(notes)]))
    for n in notes:
        h.update(n)
    h.update(len(meta).to_bytes(4, "little"))
    h.update(meta)
    return h.digest()


def receipt_address(op, rules, version):
    """The account LEZ's bridge writes when it mints the deposit `op` (once, in the transaction that credits it)."""
    padded = b"bridge" + b"\0" * 26
    bridge = lez04.pda(lez04.b58encode(b"\xfd" * 32), hashlib.sha256(lez04.prefix32(rules["system_name_prefix"]) + padded).digest(), version)
    return lez04.pda(bridge, hashlib.sha256(lez04.prefix32(rules["receipt_seed_prefix"]) + op).digest(), version)


class Bridge04:
    """`node(path, body=None, timeout=8)` -> (http status, JSON or text; 0 for no answer): the phone's own Logos node.
    `keys()` -> [{"key", "label"}], its wallet keys. `net`: the LEZ reader (lez04.Net04): profile, RPC.
    `own()` -> the phone's LEZ account (base58) or None. `initial_key(account)` -> its 66-hex initial key or None."""

    def __init__(self, data_dir, node, keys, net, own, initial_key, event=lambda name, **d: None, clock=time.time):
        self.node, self.keys, self.net, self.own, self.initial_key_of = node, keys, net, own, initial_key
        self.event, self.clock = event, clock
        self.file = os.path.join(data_dir, FILE)
        self.lock = threading.Lock()              # this module's own; the node and the RPC are never asked under it
        self.sending = threading.Lock()           # one deposit at a time
        self.followed_at = 0.0

    # ---- files ----
    def load(self):
        try:
            with open(self.file) as f:
                d = json.load(f)
        except Exception:
            d = {}
        d = d if isinstance(d, dict) else {}
        items = d.get("items") if isinstance(d.get("items"), list) else []
        keys = d.get("keys") if isinstance(d.get("keys"), dict) else {}
        return {"items": [i for i in items if isinstance(i, dict) and isinstance(i.get("id"), str)], "keys": keys}

    def save(self, d):
        d["items"] = d["items"][-KEEP:]
        tmp = self.file + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(d, f)
        os.replace(tmp, self.file)

    def update(self, item_id, **change):
        with self.lock:
            d = self.load()
            for i in d["items"]:
                if i["id"] == item_id:
                    i.update(change)
            self.save(d)

    # ---- the network ----
    def profile(self):
        """(config, version entry, bridge rules) or raises lez04.ProfileError / ValueError with what to say."""
        c, v = lez04.profile(self.net.data_dir, self.net.app_dir)
        rules = v.get("bridge_deposit")
        if not isinstance(rules, dict):
            raise ValueError(TEXT["no_bridge"])
        return c, v, rules

    def rpc(self, c, method, params):
        return self.net.rpc(c.get("rpc_url") or "", method, params, time.monotonic() + 20)

    def lez_balance(self, c, account):
        """The account's native balance on LEZ (0 for an account the chain hasn't seen), or None if unreadable."""
        try:
            st = lez04.actor_states(self.rpc(c, "getAccount", [account]))
            nb = (st or {}).get(c.get("native_program") or "1" * 32, b"")
            return int.from_bytes(nb, "little") if len(nb) <= 16 else None
        except (lez04.Unreachable, ValueError):
            return None

    def account_key(self, account, v):
        """The account's 66-hex initial key, checked to give the account; kept once found (it never changes)."""
        with self.lock:
            key = self.load()["keys"].get(account)
        if not (isinstance(key, str) and len(key) == 66):
            key = self.initial_key_of(account)
        if not (isinstance(key, str) and re.fullmatch(r"[0-9a-f]{66}", key or "")):
            raise ValueError(TEXT["no_initial_key"])
        try:
            if lez04.public_id_raw(key, v) != lez04.b58decode(account):
                raise ValueError(TEXT["key_mismatch"])
        except ValueError as e:
            raise ValueError(TEXT["key_mismatch"] if str(e) != TEXT["key_mismatch"] else str(e))
        with self.lock:
            d = self.load()
            if d["keys"].get(account) != key:
                d["keys"] = {account: key}
                self.save(d)
        return key

    # ---- the plan ----
    def plan(self, body):
        """(http status, plan or error): what a deposit of `amount` from the key `from` would do. Asks the node and the
        RPC; sends nothing."""
        amount = amount_of(body.get("amount"))
        if amount is None:
            return 400, {"error": TEXT["amount"]}
        frm = str(body.get("from") or "").strip().lower()
        if not KEY_RE.match(frm):
            return 400, {"error": TEXT["key"]}
        if frm not in {k.get("key") for k in self.keys()}:
            return 400, {"error": TEXT["not_key"]}
        own = self.own()
        if not own:
            return 409, {"error": TEXT["no_account"]}
        try:
            c, v, rules = self.profile()
            key = self.account_key(own, v)
            ident = lez04.identity(lambda m, p: self.rpc(c, m, p), c, v)
        except lez04.Mismatch as e:
            return 409, {"error": e.text + " Nothing was sent."}
        except lez04.Unreachable:
            return 502, {"error": "LEZ isn't answering now, so the deposit couldn't be planned. Nothing was sent."}
        except (lez04.ProfileError, ValueError) as e:
            return 409, {"error": str(e)}
        channel = ident["channel"].lower()
        if not lez04.is_hex64(channel):
            return 502, {"error": "LEZ gave an odd channel id. Nothing was sent."}
        code, reply = self.node("/wallet/%s/balance" % frm)
        if code == 404 and isinstance(reply, dict) and reply.get("code") == 404:
            notes = {}
        elif code == 200 and isinstance(reply, dict) and isinstance(reply.get("notes") or {}, dict):
            notes = {str(i): int(str(n).replace(",", "")) for i, n in (reply.get("notes") or {}).items()
                     if re.fullmatch(r"[0-9]{1,30}", str(n).replace(",", ""))}
        else:
            return 502, {"error": TEXT["node"]}
        with self.lock:
            busy = [i for i in self.load()["items"] if i.get("from") == frm and i.get("state") in ("sending", "sent", "unsure")]
        if busy:
            return 409, {"error": TEXT["busy"], "busy": True}
        picked, total = pick_notes(notes, amount, int(rules["max_notes"]))
        if total < amount:
            return 409, {"error": TEXT["short"].format(n=len(picked), total=fmt(total), amount=fmt(amount), most=rules["max_notes"])}
        meta = metadata(key, rules)
        held = sum(notes.values())
        digest = hashlib.sha256(json.dumps([frm, own, channel, picked, total, meta.hex()]).encode()).hexdigest()[:24]
        return 200, {"amount": str(amount), "total": str(total), "notes": len(picked), "inputs": picked, "from": frm,
                     "to": own, "channel": channel, "fee_max": str(rules["max_fee"]), "held": str(held),
                     "rest": str(held - total), "fee_room": held - total >= int(rules["max_fee"]),
                     "metadata": meta.hex(), "plan": digest, "lez_label": v.get("label")}

    # ---- the deposit ----
    def deposit(self, body):
        """(http status, item or error). The plan is made again here; it must be the one the person saw (`plan`)."""
        if not self.sending.acquire(blocking=False):
            return 409, {"error": "A deposit is being sent now. Wait for it."}
        try:
            code, p = self.plan(body)
            if code != 200:
                return code, p
            if body.get("plan") != p["plan"]:
                return 409, {"error": TEXT["changed"], "plan_now": p}
            c, v, rules = self.profile()
            base = self.lez_balance(c, p["to"])
            meta = bytes.fromhex(p["metadata"])
            op = op_id(p["channel"], p["inputs"], meta, rules)
            item = {"id": "%d-%s" % (int(self.clock() * 1000), secrets.token_hex(3)), "state": "sending",
                    "amount": p["amount"], "total": p["total"], "notes": p["notes"], "inputs": p["inputs"],
                    "from": p["from"], "to": p["to"], "channel": p["channel"], "base": None if base is None else str(base),
                    "op_id": op.hex() if op else None, "receipt": receipt_address(op, rules, v) if op else None,
                    "at": self.clock(), "sent_at": None, "hash": None, "error": None, "credited_at": None}
            with self.lock:                        # written before the node is asked: a restart never sends it twice
                d = self.load()
                d["items"].append(item)
                self.save(d)
            req = {"tip": None, "deposit": {"channel_id": p["channel"], "inputs": p["inputs"], "metadata": list(meta)},
                   "change_public_key": p["from"], "funding_public_keys": [p["from"]], "max_tx_fee": int(rules["max_fee"])}
            rc, reply = self.node("/channel/deposit", req, timeout=60)
            if rc == 0:
                self.update(item["id"], state="unsure", sent_at=self.clock(), error=TEXT["unsure"])
                self.event("bridge04 deposit unsure", total=p["total"], to=p["to"])
            elif 200 <= rc < 300:
                h = reply.get("hash") if isinstance(reply, dict) else None
                self.update(item["id"], state="sent", sent_at=self.clock(), hash=str(h)[:80] if h else None)
                self.event("bridge04 deposit sent", total=p["total"], to=p["to"], notes=p["notes"])
            else:
                why = reply.get("message") or reply.get("error") if isinstance(reply, dict) else reply
                self.update(item["id"], state="failed", error=TEXT["refused"].format(why=str(why or "HTTP %s" % rc)[:200]))
                self.event("bridge04 deposit refused", status=rc)
            return 200, self.item(item["id"])
        except (lez04.ProfileError, ValueError) as e:
            return 409, {"error": str(e)}
        finally:
            self.sending.release()

    def item(self, item_id):
        with self.lock:
            return next((shown(i) for i in self.load()["items"] if i["id"] == item_id), None)

    # ---- following ----
    def follow(self, force=False):
        """Looks at the deposits on their way (at most every FOLLOW_EVERY seconds): credited when the receipt account
        exists, or the account's balance rose by what was deposited."""
        now = self.clock()
        if not force and now - self.followed_at < FOLLOW_EVERY:
            return
        self.followed_at = now
        if self.sending.acquire(blocking=False):    # a "sending" left by an app that stopped part way: maybe sent
            try:
                with self.lock:
                    d = self.load()
                    stale = [i for i in d["items"] if i.get("state") == "sending" and now - (i.get("at") or now) > 120]
                    for i in stale:
                        i.update(state="unsure", sent_at=i.get("at"), error=TEXT["unsure"])
                    if stale:
                        self.save(d)
            finally:
                self.sending.release()
        with self.lock:
            todo = [dict(i) for i in self.load()["items"] if i.get("state") in ("sent", "unsure", "overdue")
                    and now - (i.get("sent_at") or i.get("at") or now) < STOP_AFTER]
        if not todo:
            return
        try:
            c, v, rules = self.profile()
        except (lez04.ProfileError, ValueError):
            return
        balances = {}
        for i in todo:
            credited = False
            if i.get("receipt"):
                try:
                    credited = self.rpc(c, "getAccount", [i["receipt"]]) is not None
                except lez04.Unreachable:
                    continue
            if not credited and i.get("base") is not None:
                if i["to"] not in balances:
                    balances[i["to"]] = self.lez_balance(c, i["to"])
                b = balances[i["to"]]
                credited = b is not None and b >= int(i["base"]) + int(i["total"])
            if credited:
                self.update(i["id"], state="credited", credited_at=self.clock(), error=None)
                self.event("bridge04 deposit credited", total=i["total"], to=i["to"])
            elif i["state"] != "overdue" and now - (i.get("sent_at") or i["at"]) > OVERDUE_AFTER:
                self.update(i["id"], state="overdue")

    # ---- the view ----
    def view(self):
        """What the page shows: the node's keys (with their balances from `balances`), the LEZ account, and the
        deposits (newest first)."""
        with self.lock:
            items = [shown(i) for i in reversed(self.load()["items"])]
        try:
            c, v, rules = self.profile()
            why = None
        except (lez04.ProfileError, ValueError) as e:
            why = str(e)
        return {"available": why is None, "why": why, "account": self.own(), "items": items,
                "on_way": any(i["state"] in ON_WAY for i in items)}


def shown(i):
    return {k: i.get(k) for k in ("id", "state", "amount", "total", "notes", "from", "to", "at", "sent_at", "hash", "error",
                                  "credited_at", "op_id")}


def fmt(n):
    return "{:,}".format(int(n))
