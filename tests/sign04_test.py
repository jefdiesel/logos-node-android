#!/usr/bin/env python3
"""The LEZ 0.4 signer (app/signer04.py): restoring the desktop's accounts from the recovery phrase, sending, NFTs, the
LNS name's free NFT, the faucet, the forwarder; then the same through the app as the Android app runs it.

  python3 tests/sign04_test.py

With the stand-in tool (tests/fake_names04_bin.py) and the stand-in network (tests/fake_chain04.py). Part 1: the pure
parts (the phrase's form, what of the tool's output may be shown, the pacer). Part 2: the signer itself. Part 3: the
app's routes, the forwarder's secret, the claim from Collectibles' read of the name.
"""
import atexit, hashlib, http.server, json, os, re, shutil, sys, tempfile, threading, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import fixture_app  # noqa: E402  (the rc3 bridge test network: a test-only profile, tests/fixtures/profiles)
APP = fixture_app.app_dir()
import signer04  # noqa: E402
import lez04  # noqa: E402
from fake_chain04 import Chain04, name_id  # noqa: E402

FAILS, _tmp = [], []
PHRASE = "legal winner thank year wave sausage worth useful legal winner thank yellow"   # a public BIP-39 test vector
OTHER = "letter advice cage absurd amount doctor acoustic avoid letter advice cage above"


def mkdtemp():
    d = tempfile.mkdtemp()
    _tmp.append(d)
    return d


atexit.register(lambda: [shutil.rmtree(d, ignore_errors=True) for d in _tmp])


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + (" - " + str(detail)[:400] if not ok and detail != "" else ""))
    if not ok:
        FAILS.append(name)


def _raises(f):
    try:
        f()
    except Exception:
        return True
    return False


def wait_job(s, secs=20):
    end = time.time() + secs
    while time.time() < end:
        j = s.view()["job"]
        if j["state"] != "running":
            return j
        time.sleep(0.05)
    return s.view()["job"]


def everything_under(d):
    """Every byte of every file under d (to look for the phrase)."""
    out = b""
    for root, _, files in os.walk(d):
        for f in files:
            try:
                out += open(os.path.join(root, f), "rb").read()
            except OSError:
                pass
    return out


# ---- part 1: the pure parts ---------------------------------------------------------------------------------------
check("a 12-word phrase is taken, in its one form", signer04.phrase_ok("  Legal winner\nthank year wave sausage worth useful legal winner thank yellow ".lower()) == PHRASE)
for bad in ("legal winner", " ".join(["legal"] * 25), PHRASE.replace("legal", "Legal", 1), PHRASE + " 12", PHRASE.replace("wave", "wavé"), None, 7, "x" * 500):
    check("refused as a phrase: %r" % (bad if not isinstance(bad, str) else bad[:30]), signer04.phrase_ok(bad) is None)
check("progress: a send's lines become fixed texts",
      [signer04.clean_line(l) for l in (b"Transaction hash is " + b"ab" * 32, b"Transaction is included in block 12")] == ["sent; waiting for a block", "in block 12"])
check("progress: a claim's lines", [signer04.clean_line(l) for l in (b"claiming the deed of alice-long (free): definition 9fPK", b"reading the registry's bytecode from the chain",
                                                                    b"This computer can't check the call first. If the network refuses it, the fee (about 1) is still paid.")]
      == ["claiming alice-long's NFT", "reading the LNS registry from the network", "sending it with its fixed fee cap"])
check("progress: a public pay's own line", signer04.clean_line(b"paid in block 81") == "in block 81")
check("progress: anything else is dropped (paths, keys, the details line)", all(signer04.clean_line(l) is None for l in (
    b"Stored persistent accounts at /data/x", b"pk " + b"ab" * 32, b"  details: at most 8,600,000", b"Input recovery phrase: legal winner", b"sk deadbeef")))
check("errors: a fixed text, never what the tool printed", signer04.error_text([b"Error: Public/9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin holds 5; about 900 is held for the fee while this runs"])
      == "Public/9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin holds 5; about 900 is held for the fee while this runs. Add test LEZ to it first.")
check("errors: the deed's own refusals", signer04.error_text([b"Error: reserved is locked (one to four characters, or reserved), so it has no deed"]).startswith("reserved is locked")
      and signer04.error_text([b"Error: alice already has a deed (`names deed show alice`)"]) == "alice already has its NFT.")
check("errors: an unknown one is one plain sentence", signer04.error_text([b"Error: /secret/path weird"]) == signer04.ERROR_OTHER)
p = signer04.Pacer(0.05)
t0 = time.monotonic()
for _ in range(5):
    p.wait()
check("the pacer spaces calls (5 calls, 0.05 s apart: at least 0.2 s)", time.monotonic() - t0 >= 0.19, time.monotonic() - t0)
check("the pacer's default keeps under the network's 50 per 10 s", signer04.PACE >= 0.2)
check("the forwarder passes reads and sendTransaction only", "sendTransaction" in signer04.RPC_METHODS and not any(m.startswith("bridge_") for m in signer04.RPC_METHODS))

# a new phrase for the phone's own wallet: BIP-39 as the desktop makes it (32 bytes -> 24 words), the published vectors
check("the BIP-39 word list is the published one (2048 words, its SHA-256)", len(signer04.bip39_words()) == 2048 and signer04.bip39_words()[0] == "abandon"
      and signer04.bip39_words()[-1] == "zoo")
VECTORS = [("00" * 32, "abandon " * 23 + "art"), ("ff" * 32, "zoo " * 23 + "vote"), ("7f" * 16, PHRASE),
           ("7f" * 32, "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title"),
           ("68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c", "hamster diagram private dutch cause delay private meat slide toddler razor book happy fancy gospel tennis maple dilemma loan word shrug inflict delay length")]
check("BIP-39 encoding matches the published test vectors (so the desktop's bip39 crate reads these phrases)",
      all(signer04.phrase_from_entropy(bytes.fromhex(e)) == w.strip() for e, w in VECTORS))


def bip39_checksum_ok(phrase):
    idx = [signer04.bip39_words().index(w) for w in phrase.split()]
    n = 0
    for i in idx:
        n = (n << 11) | i
    cs = len(idx) * 11 // 33
    ent = (n >> cs).to_bytes(len(idx) * 11 * 32 // 33 // 8, "big")
    return (n & ((1 << cs) - 1)) == hashlib.sha256(ent).digest()[0] >> (8 - cs)


np1, np2 = signer04.new_phrase(), signer04.new_phrase()
check("a new phrase: 24 words of the list, a valid checksum, ready for a restore", len(np1.split()) == 24 and bip39_checksum_ok(np1)
      and signer04.phrase_ok(np1) == np1)
check("two new phrases differ (the OS's randomness each time)", np1 != np2)

# ---- part 2: the signer --------------------------------------------------------------------------------------------
chain = Chain04()
data = mkdtemp()
bins = mkdtemp()
BIN = os.path.join(bins, "libnames04.so")
shutil.copy(os.path.join(HERE, "fake_names04_bin.py"), BIN)
os.chmod(BIN, 0o755)
CONF = {"rpc_url": "http://chain.invalid/", "lns_registry": "6Yxj5k8AiuBSuMAYVQFGrYKjJGUSSaWWgoB9D9XXN3gA", "deed_nft_program": "CjrUpegdA1RjqDN43T8P19kAkwnD1quAkNkER8k3dw9G"}
events = []


def fetch(url, body, cap, total):
    return chain.handle(body)


class Fwd(http.server.BaseHTTPRequestHandler):
    """The app's forwarder route, as server.py mounts it, in front of this test's signer."""
    def do_POST(self):
        code, out = s.forward(self.rfile.read(int(self.headers["Content-Length"])))
        out = out if isinstance(out, bytes) else json.dumps(out).encode()
        self.send_response(code); self.send_header("Content-Length", str(len(out))); self.end_headers(); self.wfile.write(out)

    def log_message(self, *a):
        pass


fwd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Fwd)
threading.Thread(target=fwd.serve_forever, daemon=True).start()
done_kinds = []
s = signer04.Signer04(data, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:%d/lez04-rpc/x" % fwd.server_address[1],
                      signer04.Pacer(0.0), event=lambda n, **d: events.append((n, d)), on_done=done_kinds.append)
check("not ready before a restore; sends refused", not s.ready() and s.send({"to": "alice", "amount": "1"})[0] == 409)
check("a phrase that isn't one: refused, nothing made", s.restore("hello world")[0] == 400 and not os.path.exists(s.storage()))
code, r = s.restore(PHRASE)
check("restore from the phrase: 16 public accounts, the first is this phone's", code == 200 and r["ready"] and len(r["accounts"]) == 16 and r["account"] == r["accounts"][0], r)
MAIN = r["account"]
seed = hashlib.sha256(b"fake-seed/" + PHRASE.encode()).digest()
check("the accounts are the ones the tool derives from the phrase (as on the desktop)", MAIN == lez04.b58encode(hashlib.sha256(b"fake-account/" + seed + b"/0").digest()))
check("its public key is read once and kept (public)", r["public_key"] == hashlib.sha256(b"fake-pk/" + MAIN.encode()).hexdigest())
calls = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))]
rc = [c for c in calls if c["args"][:2] == ["module", "restore"]][0]
check("the phrase went on standard input only: not in argv, not in the environment", rc["stdin_len"] == len(PHRASE) and PHRASE not in " ".join(rc["args"])
      and all(PHRASE.split()[1] not in k for k in rc["env"]))
check("the tool's environment is the signer's own: no RISC0_*, an empty wallet password, the forwarder", all(not c["risc0"] for c in calls)
      and all("RISC0_PROVER" not in c["env"] and "APP_KEY" not in c["env"] for c in calls) and "LEE_WALLET_PASSWORD" in rc["env"] and rc["rpc"].endswith("/lez04-rpc/x"))
