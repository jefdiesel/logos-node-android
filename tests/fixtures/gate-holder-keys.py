"""Writes <out dir>/.holder-pks.json: the fixture wallet's holder public keys for n = 0 and 1 (app/gate04.py's keygen),
which make-gate-fixture.mjs wraps the content keys to. Throwaway test material only.

  python3 tests/fixtures/gate-holder-keys.py <out dir>
"""
import hashlib, json, os, sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "app"))
import gate04  # noqa: E402

H = lambda s: hashlib.sha256(s.encode()).digest()
coll, wallet = H("e2e-fixture-collection"), H("e2e-fixture-wallet-secret")
out = {str(n): gate04.derive_holder_keypair(wallet, coll, n)[0].hex() for n in (0, 1)}
json.dump(out, open(os.path.join(sys.argv[1], ".holder-pks.json"), "w"))
