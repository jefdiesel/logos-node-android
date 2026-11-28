#!/usr/bin/env python3
"""LNS Gate v1 wallet unit tests (app/gate04.py and server.py native_gate_* hooks).

  python3 tests/gate04_test.py

Covers:
1. Pure-Python AES-256-GCM against NIST SP 800-38D Test Cases 13 & 14, plus tamper / wrong-key / wrong-AAD refusal
   (and cross-checks against `cryptography` when installed).
2. Pure-Python FIPS 203 ML-KEM-768 keygen / encaps / decaps round trips, deterministic coins, key/ct lengths,
   wrong secret key implicit rejection, and tampered ciphertext implicit rejection.
3. LNS Gate v1 protocol vectors: 1,141-byte wrap/unwrap (`lns-gate/v1/wrap` AAD binding token_id & epoch),
   LNSR1 ring encode/decode, backward epoch hash chain, head_commit, LNSG1 file & map encryption/decryption.
4. GateWallet: decrypt-only unwrap, per-site-per-publish RAM caching, cache invalidation on new publish,
   refusal when no ticket or expired or head_commit mismatch or unheld token_id, zero private key leakage.
5. Embedded server.py integration: works only while wallet is unlocked, clears/zeroizes key cache on lock,
   and exposes no HTTP route for gate unwrap.
"""
import atexit
import base64
import hashlib
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
APP = os.path.join(HERE, "..", "app")
sys.path.insert(0, APP)
import gate04  # noqa: E402

FAILS = []
_tmp = []


def mkdtemp():
    d = tempfile.mkdtemp()
    _tmp.append(d)
    return d


atexit.register(lambda: [shutil.rmtree(d, ignore_errors=True) for d in _tmp])


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + (" - " + str(detail)[:300] if not ok and detail != "" else ""))
    if not ok:
        FAILS.append(name)


def flip_byte(data, index):
    b = bytearray(data)
    b[index] ^= 0x01
    return bytes(b)


# ---- 1. Pure-Python AES-256-GCM (NIST SP 800-38D) ----------------------------------------------------------

# Test Case 13: 256-bit zero key, 96-bit zero IV, empty PT, empty AAD
tc13 = gate04.aes256_gcm_encrypt(bytes(32), bytes(12), b"", b"")
check("AES-256-GCM NIST Test Case 13 (empty PT/AAD)",
      tc13.hex() == "530f8afbc74536b9a963b4f1c4cb738b", tc13.hex())
check("AES-256-GCM TC13 decrypt round trip",
      gate04.aes256_gcm_decrypt(bytes(32), bytes(12), tc13, b"") == b"")

# Test Case 14: 256-bit zero key, 96-bit zero IV, 16 zero bytes PT, empty AAD
tc14 = gate04.aes256_gcm_encrypt(bytes(32), bytes(12), bytes(16), b"")
check("AES-256-GCM NIST Test Case 14 (16-byte zero PT)",
      tc14[:16].hex() == "cea7403d4d606b6e074ec5d3baf39d18"
      and tc14[16:].hex() == "d0d1c8a799996bf0265b98b5d48ab919", tc14.hex())
check("AES-256-GCM TC14 decrypt round trip",
      gate04.aes256_gcm_decrypt(bytes(32), bytes(12), tc14, b"") == bytes(16))

# Wrong key, wrong AAD, tampered ciphertext, tampered tag all refused
k_fix = bytes(range(32))
iv_fix = bytes(range(12))
aad_fix = b"lns-gate/v1/file\x00/members/index.html\x01\x00\x00\x00"
pt_fix = b"<h1>Secret members post</h1>"
sealed_fix = gate04.aes256_gcm_encrypt(k_fix, iv_fix, pt_fix, aad_fix)
check("AES-256-GCM decrypt succeeds with right key/IV/AAD",
      gate04.aes256_gcm_decrypt(k_fix, iv_fix, sealed_fix, aad_fix) == pt_fix)
check("AES-256-GCM refuses wrong key",
      gate04.aes256_gcm_decrypt(flip_byte(k_fix, 0), iv_fix, sealed_fix, aad_fix) is None)