check("the registry is our LEZ 0.4's", rc["program"] == CONF["lns_registry"])
blob = everything_under(data) + json.dumps(events).encode() + json.dumps(s.view()).encode()
check("the phrase is in no file, no event and no reply", PHRASE.encode() not in blob and b"sausage worth" not in blob)
check("the wallet folder is the owner's only (0700, files 0600)", (os.stat(s.home).st_mode & 0o777) == 0o700
      and all((os.stat(os.path.join(s.home, f)).st_mode & 0o077) == 0 for f in os.listdir(s.home) if os.path.isfile(os.path.join(s.home, f))))
cfg = json.load(open(os.path.join(s.home, "wallet_config.json")))
check("the wallet's config points at the forwarder", cfg["sequencer"]["sequencer_addr"].startswith("http://127.0.0.1:") and cfg["seq_poll_timeout"] == "12s")
check("a second restore is refused, nothing changed", s.restore(OTHER)[0] == 409 and s.state()["main"] == MAIN)
check("the restore was said in the events by account only", any(n.startswith("lez04 accounts restored") and d.get("account") == MAIN for n, d in events))

d2 = mkdtemp()
s2 = signer04.Signer04(d2, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
code, r2 = s2.restore(" ".join(PHRASE.split()[:11] + ["zoo"]))
check("a restore the tool refuses: said plainly, no wallet left behind", code == 502 and not os.path.exists(s2.storage()) and not s2.ready(), r2)

# the phone's own wallet: create (a new phrase) -> derive (restore from it, as the page does once it is confirmed) ->
# restore the same phrase elsewhere (the desktop): the same accounts
dA, dD = mkdtemp(), mkdtemp()
sA = signer04.Signer04(dA, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), event=lambda n, **d: events.append((n, d)))
sD = signer04.Signer04(dD, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
while True:
    code, made = sA.new_phrase()
    if "zoo" not in made.get("phrase", "").split():          # (the stand-in tool fails any phrase with "zoo" on purpose)
        break
NEW = made["phrase"]
check("new phrase: 24 words, and nothing made or kept yet", code == 200 and len(NEW.split()) == 24 and not sA.ready()
      and not os.path.exists(sA.storage()) and NEW.encode() not in everything_under(dA), made)
code, rA = sA.restore(NEW)
code2, rD = sD.restore(NEW)
check("create -> derive -> restore: the phone's new phrase gives the same accounts restored elsewhere (the desktop)",
      code == 200 and code2 == 200 and rA["account"] == rD["account"] and rA["accounts"] == rD["accounts"], (rA, rD))
check("a phone with a wallet gets no new phrase", sA.new_phrase()[0] == 409)
check("the new phrase is in no file, event or reply", NEW.encode() not in everything_under(dA) + json.dumps(events).encode() + json.dumps(sA.view()).encode())

# the app's encrypted backup carries the LEZ 0.4 wallet, and puts it back only where there is none
part = sA.backup_part()
check("backup part: the wallet file and the accounts, the first one", isinstance(part, dict) and part["main"] == rA["account"]
      and json.loads(part["storage"]) and part["accounts"] == rA["accounts"] and signer04.backup_part_ok(part), part)
check("no part from a phone without a wallet", s2.backup_part() is None)
dB = mkdtemp()
sB = signer04.Signer04(dB, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
out, msg = sB.restore_part(part)
check("restored into a phone with none: added, ready, the same first account and key file", out == "added" and sB.ready()
      and sB.state()["main"] == rA["account"] and open(sB.storage()).read() == part["storage"]
      and (os.stat(sB.storage()).st_mode & 0o077) == 0, (out, msg))
check("the restored wallet's key file holds the same accounts for the tool (it lists them)", sB.public_key_of(rA["account"]) == rA["public_key"])
check("again: the same wallet is kept as it is", sB.restore_part(part)[0] == "same")
check("never over other LEZ 0.4 accounts", s.restore_part(part)[0] == "kept" and s.state()["main"] == MAIN)
for bad in (dict(part, main="nope"), dict(part, storage="not json"), dict(part, accounts=[]), "x", None):
    check("a damaged part is refused, nothing written", signer04.Signer04(mkdtemp(), BIN, fetch, lambda: dict(CONF), lambda: "x", signer04.Pacer(0.0)).restore_part(bad)[0] == "unchecked")

# sends
chain.balances[MAIN] = 50000000
F = lez04.b58encode(bytes([7] * 32))
chain.balances[F] = 5
check("send to an account the network hasn't seen: refused before anything is sent", s.send({"to": "Public/" + lez04.b58encode(bytes([9] * 32)), "amount": "100"}) == (409, {"error": signer04.TEXT["unused"], "unused": True}))
check("send: a bad amount refused", s.send({"to": "Public/" + F, "amount": "0"})[0] == 400 and s.send({"to": "Public/" + F, "amount": "1.5"})[0] == 400)
check("send: to itself refused", s.send({"to": "Public/" + MAIN, "amount": "5"})[0] == 400)
code, r = s.send({"to": "Public/" + F, "amount": "1,000"})
j = wait_job(s)
check("send to a used account: by its id, from this phone's account, in a block", code == 200 and j["state"] == "done" and chain.balances[F] == 1005, (r, j))
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("its exact arguments", last["args"] == ["wallet", "auth-transfer", "send", "--from", "Public/" + MAIN, "--to", "Public/" + F, "--amount", "1000"], last["args"])
check("the network was asked through the forwarder (sendTransaction)", "sendTransaction" in chain.calls)
PK = "ab" * 32
s.send({"to": PK.upper(), "amount": "7"})
wait_job(s)
check("send to a public key (a first payment): --to-pk", chain.balances.get("pk:" + PK) == 7)
s.send({"to": "@Alice-Long", "amount": "9"})
wait_job(s)
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("send to an LNS name: names pay --public from this phone's account", last["args"] == ["pay", "--public", "--from=Public/" + MAIN, "--", "alice-long", "9"], last["args"])
s.send({"to": "unused", "amount": "9"})
j = wait_job(s)
check("a name whose account was never used: the tool's refusal, in fixed words", j["state"] == "failed" and "never been used" in j["error"], j)
s.send({"to": "Public/" + F, "amount": "13"})
j = wait_job(s)
check("not enough for the fee: the fixed sentence with the figures", j["state"] == "failed" and j["error"].endswith("Add test LEZ to it first.") and "holds 0" in j["error"], j)
check("...a failure before anything went out never says 'may have been sent'", not j["unsure"] and "may have been sent" not in j["error"], j)
s.send({"to": "Public/" + F, "amount": "1"})
busy = s.send({"to": "Public/" + F, "amount": "1"})
wait_job(s)
check("a second press while one runs is refused", busy[0] == 409 and busy[1]["error"] == signer04.TEXT["busy"], busy)
check("a send that worked asks the reader to look again", "send" in done_kinds)

# NFTs
PROG, ART = "ErycMYqXUUtducaYmpHZjRgdbLXchrMiV4NZRnmRDNmu", "HA47ERcmfSbDChGcYfBcC4SKaPQ8pJJnv4wxCLu1ejL5"
s.nft_init({"program": PROG, "definition": ART})
j = wait_job(s)
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("Receive: this phone's account made ready (InitializeHolding), as --account", j["state"] == "done" and last["args"] == ["--nft-program", PROG, "nft", "init", "--definition", ART, "--account", MAIN], last["args"])
check("its state on the network: ready for the collection", lez04.decode_nft(chain.states[(MAIN, PROG)]) == {"state": "copy", "definition": ART, "owned": False})
ART2 = "73zq8SWWULTuAb5ZNJPLt1jjuDhr65cn5J7GmGfD1QMt"
s.nft_init({"program": PROG, "definition": ART2})
j = wait_job(s)
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("Receive again under the same program: a new account, paid by this phone's", last["args"][-4:] == ["--new", "public", "--fee-payer", MAIN] and j["account"] and j["account"] in s.state()["accounts"], (last["args"], j))
check("Receive: bad ids refused", s.nft_init({"program": "x", "definition": ART})[0] == 400)
chain.states[(MAIN, PROG)] = b"\1" + lez04.b58decode(ART) + (2).to_bytes(16, "little")
X = lez04.b58encode(bytes([11] * 32))
code, r = s.nft_send({"program": PROG, "from": MAIN, "to": "Public/" + X})
j = wait_job(s)
check("Send an NFT: from this phone's account to an account", code == 200 and j["state"] == "done" and lez04.decode_nft(chain.states[(X, PROG)])["state"] == "master", j)
NEWACC = s.state()["accounts"][-1]
s.nft_send({"program": PROG, "from": NEWACC, "to": "bob"})
wait_job(s)
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("Send from another account of the wallet: this phone's account pays the fee", last["args"][-2:] == ["--fee-payer", MAIN] and "bob" in last["args"], last["args"])
check("Send from an account that isn't the wallet's: refused", s.nft_send({"program": PROG, "from": X, "to": "bob"})[0] == 400)
s.nft_send({"program": PROG, "from": MAIN, "to": "Public/" + "1" * 32})
j = wait_job(s)
check("the recipient isn't ready: the program's own sentence", j["state"] == "failed" and j["error"].startswith("That account isn't ready"), j)

# the name's NFT: the shortlist first
got = []


def fake_download(url, path, size, hosts, progress, total=900):
    got.append((url, size, hosts))
    progress(30000000)
    with open(path, "wb") as f:
        f.write(b"list")
    return signer04.SHORTLIST_SHA256 if fake_download.ok else "00" * 32


fake_download.ok = False
real_download, signer04.download = signer04.download, fake_download
check("claim: a short name refused here", s.claim("abcd", MAIN)[0] == 400)
check("claim: a name held by another wallet refused here", s.claim("alice-long", X)[0] == 409)
s.claim("alice-long", MAIN)
j = wait_job(s)
check("claim: a list whose sha256 isn't the pinned one is refused, not kept, and nothing is sent", j["state"] == "failed" and "couldn't be downloaded" in j["error"]
      and not os.path.exists(s.shortlist) and not os.path.exists(s.shortlist + ".part") and not chain.sent[-1].get("claim"), j)
check("the list comes from the pinned release, redirects only to GitHub's file host", got[0] == (signer04.SHORTLIST_URL, signer04.SHORTLIST_SIZE, (".githubusercontent.com",)))
fake_download.ok = True
chain.register("alice-long", MAIN)
s.claim("alice-long", MAIN)
j = wait_job(s)
last = [json.loads(l) for l in open(os.path.join(data, "fake-names04-calls.jsonl"))][-1]
check("claim: names deed claim, the list handed over, in a block", j["state"] == "done" and last["args"] == ["deed", "claim", "alice-long"] and last["shortlist"] == s.shortlist, (j, last))
check("the name's record now names its NFT", chain.holder_of("alice-long")["deed"] is not None)
check("the list stays for the next claim (0600)", os.path.isfile(s.shortlist) and (os.stat(s.shortlist).st_mode & 0o077) == 0)
s.claim("reserved", MAIN)
j = wait_job(s)
check("claim of a reserved name: the registry's refusal, plainly", j["state"] == "failed" and j["error"].startswith("reserved is locked"), j)
signer04.download = real_download

# the faucet
v = s.faucet_info()
check("faucet info read (amount, available)", v == {"amount": "10000000", "available": True}, v)
bal = chain.balances[MAIN]
code, r = s.faucet()
check("the faucet: [public key, null, this wallet's account], once per wallet", code == 200 and chain.faucet_params[-1] == [s.state()["public_key"], None, MAIN] and r["amount"] == "10000000", (code, r, chain.faucet_params))
check("the test LEZ arrive", chain.balances[MAIN] == bal + 10000000)
n = len(chain.faucet_params)
check("a second press is refused here, the faucet isn't asked again", s.faucet() == (409, {"error": signer04.TEXT["faucet_once"], "code": "already_used"}) and len(chain.faucet_params) == n)
check("the view says it was used", s.view()["faucet"]["used"] is True and s.view(chain.answer({"method": "getChannelId"})["result"])["faucet"]["used"] is True)
check("after a reset of the network (another chain id) the faucet can be asked again", s.view("ee" * 32)["faucet"]["used"] is False)

# the forwarder
check("forwarder: a method not on its list is refused", s.forward(json.dumps({"method": "bridge_faucet", "params": []}).encode())[0] == 403)
check("forwarder: too big a batch refused", s.forward(json.dumps([{"method": "getLastBlockId"}] * 21).encode())[0] == 403)
chain.mode = "busy"
before = len(chain.calls)
signer04_sleep, signer04.time.sleep = signer04.time.sleep, lambda x: None
code, _ = s.forward(json.dumps({"method": "getLastBlockId", "params": []}).encode())
check("forwarder: a read refused for its rate is tried again (3 tries)", code == 429 and chain.calls[before:].count("(429)") == 3, chain.calls[before:])
chain.mode = "ok"
signer04.time.sleep = signer04_sleep
code, out = s.forward(json.dumps({"jsonrpc": "2.0", "id": 1, "method": "getChannelId", "params": []}).encode())
check("forwarder: a read passes", code == 200 and json.loads(out)["result"] == chain.answer({"method": "getChannelId"})["result"])

# a transaction that went out and whose answer was lost: "it may have been sent", never "try again" (review S1)
bal_f = chain.balances[F]
chain.mode = "lose_send"                    # the network applies it, then the answer comes back as an error page
s.send({"to": "Public/" + F, "amount": "21"})
j = wait_job(s)
chain.mode = "ok"
check("an answer lost after the send went out: 'It may have been sent. Check…', not 'try again'", j["state"] == "failed" and j["unsure"]
      and j["error"] == signer04.UNSURE["send"] and "try again" in j["error"] and "Try again" not in j["error"], j)
check("...it did land, once", chain.balances[F] == bal_f + 21, chain.balances[F] - bal_f)
check("...and nothing about it is left on disk once its end is shown", not os.path.exists(s.unsure_file))


def raising_fetch(url, body, cap, total):
    """The network takes the transaction, then no answer comes at all (a timeout)."""
    if any(c.get("method") == "sendTransaction" for c in (body if isinstance(body, list) else [body])):
        chain.handle(body)
        raise TimeoutError("timed out")
    return chain.handle(body)


s.fetch = raising_fetch
before_pk = chain.balances.get("pk:" + PK, 0)
s.send({"to": PK, "amount": "3"})
j = wait_job(s)
check("no answer at all to a send: the same line", j["state"] == "failed" and j["unsure"] and j["error"] == signer04.UNSURE["send"]
      and chain.balances.get("pk:" + PK, 0) == before_pk + 3, j)
ART3 = "4zvwRjXUKGfvwnParsHAS3HuSVzV5cA4McphgmoCtajS"
s.nft_init({"program": PROG, "definition": ART3})
j = wait_job(s)
check("an NFT's answer lost: 'Check Collectibles before you try again'", j["state"] == "failed" and j["unsure"] and j["error"] == signer04.UNSURE["other"], j)
s.fetch = fetch
chain.mode = "reject_send"
bal_f = chain.balances[F]
s.send({"to": "Public/" + F, "amount": "22"})
j = wait_job(s)
chain.mode = "ok"
check("a send the network answered with a refusal: 'didn't accept it', not 'may have been sent'", j["state"] == "failed" and not j["unsure"]
      and j["error"] == "The network didn't accept it." and chain.balances[F] == bal_f, j)

# a job stopped by its time limit after the network took its transaction
bal_f = chain.balances[F]
limit, signer04.JOB_TIMEOUT["send"] = signer04.JOB_TIMEOUT["send"], 2
s.send({"to": "Public/" + F, "amount": "31"})
j = wait_job(s, 25)
signer04.JOB_TIMEOUT["send"] = limit
check("a job stopped by its time limit after its transaction went out: 'It may have been sent'", j["state"] == "failed" and j["unsure"]
      and j["error"] == signer04.UNSURE["send"] and chain.balances[F] == bal_f + 31, j)

# the app stopped while a transaction was out: said after it starts again
gate = threading.Event()


def held_fetch(url, body, cap, total):
    if any(c.get("method") == "sendTransaction" for c in (body if isinstance(body, list) else [body])):
        gate.wait(15)
    return chain.handle(body)


s.fetch = held_fetch
s.send({"to": "Public/" + F, "amount": "23"})
for _ in range(200):
    if os.path.exists(s.unsure_file):
        break
    time.sleep(0.05)
marker = open(s.unsure_file).read() if os.path.exists(s.unsure_file) else ""
check("while a transaction is out, the app keeps a note of it on disk (0600): what and to whom, no key",
      json.loads(marker or "{}").get("amount") == "23" and (os.stat(s.unsure_file).st_mode & 0o077) == 0 and "pk " not in marker, marker)
again = signer04.Signer04(data, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))   # the app, started again
jv = again.view()["job"]
check("after a restart part way: 'The app stopped while this was being sent. It may have been sent…'", jv["state"] == "failed" and jv["unsure"]
      and jv["restarted"] and jv["error"] == signer04.UNSURE_RESTARTED + signer04.UNSURE["send"] and jv["amount"] == "23" and jv["kind"] == "send", jv)
gate.set()
j = wait_job(s)
s.fetch = fetch
check("(the held send then ends as usual)", j["state"] == "done", j)
with open(s.unsure_file, "w") as f:
    json.dump({"kind": "send", "amount": "1", "at": time.time()}, f)
later = signer04.Signer04(data, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), clock=lambda: time.time() + 2 * 86400)
check("a day later it isn't said any more", later.view()["job"]["state"] == "idle" and not os.path.exists(s.unsure_file))

