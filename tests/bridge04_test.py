#!/usr/bin/env python3
"""Getting LEZ from this phone's own Logos node (app/bridge04.py), against a fake node and a fake LEZ:

  python3 tests/bridge04_test.py

The notes picked and the request sent are `names bridge`'s (logos-names cli/src/main.rs, deposit.rs); the account is
named by its initial key, checked against the LEZ v0.4.1 golden vectors (tests/vectors/lez-v0.4.1.json); nothing is
sent when anything about the plan is off; a deposit is followed until LEZ shows it.
"""
import json, os, shutil, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
APP = os.path.join(HERE, "..", "app")
sys.path.insert(0, APP)
import lez04  # noqa: E402
import bridge04  # noqa: E402

FAILS = []


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + (" - " + str(detail)[:300] if not ok and detail != "" else ""))
    if not ok:
        FAILS.append(name)


VEC = json.load(open(os.path.join(HERE, "vectors", "lez-v0.4.1.json")))["specific"]["public_id"]
ACCOUNT = VEC["account"]                                   # the v0.4.1 crates' own account for this key
KEY = "%02x" % VEC["key_type"] + VEC["key_commitment_hex"]
SHIPPED = json.load(open(os.path.join(APP, "lez04.json")))
ZONE, CHANNEL = SHIPPED["zone_id"], "04" * 32
FROM = "ab" * 32
NOTE = lambda n: "%064x" % n                               # noqa: E731


class Lez:
    """getChannelId / getZoneId / getAccount; accounts: id -> native balance, or present (a receipt)."""
    def __init__(self):
        self.zone, self.balances, self.present, self.calls, self.down = ZONE, {}, set(), [], False

    def fetch(self, url, body, cap, total):
        m, p = body["method"], body["params"]
        self.calls.append(m)
        if self.down:
            raise OSError("down")
        if m == "getChannelId":
            res = CHANNEL
        elif m == "getZoneId":
            res = self.zone
        elif m == "getAccount":
            a = p[0]
            if a in self.balances:
                res = {"nonce": 0, "data": {"actor_states": {SHIPPED["native_program"]: list(self.balances[a].to_bytes(16, "little"))}}}
            elif a in self.present:
                res = {"nonce": 0, "data": {"actor_states": {"x" * 32: [1]}}}
            else:
                res = None
        else:
            return 200, json.dumps({"jsonrpc": "2.0", "id": 1, "error": {"code": -32601}}).encode()
        return 200, json.dumps({"jsonrpc": "2.0", "id": 1, "result": res}).encode()


class Node:
    """GET /wallet/<key>/balance, POST /channel/deposit."""
    def __init__(self):
        self.notes = {FROM: {NOTE(1): 1_000_000, NOTE(2): 5_000_000, NOTE(3): 46_000_000}}
        self.sent, self.mode, self.asked = [], "ok", []

    def __call__(self, path, body=None, timeout=8):
        self.asked.append(path)
        if self.mode == "down":
            return 0, None
        if path.startswith("/wallet/") and body is None:
            key = path.split("/")[2]
            if key not in self.notes:
                return 404, {"code": 404}
            n = self.notes[key]
            return 200, {"balance": sum(n.values()), "notes": dict(n)}
        if path == "/channel/deposit":
            self.sent.append(body)
            if self.mode == "refuse":
                return 400, {"message": "Wallet does not have enough funds"}
            if self.mode == "lost":
                return 0, None
            for i in body["deposit"]["inputs"]:
                self.notes[body["funding_public_keys"][0]].pop(i, None)
            return 200, {"hash": "feed" * 16}
        return 404, None


def make(own=ACCOUNT, key=KEY, keys=(FROM,)):
    d = tempfile.mkdtemp()
    lez, node, now = Lez(), Node(), [1_000_000.0]
    net = lez04.Net04(d, APP, lez.fetch, clock=lambda: now[0])
    asked = []
    b = bridge04.Bridge04(d, node, lambda: [{"key": k, "label": "Main"} for k in keys], net, lambda: own,
                          lambda a: (asked.append(a), key)[1], clock=lambda: now[0])
    return b, lez, node, now, d, asked


# ---- the rules, as `names bridge` ----
check("whole notes: an exact note is taken, not the largest", bridge04.pick_notes({"a": 1000, "b": 1_000_000}, 1000, 30) == (["a"], 1000))
check("no single note covers it: the largest first, then the smallest that covers the rest",
      bridge04.pick_notes({"a": 10, "b": 20, "c": 30, "d": 100}, 125, 30) == (["d", "c"], 130))
check("at most `most` notes: short then", bridge04.pick_notes({str(i): 1 for i in range(40)}, 35, 30)[1] == 30)
check("same notes every time (ties by id)", bridge04.pick_notes({"b": 5, "a": 5}, 5, 30) == (["a"], 5))
check("amounts: '1,000' is 1000; 0, -5, 1.5, words refused",
      bridge04.amount_of("1,000") == 1000 and all(bridge04.amount_of(x) is None for x in ("0", "-5", "1.5", "lots", "", None)))