check("AES-256-GCM refuses wrong AAD",
      gate04.aes256_gcm_decrypt(k_fix, iv_fix, sealed_fix, aad_fix + b"x") is None)
check("AES-256-GCM refuses tampered ciphertext byte",
      gate04.aes256_gcm_decrypt(k_fix, iv_fix, flip_byte(sealed_fix, 0), aad_fix) is None)
check("AES-256-GCM refuses tampered auth tag byte",
      gate04.aes256_gcm_decrypt(k_fix, iv_fix, flip_byte(sealed_fix, len(sealed_fix) - 1), aad_fix) is None)

# Cross-check against `cryptography` library when available in the test environment
try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    ref = AESGCM(k_fix).encrypt(iv_fix, pt_fix, aad_fix)
    check("AES-256-GCM matches cryptography.hazmat AESGCM byte-for-byte", sealed_fix == ref)
except ImportError:
    print("info skipping cryptography cross-check (not installed)")


# ---- 2. Pure-Python FIPS 203 ML-KEM-768 -------------------------------------------------------------------

d_a = hashlib.sha256(b"fixture-mlkem-d-alice").digest()
z_a = hashlib.sha256(b"fixture-mlkem-z-alice").digest()
m_enc = hashlib.sha256(b"fixture-mlkem-encaps-coins").digest()
ek_a, dk_a = gate04.ml_kem_768_keygen_from_coins(d_a, z_a)
check("ML-KEM-768 key lengths match FIPS 203 (ek=1184, dk=2400)",
      len(ek_a) == 1184 and len(dk_a) == 2400 and gate04.ml_kem_768_ek_valid(ek_a))

ct_a, ss_enc = gate04.ml_kem_768_encaps_from_coins(ek_a, m_enc)
check("ML-KEM-768 ciphertext/secret lengths match FIPS 203 (ct=1088, ss=32)",
      len(ct_a) == 1088 and len(ss_enc) == 32)
ss_dec = gate04.ml_kem_768_decaps(dk_a, ct_a)
check("ML-KEM-768 encaps/decaps shared secrets match", ss_dec == ss_enc)

# Deterministic keygen
ek_a2, dk_a2 = gate04.ml_kem_768_keygen_from_coins(d_a, z_a)
check("ML-KEM-768 keygen is deterministic from (d, z)", ek_a2 == ek_a and dk_a2 == dk_a)

# Wrong key and tampered ciphertext produce implicit rejection (different shared secret)
ek_b, dk_b = gate04.ml_kem_768_keygen_from_coins(
    hashlib.sha256(b"fixture-mlkem-d-bob").digest(),
    hashlib.sha256(b"fixture-mlkem-z-bob").digest(),
)
check("ML-KEM-768 wrong decapsulation key does not recover shared secret",
      gate04.ml_kem_768_decaps(dk_b, ct_a) != ss_enc)
check("ML-KEM-768 tampered ciphertext triggers implicit rejection",
      gate04.ml_kem_768_decaps(dk_a, flip_byte(ct_a, 10)) != ss_enc)


# ---- 3. LNS Gate v1 wrap / unwrap / ring / epoch chain / LNSG1 ---------------------------------------------

COLLECTION_ID = hashlib.sha256(b"fixture-collection-alice").digest()
COLLECTION_HEX = COLLECTION_ID.hex()
TOKEN_A = hashlib.sha256(b"fixture-token-alice-1").digest()
TOKEN_B = hashlib.sha256(b"fixture-token-bob-2").digest()
K_EPOCH_3 = hashlib.sha256(b"fixture-epoch-3-key").digest()
K_EPOCH_2 = gate04.prev_epoch_key(K_EPOCH_3)
K_EPOCH_1 = gate04.prev_epoch_key(K_EPOCH_2)

check("backward epoch chain derives K(1) from K(3)",
      gate04.derive_older_epoch_key(K_EPOCH_3, 3, 1) == K_EPOCH_1
      and gate04.derive_older_epoch_key(K_EPOCH_3, 3, 2) == K_EPOCH_2
      and gate04.derive_older_epoch_key(K_EPOCH_3, 3, 3) == K_EPOCH_3)