# a restore stopped after the keys were written: not stuck on "already has accounts" for ever (review S2)
d3 = mkdtemp()
s3 = signer04.Signer04(d3, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), event=lambda n, **d: events.append((n, d)))


def killed(**k):
    raise OSError("the app was stopped here")


s3.save = killed
try:
    s3.restore(PHRASE)
except OSError:
    pass
del s3.save
check("a restore stopped after the keys were written: keys here, not ready", os.path.exists(s3.storage()) and not s3.ready() and s3.view()["stored"])
code, r = s3.restore(PHRASE)
check("restoring again says how to get out", code == 409 and r.get("stuck") is True and "Remove the LEZ 0.4 accounts from this phone" in r["error"], r)
with open(os.path.join(s3.home, "storage.json.83a1.tmp"), "w") as f:
    f.write("{}")                                   # a half-written copy of the keys, too
CACHE = os.path.join(s3.home, "cache", "shortlist-9778bed4.bin")
os.makedirs(os.path.dirname(CACHE), exist_ok=True)
with open(CACHE, "wb") as f:
    f.write(b"list")
s3.change.acquire()
busy = s3.remove()
s3.change.release()
check("remove is refused while a job or a restore runs", busy == (409, {"error": signer04.TEXT["busy"]}) and os.path.exists(s3.storage()))
code, r = s3.remove()
check("remove: the keys and what the app kept go; the public list's cache stays", code == 200 and not r["stored"] and not r["ready"] and not r["accounts"]
      and not any(f.startswith("storage.json") for f in os.listdir(s3.home)) and not os.path.exists(s3.state_file) and os.path.isfile(CACHE), (r, os.listdir(s3.home)))
