"""Stand-ins for the LNS Browser's emulator test (tests/browser_emulator_e2e.sh): a LEZ 0.4 RPC that answers
getAccountView for a few fixture names, and a Logos Storage node that serves the fixture site's file.

The fixture records are made here independently of the app's Kotlin code: Argon2id from argon2-cffi, AES-256-GCM from
cryptography, the PDA and Borsh layout from app/lez04.py (the wallet's reader, checked against the real chain).

  python3 tests/browser_fixture.py <rpc port> <storage port> <work dir>

Names (all with gateway=off, so the public gateway is never asked):
  fixsite    cid + cid.sha256 of one HTML file; Storage serves it, or a copy with one byte changed while
             <work dir>/tamper exists
  fixnosite  registered, a profile with no site
  any other  unregistered (no account)
Every Storage request is logged to <work dir>/storage.log, every RPC call to <work dir>/rpc.log.
"""
import hashlib, json, os, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "app"))
import lez04  # noqa: E402
from argon2.low_level import Type, hash_secret_raw  # noqa: E402
from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # noqa: E402

REGISTRY = json.load(open(os.path.join(HERE, "..", "app", "lez04.json")))["lns_registry"]
CID = "zDvZFixtureSite0001browserE2E"
MARKER = "LNS-FIXTURE-PAGE-7Q2"
PAGE = ("<!doctype html><html><head><meta charset=\"utf-8\"><title>Fixture site</title></head>"
        f"<body><h1>{MARKER}</h1><p>This page comes from the browser test's stand-in Storage node.</p>"
        "<p><a href=\"lns://fixnosite\">a name with no site</a></p></body></html>").encode()
TAMPERED = PAGE.replace(MARKER.encode(), MARKER.replace("7", "8").encode())
assert len(TAMPERED) == len(PAGE) and TAMPERED != PAGE


def derive(name):
    master = hash_secret_raw(name.encode(), b"logos-names/v5", time_cost=3, memory_cost=65536, parallelism=1,
                             hash_len=32, type=Type.ID, version=19)
    return hashlib.sha256(b"logos-names/v5/id" + master).digest(), hashlib.sha256(b"logos-names/v5/key" + master).digest()


def vec(b):
    return len(b).to_bytes(4, "little") + b


def profile(name, texts):
    out = vec(name.encode()) + b"\0" + b"\0" + vec(b"") + len(texts).to_bytes(4, "little")
    for k, v in texts.items():
        out += vec(k.encode()) + vec(v.encode())
    return out


def record(name, texts):
    nid, key = derive(name)
    nonce = hashlib.sha256(b"fixture-nonce/" + name.encode()).digest()[:12]
    sealed = nonce + AESGCM(key).encrypt(nonce, profile(name, texts), b"logos-names/v5/record")
    rec = b"\6" + b"\0" * 32 + (2 ** 64 - 1).to_bytes(8, "little") + vec(sealed) + b"\0"
    return lez04.record_address(REGISTRY, nid), rec


STATES = dict([
    record("fixsite", {"cid": CID, "cid.sha256": hashlib.sha256(PAGE).hexdigest(), "cid.type": "single", "gateway": "off"}),
    record("fixnosite", {"bio": "a name with no site", "gateway": "off"}),
])


def main():
    rpc_port, storage_port, work = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
    os.makedirs(work, exist_ok=True)
    lock = threading.Lock()

    def log(fname, line):
        with lock, open(os.path.join(work, fname), "a") as f:
            f.write(line + "\n")

    class Rpc(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_POST(self):
            req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))) or b"{}")
            log("rpc.log", json.dumps({"method": req.get("method"), "params": req.get("params")}))
            result = None
            if req.get("method") == "getAccountView":
                p = (req.get("params") or [{}])[0]
                st = STATES.get(p.get("account_id")) if p.get("program_account_id") == REGISTRY else None
                result = {"nonce": 0, "data": {"actor_states": {REGISTRY: list(st)}}} if st else None
            body = json.dumps({"jsonrpc": "2.0", "id": req.get("id"), "result": result}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    class Storage(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_GET(self):
            tamper = os.path.exists(os.path.join(work, "tamper"))
            log("storage.log", f"GET {self.path} tamper={int(tamper)}")
            if self.path in (f"/api/storage/v1/data/{CID}/network/stream", f"/api/storage/v1/data/{CID}"):
                body = TAMPERED if tamper else PAGE
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
            else:
                body = b"not found"
                self.send_response(404)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    servers = [ThreadingHTTPServer(("127.0.0.1", rpc_port), Rpc), ThreadingHTTPServer(("127.0.0.1", storage_port), Storage)]
    for s in servers[1:]:
        threading.Thread(target=s.serve_forever, daemon=True).start()
    print(f"fixture: rpc 127.0.0.1:{rpc_port}, storage 127.0.0.1:{storage_port}, names fixsite fixnosite", flush=True)
    servers[0].serve_forever()


if __name__ == "__main__":
    main()
