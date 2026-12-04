"""The network profile and the LEZ version table (app/lez04.json, app/lez-versions.json):
- the app's hand-made encodings (account ids, PDAs, what is signed) against golden vectors from the real crates
  (tests/vectors/, made by tools/lez-vectors/gen.sh at each version's tag);
- the profile: an old override still loads, an unknown version is refused plainly, a pinned chain or zone that the RPC
  doesn't report stops reads and sends with a plain message, getZoneId is asked only of a version with zones;
- nothing outside the two files names a chain, a LEZ version or a program id;
- the LEZ 0.4 account derivation from the wallet's own key (HKDF, names-wallet/lez04/v1) is unchanged.
Run: python3 tests/lez_versions_test.py"""
import hashlib
import json
import os
import re
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
APP = os.path.join(HERE, "..", "app")
ROOT = os.path.join(HERE, "..")
sys.path.insert(0, APP)
import lez04      # noqa: E402
import signer04   # noqa: E402

FAILED = []


def check(what, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + what + ("" if ok else "  " + str(detail)[:300]))
    if not ok:
        FAILED.append(what)


T = json.load(open(os.path.join(APP, "lez-versions.json")))
SHIPPED = json.load(open(os.path.join(APP, "lez04.json")))
# our rc3 bridge test network, no longer shipped: a test-only profile (tests/fixtures/profiles), for the rc3 checks
RC3 = json.load(open(os.path.join(HERE, "fixtures", "profiles", "rc3-bridge.json")))

# ---- the table ----
check("the table's default is the shipped profile's version (the official v0.4.1 testnet)", T["default"] == SHIPPED["lez_version"] == "v0.4.1")
check("the rc3 test profile names its version itself", RC3["lez_version"] == "v0.4.0-rc3")
check("no profile defaults to a version without a pinned signer",
      (T["versions"][T["default"]]["signer"] or {}).get("sha256") is not None)
for tag, v in T["versions"].items():
    check(tag + ": lez_tag is the key", v["lez_tag"] == tag)
    check(tag + ": zone RPC only with zone-bound signing", bool(v["zone_rpc"]) == v["zone_bound"] == (v["signing"] == "keyed_with_zone"))
    check(tag + ": prefixes fit 32 bytes", all(len(lez04.prefix32(v[k])) == 32 for k in
          ("message_prefix_public", "public_id_prefix", "pda_prefix") + (("keyed_prefix_public",) if v["keyed_prefix_public"] else ())))
check("every version has the same PDA prefix (else pass the profile's version to lez04.pda)",
      len({v["pda_prefix"] for v in T["versions"].values()}) == 1)
# hand-rolled PDA prefixes outside Python: the browser's Kotlin and the vendored names.js
pda = lez04.version_entry()["pda_prefix"]
for path in ("android/app/src/main/java/io/github/jefdiesel/logosnode/Argon2id.kt", "app/names/names.js"):
    src = open(os.path.join(ROOT, path)).read()
    found = set(re.findall(r'"(/LEE/v[0-9.]+/AccountId/PDA/)"', src))
    check(path + " uses the table's PDA prefix", found == {pda}, found)

# the rc3 signer's own build (names04-build.yml, with its emulator test) builds what the table pins for it
wf = open(os.path.join(ROOT, ".github/workflows/names04-build.yml")).read()
rc3 = T["versions"]["v0.4.0-rc3"]
check("names04-build.yml builds the rc3 signer the table names", ("NAMES_REV: " + rc3["signer"]["names_rev"]) in wf
      and ("LEZ_TAG: " + rc3["lez_tag"]) in wf and ('LEZ_COMMIT: "%s"' % rc3["lez_commit"]) in wf)