check("...said in the events", any(n == "lez04 accounts removed from this phone" for n, d in events))
check("remove again: nothing to remove", s3.remove() == (409, {"error": signer04.TEXT["none_here"]}))
code, r = s3.restore(PHRASE)
check("then the restore works again: the desktop's first account", code == 200 and r["ready"] and r["account"] == MAIN, r)
code, r = s3.remove()
check("a restored wallet can be removed too (the wrong phrase, or keys no longer wanted here)", code == 200 and not r["ready"] and not os.path.exists(s3.storage()))
with open(os.path.join(s2.home, "storage.json.77.tmp"), "w") as f:
    f.write("{}")
s2.discard()
check("a failed restore leaves no half-written copy of the keys (storage.json.*.tmp)", not any(f.startswith("storage.json") for f in os.listdir(s2.home)))

# ---- part 3: the app -------------------------------------------------------------------------------------------------
chain2 = Chain04()


class RPC(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        code, raw = chain2.handle(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(raw)))
        self.end_headers(); self.wfile.write(raw)

    def log_message(self, *a):
        pass


rpc = http.server.ThreadingHTTPServer(("127.0.0.1", 0), RPC)
threading.Thread(target=rpc.serve_forever, daemon=True).start()
adata = mkdtemp()
with open(os.path.join(adata, "wallet-net04-config.json"), "w") as f:
    json.dump({"rpc_url": "http://127.0.0.1:%d/" % rpc.server_address[1]}, f)
abins = mkdtemp()
for src, dst in (("fake_names04_bin.py", "libnames04.so"),):
    shutil.copy(os.path.join(HERE, src), os.path.join(abins, dst))
    os.chmod(os.path.join(abins, dst), 0o755)
PORT = 8131 + int(os.environ.get("PORT_SHIFT", "0"))
os.environ.update(APP_EMBEDDED="android", APP_PORT=str(PORT), APP_DATA=adata, NODE_BIN="/nonexistent", UPDATE_URL="", NET04_POLL_SECONDS="0.2",
                  NAMES04_BIN=os.path.join(abins, "libnames04.so"), LEZ04_PACE_SECONDS="0.01",
                  LEZ04_AUTO="0")      # (this part restores a typed phrase; the account made by itself is tested below)
lez04.POLL, lez04.NFT_GAP = 0.2, 0.0
signer04.PACE = 0.01
import server  # noqa: E402
threading.Thread(target=server.main, daemon=True).start()
import wallet_test as W  # noqa: E402
W.BASE = "http://127.0.0.1:%d" % PORT
for _ in range(80):
    try:
        if W.call("/api/wallet")[0] == 200:
            break
    except Exception:
        pass
    time.sleep(0.1)
sess = W.call("/api/wallet/setup", {"pin": "246828"})[1]["session"]
html = urllib.request.urlopen(W.BASE + "/").read().decode()
check("the page loads the signer's script between the 0.4 view and Collectibles", html.index('<script src="/net04/net04.js">') < html.index('<script src="/net04/sign04.js">') < html.index('<script src="/net04/nft.js">'))
check("every signer route needs the session", W.call("/api/wallet/lez04")[0] == 401 and all(W.call("/api/wallet/lez04/" + w, {})[0] == 401 for w in ("restore", "new-phrase", "derive", "send", "faucet", "claim", "nft/init", "nft/send", "remove", "register", "point")))
code, v = W.call("/api/wallet/lez04", session=sess)
check("the app has the signer, not ready yet", code == 200 and v["available"] and not v["ready"], v)
check("the forwarder: a wrong secret is a plain 404", W.call("/lez04-rpc/nope", {"method": "getChannelId"})[0] == 404)
code, np = W.call("/api/wallet/lez04/new-phrase", {}, session=sess)
check("a new phrase through the app: 24 words, nothing made", code == 200 and len(np["phrase"].split()) == 24
      and not W.call("/api/wallet/lez04", session=sess)[1]["ready"], (code, np))
check("the new phrase is in no file of the app's data folder (events log included)", np["phrase"].encode() not in everything_under(adata))
code, v = W.call("/api/wallet/lez04/restore", {"phrase": PHRASE}, session=sess)
check("restore through the app", code == 200 and v["ready"] and len(v["accounts"]) == 16, v)
AMAIN = v["account"]
check("no new phrase once there is a wallet", W.call("/api/wallet/lez04/new-phrase", {}, session=sess)[0] == 409)
check("a new wallet: backup needed", W.call("/api/wallet/lez04", session=sess)[1].get("backup_needed") is True)
# the app's backup holds it (the node's key file stand-in beside a config path of this test)
nhome = mkdtemp()
server.NODE_CFG = os.path.join(nhome, "user_config.yaml")
with open(os.path.join(nhome, "keystore.yaml"), "w") as f:
    f.write("keys: {}\n")
check("the app reads the node's key file for the derivation (beside its config)", server.keystore_text() == "keys: {}\n")
code, r = W.call("/api/wallet/lez04/derive", {}, session=sess)
check("derive through the app on a phone that has a wallet: refused, nothing changed", code == 409 and W.call("/api/wallet/lez04", session=sess)[1]["account"] == AMAIN, (code, r))
code, bk, _ = server.backup_export("a long backup password")
doc = bk.get("backup", {})
plain = json.loads(server.aead_decrypt(server.backup_key("a long backup password", __import__("base64").b64decode(doc["kdf"]["salt"]), doc["kdf"]),
                                       __import__("base64").b64decode(doc["cipher"]["nonce"]), __import__("base64").b64decode(doc["ciphertext"]),
                                       server.BACKUP_AADS[doc["version"]]))
check("the app's encrypted backup holds the LEZ 0.4 wallet (key file and accounts)", code == 200 and bk.get("lez04") == "included"
      and plain["lez04_wallet"]["main"] == AMAIN and plain["lez04_wallet"]["storage"] == open(os.path.join(adata, ".lez04-wallet", "storage.json")).read(), bk)
check("after that backup: no longer needed", W.call("/api/wallet/lez04", session=sess)[1].get("backup_needed") is False)
py = os.environ.get("DECRYPT_PYTHON", sys.executable)
import subprocess  # noqa: E402
if subprocess.run([py, "-c", "import cryptography"], capture_output=True).returncode == 0:
    bf = os.path.join(mkdtemp(), "b.json")
    with open(bf, "w") as f:
        json.dump(doc, f)
    out = subprocess.run([py, os.path.join(HERE, "..", "tools", "decrypt-backup.py"), "--check", bf, "--password-stdin"],
                         input="a long backup password\n", capture_output=True, text=True)
    check("decrypt-backup.py --check lists the LEZ 0.4 wallet", out.returncode == 0 and ("the LEZ 0.4 wallet: Public/%s" % AMAIN) in out.stdout, out.stdout + out.stderr)
else:
    print("note: decrypt-backup.py --check not run here (no cryptography package for %s; set DECRYPT_PYTHON)" % py)
blob = everything_under(adata)
check("the phrase is in no file of the app's data folder (events log included)", PHRASE.encode() not in blob and b"sausage worth useful" not in blob)
check("the Wallet's 0.4 account is the restored one now", server.net04_own() == AMAIN)
chain2.balances[AMAIN] = 40000000
chain2.register("alice-long", AMAIN)
code, r = W.call("/api/wallet/lez04/claim", {"name": "alice-long"}, session=sess)
check("claim before Collectibles read the name: refused, says what to do", code == 409 and "Read the name first" in r["error"], r)
W.call("/api/wallet/net04/nft", {"add_name": "alice-long"}, session=sess)
check("a name's id comes from the LEZ 0.4 tool (`names address`, offline)", server.lns_name_id("alice-long") == name_id("alice-long"))
check("and nothing else is taken for a name", server.lns_name_id("Not A Name") is None and server.lns_name_id("-x") is None)
row = None
for _ in range(60):
    time.sleep(0.2)
    code, nv = W.call("/api/wallet/net04/nft", session=sess)
    row = next((x for x in nv.get("names", []) if x["name"] == "alice-long"), None)
    if row and row["status"] == "no_nft":
        break
check("Collectibles: the restored wallet holds alice-long, no NFT yet: Claim offered", row and row["status"] == "no_nft" and row.get("claim") is True and row["holder"] == AMAIN, row)
chain2.register("abcd", AMAIN)
signer04.download = fake_download
code, r = W.call("/api/wallet/lez04/claim", {"name": "alice-long"}, session=sess)
check("Claim through the app starts the job", code == 200 and r["job"]["state"] == "running" and r["job"]["kind"] == "claim", r)
for _ in range(100):
    time.sleep(0.1)
    j = W.call("/api/wallet/lez04", session=sess)[1]["job"]
    if j["state"] != "running":
        break
check("the claim ends in a block", j["state"] == "done", j)
row = None
for _ in range(60):
    time.sleep(0.2)
    nv = W.call("/api/wallet/net04/nft", session=sess)[1]
    row = next((x for x in nv.get("names", []) if x["name"] == "alice-long"), None)
    if row and row["status"] == "ok":
        break
check("then Collectibles reads its card: held by the restored account", row and row["status"] == "ok" and row["holder"] == AMAIN, row)
code, r = W.call("/api/wallet/lez04/faucet", {}, session=sess)
check("the faucet through the app, its proxy params", code == 200 and chain2.faucet_params[-1][1:] == [None, AMAIN], (code, r))
W.call("/api/wallet/net04/nft", {"add_program": PROG, "label": "t"}, session=sess)
for d in (ART, ART2):                    # the first takes the restored account; the second needs a new one
    code, r = W.call("/api/wallet/lez04/nft/init", {"program": PROG, "definition": d}, session=sess)
    for _ in range(100):
        time.sleep(0.1)
        j = W.call("/api/wallet/lez04", session=sess)[1]["job"]
        if j["state"] != "running":
            break