check("backward epoch chain refuses deriving a newer epoch",
      gate04.derive_older_epoch_key(K_EPOCH_2, 2, 3) is None)

wrap_a = gate04.wrap_epoch_key(ek_a, TOKEN_A, 3, K_EPOCH_3, encaps_coins=m_enc)
check("sealed wrap length is 1141 bytes with version 0x01",
      len(wrap_a) == 1141 and wrap_a[0] == 0x01)
check("unwrap succeeds with holder dk + matching token_id",
      gate04.unwrap_epoch_key(dk_a, TOKEN_A, wrap_a) == (3, K_EPOCH_3))
check("unwrap refuses wrong holder dk",
      gate04.unwrap_epoch_key(dk_b, TOKEN_A, wrap_a) is None)
check("unwrap refuses wrong token_id (AAD mismatch)",
      gate04.unwrap_epoch_key(dk_a, TOKEN_B, wrap_a) is None)
check("unwrap refuses tampered epoch byte in header (AAD mismatch)",
      gate04.unwrap_epoch_key(dk_a, TOKEN_A, flip_byte(wrap_a, 1)) is None)
check("unwrap refuses tampered KEM ciphertext byte",
      gate04.unwrap_epoch_key(dk_a, TOKEN_A, flip_byte(wrap_a, 20)) is None)
check("unwrap refuses tampered wrapped key tag byte",
      gate04.unwrap_epoch_key(dk_a, TOKEN_A, flip_byte(wrap_a, 1140)) is None)

# LNSR1 ring encode / decode
head_commit_3 = gate04.compute_head_commit(K_EPOCH_3)
wrap_b = gate04.wrap_epoch_key(ek_b, TOKEN_B, 3, K_EPOCH_3)
ring_bytes = gate04.encode_ring(COLLECTION_ID, 3, head_commit_3, [
    (TOKEN_A, wrap_a[5:5 + 1088], wrap_a[5 + 1088:]),
    (TOKEN_B, wrap_b[5:5 + 1088], wrap_b[5 + 1088:]),
])
ring_parsed = gate04.decode_ring(ring_bytes)
check("LNSR1 ring round-trips header and sorted entries",
      ring_parsed["collection_id"] == COLLECTION_ID
      and ring_parsed["epoch"] == 3
      and ring_parsed["head_commit"] == head_commit_3
      and len(ring_parsed["entries"]) == 2
      and ring_parsed["entries"][0][0] < ring_parsed["entries"][1][0])

# LNSG1 file encrypt/decrypt
site_path = "/members/issue-1.html"
fk = gate04.derive_file_key(K_EPOCH_3, site_path)
faad = gate04.build_file_aad(site_path, 3)
blob = gate04.encrypt_lnsg1(3, fk, faad, b"<h1>Members Issue 1</h1>", nonce=iv_fix)
check("LNSG1 decrypt succeeds with right key and path AAD",
      gate04.decrypt_lnsg1(blob, fk, faad) == b"<h1>Members Issue 1</h1>")
check("LNSG1 refuses wrong path AAD",
      gate04.decrypt_lnsg1(blob, fk, gate04.build_file_aad("/members/other.html", 3)) is None)
check("LNSG1 refuses tampered ciphertext",
      gate04.decrypt_lnsg1(flip_byte(blob, 25), fk, faad) is None)


# ---- 4. GateWallet: caching, expiry, wrong key, head_commit mismatch, no secret leak -----------------------

now_ms = [1_800_000_000_000]
gate_seed = hashlib.sha256(b"fixture-wallet-gate-seed").digest()
wdir = mkdtemp()
gw = gate04.GateWallet(wdir, seed_provider=lambda: gate_seed, clock_ms=lambda: now_ms[0])

# Derive fresh holder key for collection
hk_res = gw.new_holder_key(COLLECTION_HEX)
check("new_holder_key returns 1184-byte public key hex and never any secret key",
      hk_res["status"] == "ok" and len(hk_res["holder_key"]) == 1184 * 2
      and "dk" not in hk_res and "secret" not in hk_res and "seed" not in hk_res, hk_res)