rules = lez04.version_entry("v0.4.1")["bridge_deposit"]
check("v0.4.1 has its deposit rules (30 notes, fee cap 100,000); rc3 has none",
      rules["max_notes"] == 30 and rules["max_fee"] == 100000 and lez04.version_entry("v0.4.0-rc3")["bridge_deposit"] is None)
meta = bridge04.metadata(KEY, rules)
check("metadata: 1, 0, then the 33-byte initial key (DepositRecipient::Identified(Key))", meta == bytes([1, 0]) + bytes.fromhex(KEY) and len(meta) == 35)
check("the key gives the vectors' account (as LEZ credits it)", lez04.b58encode(lez04.public_id_raw(KEY, "v0.4.1")) == ACCOUNT)
try:
    bridge04.metadata("01" + KEY[2:], rules)
    check("a key of another type is refused", False)
except ValueError:
    check("a key of another type is refused", True)
op = bridge04.op_id(CHANNEL, [NOTE(3)], meta, rules)
check("the deposit's op id: 32 bytes, and it changes with the notes and the metadata",
      op and len(op) == 32 and op != bridge04.op_id(CHANNEL, [NOTE(2)], meta, rules) and op != bridge04.op_id(CHANNEL, [NOTE(3)], meta + b"\0", rules))
check("note ids that aren't 32 bytes: no op id (followed by the balance instead)", bridge04.op_id(CHANNEL, ["xyz"], meta, rules) is None)
rc = bridge04.receipt_address(op, rules, "v0.4.1")
check("its receipt account is an account id", len(lez04.b58decode(rc)) == 32)

# ---- the plan ----
b, lez, node, now, d, asked = make()
code, p = b.plan({"amount": "40,000,000", "from": FROM})
check("plan: one 46,000,000 note covers 40,000,000", code == 200 and p["total"] == "46000000" and p["notes"] == 1 and p["inputs"] == [NOTE(3)], (code, p))
check("plan: to this phone's LEZ account, on the profile's channel, fee cap 100,000",
      p["to"] == ACCOUNT and p["channel"] == CHANNEL and p["fee_max"] == "100000" and p["metadata"] == meta.hex())
check("plan: what's left for the fee (6,000,000), enough", p["rest"] == "6000000" and p["fee_room"] is True)
check("plan: the node was only asked for notes, nothing sent", node.sent == [] and all(a.startswith("/wallet/") for a in node.asked))
check("plan: the zone was checked", "getZoneId" in lez.calls)
code, p2 = b.plan({"amount": "52,000,000", "from": FROM})
check("plan: all three notes for 52,000,000, nothing left for the fee: said", code == 200 and p2["notes"] == 3 and p2["fee_room"] is False, p2)
code, r = b.plan({"amount": "53,000,000", "from": FROM})
check("plan: more than the notes hold: refused plainly", code == 409 and "less than 53,000,000" in r["error"], r)
for body, why in (({"amount": "0", "from": FROM}, "amount 0"), ({"amount": "5", "from": "cd" * 32}, "a key not the node's"),
                  ({"amount": "5", "from": "nothex"}, "not a key")):
    code, r = b.plan(body)
    check("plan refused: " + why, code == 400 and r.get("error"), (code, r))
lez.zone = "99" * 32
code, r = b.plan({"amount": "5", "from": FROM})
check("plan refused: the RPC reports another zone than the profile's", code == 409 and r["error"].startswith(lez04.MISMATCH_ZONE_TEXT), r)
lez.zone = ZONE
b2, *_ = make(key=None)
code, r = b2.plan({"amount": "5", "from": FROM})
check("plan refused: the account's key can't be read", code == 409 and r["error"] == bridge04.TEXT["no_initial_key"], r)
b2, *_ = make(key="00" + "11" * 32)
code, r = b2.plan({"amount": "5", "from": FROM})
check("plan refused: a key that isn't this account's", code == 409 and r["error"] == bridge04.TEXT["key_mismatch"], r)
b2, *_ = make(own=None)
code, r = b2.plan({"amount": "5", "from": FROM})
check("plan refused: no LEZ account on this phone", code == 409 and r["error"] == bridge04.TEXT["no_account"], r)
b2, _, n2, *_ = make()
n2.mode = "down"
code, r = b2.plan({"amount": "5", "from": FROM})
check("plan refused: the node isn't answering", code == 502 and r["error"] == bridge04.TEXT["node"], r)
os.makedirs(os.path.join(d, "o"), exist_ok=True)
b3, *_ = make()
json.dump({"lez_version": "v0.4.0-rc3", "rpc_url": "https://lez.example/", "zone_id": None}, open(os.path.join(b3.net.data_dir, "wallet-net04-config.json"), "w"))
code, r = b3.plan({"amount": "5", "from": FROM})
check("plan refused: a LEZ version with no deposits (rc3)", code == 409 and r["error"] == bridge04.TEXT["no_bridge"], r)
check("its view says so", b3.view()["available"] is False and b3.view()["why"] == bridge04.TEXT["no_bridge"])