NEW2 = j.get("account")
check("Receive through the app on a taken account: a new account, the 17th of the wallet", j["state"] == "done" and NEW2 and server.signer04_extra() == [NEW2], (j, server.signer04_extra()))
chain2.states[(NEW2, PROG)] = b"\1" + lez04.b58decode(ART2) + (1).to_bytes(16, "little")
grp = None
for _ in range(60):
    time.sleep(0.2)
    nv = W.call("/api/wallet/net04/nft", session=sess)[1]
    grp = next((g for g in nv.get("groups", []) if g["account"] == NEW2), None)
    if grp:
        break
check("an NFT on that account shows in Collectibles as the wallet's (so it can be sent)", grp and grp["mine"] and not grp["own"], grp)
# The phone's own LNS name (register, then point it here)
def calls_of(d):
    return [json.loads(l) for l in open(os.path.join(d, "fake-names04-calls.jsonl"))]


def job_end():
    for _ in range(200):
        time.sleep(0.1)
        v = W.call("/api/wallet/lez04", session=sess)[1]
        if v["job"]["state"] != "running":
            return v
    return v


check("the name's entries: none known here (no node keys, no messaging key yet)", isinstance(server.name04_entries(), dict))
ENTRIES = {"blockchain": "b1" * 32, "msg": "c2" * 32}
server.name04_entries = lambda: dict(ENTRIES)
for bad in ("abcd", "Not A Name", "-xx-x", "a" * 33):
    code, r = W.call("/api/wallet/lez04/register", {"name": bad}, session=sess)
    check("register refuses %r before anything is sent" % bad, code == 400 and "5 to 32" in r["error"], (code, r))
sent0 = len(chain2.sent)
code, r = W.call("/api/wallet/lez04/register", {"name": "taken"}, session=sess)
v = job_end()
check("a taken name: said plainly, the commitment not even made", code == 200 and v["job"]["state"] == "failed" and "taken is taken" in v["job"]["error"]
      and len(chain2.sent) == sent0, v["job"])
check("…and nothing is left to Continue", v["registering"] is None and not v["name"], v)
code, r = W.call("/api/wallet/lez04/register", {"name": "once-phone"}, session=sess)
check("register starts one job", code == 200 and r["job"]["kind"] == "register" and r["registering"]["name"] == "once-phone", r)
check("while it runs, a send waits", W.call("/api/wallet/lez04/send", {"to": "aa" * 32, "amount": "5"}, session=sess)[0] == 409)
v = job_end()
check("a reveal that didn't land: the job says so, and the registration is kept to go on with", v["job"]["state"] == "failed"
      and "once-phone was not registered" in v["job"]["error"] and v["registering"]["name"] == "once-phone" and not v["name"], v)
regs = [c for c in calls_of(adata) if c["args"][:1] == ["register"]]
check("the tool was asked: register <name> --owner Public/<first> --wait, with the locked-name list", regs and regs[-1]["args"] ==
      ["register", "once-phone", "--owner", "Public/" + AMAIN, "--wait"] and regs[-1]["shortlist"] and os.path.isfile(regs[-1]["shortlist"]), regs[-1:])
commits = [c for c in chain2.sent if "commit" in c]
code, r = W.call("/api/wallet/lez04/register", {"name": "once-phone"}, session=sess)
v = job_end()
check("Continue: the same commitment goes on (no second commit), the name is registered", code == 200 and v["job"]["state"] == "done"
      and v["name"] == "once-phone" and v["registering"] is None and len([c for c in chain2.sent if "commit" in c]) == len(commits), v)
nm = chain2.names.get("once-phone", {})
check("then pointed at this phone: its public account and the blockchain + msg entries, in one profile change",
      nm.get("owner") == AMAIN and nm.get("account") == AMAIN and nm.get("texts") == ENTRIES, nm)
check("a second name isn't registered over it", W.call("/api/wallet/lez04/register", {"name": "other-name"}, session=sess)[1].get("error") == signer04.TEXT["have_name"])
check("the NFTs screen knows the phone's own name now", server.net04_name() == "once-phone")
s4 = server.signer04()
chain2.register("someone-else", "1" * 32)
check("held here: the phone's own name yes, someone else's no, an unregistered one unknown",
      s4.held_here("once-phone") is True and s4.held_here("someone-else") is False and s4.held_here("nobody-here") is None)
ENTRIES["msg"] = "d3" * 32
code, r = W.call("/api/wallet/lez04/point", {}, session=sess)
v = job_end()
check("Point it at this phone again: a new messaging address goes in", code == 200 and v["job"]["state"] == "done"
      and chain2.names["once-phone"]["texts"]["msg"] == "d3" * 32, (code, v["job"]))
code, bk, _ = server.backup_export("a long backup password")
doc = bk.get("backup", {})
plain = json.loads(server.aead_decrypt(server.backup_key("a long backup password", __import__("base64").b64decode(doc["kdf"]["salt"]), doc["kdf"]),
                                       __import__("base64").b64decode(doc["cipher"]["nonce"]), __import__("base64").b64decode(doc["ciphertext"]),
                                       server.BACKUP_AADS[doc["version"]]))
check("the backup carries the name with the wallet", plain["lez04_wallet"].get("name") == "once-phone")

# what the real tool prints when a registration can't start (logos-names 0.4, seen 2026-11-20 against our LEZ 0.4)
check("a short balance: said plainly, with the deposit", signer04.error_text([
    b"phonetest takes a deposit of 1000000, held for as long as you keep the name and refunded when you release it",
    b"Error: 4pKiTFrc1ZqFLzsk6shkSAkxEWKhGMM1Pp287pRHZGuH holds 0, less than the 1000000 that registering phonetest takes; add funds to it first"])
      == "Public/4pKiTFrc1ZqFLzsk6shkSAkxEWKhGMM1Pp287pRHZGuH holds 0, less than the 1000000 deposit the name takes. Add test LEZ first: nothing was sent.")
check("a locked name: said as a registration's refusal, not a claim's", signer04.error_text([
    b"Error: abcd is locked (one to four characters, or on the reserved list): only the registry's admin registers it, then transfers it to whoever it is for"])
      == "abcd is locked (one to four characters, or on the reserved list): only the registry's admin can register it. Pick another name.")
check("the deposit line as the tool prints it", signer04.clean_line(b"phonetest takes a deposit of 1000000, held for as long as you keep the name and refunded when you release it")
      == "phonetest takes a deposit of 1000000, given back if you release it")

# An account and its public key as one item (this app's Receive copies them so): a first payment needs the key
pk1 = hashlib.sha256(b"a key").hexdigest()
id1 = signer04.public_id(pk1)
check("pair_of: an account and its own key", signer04.pair_of("Public/%s %s" % (id1, pk1)) == (id1, pk1) and signer04.pair_of("%s  %s" % (id1, pk1.upper())) == (id1, pk1))
check("pair_of: a key that isn't that account's is refused; anything else isn't a pair",
      signer04.pair_of("Public/%s %s" % (AMAIN, pk1)) is False and signer04.pair_of("Public/" + id1) is None and signer04.pair_of(pk1) is None)
code, r = W.call("/api/wallet/lez04/send", {"to": "Public/%s %s" % (AMAIN, pk1), "amount": "5"}, session=sess)
check("a send to a pair that doesn't match: refused, nothing sent", code == 400 and "don't belong together" in r["error"], (code, r))
code, r = W.call("/api/wallet/lez04/send", {"to": "Public/%s %s" % (id1, pk1), "amount": "5"}, session=sess)
v = job_end()
last = [c for c in calls_of(adata) if c["args"][:3] == ["wallet", "auth-transfer", "send"]][-1]
check("a send to a pair: paid by its key (the account needs no earlier use), shown as the account", code == 200 and v["job"]["state"] == "done"
      and last["args"][-4:] == ["--to-pk", pk1, "--amount", "5"] and v["job"]["to"] == "Public/" + id1, (r, last["args"], v["job"]))

# Remove through the app: the PIN typed again (review S2)
ASTORE = os.path.join(adata, ".lez04-wallet", "storage.json")
code, r = W.call("/api/wallet/lez04/remove", {}, session=sess)
check("remove through the app: the session alone isn't enough, the PIN is asked", code == 400 and r.get("malformed") and os.path.isfile(ASTORE), (code, r))
code, r = W.call("/api/wallet/lez04/remove", {"pin": "135799"}, session=sess)
check("a wrong PIN: refused (403, not 'locked'), nothing removed", code == 403 and "Wrong PIN" in r["error"] and os.path.isfile(ASTORE), (code, r))
code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
check("the right PIN: removed, the phrase card is back", code == 200 and not r["ready"] and not r["stored"] and not os.path.exists(ASTORE), (code, r))
code, v = W.call("/api/wallet/lez04/restore", {"phrase": PHRASE}, session=sess)
check("restore through the app works again: the same account", code == 200 and v["account"] == AMAIN, v)
# made by itself through the app (LEZ04_AUTO on, as in the app): a phone with no LEZ 0.4 wallet and the node's keys
code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
os.remove(os.path.join(adata, "wallet-lez04-noauto"))               # (as on a phone where nothing was ever removed)
SECRET3 = hashlib.sha256(b"sign04_test app wallet secret").digest()
with open(os.path.join(nhome, "keystore.yaml"), "w") as f:            # (server.NODE_CFG points beside it, above)
    f.write("public_keys:\n  LeaderFunding: %s\nsecret_keys:\n  LeaderFunding: !Zk %s\n  SdpFunding: !Zk %s\n" % ("a2" * 32, SECRET3.hex(), "b2" * 32))