holder_ek = bytes.fromhex(hk_res["holder_key"])
ROOT_SHA_1 = hashlib.sha256(b"publish-root-1").hexdigest()
ROOT_SHA_2 = hashlib.sha256(b"publish-root-2").hexdigest()

# No ticket -> refused
check("no ticket refused with status no_ticket",
      gw.unwrap_for_browser({"site_name": "alice", "root_sha256": ROOT_SHA_1, "collection_id": COLLECTION_HEX})["status"] == "no_ticket")

# Save active ticket + valid wrap
valid_wrap = gate04.wrap_epoch_key(holder_ek, TOKEN_A, 3, K_EPOCH_3)
gw.save_ticket({
    "collection_id": COLLECTION_HEX,
    "token_id": TOKEN_A.hex(),
    "serial": 1,
    "expires_ms": now_ms[0] + 86_400_000,
    "holder_key": holder_ek.hex(),
    "holding_index": hk_res["index"],
    "sealed_b64": base64.b64encode(valid_wrap).decode("ascii"),
})
gw.save_collection_info(COLLECTION_HEX, {
    "title": "Alice Club",
    "listing_url": "lns://alice/tickets",
    "terms": [{"duration_ms": 30 * 86_400_000, "price": "10"}],
    "head_commit": head_commit_3.hex(),
    "head_epoch": 3,
})

tinfo = gw.tickets_for_browser(COLLECTION_HEX)
check("tickets_for_browser returns local ticket summary with no private keys",
      tinfo["status"] == "ok" and len(tinfo["tickets"]) == 1
      and tinfo["tickets"][0]["token_id"] == TOKEN_A.hex()
      and "holder_key" not in tinfo["tickets"][0]
      and "sealed_b64" not in tinfo["tickets"][0], tinfo)

# First unwrap succeeds (cache miss)
u1 = gw.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [{"token_id": TOKEN_A.hex(), "wrap_b64": base64.b64encode(valid_wrap).decode("ascii")}],
})
check("unwrap succeeds and returns K(3) with cached=False",
      u1["status"] == "ok" and u1["epoch"] == 3 and u1["cached"] is False
      and base64.b64decode(u1["key_b64"]) == K_EPOCH_3, u1)

# Second unwrap for same site + same publish -> cached=True
u2 = gw.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})
check("second unwrap for same (site, publish) returns cached=True",
      u2["status"] == "ok" and u2["cached"] is True and base64.b64decode(u2["key_b64"]) == K_EPOCH_3, u2)

# Different publish root_sha256 -> cache miss (unwraps again from sealed/ring)
u3 = gw.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_2,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})
check("new publish root_sha256 misses cache and unwraps fresh",
      u3["status"] == "ok" and u3["cached"] is False and base64.b64decode(u3["key_b64"]) == K_EPOCH_3, u3)

# Cache clear zeroizes key bytes
gw.clear_cache()
check("clear_cache empties RAM cache", len(gw._cache) == 0)

# Cheating seller: head_commit mismatch refused
bad_key = hashlib.sha256(b"cheating-seller-garbage").digest()
bad_wrap = gate04.wrap_epoch_key(holder_ek, TOKEN_A, 3, bad_key)
gw_cheat = gate04.GateWallet(mkdtemp(), seed_provider=lambda: gate_seed, clock_ms=lambda: now_ms[0])
hk_c = gw_cheat.new_holder_key(COLLECTION_HEX)
gw_cheat.save_ticket({
    "collection_id": COLLECTION_HEX,
    "token_id": TOKEN_A.hex(),
    "serial": 1,
    "expires_ms": now_ms[0] + 86_400_000,
    "holder_key": hk_c["holder_key"],
    "holding_index": hk_c["index"],
    "sealed_b64": base64.b64encode(bad_wrap).decode("ascii"),
})
u_cheat = gw_cheat.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})
check("head_commit mismatch refuses cheating seller wrap",
      u_cheat["status"] == "head_commit_mismatch" and "key_b64" not in u_cheat, u_cheat)