# ---- the deposit ----
lez.balances[ACCOUNT] = 7
code, r = b.deposit({"amount": "40000000", "from": FROM, "plan": "not-the-plan"})
check("deposit: a plan other than the one shown: nothing sent, the new plan given", code == 409 and r["plan_now"]["total"] == "46000000" and node.sent == [], r)
code, p = b.plan({"amount": "40000000", "from": FROM})
code, it = b.deposit({"amount": "40000000", "from": FROM, "plan": p["plan"]})
check("deposit: sent, on its way", code == 200 and it["state"] == "sent" and it["total"] == "46000000" and it["notes"] == 1, (code, it))
s = node.sent[-1]
check("the request is `names bridge`'s: tip null, the deposit (channel, inputs, metadata bytes), change and funding key, fee cap",
      s == {"tip": None, "deposit": {"channel_id": CHANNEL, "inputs": [NOTE(3)], "metadata": list(meta)},
            "change_public_key": FROM, "funding_public_keys": [FROM], "max_tx_fee": 100000}, s)
rec = json.load(open(os.path.join(d, "wallet-bridge04.json")))
check("kept on disk (0600) with its op id, receipt and the balance before", oct(os.stat(os.path.join(d, "wallet-bridge04.json")).st_mode & 0o777) == "0o600"
      and rec["items"][-1]["base"] == "7" and rec["items"][-1]["op_id"] == bridge04.op_id(CHANNEL, [NOTE(3)], meta, rules).hex())
code, r = b.plan({"amount": "1000", "from": FROM})
check("while it's on its way, the key's notes are spoken for: another is refused", code == 409 and r.get("busy"), r)
check("the view lists it as on its way", b.view()["on_way"] and b.view()["items"][0]["state"] == "sent")
b.follow(force=True)
check("follow: not there yet: still on its way", b.view()["items"][0]["state"] == "sent")
lez.present.add(rec["items"][-1]["receipt"])
b.follow(force=True)
check("follow: the receipt account appears: arrived", b.view()["items"][0]["state"] == "credited" and not b.view()["on_way"])
code, p = b.plan({"amount": "1000", "from": FROM})
check("after it arrived, the key can deposit again", code == 200, p)

# by the balance alone (note ids not 32 bytes: no receipt to look for)
b4, lez4, node4, now4, d4, _ = make()
node4.notes[FROM] = {"n1": 2_000_000}
lez4.balances[ACCOUNT] = 100
code, p = b4.plan({"amount": "2000000", "from": FROM})
code, it = b4.deposit({"amount": "2000000", "from": FROM, "plan": p["plan"]})
check("no receipt to look for: followed by the balance", code == 200 and json.load(open(os.path.join(d4, "wallet-bridge04.json")))["items"][-1]["receipt"] is None)
lez4.balances[ACCOUNT] = 1_000_100
b4.follow(force=True)
check("follow: the balance rose, but by less than deposited: still on its way", b4.view()["items"][0]["state"] == "sent")
lez4.balances[ACCOUNT] = 2_000_100
b4.follow(force=True)
check("follow: risen by what was deposited: arrived", b4.view()["items"][0]["state"] == "credited")

# refused, lost, overdue, an app stopped part way
b5, lez5, node5, now5, d5, _ = make()
node5.mode = "refuse"
code, p = b5.plan({"amount": "1000", "from": FROM})
code, it = b5.deposit({"amount": "1000", "from": FROM, "plan": p["plan"]})
check("the node refuses: 'Not sent', its words, the notes free again", it["state"] == "failed" and "enough funds" in it["error"] and b5.plan({"amount": "1000", "from": FROM})[0] == 200, it)
node5.mode = "lost"
code, p = b5.plan({"amount": "1000", "from": FROM})
code, it = b5.deposit({"amount": "1000", "from": FROM, "plan": p["plan"]})
check("no answer from the node: may have gone out, said; not offered again", it["state"] == "unsure" and b5.plan({"amount": "1000", "from": FROM})[0] == 409, it)
now5[0] += bridge04.OVERDUE_AFTER + 10
b5.follow(force=True)
check("still not there after hours: overdue, still looked for", b5.view()["items"][0]["state"] == "overdue" and b5.view()["on_way"])
b6, lez6, node6, now6, d6, _ = make()
code, p = b6.plan({"amount": "1000", "from": FROM})
json.dump({"items": [{"id": "x", "state": "sending", "from": FROM, "to": ACCOUNT, "total": "1000000", "amount": "1000", "at": now6[0], "base": None}], "keys": {}},
          open(os.path.join(d6, "wallet-bridge04.json"), "w"))
now6[0] += 300
b6.follow(force=True)
check("a deposit left 'sending' by an app that stopped: may have gone out (never sent again)", b6.view()["items"][0]["state"] == "unsure")
check("the account's key is read once and kept", asked == [ACCOUNT])

for x in (d, d4, d5, d6):
    shutil.rmtree(x, ignore_errors=True)
print("\n%d failed" % len(FAILS) if FAILS else "\nall checks passed")
sys.exit(1 if FAILS else 0)