# ---- golden vectors from the crates ----
vectors_seen = 0
for tag, v in T["versions"].items():
    path = os.path.join(ROOT, v["vectors"])
    if not os.path.isfile(path):
        check(tag + ": golden vectors present (" + v["vectors"] + ")", False, "run tools/lez-vectors/gen.sh " + tag)
        continue
    vectors_seen += 1
    g = json.load(open(path))
    check(tag + ": vectors are from this tag", g["lez_tag"] == tag, g["lez_tag"])
    p = g["pda"]
    got = lez04.pda(lez04.b58encode(bytes.fromhex(p["program_hex"])), bytes.fromhex(p["seed_hex"]), v)
    check(tag + ": PDA id", got == p["account"], (got, p["account"]))
    pid = g["specific"]["public_id"]
    key = pid.get("public_key_hex") or ("%02x" % pid["key_type"]) + pid["key_commitment_hex"]
    check(tag + ": public account id from what Receive gives", lez04.public_id_raw(key, v).hex() == pid["account_hex"])
    check(tag + ": the signer's pairing check agrees", signer04.pair_of("Public/%s %s" % (pid["account"], key), v) == (pid["account"], key))
    check(tag + ": a key of another length isn't this version's", signer04.key_of(key + "00", v) is None)
    km = g["specific"].get("keyed_message")
    if km:
        for case in km["cases"]:
            zone = bytes.fromhex(case["zone_hex"]) if case.get("zone_hex") else b"\0" * 32
            keys = [b"\0" + bytes([n]) * 32 for n in case["next"]]
            got = lez04.keyed_message(bytes.fromhex(km["message_bytes_hex"]), zone, keys, v).hex()
            check(tag + ": signed value, zone %s, keys %s" % ((case.get("zone_hex") or "-")[:4], case["next"]), got == case["signed_hex"], got)
    else:
        check(tag + ": signs the message hash (no keyed vectors)", v["signing"] == "message_hash")
    check(tag + ": the phrase gives public accounts", len(g["tree"]) >= 2 and all(lez04.account_id(x["account"]) for x in g["tree"]))
# the crates' own pinned answers (lee public_transaction/message.rs tests), independent of the generator
v041 = lez04.version_entry("v0.4.1")
msg = bytes([1, 0, 0, 0]) + bytes([42] * 32) + bytes(32) + bytes([1]) + bytes([1, 0, 0, 0]) + bytes([42] * 32) + bytes(4) + bytes(4) \
    + bytes([42] * 32) + bytes(32) + bytes([1, 0, 0, 0]) + bytes([0]) + bytes([1, 0, 0, 0]) + bytes([42] * 32) + (1).to_bytes(16, "little") + bytes([0]) + bytes(4)
check("v0.4.1: the crate's own known answer, zone 0, key 7",
      lez04.keyed_message(msg, bytes(32), [b"\0" + bytes([7]) * 32], v041).hex() == "17129c53b9df268ef9ca62845d71543b0b13ccec7c8443cadb86b2d87e25a19d")
check("v0.4.0: the crate's own known answer, key 7",
      lez04.keyed_message(msg, bytes(32), [b"\0" + bytes([7]) * 32], "v0.4.0").hex() == "ae983ec82822a8363e7fc615b34760e312acba3b319b34b6d58e96b4192b6ed7")
if vectors_seen >= 2:
    trees = {tag: [x["account"] for x in json.load(open(os.path.join(ROOT, v["vectors"])))["tree"]]
             for tag, v in T["versions"].items() if os.path.isfile(os.path.join(ROOT, v["vectors"]))}
    print("note: the same recovery phrase gives these first public accounts per version:")
    for tag, ids in trees.items():
        print("      %-11s %s" % (tag, " ".join(i[:6] for i in ids)))

# ---- requirement: the LEZ 0.4 account made from the wallet's key never changes ----
check("the derivation label is unchanged", signer04.DERIVE_LABEL == b"names-wallet/lez04/v1")
check("the derived phrase of a fixed key is unchanged (frozen from wallet-04-fix)",
      hashlib.sha256(signer04.derived_phrase(bytes(range(32))).encode()).hexdigest()
      == "51fa3774cccc2baf519a6b01e108e4114df94b5da973417e3229a1ad62b7e5c1")


# ---- the profile ----
class Chain:
    """An RPC answering getChannelId / getZoneId / getLastBlockId, counting calls."""

    def __init__(self, channel="ab" * 32, zone="cd" * 32):
        self.channel, self.zone, self.calls = channel, zone, []

    def fetch(self, url, body, cap, total):
        m = body["method"]
        self.calls.append(m)
        res = {"getChannelId": self.channel, "getZoneId": self.zone, "getLastBlockId": 10}.get(m)
        if m == "getAccount":
            res = None
        if res is None and m not in ("getAccount",):
            return 200, json.dumps({"jsonrpc": "2.0", "id": 1, "error": {"code": -32601, "message": "no method"}}).encode()
        return 200, json.dumps({"jsonrpc": "2.0", "id": 1, "result": res}).encode()


def net(over=None, chain=None):
    d = tempfile.mkdtemp()
    if over is not None:
        json.dump(over, open(os.path.join(d, "wallet-net04-config.json"), "w"))
    c = chain or Chain()
    return lez04.Net04(d, APP, c.fetch), c, d