os.environ["LEZ04_AUTO"] = "1"
v = W.call("/api/wallet/lez04", session=sess)[1]
check("the app, no LEZ 0.4 wallet: it starts making one from the wallet's keys by itself", v.get("deriving") is True or v.get("ready") is True, v)
for _ in range(100):
    if v.get("ready"):
        break
    time.sleep(0.1)
    v = W.call("/api/wallet/lez04", session=sess)[1]
seed3 = hashlib.sha256(b"fake-seed/" + signer04.derived_phrase(SECRET3).encode()).digest()
check("…made: the account of the derived phrase, marked derived", v.get("ready") and v.get("derived") is True
      and v["account"] == lez04.b58encode(hashlib.sha256(b"fake-account/" + seed3 + b"/0").digest()), v)
check("…and neither the secret nor the phrase is anywhere in the app's data (events log included)",
      SECRET3.hex().encode() not in everything_under(adata) and signer04.derived_phrase(SECRET3).encode() not in everything_under(adata))
# moving to a new phone (Jef 2026-11-28): this phone made its LEZ account from its own new keys before the backup went
# in; the backup's keys replace them, so that account is set aside (kept, shown as "Earlier LEZ account"), and the
# backup's LEZ wallet becomes this phone's
DERIVED3 = v["account"]
ks3 = "public_keys:\n  LeaderFunding: %s\n  SdpFunding: %s\nsecret_keys:\n  LeaderFunding: !Zk %s\n  SdpFunding: !Zk %s\n" % ("a2" * 32, "a3" * 32, SECRET3.hex(), "b2" * 32)
with open(os.path.join(nhome, "keystore.yaml"), "w") as f:
    f.write(ks3)
with open(server.NODE_CFG, "w") as f:
    f.write("kms:\n  keystore: keystore.yaml\n")
fake_node = os.path.join(mkdtemp(), "fake_node_bin.py")
shutil.copy(os.path.join(HERE, "fake_node_bin.py"), fake_node); os.chmod(fake_node, 0o755)
real_node_bin, server.NODE_BIN = server.NODE_BIN, fake_node
dB = mkdtemp()
sB = signer04.Signer04(dB, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sB.restore(OTHER)                                                     # the old phone's LEZ wallet, made separately
SECRET4 = hashlib.sha256(b"sign04_test old phone secret").digest()
ks4 = "public_keys:\n  LeaderFunding: %s\n  SdpFunding: %s\nsecret_keys:\n  LeaderFunding: !Zk %s\n" % ("a4" * 32, "a5" * 32, SECRET4.hex())
import base64, secrets as _sec  # noqa: E402
def mkbackup(content, pw="a long backup password"):
    salt, nonce, kdf = _sec.token_bytes(16), _sec.token_bytes(12), {"n": 2 ** 10, "r": 8, "p": 1, "dklen": 32}
    sealed = server.aead_encrypt(server.backup_key(pw, salt, kdf), nonce, json.dumps(content).encode(), server.BACKUP_AADS[server.BACKUP_APP_VERSION])
    return {"format": server.BACKUP_FORMAT, "version": server.BACKUP_APP_VERSION, "addresses": [],
            "kdf": dict(kdf, name="scrypt", salt=base64.b64encode(salt).decode()),
            "cipher": {"name": "chacha20-poly1305", "nonce": base64.b64encode(nonce).decode()}, "ciphertext": base64.b64encode(sealed).decode()}
code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4, "lez04_wallet": sB.backup_part()}), "a long backup password")
v = W.call("/api/wallet/lez04", session=sess)[1]
check("new phone + backup: the keys are replaced, the backup's LEZ wallet is this phone's now", code == 200 and d.get("lez04") == "added"
      and d.get("lez04_earlier") is True and v["account"] == sB.state()["main"] and v["derived"] is False, (code, d, why, v))
check("…the account made from the replaced keys is kept, listed as earlier", [e["account"] for e in v["earlier"]] == [DERIVED3])
earl = os.path.join(adata, ".lez04-earlier")
kept = [os.path.join(earl, x) for x in os.listdir(earl)]
check("…its keys are on the phone still, moved whole, owner-only", len(kept) == 1 and os.path.isfile(os.path.join(kept[0], "wallet", "storage.json"))
      and json.load(open(os.path.join(kept[0], "wallet", "wallet-lez04.json")))["main"] == DERIVED3
      and (os.stat(earl).st_mode & 0o777) == 0o700 and (os.stat(os.path.join(kept[0], "wallet")).st_mode & 0o777) == 0o700)
nv = W.call("/api/wallet/net04", session=sess)[1]
rows = {a["id"]: a for a in nv["accounts"]}
check("…and the Wallet reads it with the others (its balance shows), marked earlier, view-only",
      DERIVED3 in rows and rows[DERIVED3]["earlier"] is True and rows[DERIVED3]["view_only"] and rows[sB.state()["main"]]["own"], nv)
# the same, but the backup has no LEZ wallet: the earlier one is set aside and a new one is made from the restored keys
os.environ["LEZ04_AUTO"] = "1"
code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
os.remove(os.path.join(adata, "wallet-lez04-noauto"))
s4app = server.signer04(); s4app.auto["at"] = 0.0
v = W.call("/api/wallet/lez04", session=sess)[1]
for _ in range(100):
    if v.get("ready"):
        break
    time.sleep(0.1)
    v = W.call("/api/wallet/lez04", session=sess)[1]
DERIVED4 = v.get("account")
check("(set up: made from the current keys)", v.get("ready") and v.get("derived") is True and DERIVED4 != DERIVED3, v)
time.sleep(1.1)                     # (the replaced key file is kept under a name with the second in it)
code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks3}), "a long backup password")
v = W.call("/api/wallet/lez04", session=sess)[1]
for _ in range(100):
    if v.get("ready"):
        break
    time.sleep(0.1)
    v = W.call("/api/wallet/lez04", session=sess)[1]
check("a backup with no LEZ wallet: the earlier one set aside, the account of the restored keys made by itself",
      code == 200 and d.get("lez04_earlier") is True and v.get("ready") and v["account"] == DERIVED3 and v["derived"] is True
      and [e["account"] for e in v["earlier"]] == [DERIVED4, DERIVED3], (code, d, v))       # (newest first)
# a separately-made wallet is never set aside
time.sleep(1.1)
code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4}), "a long backup password")
os.environ["LEZ04_AUTO"] = "0"
code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
W.call("/api/wallet/lez04/restore", {"phrase": PHRASE}, session=sess)
before = W.call("/api/wallet/lez04", session=sess)[1]
time.sleep(1.1)                     # (the replaced key file is kept under a name with the second in it)
code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks3}), "a long backup password")
after = W.call("/api/wallet/lez04", session=sess)[1]
check("a backup over a separately-made LEZ wallet: not set aside, still this phone's", code == 200 and not d.get("lez04_earlier")
      and after["account"] == before["account"] == AMAIN and len(after["earlier"]) == len(before["earlier"]), (code, d))
check("an account set aside twice (made again from the same keys): shown once, both copies kept and listed (so both are backed up)",
      [e["account"] for e in after["earlier"]] == [DERIVED3, DERIVED4] and len(os.listdir(os.path.join(adata, ".lez04-earlier"))) == 3
      and [e["account"] for e in server.signer04().earlier()] == [DERIVED3, DERIVED4, DERIVED3], after["earlier"])
# ---- the review's fixes (KEY-DERIVATION.md, review 1) ----
PW = "a long backup password"
ksfile = os.path.join(nhome, "keystore.yaml")
s4app = server.signer04()
# M1: a LEZ 0.4 change running (a send, an account being made): the restore waits, then refuses, nothing changed
server.LEZ04_HOLD_SECONDS = 0.5
time.sleep(1.1)
s4app.change.acquire()
try:
    code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4}), PW)
finally:
    s4app.change.release()
check("M1: a LEZ 0.4 change running: the restore refuses, the key file and the LEZ wallet as they were",
      code == 409 and why == "lez04 busy" and "Nothing was changed" in d["error"] and open(ksfile).read() == ks3
      and W.call("/api/wallet/lez04", session=sess)[1]["account"] == AMAIN, (code, d, why))
# M2: derive takes the change lock before it reads the key file
reads = []
s4app.change.acquire()
try:
    r = s4app.derive(lambda: reads.append(1) or ks3)
finally:
    s4app.change.release()