# Expired ticket refused (even if key was previously cached!)
gw.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})
now_ms[0] += 90_000_000  # past expires_ms
u_exp = gw.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})
# Browser contract 4.1: an ended ticket still opens what it holds (pages published before it ended); the browser
# shows "Your ticket ended" only when the page is in a newer epoch than this key.
check("ended ticket still opens the key it holds, with its end time",
      u_exp["status"] == "ok" and u_exp["epoch"] == 3 and u_exp["expires_ms"] < now_ms[0], u_exp)
gw_end = gate04.GateWallet(mkdtemp(), seed_provider=lambda: gate_seed, clock_ms=lambda: now_ms[0])
hk_e = gw_end.new_holder_key(COLLECTION_HEX)
gw_end.save_ticket({"collection_id": COLLECTION_HEX, "token_id": TOKEN_A.hex(), "serial": 1,
                    "expires_ms": now_ms[0] - 1, "holder_key": hk_e["holder_key"], "holding_index": hk_e["index"],
                    "sealed_b64": ""})
u_end = gw_end.unwrap_for_browser({"site_name": "alice", "root_sha256": "ab" * 32, "collection_id": COLLECTION_HEX,
                                   "ring_epoch": 3, "ring_head_commit": head_commit_3.hex(), "ring_wraps": []})
check("ended ticket that opens nothing is refused with status expired and no key",
      u_end["status"] == "expired" and "key_b64" not in u_end and u_end["expires_ms"] == now_ms[0] - 1, u_end)

# Wrap for an unheld token_id is never accepted
gw_other = gate04.GateWallet(mkdtemp(), seed_provider=lambda: gate_seed, clock_ms=lambda: now_ms[0])
u_unheld = gw_other.unwrap_for_browser({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [{"token_id": TOKEN_A.hex(), "wrap_b64": base64.b64encode(valid_wrap).decode("ascii")}],
})
check("wrap for unheld token_id is refused",
      u_unheld["status"] == "no_ticket" and "key_b64" not in u_unheld, u_unheld)

# Private seed / decapsulation key never written to holdings or tickets files
_, dk_check = gate04.derive_holder_keypair(gate_seed, COLLECTION_ID, hk_res["index"])
disk_bytes = b""
for root_d, _, files in os.walk(wdir):
    for f in files:
        disk_bytes += open(os.path.join(root_d, f), "rb").read()
check("gate_seed and ML-KEM dk are never written to holdings/tickets files",
      gate_seed not in disk_bytes and gate_seed.hex().encode() not in disk_bytes
      and dk_check not in disk_bytes and dk_check[:64].hex().encode() not in disk_bytes)


# ---- 5. Embedded server.py integration: locked refusal, cache clear on lock, no HTTP route ----------------

sdir = mkdtemp()
PORT = 18691
os.environ.update(
    APP_EMBEDDED="android",
    APP_PORT=str(PORT),
    APP_DATA=sdir,
    NODE_BIN="/nonexistent",
    UPDATE_URL="",
    NODE_RESTART_CMD="",
)
import server  # noqa: E402

threading.Thread(target=server.main, daemon=True).start()
for _ in range(80):
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/api/wallet", timeout=2) as r:
            if r.status == 200:
                break
    except Exception:
        time.sleep(0.05)