n, c, d = net()
check("the shipped profile: the official v0.4.1 testnet, its zone pinned, no bridge", n.config()["lez_version"] == "v0.4.1"
      and n.config()["rpc_url"] == SHIPPED["rpc_url"] and lez04.is_hex64(n.config()["zone_id"]) and not n.config().get("bridge_program"))
n, c, d = net(chain=Chain(zone=SHIPPED["zone_id"]))
n.refresh(None)
v = n.view(None)
check("the shipped profile reads with no bridge: its zone checked, no token list asked, nothing said about tokens",
      not v.get("unreachable") and not v.get("tokens_error") and not v.get("mismatch") and "getZoneId" in c.calls
      and "getAccount" not in c.calls, (v, c.calls))
n, c, d = net(chain=Chain(zone="99" * 32))
n.refresh(None)
check("the shipped profile on an RPC reporting another zone: plain message, nothing read", n.view(None)["unreachable"] == lez04.MISMATCH_ZONE_TEXT
      and "getLastBlockId" not in c.calls, (n.view(None), c.calls))
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32})
check("an override saved before versions loads as the default version", n.config()["lez_version"] == T["default"] and n.network()["custom"])
check("another RPC: the shipped zone pin doesn't carry over to it", n.config()["zone_id"] is None and n.config()["chain_id"] == "ab" * 32)
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32, "lez_version": "v0.4.0-rc3"})
check("an rc3 network over the shipped v0.4.1 profile: usable (no zone id carried over)", not n.network()["problem"], n.network()["problem"])
n.refresh(None)
check("rc3 reads: getZoneId is never asked", "getZoneId" not in c.calls and n.state.get("channel") == "ab" * 32, c.calls)
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ef" * 32})
n.refresh(None)
v = n.view(None)
check("a pinned chain the RPC doesn't report: plain message, no reads", v["mismatch"] and v["unreachable"] == lez04.MISMATCH_CHAIN_TEXT
      and c.calls == ["getChannelId"], (v["unreachable"], c.calls))
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32, "lez_version": "v9.9.9"})
n.refresh(None)
check("an unknown LEZ version: says which ones the app knows, reads nothing", "doesn't know LEZ version v9.9.9" in (n.view(None)["unreachable"] or "")
      and c.calls == [], n.view(None)["unreachable"])
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32, "lez_version": "v0.4.1", "zone_id": "99" * 32})
n.refresh(None)
check("v0.4.1, a pinned zone the RPC doesn't report: plain message", n.view(None)["unreachable"] == lez04.MISMATCH_ZONE_TEXT, n.view(None))
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32, "lez_version": "v0.4.1"})
n.refresh(None)
check("v0.4.1 without a pinned zone: reads it and keeps it", n.state.get("zone") == "cd" * 32 and "getZoneId" in c.calls, n.state)
n, c, d = net({"rpc_url": "https://lez.example/", "chain_id": "ab" * 32, "lez_version": "v0.4.0-rc3", "zone_id": "cd" * 32})
check("a zone id on a version without zones is refused", "has no zone id" in (n.network()["problem"] or ""), n.network()["problem"])

# set_network with the whole profile
n, c, d = net()
code, r = n.set_network("https://lez.example/", "AB" * 32, {"lez_version": "v0.4.1", "zone_id": "CD" * 32, "lns_registry": "1" * 32})
saved = json.load(open(os.path.join(d, "wallet-net04-config.json")))
check("switch to a v0.4.1 profile with a zone pin", code == 200 and saved == {"rpc_url": "https://lez.example/", "chain_id": "ab" * 32,
      "lez_version": "v0.4.1", "zone_id": "cd" * 32, "lns_registry": "1" * 32} and r["lez_version"] == "v0.4.1", (code, r, saved))
code, r = n.set_network("https://lez.example/", "ab" * 32, {"lez_version": "v0.4.1", "zone_id": "99" * 32})
check("a zone the RPC doesn't report: refused, nothing changed", code == 409 and "another zone id" in r["error"]
      and json.load(open(os.path.join(d, "wallet-net04-config.json")))["zone_id"] == "cd" * 32, r)
code, r = n.set_network("https://lez.example/", "ab" * 32, {"lez_version": "v0.3"})
check("an unknown version: refused plainly", code == 400 and "doesn't know LEZ version" in r["error"], r)
code, r = n.set_network("https://lez.example/", "ab" * 32, {"lns_registry": "not-an-id"})
check("a malformed program id: refused plainly", code == 400 and "program's account ID" in r["error"], r)
code, r = n.set_network(None, None)
check("back to the shipped profile", code == 200 and not r["custom"] and r["lez_version"] == T["default"]
      and not os.path.exists(os.path.join(d, "wallet-net04-config.json")), r)