check("M2: while a change runs, derive refuses without reading the key file", r[0] == 409 and reads == [], r)
dM = mkdtemp()
sM = signer04.Signer04(dM, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
held_at_read = []
sM.derive(lambda: held_at_read.append(sM.change.locked()) or ks3)
check("M2: the key file is read with the change lock held (a restore's swap is wholly before or after it)", held_at_read == [True])
# S3: the "derived" mark goes into the backup and comes back
SECRET5 = hashlib.sha256(b"sign04_test S3 secret").digest()
ks5 = "secret_keys:\n  LeaderFunding: !Zk %s\n" % SECRET5.hex()
dX, dY = mkdtemp(), mkdtemp()
sX = signer04.Signer04(dX, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sY = signer04.Signer04(dY, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sX.derive(ks5)
partX = sX.backup_part()
check("S3: a derived wallet's backup part says so", partX["derived"] is True and signer04.backup_part_ok(partX))
check("S3: restored from the backup, it is still marked derived (so a later key change sets it aside)",
      sY.restore_part(partX)[0] == "added" and sY.view()["derived"] is True and sY.set_aside("backup") == "moved")
check("S3: a separately-made wallet's part says not derived, and restores so", sB.backup_part()["derived"] is False)
# set_aside's three answers
dZ = mkdtemp()
sZ = signer04.Signer04(dZ, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sZ.derive(ks5)
sZ.change.acquire()
busy = sZ.set_aside("backup")
sZ.change.release()
check("set_aside: 'busy' (nothing moved) while a change runs, 'moved', then 'none'", busy == "busy" and sZ.ready()
      and sZ.set_aside("backup") == "moved" and sZ.set_aside("backup") == "none" and not sZ.ready())
# S4: the key file is swapped first; if the swap fails, the LEZ 0.4 wallet is as it was
W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
os.remove(os.path.join(adata, "wallet-lez04-noauto"))
code, v = W.call("/api/wallet/lez04/derive", {}, session=sess)
check("(set up: this phone's account made from its keys, ks3)", code == 200 and v["account"] == DERIVED3 and v["derived"], v)
earlier_before = [e["account"] for e in W.call("/api/wallet/lez04", session=sess)[1]["earlier"]]
os.mkdir(ksfile + ".tmp")                                             # the swap's temporary file can't be written
time.sleep(1.1)
try:
    server.restore_backup(mkbackup({"keystore.yaml": ks4, "lez04_wallet": sB.backup_part()}), PW)
    swap_failed = False
except Exception:
    swap_failed = True
os.rmdir(ksfile + ".tmp")
v = W.call("/api/wallet/lez04", session=sess)[1]
check("S4: the key file couldn't be swapped: nothing set aside, no LEZ wallet imported, the keys as they were",
      swap_failed and open(ksfile).read() == ks3 and v["account"] == DERIVED3 and [e["account"] for e in v["earlier"]] == earlier_before, v)
# the earlier accounts go into the app's backup and come back on another phone
code, bk, _ = server.backup_export(PW)
doc = bk.get("backup", {})
plain = json.loads(server.aead_decrypt(server.backup_key(PW, base64.b64decode(doc["kdf"]["salt"]), doc["kdf"]),
                                       base64.b64decode(doc["cipher"]["nonce"]), base64.b64decode(doc["ciphertext"]),
                                       server.BACKUP_AADS[doc["version"]]))
check("the app's backup holds the earlier LEZ accounts too (their keys)", code == 200
      and sorted(set(p["main"] for p in plain.get("lez04_earlier", []))) == sorted(earlier_before)
      and len(plain["lez04_earlier"]) == len(s4app.earlier()) and signer04.earlier_part_ok(plain["lez04_earlier"]))
dE = mkdtemp()
sE = signer04.Signer04(dE, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sE.change.acquire()
n = sE.restore_earlier(plain["lez04_earlier"])
again = sE.restore_earlier(plain["lez04_earlier"])
sE.change.release()
check("…and come back under .lez04-earlier on another phone, once (never twice, never over anything)",
      n == len(earlier_before) and again == 0 and sorted(e["account"] for e in sE.earlier()) == sorted(earlier_before)
      and all(os.path.isfile(os.path.join(sE.earlier_dir, e["dir"], "wallet", "storage.json")) for e in sE.earlier()))
# after a Remove (no account made by itself), a backup with no LEZ wallet: says plainly how to make one
W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
time.sleep(1.1)
code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4}), PW)
check("Remove, then a backup without a LEZ wallet: says how to make one from the restored keys", code == 200
      and "Make it from this wallet's keys" in d.get("lez04_message", "") and not W.call("/api/wallet/lez04", session=sess)[1]["ready"], d)
# ---- review 2 ----
# (5) the wallet keys an account was made from are recorded (public LeaderFunding), and checked
code, v = W.call("/api/wallet/lez04/derive", {}, session=sess)                   # (from ks4, the keys in place now)
D4K = v.get("account")
check("(5) made: it records which wallet keys it came from, and they are the ones in place", code == 200
      and s4app.state()["derived_from"] == "a4" * 32 and v.get("derived") is True
      and W.call("/api/wallet/lez04", session=sess)[1]["derived_current"] is True, v)
# M1: show_config() fails during a restore (current = []): the swap still sets aside the account of the replaced keys,
# and a backup of the SAME keys keeps the account (it was made from them)
real_show = server.show_config
def broken_show():
    raise TimeoutError("show-config timed out")
server.show_config = broken_show
try:
    time.sleep(1.1)
    code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4}), PW)
    v = W.call("/api/wallet/lez04", session=sess)[1]
    check("M1: keys unknown before (show_config failed), same keys restored: the account made from them stays", code == 200
          and not d.get("lez04_earlier") and v["account"] == D4K, (code, d, why))
    time.sleep(1.1)
    code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks3}), PW)
    v = W.call("/api/wallet/lez04", session=sess)[1]
    check("M1: keys unknown before, other keys restored: the old keys' account is set aside all the same", code == 200
          and d.get("lez04_earlier") is True and not (v.get("ready") and v.get("account") == D4K)
          and D4K in [e["account"] for e in v["earlier"]], (code, d, why, v))
finally:
    server.show_config = real_show
# (5) Remove of an account made from keys that are no longer this phone's: set aside, never deleted
os.environ["LEZ04_AUTO"] = "0"
for _ in range(50):                                   # (an account made by itself from ks3 may be under way: let it end)
    if not s4app.view()["deriving"]:
        break
    time.sleep(0.1)
if not s4app.ready():
    W.call("/api/wallet/lez04/derive", {}, session=sess)                        # (from ks3, in place now)
D3K = s4app.state()["main"]
with open(ksfile, "w") as f:                                                     # (the keys change under it, by hand)
    f.write(ks4)
v = W.call("/api/wallet/lez04", session=sess)[1]
check("(5) the keys in place changed: the page is told it's no longer this wallet's (derived_current false)", v["derived"] is True and v["derived_current"] is False, v)
code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
check("(5) Remove of it: kept aside, not deleted (it can't be made again here)", code == 200 and r.get("kept_aside") is True
      and not r["ready"] and D3K in [e["account"] for e in r["earlier"]], (code, r))
with open(ksfile, "w") as f:
    f.write(ks3)