def post_json(path, body, session=None):
    req = urllib.request.Request(
        f"http://127.0.0.1:{PORT}{path}",
        data=json.dumps(body).encode(),
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Origin": f"http://127.0.0.1:{PORT}",
            **({"X-Session": session} if session else {}),
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


# While locked: native_gate_* refuse as locked
check("native_gate_tickets returns locked before unlock",
      json.loads(server.native_gate_tickets(COLLECTION_HEX)) == {"status": "locked"})
check("native_gate_unwrap returns locked before unlock",
      json.loads(server.native_gate_unwrap(json.dumps({
          "site_name": "alice", "root_sha256": ROOT_SHA_1, "collection_id": COLLECTION_HEX,
      }))) == {"status": "locked"})

# Unlock via PIN setup
code, setup = post_json("/api/wallet/setup", {"pin": "246810"})
sess = setup["session"]
check("wallet unlocked via setup", code == 200 and bool(sess))

# Prepare a ticket inside server.gate04()
sg = server.gate04()
hk_s = json.loads(server.native_gate_new_holder_key(COLLECTION_HEX))
check("native_gate_new_holder_key works when unlocked", hk_s["status"] == "ok")
s_ek = bytes.fromhex(hk_s["holder_key"])
s_wrap = gate04.wrap_epoch_key(s_ek, TOKEN_A, 3, K_EPOCH_3)
sg.save_ticket({
    "collection_id": COLLECTION_HEX,
    "token_id": TOKEN_A.hex(),
    "serial": 1,
    "expires_ms": int(time.time() * 1000) + 3_600_000,
    "holder_key": s_ek.hex(),
    "holding_index": hk_s["index"],
    "sealed_b64": base64.b64encode(s_wrap).decode("ascii"),
})

su1 = json.loads(server.native_gate_unwrap(json.dumps({
    "site_name": "alice",
    "root_sha256": ROOT_SHA_1,
    "collection_id": COLLECTION_HEX,
    "ring_epoch": 3,
    "ring_head_commit": head_commit_3.hex(),
    "ring_wraps": [],
})))
check("native_gate_unwrap succeeds when unlocked",
      su1["status"] == "ok" and base64.b64decode(su1["key_b64"]) == K_EPOCH_3 and len(sg._cache) == 1, su1)

# No HTTP route exists for gate unwrap
hcode, _ = post_json("/api/wallet/gate/unwrap", {"collection_id": COLLECTION_HEX}, session=sess)
check("no HTTP route exposes gate unwrap", hcode == 404, hcode)

# Locking wallet clears & zeroizes RAM cache and refuses subsequent unwrap
post_json("/api/wallet/lock", {}, session=sess)
check("wallet lock clears gate RAM cache", len(sg._cache) == 0)
check("native_gate_unwrap returns locked after wallet lock",
      json.loads(server.native_gate_unwrap(json.dumps({
          "site_name": "alice", "root_sha256": ROOT_SHA_1, "collection_id": COLLECTION_HEX,
      }))) == {"status": "locked"})

# Keys never appear in wallet-events.log
events_path = os.path.join(sdir, "wallet-events.log")
elog = open(events_path).read() if os.path.exists(events_path) else ""
check("no gate epoch key or holder key in wallet-events.log",
      K_EPOCH_3.hex() not in elog and base64.b64encode(K_EPOCH_3).decode() not in elog)


# ---- Holder keys from a counter (browser contract 3.2/3.3) and seed restore with the 20-miss rule ----
ws = hashlib.sha256(b"restore-test-wallet").digest()
col_r = hashlib.sha256(b"restore-test-collection").digest()
dz = hashlib.sha512(b"lns-gate/v1/holder" + ws + col_r + (5).to_bytes(8, "little")).digest()
check("holder key n is ML-KEM KeyGen(SHA-512(domain || wallet_secret || collection || u64le(n)))",
      gate04.derive_holder_keypair(ws, col_r, 5)[0] == gate04.ml_kem_768_keygen_from_coins(dz[:32], dz[32:])[0])
pk = {n: gate04.derive_holder_keypair(ws, col_r, n)[0].hex() for n in (0, 3, 23, 44)}
gw_r = gate04.GateWallet(mkdtemp(), seed_provider=lambda: ws)
got = gw_r.restore_holdings(col_r.hex(), [pk[0], pk[3], pk[23], pk[44]])
check("restore finds counters within 20 misses of the last match and stops after 20 in a row",
      got == [0, 3, 23], got)

# ---- Interop with the real publisher: fixture made by lns-gateway gate-v1 publishSite (tests/fixtures) ----
fx = json.load(open(os.path.join(HERE, "fixtures", "gate-fixture-v1.json")))
FB = lambda cid: base64.b64decode(fx["blobs"][cid]["b64"])
def fx_list(cid):
    return {ln.split()[0]: ln.split()[1] for ln in FB(cid).decode().splitlines() if ln and not ln.startswith("#")}
fx_root = fx_list(fx["rootCid"])
fx_ring = gate04.decode_ring(FB(fx_root["lns-gate.ring"]))
fx_ws = bytes.fromhex(fx["wallet"]["walletSecretHex"])
fx_now = [fx["publishNowMs"]]
gw_fx = gate04.GateWallet(mkdtemp(), seed_provider=lambda: fx_ws, clock_ms=lambda: fx_now[0])
for _ in range(2):
    gw_fx.new_holder_key(fx["collection"])
for t in fx["wallet"]["tickets"].values():
    gw_fx.save_ticket({"collection_id": fx["collection"], "token_id": t["tokenId"], "serial": t["serial"],
                       "expires_ms": t["expiresMs"], "holder_key": t["holderKey"], "sealed_b64": t["sealedB64"]})
def fx_wraps():
    out = []
    for tid, kem, wk in fx_ring["entries"]:
        out.append({"token_id": tid.hex(), "wrap_b64": base64.b64encode(
            bytes([1]) + fx_ring["epoch"].to_bytes(4, "little") + kem + wk).decode("ascii")})
    return out
u_fx = gw_fx.unwrap_for_browser({"site_name": "fixgate", "root_sha256": fx["rootSha256"], "collection_id": fx["collection"],
                                 "ring_epoch": fx_ring["epoch"], "ring_head_commit": fx_ring["head_commit"].hex(),
                                 "ring_wraps": fx_wraps()})
check("publisher fixture: live ticket opens the ring's K(2) (Node ML-KEM encaps, Python decaps)",
      u_fx["status"] == "ok" and u_fx["epoch"] == 2
      and base64.b64decode(u_fx["key_b64"]).hex() == fx["expectedOpen"]["alive"]["ring"]["keyHex"], u_fx)
k_fx = base64.b64decode(u_fx["key_b64"])
fx_mem = fx_list(fx_root["members/"])
fx_mb = FB(fx_mem["lns-gate.map"])
fx_map = json.loads(gate04.decrypt_lnsg1(fx_mb, gate04.derive_map_key(k_fx, "/members/"), gate04.build_map_aad("/members/", 2)))
fx_pt = gate04.decrypt_lnsg1(FB(fx_mem[fx_map["files"]["index.html"]["opaque"]]),
                             gate04.derive_file_key(k_fx, "/members/index.html"), gate04.build_file_aad("/members/index.html", 2))
check("publisher fixture: map and members page decrypt", fx["markers"]["member"].encode() in (fx_pt or b""))
# only the ended ticket held: it opens its sealed K(1), older than the map's epoch 2
gw_fx2 = gate04.GateWallet(mkdtemp(), seed_provider=lambda: fx_ws, clock_ms=lambda: fx_now[0])
te = fx["wallet"]["tickets"]["ended"]
gw_fx2.save_ticket({"collection_id": fx["collection"], "token_id": te["tokenId"], "serial": te["serial"],
                    "expires_ms": te["expiresMs"], "holder_key": te["holderKey"], "sealed_b64": te["sealedB64"]})
u_fx2 = gw_fx2.unwrap_for_browser({"site_name": "fixgate", "root_sha256": fx["rootSha256"], "collection_id": fx["collection"],
                                   "ring_epoch": fx_ring["epoch"], "ring_head_commit": fx_ring["head_commit"].hex(),
                                   "ring_wraps": fx_wraps()})
check("publisher fixture: ended ticket (restored by the counter scan) opens only K(1) from sealed",
      u_fx2["status"] == "ok" and u_fx2["epoch"] == 1 and u_fx2["expires_ms"] == te["expiresMs"]
      and base64.b64decode(u_fx2["key_b64"]).hex() == fx["expectedOpen"]["ended"]["sealed"]["keyHex"], u_fx2)
check("publisher fixture: K(1) cannot open the epoch-2 map",
      gate04.decrypt_lnsg1(fx_mb, gate04.derive_map_key(base64.b64decode(u_fx2["key_b64"]), "/members/"),
                           gate04.build_map_aad("/members/", 2)) is None)

if FAILS:
    sys.exit("FAILED: " + ", ".join(FAILS))
print("all gate04 checks passed")