check("the official preset is the shipped network: its version, zone and program ids",
      [all(p.get(k) == SHIPPED.get(k) for k in ("rpc_url", "lez_version", "chain_id", "zone_id", "lns_registry", "deed_nft_program", "bridge_program"))
       for p in SHIPPED["presets"] if p["id"] == "official"] == [True])
check("the official network ships with no bridge and no token symbols", SHIPPED["bridge_program"] is None and SHIPPED["symbols"] == {})


# ---- the signer per version ----
class FakeSigner(signer04.Signer04):
    def job_after_restart(self):
        pass


def signer(conf, files=("libnames04.so",)):
    d = tempfile.mkdtemp()
    libdir = tempfile.mkdtemp()
    for f in files:
        p = os.path.join(libdir, f)
        open(p, "w").write("#!/bin/sh\nexit 0\n")
        os.chmod(p, 0o755)
    ch = Chain()
    s = FakeSigner(d, os.path.join(libdir, "libnames04.so"), ch.fetch, lambda: conf, lambda: "http://127.0.0.1:1/x",
                   signer04.Pacer(0))
    return s, ch, libdir


s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3"})
check("rc3 profile: the given signer file", s.bin == os.path.join(libdir, "libnames04.so") and s.can("nft_send") is None)
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.1"})
check("v0.4.1 profile: its own signer beside the given one", s.bin == os.path.join(libdir, "libnames041.so"))
check("v0.4.1 without its signer in the app: a plain no", "no signer for LEZ 0.4.1" in (s.can("send") or ""), s.can("send"))
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.1"}, ("libnames04.so", "libnames041.so"))
check("v0.4.1 with its signer: sends yes, NFT jobs a plain no", s.can("send") is None and "can't be done on LEZ 0.4.1" in (s.can("nft_send") or ""))
os.makedirs(s.home, exist_ok=True)
s.write_config(signing=True)
cfg = json.load(open(os.path.join(s.home, "wallet_config.json")))
check("v0.4.1: the wallet config pins the zone the app read", cfg.get("zone_id") == "cd" * 32 and "getZoneId" in ch.calls, cfg)
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.1", "zone_id": "99" * 32}, ("libnames04.so", "libnames041.so"))
os.makedirs(s.home, exist_ok=True)
try:
    s.write_config(signing=True)
    check("v0.4.1, the wrong zone: nothing is signed", False)
except signer04.Refused as e:
    check("v0.4.1, the wrong zone: nothing is signed, plain message", e.text.startswith(lez04.MISMATCH_ZONE_TEXT), e.text)
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3"})
os.makedirs(s.home, exist_ok=True)
s.write_config(signing=True)
cfg = json.load(open(os.path.join(s.home, "wallet_config.json")))
check("rc3, nothing pinned: no zone in the wallet config, nothing asked first", "zone_id" not in cfg and ch.calls == [], (cfg, ch.calls))
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3", "chain_id": "ef" * 32})
os.makedirs(s.home, exist_ok=True)
try:
    s.write_config(signing=True)
    check("rc3, a pinned chain the RPC doesn't report: nothing is signed", False)
except signer04.Refused as e:
    check("rc3, a pinned chain the RPC doesn't report: nothing is signed, plain message", e.text.startswith(lez04.MISMATCH_CHAIN_TEXT)
          and ch.calls == ["getChannelId"], (e.text, ch.calls))
check("the forwarder passes getZoneId", "getZoneId" in signer04.RPC_METHODS)
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3", "deed_nft_program": RC3["deed_nft_program"]})
check("rc3: a name's NFT claim on the signer's built-in NFT program", s.can("claim") is None)
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3", "deed_nft_program": "1" * 32})
check("rc3: another NFT program in the profile: the claim is refused plainly", s.can("claim") == signer04.TEXT["deed_program"]
      and s.can("nft_send") is None)
check("the rc3 test profile's NFT program is the rc3 signer's built-in one",
      RC3["deed_nft_program"] == T["versions"]["v0.4.0-rc3"]["signer"]["deed_nft_program"])
check("the shipped (v0.4.1) signer does no NFT job, so its profile's NFT program is never minted on by it",
      not {"claim", "nft_send", "nft_init"} & set(T["versions"][SHIPPED["lez_version"]]["signer"]["jobs"]))