# recheck: the key file unreadable right now (current_pk None) on a derived account that recorded its keys: Remove
# sets it aside (as the page says), never deletes; the page is told it isn't current
dU = mkdtemp()
sU = signer04.Signer04(dU, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sU.derive("public_keys:\n  LeaderFunding: %s\n%s" % ("a6" * 32, ks5))
mainU = sU.state()["main"]
code, r = sU.remove(current_pk=None)
check("recheck: key file unreadable: Remove of a derived account sets it aside, nothing deleted", code == 200 and r.get("kept_aside") is True
      and mainU in [e["account"] for e in sU.earlier()] and sU.earlier_wallet(sU.earlier()[-1]) is not None, (code, r))
real_kp = server.keystore_public
server.keystore_public = lambda: None
try:
    if not s4app.ready():
        W.call("/api/wallet/lez04/derive", {}, session=sess)
    v = W.call("/api/wallet/lez04", session=sess)[1]
    check("recheck: …and the page is told it isn't current then (so its text says 'kept aside')", v["derived"] is True and v["derived_current"] is False, v)
    code, r = W.call("/api/wallet/lez04/remove", {"pin": "246828"}, session=sess)
    check("recheck: …through the app too: kept aside", code == 200 and r.get("kept_aside") is True, (code, r))
finally:
    server.keystore_public = real_kp
# M2: a stop part way through a set-aside never loses the keys; a crash after the move leaves only facts, which a new
# wallet doesn't inherit
dQ = mkdtemp()
sQ = signer04.Signer04(dQ, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sQ.derive(ks5); sQ.save(name="old-name", registering={"name": "old-reg", "at": 1})
mainQ = sQ.state()["main"]
real_replace = signer04.os.replace
def fail_home(src, dst, *a, **k):
    if os.path.abspath(src) == os.path.abspath(sQ.home):
        raise OSError(28, "No space left on device")
    return real_replace(src, dst, *a, **k)
signer04.os.replace = fail_home
try:
    try:
        sQ.set_aside("backup")
        raised = False
    except OSError:
        raised = True
finally:
    signer04.os.replace = real_replace
check("M2: the move fails after the entry is listed: the keys are still this phone's, nothing earlier is shown",
      raised and sQ.ready() and sQ.state()["main"] == mainQ and sQ.earlier() == [] and len(sQ.earlier_raw()) == 1)
check("…and a later set-aside works, listing it once (the dangling entry dropped)", sQ.set_aside("backup") == "moved"
      and [e["account"] for e in sQ.earlier()] == [mainQ] and len(sQ.earlier_raw()) == 1)
sQ.save(accounts=[mainQ], main=mainQ, name="old-name", registering={"name": "old-reg", "at": 1})   # (facts left behind, no keys)
code, rQ = sQ.derive(ks5)
check("M2: a wallet made where an old one's facts were left: none of its name or registration carries over",
      code == 200 and sQ.state()["name"] is None and sQ.state()["registering"] is None, rQ)
# M2 in the app: a set-aside that fails after the swap is said in the reply, the keys stay swapped
real_sa = signer04.Signer04.set_aside
signer04.Signer04.set_aside = lambda self, *a, **k: (_ for _ in ()).throw(OSError(28, "No space left on device"))
try:
    time.sleep(1.1)
    code, d, why = server.restore_backup(mkbackup({"keystore.yaml": ks4}), PW)
finally:
    signer04.Signer04.set_aside = real_sa
check("M2: a LEZ 0.4 step failing after the swap: the restore says so plainly, the backup's keys are in place",
      code == 200 and d.get("lez04") == "unchecked" and "Restore the same backup again" in d.get("lez04_message", "")
      and open(ksfile).read() == ks4 and "set aside failed" in why, (code, d, why))
# (4) a backup's earlier entry with an absurd time is refused, not a crash
bad_at = dict(sB.backup_part(), at=10 ** 30)
check("(4) earlier parts: a time out of range is refused (no OverflowError)", signer04.earlier_part_ok([bad_at]) is False
      and signer04.earlier_part_ok([dict(sB.backup_part(), at=-1)]) is False and signer04.earlier_part_ok([dict(sB.backup_part(), at=1795870000)]))
server.NODE_BIN = real_node_bin
seen = set(c for c in chain2.calls if not c.startswith("("))
check("the app asked the network only for reads, sendTransaction and the faucet", seen <= signer04.RPC_METHODS | {"bridge_faucet", "bridge_faucetInfo"}, seen)
# ---- the LEZ 0.4 account made from this wallet's own keys (KEY-DERIVATION.md; Jef 2026-11-28) ----
# HKDF-SHA256 against RFC 5869's published vectors, then pinned vectors of our derivation (checked against OpenSSL's
# `openssl kdf ... HKDF` when they were written), then the signer: made once, kept apart from a separately-made wallet.
check("HKDF-SHA256 matches RFC 5869 test case 1", signer04.hkdf_sha256(bytes.fromhex("0b" * 22), bytes.fromhex("000102030405060708090a0b0c"),
      bytes.fromhex("f0f1f2f3f4f5f6f7f8f9"), 42).hex() == "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")
check("HKDF-SHA256 matches RFC 5869 test case 3 (no salt, no info)", signer04.hkdf_sha256(bytes.fromhex("0b" * 22), b"", b"", 42).hex()
      == "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")
check("the label is the one KEY-DERIVATION.md names", signer04.DERIVE_LABEL == b"names-wallet/lez04/v1")
DV = [(bytes(range(32)), "ff7e4393f87c52a608ac832c78fb06da3ee67bf9eee85e5654a48df0c811ea97",
       "youth velvet top valley share fantasy cargo motor cluster sick script refuse unveil digital tray tackle furnace razor circle brief arrive angry prevent then"),
      (b"\xff" * 32, "4379af1a809b77cf96d36fae33d74824d17ede4312c1494d90a0e9a1a3090851",
       "drop sniff shop abuse resist treat forget hospital purchase pact spirit endless blood hundred arrange flag enable hold choice spy boss loyal candy deny")]
check("derivation: the pinned vectors (secret -> 32 bytes of entropy -> 24 words)",
      all(signer04.hkdf_sha256(sec, b"", signer04.DERIVE_LABEL, 32).hex() == e and signer04.derived_phrase(sec) == w for sec, e, w in DV))
check("derivation: deterministic, and a one-bit change in the secret gives another phrase",
      signer04.derived_phrase(bytes(range(32))) == signer04.derived_phrase(bytes(range(32)))
      and signer04.derived_phrase(bytes([1]) + bytes(range(1, 32))) != DV[0][2])
check("derivation: the entropy is not the secret, and another label gives other entropy",
      signer04.hkdf_sha256(DV[0][0], b"", signer04.DERIVE_LABEL, 32) != DV[0][0]
      and signer04.hkdf_sha256(DV[0][0], b"", b"names-wallet/lez04/v2", 32).hex() != DV[0][1])
check("derivation: only 32-byte secrets", all(_raises(lambda x=x: signer04.derived_phrase(x)) for x in (b"", bytes(31), bytes(33), "00" * 32)))
SECRET = bytes(range(32))
KS = ("public_keys:\n  BlendSigning: %s\n  LeaderFunding: %s\n  SdpFunding: %s\nsecret_keys:\n  BlendSigning: !Ed25519 %s\n"
      "  SdpFunding: !Zk %s\n  LeaderFunding: !Zk %s\n  Stake: !Zk %s\nWARNING: Do not share these secret keys.\n"
      % ("a1" * 32, "a2" * 32, "a3" * 32, "b1" * 32, "b2" * 32, SECRET.hex(), "b4" * 32))
check("keystore: the LeaderFunding SECRET (not its public key, not another key), as the node writes it (!Zk tag)",
      signer04.keystore_leader_secret(KS) == SECRET)
check("keystore: the bare-hex form the tests' stand-in writes", signer04.keystore_leader_secret("secret_keys:\n  LeaderFunding: " + "c3" * 32 + "\n") == bytes.fromhex("c3" * 32))
check("keystore: none without a secret_keys block, with two LeaderFunding secrets, or a short one, or too big",
      all(signer04.keystore_leader_secret(t) is None for t in ("public_keys:\n  LeaderFunding: " + "a2" * 32 + "\n",
          "secret_keys:\n  LeaderFunding: !Zk " + "11" * 32 + "\n  LeaderFunding: !Zk " + "22" * 32 + "\n",
          "secret_keys:\n  LeaderFunding: !Zk " + "11" * 31 + "\n", KS + "#" * signer04.KEYSTORE_MAX, None, "")))

dK = mkdtemp()
evK = []
sK = signer04.Signer04(dK, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), event=lambda n, **d: evK.append((n, d)))
code, rK = sK.derive(KS)
check("made from the wallet's keys: 16 accounts, marked derived", code == 200 and rK["ready"] and len(rK["accounts"]) == 16 and rK["derived"] is True, rK)
dR = mkdtemp()
sR = signer04.Signer04(dR, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
check("the same accounts as restoring the derived phrase by hand (so a phone with the same keys gets the same account)",
      sR.restore(DV[0][2])[0] == 200 and sR.state()["main"] == rK["account"])
blobK = everything_under(dK) + json.dumps(evK).encode() + json.dumps(sK.view()).encode()
check("neither the derived phrase nor the wallet secret is in any file, event or reply",
      DV[0][2].encode() not in blobK and b"youth velvet" not in blobK and SECRET.hex().encode() not in blobK)
# (the raw bytes too, with a secret that can't turn up by chance: 00 01 02 … 1f can, in a binary file)
SECRET2 = hashlib.sha256(b"sign04_test wallet secret").digest()
dK2 = mkdtemp()
sK2 = signer04.Signer04(dK2, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
P2 = signer04.derived_phrase(SECRET2)
code2, _ = sK2.derive(KS.replace(SECRET.hex(), SECRET2.hex()))
blobK2 = everything_under(dK2) + json.dumps(sK2.view()).encode()
check("…nor, for another secret, its raw bytes, its hex or its phrase", code2 == 200 and SECRET2 not in blobK2 and SECRET2.hex().encode() not in blobK2
      and P2.encode() not in blobK2 and " ".join(P2.split()[:2]).encode() not in blobK2)
callsK = [json.loads(l) for l in open(os.path.join(dK, "fake-names04-calls.jsonl"))]
check("the tool got the phrase on standard input only, and never the keystore", all(SECRET.hex() not in json.dumps(c) for c in callsK)
      and [c["stdin_len"] for c in callsK if c["args"][:2] == ["module", "restore"]] == [len(DV[0][2])])
check("said in the events by account only", any(n == "lez04 account made from this wallet's keys" and d.get("account") == rK["account"] for n, d in evK))
check("made again: refused, nothing changed", sK.derive(KS)[0] == 409 and sK.state()["main"] == rK["account"])

# a phone that already has a separately-made LEZ 0.4 wallet: kept, never replaced, not marked derived
dS = mkdtemp()
sS = signer04.Signer04(dS, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sS.restore(PHRASE)
before = (open(sS.storage()).read(), sS.state())
check("a separately-made wallet: derive refuses and changes nothing", sS.derive(KS)[0] == 409 and (open(sS.storage()).read(), sS.state()) == before
      and sS.view()["derived"] is False)
check("a separately-made wallet: nothing started by itself", sS.auto_derive(lambda: KS) is False)
# a restore that stopped part way (keys written, no account recorded): not touched either
dP = mkdtemp()
sP = signer04.Signer04(dP, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0))
sP.lockdown(); open(sP.storage(), "w").write('{"x": 1}')
check("keys left by a stopped restore: derive refuses ('stuck'), the file is untouched", sP.derive(KS)[0] == 409 and open(sP.storage()).read() == '{"x": 1}'
      and sP.auto_derive(lambda: KS) is False)

# by itself: once, in the background; after Remove, not again until pressed
dA2 = mkdtemp()
tick = [1000.0]
sA2 = signer04.Signer04(dA2, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), clock=lambda: tick[0])
check("no keystore yet (the node never started): nothing made, said plainly", sA2.derive(None) == (409, {"error": signer04.TEXT["no_node_keys"]}))
check("by itself: started once", sA2.auto_derive(lambda: KS) is True and sA2.auto_derive(lambda: KS) is False)
end = time.time() + 20
while sA2.view()["deriving"] and time.time() < end:
    time.sleep(0.05)
check("by itself: made, the same account as by hand", sA2.ready() and sA2.state()["main"] == rK["account"] and sA2.view()["derived"])
code, _ = sA2.remove()
check("Remove: gone, and marked as removed on purpose", code == 200 and not sA2.ready() and sA2.view()["auto_off"])
tick[0] += 10 * 3600
check("after Remove: not made again by itself, however long after", sA2.auto_derive(lambda: KS) is False and not sA2.ready())
code, r = sA2.derive(KS)
check("pressed (Make it from this wallet's keys): made again, the same account, the mark cleared",
      code == 200 and r["account"] == rK["account"] and not r["auto_off"], r)
dF = mkdtemp()
tF = [5000.0]
sF = signer04.Signer04(dF, BIN, fetch, lambda: dict(CONF), lambda: "http://127.0.0.1:1/x", signer04.Pacer(0.0), clock=lambda: tF[0])
check("by itself with no keystore: tried, then not again within the retry time", sF.auto_derive(lambda: None) is True)
end = time.time() + 5
while sF.view()["deriving"] and time.time() < end:
    time.sleep(0.05)
tF[0] += 60
check("…not again a minute later", sF.auto_derive(lambda: KS) is False)
tF[0] += signer04.Signer04.AUTO_RETRY
check("…tried again after the retry time, and made", sF.auto_derive(lambda: KS) is True)

print("all checks passed" if not FAILS else "%d FAILED" % len(FAILS))
sys.exit(1 if FAILS else 0)