check("the shipped (v0.4.1) signer registers and points names (0.9.43: Names 0.19.13)",
      {"register", "entries"} <= set(T["versions"][SHIPPED["lez_version"]]["signer"]["jobs"]))
# each LEZ version keeps its own wallet files; the rc3 one keeps the names existing phones have
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.0-rc3"})
check("rc3: the wallet files existing phones have", os.path.basename(s.home) == ".lez04-wallet"
      and os.path.basename(s.state_file) == "wallet-lez04.json" and os.path.basename(s.earlier_dir) == ".lez04-earlier")
conf = {"rpc_url": "https://lez.example/", "lez_version": "v0.4.1"}
s, ch, libdir = signer(conf)
check("v0.4.1: its own wallet files, never the rc3 ones", os.path.basename(s.home) == ".lez04-wallet-v0.4.1"
      and os.path.basename(s.state_file) == "wallet-lez04-v0.4.1.json")
conf["lez_version"] = "v9"
check("an unknown version: a folder of its own", os.path.basename(s.home) == ".lez04-wallet-unknown")
check("not busy when idle", s.busy() is False)
s.change.acquire()
check("busy while a change runs (Settings can't switch networks then)", s.busy() is True)
s.change.release()
# the faucet: both its calls go to the profile's faucet URL
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "faucet_rpc_url": "https://faucet.example/"})
urls = []
s.fetch = lambda url, body, cap, total: (urls.append(url), (200, b'{"jsonrpc":"2.0","id":1,"result":{"amount":"5","available":true}}'))[1]
check("faucet info asks the profile's faucet URL", s.faucet_info()["amount"] == "5" and urls == ["https://faucet.example/"], urls)
# a backup's LEZ wallet goes back only into the same LEZ version's folder
part = {"storage": "{}", "names": None, "accounts": ["1" * 32], "main": "1" * 32, "public_key": None}
s, ch, libdir = signer({"rpc_url": "https://lez.example/", "lez_version": "v0.4.1"}, ("libnames04.so", "libnames041.so"))
out, msg = s.restore_part(dict(part))
check("a backup part from before versions (rc3) isn't put into the v0.4.1 folder", out == "kept" and "LEZ 0.4.0-rc3" in msg
      and not os.path.exists(os.path.join(s.home, "storage.json")), (out, msg))
out, msg = s.restore_part(dict(part, lez_version="v0.4.1"))
check("a v0.4.1 part goes into the v0.4.1 folder", out == "added" and os.path.isfile(os.path.join(s.home, "storage.json"))
      and os.path.basename(s.home) == ".lez04-wallet-v0.4.1", (out, msg))
check("its backup says which version it is", (s.backup_part() or {}).get("lez_version") == "v0.4.1")
check("every version names its wallet suffix; rc3's (the wallet existing phones have) is ''", all("wallet_suffix" in v for v in T["versions"].values())
      and T["versions"]["v0.4.0-rc3"]["wallet_suffix"] == ""
      and len({v["wallet_suffix"] for v in T["versions"].values()}) == len(T["versions"]))

# ---- nothing else names a chain, a version or a program id ----
SHIPPED_IDS = {SHIPPED[k] for k in ("lns_registry", "deed_nft_program", "bridge_program") if SHIPPED.get(k)}
host = SHIPPED["rpc_url"].split("//")[1].strip("/")
skip = {"lez04.json", "lez-versions.json", "release.json"}
offenders = []
scan = [os.path.join(APP, f) for f in ("lez04.py", "signer04.py", "bridge04.py", "server.py", "index.html")] + \
       [os.path.join(APP, "net04", f) for f in os.listdir(os.path.join(APP, "net04")) if f.endswith(".js")] + \
       [os.path.join(ROOT, "android/app/src/main/java/io/github/jefdiesel/logosnode", f)
        for f in os.listdir(os.path.join(ROOT, "android/app/src/main/java/io/github/jefdiesel/logosnode"))]
for path in scan:
    if os.path.basename(path) in skip:
        continue
    src = open(path, encoding="utf-8").read()
    for needle in list(SHIPPED_IDS) + [host, "KeyedMessage", "/AccountId/Public/"] + list(T["versions"]):
        if needle in src:
            offenders.append("%s: %s" % (os.path.relpath(path, ROOT), needle))
check("no chain host, program id, LEZ version or id prefix outside lez04.json / lez-versions.json", not offenders, offenders)

print("\n%d failed" % len(FAILED) if FAILED else "\nall passed")
sys.exit(1 if FAILED else 0)
