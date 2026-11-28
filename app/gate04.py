"""LNS Gate v1 wallet module (decrypt-only): ML-KEM-768 + AES-256-GCM ticket key unwrap.

Standard library only (runs inside Chaquopy Python 3.12 on Android and CPython 3 on Linux/tests).
Implements the wallet side of the LNS gate v1 design and browser contract (android/GATE.md):
- Pure-Python FIPS 203 ML-KEM-768 (keygen/encaps/decaps) using hashlib SHA3-256/SHA3-512/SHAKE128/SHAKE256.
- Pure-Python NIST SP 800-38D AES-256-GCM for unwrapping 32-byte epoch keys and testing LNSG1 blobs.
- Deterministic per-collection ML-KEM-768 holder key derivation via HKDF-SHA256 from a dedicated gate seed
  (never uses or exposes the account viewing secret key `vsk`).
- Decrypt-only unwrap for the LNS Browser: given a site's gate config and candidate ring wrap(s), unwraps
  the 32-byte content epoch key K(epoch) for a ticket held by this wallet; caches K(epoch) in RAM per
  (site, publish root, collection) and zeroizes on lock; refuses when locked, no ticket, expired, unheld
  token_id, bad tag, or head_commit mismatch. Never returns or logs private keys or shared secrets.
"""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import struct
import threading
import time

HEX64_RE = re.compile(r"\A[0-9a-f]{64}\Z")
GATE_SEED_LABEL = b"names-wallet/lns-gate/v1/seed"
HOLDER_DOMAIN = b"lns-gate/v1/holder"
RESTORE_MISS_LIMIT = 20     # seed restore: stop after 20 unmatched counters in a row
WRAP_DOMAIN = b"lns-gate/v1/wrap"
PREV_DOMAIN = b"lns-gate/v1/prev"
HEAD_DOMAIN = b"lns-gate/v1/head"
FILE_KEY_DOMAIN = b"lns-gate/v1/file-key"
FILE_AAD_DOMAIN = b"lns-gate/v1/file\x00"
MAP_KEY_DOMAIN = b"lns-gate/v1/map-key"
MAP_AAD_DOMAIN = b"lns-gate/v1/map\x00"

WRAP_VERSION = 0x01
KEM_PK_LEN = 1184
KEM_SK_LEN = 2400
KEM_CT_LEN = 1088
WRAPPED_KEY_LEN = 48        # 32-byte K(epoch) + 16-byte GCM tag
SEALED_WRAP_LEN = 1141      # 1 (version) + 4 (epoch LE) + 1088 (kem ct) + 48 (wrapped key)
RING_MAGIC = b"LNSR1"
RING_VERSION = 0x01
RING_HEADER_LEN = 78        # 5 + 1 + 32 + 4 + 32 + 4
RING_ENTRY_LEN = 1168       # 32 (token_id) + 1088 (kem ct) + 48 (wrapped key)
LNSG1_MAGIC = b"LNSG1"
LNSG1_HEADER_LEN = 21       # 5 + 4 (epoch LE) + 12 (nonce)
MAX_EPOCH_STEPS = 4096
MAX_CACHE_ENTRIES = 64
MAX_HOLDINGS_PER_COLLECTION = 64


# ---- HKDF-SHA256 (RFC 5869) ---------------------------------------------------------------------------------

def hkdf_sha256(ikm, salt, info, length):
    if not 0 < length <= 255 * 32:
        raise ValueError("bad HKDF length")
    prk = hmac.new(salt or bytes(32), ikm, hashlib.sha256).digest()
    out, block = bytearray(), b""
    for i in range(1, -(-length // 32) + 1):
        block = hmac.new(prk, block + info + bytes([i]), hashlib.sha256).digest()
        out.extend(block)
    return bytes(out[:length])


def _zeroize(buf):
    if isinstance(buf, bytearray):
        for i in range(len(buf)):
            buf[i] = 0


# ---- Pure-Python AES-256-GCM (FIPS 197 + NIST SP 800-38D) --------------------------------------------------

def _gf256_mul(a, b):
    p = 0
    for _ in range(8):
        if b & 1:
            p ^= a
        hi = a & 0x80
        a = (a << 1) & 0xFF
        if hi:
            a ^= 0x1B
        b >>= 1
    return p


def _gf256_inv(a):
    if a == 0:
        return 0
    # a^254 in GF(2^8)
    res, base, exp = 1, a, 254
    while exp:
        if exp & 1:
            res = _gf256_mul(res, base)
        base = _gf256_mul(base, base)
        exp >>= 1
    return res


def _build_sbox():
    box = bytearray(256)
    for x in range(256):
        b = _gf256_inv(x)
        rot = lambda v, s: ((v << s) | (v >> (8 - s))) & 0xFF
        box[x] = b ^ rot(b, 1) ^ rot(b, 2) ^ rot(b, 3) ^ rot(b, 4) ^ 0x63
    return bytes(box)


_AES_SBOX = _build_sbox()
_AES_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)


def _aes256_expand_key(key):
    if len(key) != 32:
        raise ValueError("AES-256 requires a 32-byte key")
    sbox = _AES_SBOX
    w = list(struct.unpack(">8I", key))
    for i in range(8, 60):
        t = w[i - 1]
        if i % 8 == 0:
            t = ((sbox[(t >> 16) & 0xFF] << 24)
                 | (sbox[(t >> 8) & 0xFF] << 16)
                 | (sbox[t & 0xFF] << 8)
                 | sbox[(t >> 24) & 0xFF]) ^ (_AES_RCON[i // 8 - 1] << 24)
        elif i % 8 == 4:
            t = ((sbox[(t >> 24) & 0xFF] << 24)
                 | (sbox[(t >> 16) & 0xFF] << 16)
                 | (sbox[(t >> 8) & 0xFF] << 8)
                 | sbox[t & 0xFF])
        w.append(w[i - 8] ^ t)
    return [struct.pack(">4I", w[r * 4], w[r * 4 + 1], w[r * 4 + 2], w[r * 4 + 3]) for r in range(15)]


def _aes256_encrypt_block(round_keys, block):
    sbox = _AES_SBOX
    rk0 = round_keys[0]
    s = [block[i] ^ rk0[i] for i in range(16)]
    for r in range(1, 14):
        # SubBytes + ShiftRows
        s0, s1, s2, s3 = sbox[s[0]], sbox[s[5]], sbox[s[10]], sbox[s[15]]
        s4, s5, s6, s7 = sbox[s[4]], sbox[s[9]], sbox[s[14]], sbox[s[3]]
        s8, s9, s10, s11 = sbox[s[8]], sbox[s[13]], sbox[s[2]], sbox[s[7]]
        s12, s13, s14, s15 = sbox[s[12]], sbox[s[1]], sbox[s[6]], sbox[s[11]]
        rk = round_keys[r]
        # MixColumns + AddRoundKey
        out = [0] * 16
        for c, (a0, a1, a2, a3) in enumerate(((s0, s1, s2, s3), (s4, s5, s6, s7),
                                              (s8, s9, s10, s11), (s12, s13, s14, s15))):
            t = a0 ^ a1 ^ a2 ^ a3
            x01 = a0 ^ a1
            x12 = a1 ^ a2
            x23 = a2 ^ a3
            x30 = a3 ^ a0
            x01 = ((x01 << 1) ^ 0x1B) & 0xFF if x01 & 0x80 else (x01 << 1)
            x12 = ((x12 << 1) ^ 0x1B) & 0xFF if x12 & 0x80 else (x12 << 1)
            x23 = ((x23 << 1) ^ 0x1B) & 0xFF if x23 & 0x80 else (x23 << 1)
            x30 = ((x30 << 1) ^ 0x1B) & 0xFF if x30 & 0x80 else (x30 << 1)
            base = c * 4
            out[base] = (a0 ^ t ^ x01) ^ rk[base]
            out[base + 1] = (a1 ^ t ^ x12) ^ rk[base + 1]
            out[base + 2] = (a2 ^ t ^ x23) ^ rk[base + 2]
            out[base + 3] = (a3 ^ t ^ x30) ^ rk[base + 3]
        s = out
    rk14 = round_keys[14]
    return bytes((
        sbox[s[0]] ^ rk14[0], sbox[s[5]] ^ rk14[1], sbox[s[10]] ^ rk14[2], sbox[s[15]] ^ rk14[3],
        sbox[s[4]] ^ rk14[4], sbox[s[9]] ^ rk14[5], sbox[s[14]] ^ rk14[6], sbox[s[3]] ^ rk14[7],
        sbox[s[8]] ^ rk14[8], sbox[s[13]] ^ rk14[9], sbox[s[2]] ^ rk14[10], sbox[s[7]] ^ rk14[11],
        sbox[s[12]] ^ rk14[12], sbox[s[1]] ^ rk14[13], sbox[s[6]] ^ rk14[14], sbox[s[11]] ^ rk14[15],
    ))


_GCM_R = 0xE1 << 120


def _ghash_mul(x, y):
    z, v = 0, y
    for i in range(128):
        if (x >> (127 - i)) & 1:
            z ^= v
        if v & 1:
            v = (v >> 1) ^ _GCM_R
        else:
            v >>= 1
    return z


def _ghash(h_int, aad, ct):
    y = 0
    for data in (aad, ct):
        full = len(data) - (len(data) % 16)
        for i in range(0, full, 16):
            y = _ghash_mul(y ^ int.from_bytes(data[i:i + 16], "big"), h_int)
        rem = len(data) - full
        if rem:
            blk = data[full:] + bytes(16 - rem)
            y = _ghash_mul(y ^ int.from_bytes(blk, "big"), h_int)
    lengths = struct.pack(">QQ", len(aad) * 8, len(ct) * 8)
    y = _ghash_mul(y ^ int.from_bytes(lengths, "big"), h_int)
    return y.to_bytes(16, "big")


def _gctr(round_keys, nonce12, data):
    out = bytearray(len(data))
    ctr = 2
    for i in range(0, len(data), 16):
        ks = _aes256_encrypt_block(round_keys, nonce12 + struct.pack(">I", ctr))
        chunk = data[i:i + 16]
        for j in range(len(chunk)):
            out[i + j] = chunk[j] ^ ks[j]
        ctr = (ctr + 1) & 0xFFFFFFFF
    return bytes(out)


def aes256_gcm_encrypt(key, nonce, plaintext, aad=b""):
    """AES-256-GCM (12-byte nonce). Returns ciphertext || 16-byte tag."""
    if len(key) != 32 or len(nonce) != 12:
        raise ValueError("AES-256-GCM requires 32-byte key and 12-byte nonce")
    rk = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(rk, bytes(16)), "big")
    ct = _gctr(rk, nonce, plaintext)
    s = _ghash(h_int, aad, ct)
    j0_mask = _aes256_encrypt_block(rk, nonce + b"\x00\x00\x00\x01")
    tag = bytes(a ^ b for a, b in zip(j0_mask, s))
    return ct + tag


def aes256_gcm_decrypt(key, nonce, sealed, aad=b""):
    """AES-256-GCM (12-byte nonce). Returns plaintext bytes or None on tag mismatch / bad length."""
    if len(key) != 32 or len(nonce) != 12 or len(sealed) < 16:
        return None
    ct, tag = sealed[:-16], sealed[-16:]
    rk = _aes256_expand_key(key)
    h_int = int.from_bytes(_aes256_encrypt_block(rk, bytes(16)), "big")
    s = _ghash(h_int, aad, ct)
    j0_mask = _aes256_encrypt_block(rk, nonce + b"\x00\x00\x00\x01")
    expected = bytes(a ^ b for a, b in zip(j0_mask, s))
    if not hmac.compare_digest(expected, tag):
        return None
    return _gctr(rk, nonce, ct)


# ---- Pure-Python FIPS 203 ML-KEM-768 -----------------------------------------------------------------------
# Parameters: n = 256, q = 3329, k = 3, eta1 = 2, eta2 = 2, du = 10, dv = 4.
# Reference: NIST FIPS 203 (August 2024), Algorithms 5-18.

_Q = 3329
_K = 3
_N_INV = 3303  # 128^-1 mod 3329


def _bitrev7(x):
    r = 0
    for _ in range(7):
        r = (r << 1) | (x & 1)
        x >>= 1
    return r


_ZETA_NTT = tuple(pow(17, _bitrev7(i), _Q) for i in range(128))
_GAMMA_NTT = tuple(pow(17, 2 * _bitrev7(i) + 1, _Q) for i in range(128))


def _ntt(f):
    a = list(f)
    q = _Q
    zetas = _ZETA_NTT
    i = 1
    length = 128
    while length >= 2:
        start = 0
        while start < 256:
            zeta = zetas[i]
            i += 1
            for j in range(start, start + length):
                t = (zeta * a[j + length]) % q
                a[j + length] = (a[j] - t) % q
                a[j] = (a[j] + t) % q
            start += 2 * length
        length >>= 1
    return a


def _inv_ntt(f):
    a = list(f)
    q = _Q
    zetas = _ZETA_NTT
    i = 127
    length = 2
    while length <= 128:
        start = 0
        while start < 256:
            zeta = zetas[i]
            i -= 1
            for j in range(start, start + length):
                t = a[j]
                a[j] = (t + a[j + length]) % q
                a[j + length] = (zeta * (a[j + length] - t)) % q
            start += 2 * length
        length <<= 1
    n_inv = _N_INV
    return [(x * n_inv) % q for x in a]


def _mul_ntt(f, g):
    q = _Q
    gammas = _GAMMA_NTT
    h = [0] * 256
    for i in range(128):
        a0, a1 = f[2 * i], f[2 * i + 1]
        b0, b1 = g[2 * i], g[2 * i + 1]
        h[2 * i] = (a0 * b0 + a1 * b1 * gammas[i]) % q
        h[2 * i + 1] = (a0 * b1 + a1 * b0) % q
    return h


def _poly_add(a, b):
    q = _Q
    return [(x + y) % q for x, y in zip(a, b)]


def _poly_sub(a, b):
    q = _Q
    return [(x - y) % q for x, y in zip(a, b)]


def _sample_ntt(seed34):
    q = _Q
    size = 840
    while True:
        buf = hashlib.shake_128(seed34).digest(size)
        a = []
        idx = 0
        limit = len(buf) - 2
        while len(a) < 256 and idx < limit:
            b0, b1, b2 = buf[idx], buf[idx + 1], buf[idx + 2]
            idx += 3
            d1 = b0 | ((b1 & 0x0F) << 8)
            d2 = (b1 >> 4) | (b2 << 4)
            if d1 < q:
                a.append(d1)
            if d2 < q and len(a) < 256:
                a.append(d2)
        if len(a) == 256:
            return a
        size *= 2


def _sample_cbd2(buf128):
    # eta = 2: 4 bits per coefficient (LSB first in each byte)
    q = _Q
    f = [0] * 256
    for i in range(128):
        b = buf128[i]
        x0 = (b & 1) + ((b >> 1) & 1)
        y0 = ((b >> 2) & 1) + ((b >> 3) & 1)
        f[2 * i] = (x0 - y0) % q
        x1 = ((b >> 4) & 1) + ((b >> 5) & 1)
        y1 = ((b >> 6) & 1) + ((b >> 7) & 1)
        f[2 * i + 1] = (x1 - y1) % q
    return f


def _prf2(sigma, nonce_byte):
    return hashlib.shake_256(sigma + bytes([nonce_byte])).digest(128)


def _compress(poly, d):
    shift = 1 << (d + 1)
    mask = (1 << d) - 1
    return [((x * shift + _Q) // (2 * _Q)) & mask for x in poly]


def _decompress(poly, d):
    half = 1 << (d - 1)
    return [(y * _Q + half) >> d for y in poly]


def _byte_encode(poly, d):
    mask = (1 << d) - 1
    acc = 0
    for idx in range(255, -1, -1):
        acc = (acc << d) | (poly[idx] & mask)
    return acc.to_bytes(32 * d, "little")


def _byte_decode(data, d, strict_q=False):
    if len(data) != 32 * d:
        raise ValueError("bad encoded poly length")
    acc = int.from_bytes(data, "little")
    mask = (1 << d) - 1
    if d == 12:
        out = []
        for idx in range(256):
            v = (acc >> (idx * 12)) & mask
            if strict_q and v >= _Q:
                raise ValueError("non-canonical 12-bit coefficient")
            out.append(v % _Q)
        return out
    return [(acc >> (idx * d)) & mask for idx in range(256)]


def _kpke_keygen(d32):
    g = hashlib.sha3_512(d32 + bytes([_K])).digest()
    rho, sigma = g[:32], g[32:]
    a_hat = [[_sample_ntt(rho + bytes([j, i])) for j in range(_K)] for i in range(_K)]
    s_hat = [_ntt(_sample_cbd2(_prf2(sigma, i))) for i in range(_K)]
    e_hat = [_ntt(_sample_cbd2(_prf2(sigma, _K + i))) for i in range(_K)]
    t_hat = []
    for i in range(_K):
        acc = e_hat[i]
        for j in range(_K):
            acc = _poly_add(acc, _mul_ntt(a_hat[i][j], s_hat[j]))
        t_hat.append(acc)
    ek_pke = b"".join(_byte_encode(t_hat[i], 12) for i in range(_K)) + rho
    dk_pke = b"".join(_byte_encode(s_hat[i], 12) for i in range(_K))
    return ek_pke, dk_pke


def _kpke_encrypt(ek_pke, m32, r32):
    t_hat = [_byte_decode(ek_pke[i * 384:(i + 1) * 384], 12, strict_q=True) for i in range(_K)]
    rho = ek_pke[384 * _K:]
    a_hat = [[_sample_ntt(rho + bytes([j, i])) for j in range(_K)] for i in range(_K)]
    y_hat = [_ntt(_sample_cbd2(_prf2(r32, i))) for i in range(_K)]
    e1 = [_sample_cbd2(_prf2(r32, _K + i)) for i in range(_K)]
    e2 = _sample_cbd2(_prf2(r32, 2 * _K))
    u = []
    for i in range(_K):
        acc = [0] * 256
        for j in range(_K):
            acc = _poly_add(acc, _mul_ntt(a_hat[j][i], y_hat[j]))
        u.append(_poly_add(_inv_ntt(acc), e1[i]))
    mu = _decompress(_byte_decode(m32, 1), 1)
    v_acc = [0] * 256
    for i in range(_K):
        v_acc = _poly_add(v_acc, _mul_ntt(t_hat[i], y_hat[i]))
    v = _poly_add(_poly_add(_inv_ntt(v_acc), e2), mu)
    c1 = b"".join(_byte_encode(_compress(u[i], 10), 10) for i in range(_K))
    c2 = _byte_encode(_compress(v, 4), 4)
    return c1 + c2


def _kpke_decrypt(dk_pke, ct):
    u = [_decompress(_byte_decode(ct[i * 320:(i + 1) * 320], 10), 10) for i in range(_K)]
    v = _decompress(_byte_decode(ct[320 * _K:], 4), 4)
    s_hat = [_byte_decode(dk_pke[i * 384:(i + 1) * 384], 12) for i in range(_K)]
    acc = [0] * 256
    for i in range(_K):
        acc = _poly_add(acc, _mul_ntt(s_hat[i], _ntt(u[i])))
    w = _poly_sub(v, _inv_ntt(acc))
    return _byte_encode(_compress(w, 1), 1)


def ml_kem_768_ek_valid(ek):
    """FIPS 203 section 7.2 encapsulation key validation."""
    if not isinstance(ek, (bytes, bytearray)) or len(ek) != KEM_PK_LEN:
        return False
    try:
        for i in range(_K):
            _byte_decode(ek[i * 384:(i + 1) * 384], 12, strict_q=True)
        return True
    except ValueError:
        return False


def ml_kem_768_keygen_from_coins(d32, z32):
    """FIPS 203 Algorithm 16 ML-KEM.KeyGen_internal for ML-KEM-768 -> (ek: 1184 B, dk: 2400 B)."""
    if len(d32) != 32 or len(z32) != 32:
        raise ValueError("ML-KEM-768 keygen requires 32-byte d and z")
    ek_pke, dk_pke = _kpke_keygen(d32)
    h_ek = hashlib.sha3_256(ek_pke).digest()
    return ek_pke, dk_pke + ek_pke + h_ek + z32


def ml_kem_768_encaps_from_coins(ek, m32):
    """FIPS 203 Algorithm 17 ML-KEM.Encaps_internal for ML-KEM-768 -> (ct: 1088 B, ss: 32 B)."""
    if not ml_kem_768_ek_valid(ek) or len(m32) != 32:
        raise ValueError("invalid ML-KEM-768 encapsulation key or randomness")
    h_ek = hashlib.sha3_256(ek).digest()
    kr = hashlib.sha3_512(m32 + h_ek).digest()
    ss, r = kr[:32], kr[32:]
    ct = _kpke_encrypt(ek, m32, r)
    return ct, ss


def ml_kem_768_encaps(ek):
    return ml_kem_768_encaps_from_coins(ek, secrets.token_bytes(32))


def ml_kem_768_decaps(dk, ct):
    """FIPS 203 Algorithm 18 ML-KEM.Decaps_internal for ML-KEM-768 -> 32-byte shared secret."""
    if len(dk) != KEM_SK_LEN or len(ct) != KEM_CT_LEN:
        raise ValueError("invalid ML-KEM-768 decapsulation key or ciphertext length")
    dk_pke = dk[:1152]
    ek_pke = dk[1152:2336]
    h = dk[2336:2368]
    z = dk[2368:2400]
    if not hmac.compare_digest(hashlib.sha3_256(ek_pke).digest(), h):
        raise ValueError("invalid ML-KEM-768 decapsulation key hash")
    m_prime = _kpke_decrypt(dk_pke, ct)
    kr_prime = hashlib.sha3_512(m_prime + h).digest()
    k_prime, r_prime = kr_prime[:32], kr_prime[32:]
    k_bar = hashlib.shake_256(z + ct).digest(32)
    ct_prime = _kpke_encrypt(ek_pke, m_prime, r_prime)
    return k_prime if hmac.compare_digest(ct, ct_prime) else k_bar


# ---- LNS Gate v1 protocol primitives (the browser contract, section 2) -----------------------------------

def prev_epoch_key(epoch_key):
    if len(epoch_key) != 32:
        raise ValueError("epoch key must be 32 bytes")
    return hashlib.sha256(PREV_DOMAIN + epoch_key).digest()


def derive_older_epoch_key(epoch_key, from_epoch, target_epoch):
    if len(epoch_key) != 32 or target_epoch < 1 or target_epoch > from_epoch:
        return None
    steps = from_epoch - target_epoch
    if steps > MAX_EPOCH_STEPS:
        return None
    cur = bytes(epoch_key)
    for _ in range(steps):
        cur = prev_epoch_key(cur)
    return cur


def compute_head_commit(epoch_key):
    if len(epoch_key) != 32:
        raise ValueError("epoch key must be 32 bytes")
    return hashlib.sha256(HEAD_DOMAIN + epoch_key).digest()


def _wrap_aad(token_id, epoch):
    return WRAP_DOMAIN + token_id + struct.pack("<I", epoch)


def wrap_epoch_key(holder_ek, token_id, epoch, epoch_key, encaps_coins=None):
    """Wraps 32-byte K(epoch) to a ticket's 1184-byte ML-KEM-768 holder_key -> 1141-byte sealed blob."""
    if len(token_id) != 32 or len(epoch_key) != 32 or not (1 <= epoch <= 0xFFFFFFFF):
        raise ValueError("invalid wrap arguments")
    ct, ss = (ml_kem_768_encaps_from_coins(holder_ek, encaps_coins) if encaps_coins is not None
              else ml_kem_768_encaps(holder_ek))
    wrap_key = hashlib.sha256(WRAP_DOMAIN + ss).digest()
    wrapped = aes256_gcm_encrypt(wrap_key, bytes(12), epoch_key, _wrap_aad(token_id, epoch))
    assert len(wrapped) == WRAPPED_KEY_LEN
    return bytes([WRAP_VERSION]) + struct.pack("<I", epoch) + ct + wrapped


def unwrap_epoch_key(holder_dk, token_id, wrap_bytes):
    """Unwraps a 1141-byte sealed/ring wrap using holder_dk. Returns (epoch, key32) or None."""
    if len(holder_dk) != KEM_SK_LEN or len(token_id) != 32 or len(wrap_bytes) != SEALED_WRAP_LEN:
        return None
    if wrap_bytes[0] != WRAP_VERSION:
        return None
    epoch = struct.unpack_from("<I", wrap_bytes, 1)[0]
    if epoch < 1:
        return None
    kem_ct = wrap_bytes[5:5 + KEM_CT_LEN]
    wrapped_key = wrap_bytes[5 + KEM_CT_LEN:]
    try:
        ss = ml_kem_768_decaps(holder_dk, kem_ct)
    except Exception:
        return None
    wrap_key = hashlib.sha256(WRAP_DOMAIN + ss).digest()
    plain = aes256_gcm_decrypt(wrap_key, bytes(12), wrapped_key, _wrap_aad(token_id, epoch))
    if plain is None or len(plain) != 32:
        return None
    return epoch, plain


def encode_ring(collection_id, epoch, head_commit, entries):
    """Encodes an unsharded LNSR1 binary ring. entries: iterable of (token_id32, kem_ct1088, wrapped_key48)."""
    if len(collection_id) != 32 or len(head_commit) != 32 or not (1 <= epoch <= 0xFFFFFFFF):
        raise ValueError("invalid ring header")
    ordered = sorted(entries, key=lambda e: e[0])
    out = bytearray(RING_MAGIC + bytes([RING_VERSION]) + collection_id
                    + struct.pack("<I", epoch) + head_commit + struct.pack("<I", len(ordered)))
    for token_id, kem_ct, wrapped_key in ordered:
        if len(token_id) != 32 or len(kem_ct) != KEM_CT_LEN or len(wrapped_key) != WRAPPED_KEY_LEN:
            raise ValueError("invalid ring entry")
        out.extend(token_id)
        out.extend(kem_ct)
        out.extend(wrapped_key)
    return bytes(out)


def decode_ring(data):
    """Decodes an LNSR1 binary ring -> dict {collection_id, epoch, head_commit, entries: [(token_id, kem, wrapped)]}."""
    if not isinstance(data, (bytes, bytearray)) or len(data) < RING_HEADER_LEN:
        raise ValueError("ring too short")
    if data[:5] != RING_MAGIC or data[5] != RING_VERSION:
        raise ValueError("bad ring magic or version")
    collection_id = bytes(data[6:38])
    epoch = struct.unpack_from("<I", data, 38)[0]
    head_commit = bytes(data[42:74])
    count = struct.unpack_from("<I", data, 74)[0]
    if epoch < 1 or len(data) != RING_HEADER_LEN + count * RING_ENTRY_LEN:
        raise ValueError("ring length mismatch")
    entries = []
    off = RING_HEADER_LEN
    prev_tid = None
    for _ in range(count):
        tid = bytes(data[off:off + 32])
        if prev_tid is not None and tid <= prev_tid:
            raise ValueError("ring entries not strictly sorted")
        prev_tid = tid
        kem = bytes(data[off + 32:off + 32 + KEM_CT_LEN])
        wrapped = bytes(data[off + 32 + KEM_CT_LEN:off + RING_ENTRY_LEN])
        entries.append((tid, kem, wrapped))
        off += RING_ENTRY_LEN
    return {"collection_id": collection_id, "epoch": epoch, "head_commit": head_commit, "entries": entries}


def derive_file_key(file_epoch_key, canonical_site_path):
    return hashlib.sha256(FILE_KEY_DOMAIN + file_epoch_key + canonical_site_path.encode("utf-8")).digest()


def build_file_aad(canonical_site_path, file_epoch):
    return FILE_AAD_DOMAIN + canonical_site_path.encode("utf-8") + struct.pack("<I", file_epoch)


def derive_map_key(map_epoch_key, canonical_folder_path):
    return hashlib.sha256(MAP_KEY_DOMAIN + map_epoch_key + canonical_folder_path.encode("utf-8")).digest()


def build_map_aad(canonical_folder_path, map_epoch):
    return MAP_AAD_DOMAIN + canonical_folder_path.encode("utf-8") + struct.pack("<I", map_epoch)


def encrypt_lnsg1(epoch, key, aad, plaintext, nonce=None):
    if not (1 <= epoch <= 0xFFFFFFFF):
        raise ValueError("bad epoch")
    iv = nonce if nonce is not None else secrets.token_bytes(12)
    if len(iv) != 12:
        raise ValueError("LNSG1 nonce must be 12 bytes")
    sealed = aes256_gcm_encrypt(key, iv, plaintext, aad)
    return LNSG1_MAGIC + struct.pack("<I", epoch) + iv + sealed


def decrypt_lnsg1(blob, key, aad):
    if not isinstance(blob, (bytes, bytearray)) or len(blob) < LNSG1_HEADER_LEN + 16:
        return None
    if blob[:5] != LNSG1_MAGIC:
        return None
    nonce = bytes(blob[9:21])
    return aes256_gcm_decrypt(key, nonce, bytes(blob[21:]), aad)


# ---- Holder key derivation (never touches viewing secret key vsk) ------------------------------------------

def derive_holder_keypair(gate_seed, collection_id, holding_index):
    """Derives an unlinkable ML-KEM-768 key pair (ek: 1184 B, dk: 2400 B) for holding `n` of `collection_id`.

    Browser contract 3.3: the FIPS 203 seed `d || z` is
    SHA-512("lns-gate/v1/holder" || wallet_secret || collection_id || u64le(n)). `n` is a per-collection
    counter the wallet bumps for each new holding (not the token id: a first-sale token id hashes the key).
    """
    if len(gate_seed) != 32 or len(collection_id) != 32 or not (0 <= holding_index <= 0xFFFFFFFFFFFFFFFF):
        raise ValueError("invalid holder key derivation parameters")
    dz = hashlib.sha512(HOLDER_DOMAIN + bytes(gate_seed) + bytes(collection_id)
                        + struct.pack("<Q", holding_index)).digest()
    return ml_kem_768_keygen_from_coins(dz[:32], dz[32:])


def gate_seed_from_leader_secret(leader_secret):
    """Derives the 32-byte LNS gate master seed from the node wallet's LeaderFunding secret."""
    if not isinstance(leader_secret, (bytes, bytearray)) or len(leader_secret) != 32:
        raise ValueError("leader secret must be 32 bytes")
    return hkdf_sha256(bytes(leader_secret), b"", GATE_SEED_LABEL, 32)


# ---- lez_nft v3 Borsh record decoders (best-effort, lez_nft v3 branch gate-v1) -------
# Note: exact field ordering against nft/core/src/lib.rs should be verified when integrating with a live
# lez_nft v3 deployment.

class _Borsh:
    def __init__(self, data):
        self.b, self.i = bytes(data), 0

    def take(self, n):
        if n < 0 or self.i + n > len(self.b):
            raise ValueError("truncated borsh")
        self.i += n
        return self.b[self.i - n:self.i]

    def u8(self): return self.take(1)[0]
    def u32(self): return int.from_bytes(self.take(4), "little")
    def u64(self): return int.from_bytes(self.take(8), "little")
    def u128(self): return int.from_bytes(self.take(16), "little")
    def flag(self):
        v = self.u8()
        if v > 1:
            raise ValueError("bad bool")
        return v == 1

    def byte_vec(self, cap):
        n = self.u32()
        if n > cap:
            raise ValueError("vec exceeds cap")
        return self.take(n)

    def opt(self, fn):
        tag = self.u8()
        if tag == 0:
            return None
        if tag == 1:
            return fn()
        raise ValueError("bad option tag")

    def done(self):
        if self.i != len(self.b):
            raise ValueError("trailing bytes")


def decode_v3_collection_record(raw):
    """Decodes a lez_nft v3 CollectionRecord (gated, terms, head_commit, head_epoch)."""
    r = _Borsh(raw)
    version = r.u8()
    creator = r.take(32)
    supply = r.u32()
    max_supply = r.opt(r.u32)
    mint_price = r.u128()
    content = r.byte_vec(8192)
    gated = r.flag()
    tcount = r.u32()
    if tcount > 16:
        raise ValueError("too many terms")
    terms = [{"duration_ms": r.u64(), "price": str(r.u128())} for _ in range(tcount)]
    head_commit = r.opt(lambda: r.take(32).hex())
    head_epoch = r.u32()
    r.done()
    return {"version": version, "creator": creator.hex(), "supply": supply, "max_supply": max_supply,
            "mint_price": str(mint_price), "content": content.decode("utf-8", "replace"),
            "gated": gated, "terms": terms, "head_commit": head_commit, "head_epoch": head_epoch}


def decode_v3_nft_record(raw):
    """Decodes a lez_nft v3 NftRecord (owner, collection/serial, expires, sealed, holder_key, ask)."""
    r = _Borsh(raw)
    version = r.u8()
    owner_tag = r.take(32)
    collection = r.opt(lambda: (r.take(32).hex(), r.u32()))
    expires = r.opt(r.u64)
    content = r.byte_vec(8192)
    sealed = r.byte_vec(8192)
    holder_key = r.opt(lambda: r.byte_vec(KEM_PK_LEN))
    ask = r.opt(r.u128)
    r.done()
    return {"version": version, "owner_tag": owner_tag.hex(),
            "collection_id": collection[0] if collection else None,
            "serial": collection[1] if collection else 0,
            "expires_ms": expires, "content": content.decode("utf-8", "replace"),
            "sealed": sealed, "holder_key": holder_key,
            "ask": str(ask) if ask is not None else None}


# ---- GateWallet: local ticket portfolio, decrypt-only unwrap, RAM-only cache -------------------------------

class GateWallet:
    """Wallet-side LNS gate manager (decrypt-only).

    - `data_dir`: app wallet data directory (`files/wallet`).
    - `seed_provider`: callable returning the 32-byte gate master seed (or None if unavailable; falls back
      to a 0600 seed file inside `<data_dir>/.lez04-wallet/gate-seed` for standalone/restored wallets).
    - `clock_ms`: callable returning current wall-clock Unix time in milliseconds.

    Security invariants:
    - Never returns or logs private keys (`HK_sk`, `gate_seed`) or ML-KEM shared secrets.
    - Refuses wraps for any `token_id` not held in this wallet's portfolio.
    - Refuses when no ticket is held or when all held tickets are expired (`now_ms >= expires_ms`).
    - Unwrapped content epoch keys `K(epoch)` live in RAM only, keyed by `(site_name, root_sha256, collection_id)`,
      and are zeroized immediately on `clear_cache()` (called on every wallet lock).
    """

    def __init__(self, data_dir, seed_provider=None, clock_ms=lambda: int(time.time() * 1000)):
        self.data_dir = data_dir
        self._seed_provider = seed_provider
        self.clock_ms = clock_ms
        self.home = os.path.join(data_dir, ".lez04-wallet")
        self.seed_file = os.path.join(self.home, "gate-seed")
        self.holdings_file = os.path.join(self.home, "gate-holdings.json")
        self.tickets_file = os.path.join(data_dir, "wallet-gate-tickets.json")
        self._lock = threading.Lock()
        # RAM-only cache: (site_name, root_sha256, collection_id_hex) ->
        #   {"epoch": int, "key": bytearray(32), "token_id": str, "expires_ms": int|None, "head_commit": str|None}
        self._cache = {}

    def clear_cache(self):
        """Zeroizes and drops all cached epoch keys from RAM (called on wallet lock / shutdown)."""
        with self._lock:
            for entry in self._cache.values():
                _zeroize(entry.get("key"))
            self._cache.clear()

    def _ensure_home(self):
        os.makedirs(self.home, mode=0o700, exist_ok=True)
        try:
            os.chmod(self.home, 0o700)
        except OSError:
            pass

    def _gate_seed(self, create=False):
        """Returns the 32-byte gate master seed in memory, or None. Never logged."""
        if callable(self._seed_provider):
            try:
                s = self._seed_provider()
                if isinstance(s, (bytes, bytearray)) and len(s) == 32:
                    return bytes(s)
            except Exception:
                pass
        try:
            with open(self.seed_file, "rb") as f:
                raw = f.read(128)
            if len(raw) == 32:
                return raw
            trimmed = raw.strip()
            if len(trimmed) == 64:
                return bytes.fromhex(trimmed.decode("ascii"))
        except Exception:
            pass
        if not create:
            return None
        self._ensure_home()
        raw = secrets.token_bytes(32)
        tmp = self.seed_file + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as f:
            f.write(raw)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, self.seed_file)
        return raw

    def _load_json(self, path, default):
        try:
            with open(path) as f:
                d = json.load(f)
            return d if isinstance(d, type(default)) else default
        except Exception:
            return default

    def _save_json(self, path, obj):
        os.makedirs(os.path.dirname(path) or ".", mode=0o700, exist_ok=True)
        tmp = path + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(obj, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)

    # ---- Holder keys (public index metadata only; secret keys re-derived on demand) ----

    def new_holder_key(self, collection_hex):
        """Derives a fresh unlinkable 1184-byte ML-KEM-768 public key for `collection_hex`."""
        cid = _norm_hex64(collection_hex)
        if not cid:
            return {"status": "error", "error": "Invalid collection ID."}
        with self._lock:
            seed = self._gate_seed(create=True)
            if seed is None:
                return {"status": "error", "error": "Wallet seed is not ready."}
            holdings = self._load_json(self.holdings_file, {})
            entries = holdings.get(cid)
            if not isinstance(entries, list):
                entries = []
            next_index = (max((int(e.get("index", -1)) for e in entries if isinstance(e, dict)), default=-1) + 1)
            ek, dk = derive_holder_keypair(seed, bytes.fromhex(cid), next_index)
            del dk, seed
            pk_hex = ek.hex()
            entries.append({"index": next_index, "holder_key": pk_hex})
            holdings[cid] = entries[-MAX_HOLDINGS_PER_COLLECTION:]
            self._ensure_home()
            self._save_json(self.holdings_file, holdings)
            return {"status": "ok", "collection_id": cid, "index": next_index, "holder_key": pk_hex}

    def _holder_dk_for(self, cid_hex, holder_key_hex=None, holding_index=None):
        """Re-derives the ML-KEM-768 decapsulation key in memory for a holding of `cid_hex`. Never returned externally."""
        seed = self._gate_seed(create=False)
        if seed is None:
            return None
        cid_bytes = bytes.fromhex(cid_hex)
        # 1. Explicit holding_index on the ticket record
        if isinstance(holding_index, int) and not isinstance(holding_index, bool) and 0 <= holding_index <= 0xFFFFFFFF:
            ek, dk = derive_holder_keypair(seed, cid_bytes, holding_index)
            if holder_key_hex is None or ek.hex() == holder_key_hex.lower():
                return dk
        # 2. Match holder_key against recorded holdings
        if isinstance(holder_key_hex, str) and len(holder_key_hex) == KEM_PK_LEN * 2:
            want = holder_key_hex.lower()
            holdings = self._load_json(self.holdings_file, {})
            for e in holdings.get(cid_hex, []):
                if isinstance(e, dict) and str(e.get("holder_key", "")).lower() == want:
                    idx = e.get("index")
                    if isinstance(idx, int) and not isinstance(idx, bool) and 0 <= idx <= 0xFFFFFFFF:
                        ek, dk = derive_holder_keypair(seed, cid_bytes, idx)
                        if ek.hex() == want:
                            return dk
            # 3. Restore fallback for a ticket not yet in holdings_file: counters up to 20 past the highest recorded one
            recorded = [e.get("index") for e in holdings.get(cid_hex, []) if isinstance(e, dict)]
            top = max((i for i in recorded if isinstance(i, int) and not isinstance(i, bool)), default=-1)
            for idx in range(top + 1 + RESTORE_MISS_LIMIT):
                ek, dk = derive_holder_keypair(seed, cid_bytes, idx)
                if ek.hex() == want:
                    return dk
        return None

    def restore_holdings(self, collection_hex, chain_holder_keys):
        """Seed restore (browser contract 3.2): derive n = 0, 1, 2, ... and match each public key against the
        `holder_key`s of tokens and offers on chain, stopping after 20 misses in a row. Records each match as a
        holding (public key + counter only). Returns the matched counters."""
        cid = _norm_hex64(collection_hex)
        if not cid:
            raise ValueError("Invalid collection ID.")
        want = {str(k).lower() for k in chain_holder_keys if isinstance(k, str)}
        with self._lock:
            seed = self._gate_seed(create=False)
            if seed is None:
                return []
            found, misses, n = [], 0, 0
            while misses < RESTORE_MISS_LIMIT:
                ek, dk = derive_holder_keypair(seed, bytes.fromhex(cid), n)
                del dk
                if ek.hex() in want:
                    found.append((n, ek.hex()))
                    misses = 0
                else:
                    misses += 1
                n += 1
            del seed
            holdings = self._load_json(self.holdings_file, {})
            entries = [e for e in holdings.get(cid, []) if isinstance(e, dict)]
            have = {e.get("index") for e in entries}
            entries += [{"index": i, "holder_key": pk} for i, pk in found if i not in have]
            holdings[cid] = sorted(entries, key=lambda e: e.get("index", 0))[-MAX_HOLDINGS_PER_COLLECTION:]
            self._ensure_home()
            self._save_json(self.holdings_file, holdings)
            return [i for i, _ in found]

    # ---- Local ticket portfolio (zero chain RPC on browse) ----

    def _load_portfolio(self):
        d = self._load_json(self.tickets_file, {"tickets": [], "collections": {}})
        tickets = d.get("tickets") if isinstance(d.get("tickets"), list) else []
        collections = d.get("collections") if isinstance(d.get("collections"), dict) else {}
        return {"tickets": tickets, "collections": collections}

    def save_ticket(self, ticket):
        """Records/updates a ticket summary in the local portfolio (public metadata + sealed wrap, no private keys)."""
        cid = _norm_hex64(ticket.get("collection_id"))
        tid = _norm_hex64(ticket.get("token_id"))
        if not cid or not tid:
            raise ValueError("ticket requires 64-hex collection_id and token_id")
        row = {
            "collection_id": cid,
            "token_id": tid,
            "serial": int(ticket.get("serial") or 0),
            "expires_ms": int(ticket["expires_ms"]) if ticket.get("expires_ms") is not None else None,
            "sealed_b64": ticket.get("sealed_b64") or (
                base64.b64encode(ticket["sealed"]).decode("ascii") if isinstance(ticket.get("sealed"), (bytes, bytearray)) else ""
            ),
            "holder_key": str(ticket.get("holder_key") or "").lower(),
            "holding_index": ticket.get("holding_index"),
            "active": ticket.get("active", True) is True,
        }
        with self._lock:
            p = self._load_portfolio()
            p["tickets"] = [t for t in p["tickets"] if not (isinstance(t, dict) and t.get("token_id") == tid)]
            p["tickets"].append(row)
            self._save_json(self.tickets_file, p)

    def save_collection_info(self, collection_id, info):
        """Records cached collection metadata (title, listing_url, terms, head_commit, head_epoch)."""
        cid = _norm_hex64(collection_id)
        if not cid or not isinstance(info, dict):
            raise ValueError("bad collection info")
        with self._lock:
            p = self._load_portfolio()
            p["collections"][cid] = {
                "title": str(info.get("title") or "")[:120],
                "listing_url": str(info.get("listing_url") or "")[:512] or None,
                "terms": info.get("terms") if isinstance(info.get("terms"), list) else [],
                "head_commit": _norm_hex64(info.get("head_commit")),
                "head_epoch": int(info.get("head_epoch") or 0),
            }
            self._save_json(self.tickets_file, p)

    def _tickets_for_collection(self, cid_hex):
        p = self._load_portfolio()
        out = []
        for t in p["tickets"]:
            if not isinstance(t, dict) or t.get("active") is False:
                continue
            if _norm_hex64(t.get("collection_id")) != cid_hex:
                continue
            tid = _norm_hex64(t.get("token_id"))
            if not tid:
                continue
            exp = t.get("expires_ms")
            exp_val = int(exp) if isinstance(exp, int) and not isinstance(exp, bool) else None
            out.append({
                "collection_id": cid_hex,
                "token_id": tid,
                "serial": int(t.get("serial") or 0),
                "expires_ms": exp_val,
                "sealed_b64": t.get("sealed_b64") if isinstance(t.get("sealed_b64"), str) else "",
                "holder_key": str(t.get("holder_key") or "").lower(),
                "holding_index": t.get("holding_index"),
            })
        return out, p["collections"].get(cid_hex)

    def tickets_for_browser(self, collection_hex):
        """Decrypt-only metadata lookup: local portfolio only, zero chain RPC, no private keys."""
        cid = _norm_hex64(collection_hex)
        if not cid:
            return {"status": "error", "error": "Invalid collection ID."}
        tickets, col = self._tickets_for_collection(cid)
        summaries = [{
            "token_id": t["token_id"],
            "serial": t["serial"],
            "expires_ms": t["expires_ms"],
            "has_sealed": bool(t["sealed_b64"]),
        } for t in tickets]
        return {
            "status": "ok",
            "collection_id": cid,
            "tickets": summaries,
            "collection": col or {},
        }

    def unwrap_for_browser(self, req):
        """Decrypt-only content key unwrap for the LNS Browser.

        Request dict:
          site_name: str
          root_sha256: 64-hex str (cache key per site per publish)
          collection_id: 64-hex str
          ring_epoch: optional int
          ring_head_commit: optional 64-hex str
          ring_wraps: optional list of {"token_id": 64-hex, "wrap_b64": base64(1141 B)}

        Returns dict with status in:
          "ok" (includes epoch, key_b64, token_id, expires_ms, cached),
          "no_ticket", "expired" (includes expires_ms), "head_commit_mismatch",
          "not_in_ring", or "error".
        """
        if not isinstance(req, dict):
            return {"status": "error", "error": "Bad request."}
        site_name = str(req.get("site_name") or "").strip().lower()
        root_sha = _norm_hex64(req.get("root_sha256"))
        cid = _norm_hex64(req.get("collection_id"))
        if not site_name or not root_sha or not cid:
            return {"status": "error", "error": "Missing site_name, root_sha256, or collection_id."}

        ring_epoch = req.get("ring_epoch")
        if ring_epoch is not None and (not isinstance(ring_epoch, int) or isinstance(ring_epoch, bool) or ring_epoch < 1):
            return {"status": "error", "error": "Invalid ring_epoch."}
        ring_commit = _norm_hex64(req.get("ring_head_commit")) if req.get("ring_head_commit") else None

        tickets, col = self._tickets_for_collection(cid)
        listing_url = (col or {}).get("listing_url")
        if not tickets:
            return {"status": "no_ticket", "listing_url": listing_url}

        now = int(self.clock_ms())
        active = [t for t in tickets if t["expires_ms"] is None or now < t["expires_ms"]]
        ended_only = not active
        if ended_only:
            # Browser contract 4.1: keep the ticket that ended last; it still opens pages published before it ended
            # (the browser shows "Your ticket ended" only when the page is in a newer epoch than this key).
            active = [max(tickets, key=lambda t: t["expires_ms"] or 0)]

        # Prefer active ticket with highest expiry (None = non-expiring comes first)
        active.sort(key=lambda t: (t["expires_ms"] is None, t["expires_ms"] or 0), reverse=True)
        cache_key = (site_name, root_sha, cid)

        with self._lock:
            cached = self._cache.get(cache_key)
            if cached is not None:
                # Verify cached ticket is still active and matches ring epoch/commit if given
                c_exp = cached.get("expires_ms")
                still_valid = (ended_only or c_exp is None or now < c_exp) and any(t["token_id"] == cached["token_id"] for t in active)
                epoch_ok = ring_epoch is None or cached["epoch"] >= ring_epoch
                commit_ok = (ring_commit is None or ring_epoch != cached["epoch"]
                             or hmac.compare_digest(compute_head_commit(bytes(cached["key"])).hex(), ring_commit))
                if still_valid and epoch_ok and commit_ok:
                    return {
                        "status": "ok",
                        "epoch": cached["epoch"],
                        "key_b64": base64.b64encode(bytes(cached["key"])).decode("ascii"),
                        "token_id": cached["token_id"],
                        "expires_ms": c_exp,
                        "cached": True,
                    }
                _zeroize(cached.get("key"))
                self._cache.pop(cache_key, None)

        # Index ring wraps by token_id (only wraps for tickets we actually hold will ever be attempted)
        ring_by_tid = {}
        raw_wraps = req.get("ring_wraps")
        if isinstance(raw_wraps, list):
            for w in raw_wraps[:16]:
                if not isinstance(w, dict):
                    continue
                wtid = _norm_hex64(w.get("token_id"))
                wb64 = w.get("wrap_b64")
                if wtid and isinstance(wb64, str) and len(wb64) <= 2048:
                    try:
                        wb = base64.b64decode(wb64, validate=True)
                    except Exception:
                        continue
                    if len(wb) == SEALED_WRAP_LEN:
                        ring_by_tid[wtid] = wb

        best = None       # (epoch, from_ring, key_bytes, token_id, expires_ms)
        saw_commit_mismatch = False

        for t in active:
            dk = self._holder_dk_for(cid, holder_key_hex=t.get("holder_key") or None,
                                     holding_index=t.get("holding_index"))
            if dk is None:
                continue
            tid_bytes = bytes.fromhex(t["token_id"])
            candidates = []
            if t["token_id"] in ring_by_tid:
                candidates.append((True, ring_by_tid[t["token_id"]]))
            if t.get("sealed_b64"):
                try:
                    sb = base64.b64decode(t["sealed_b64"], validate=True)
                    if len(sb) == SEALED_WRAP_LEN:
                        candidates.append((False, sb))
                except Exception:
                    pass
            try:
                for from_ring, wrap_bytes in candidates:
                    opened = unwrap_epoch_key(dk, tid_bytes, wrap_bytes)
                    if opened is None:
                        continue
                    ep, k32 = opened
                    if ring_commit is not None and ring_epoch is not None and ep == ring_epoch:
                        actual_commit = compute_head_commit(k32).hex()
                        if not hmac.compare_digest(actual_commit, ring_commit):
                            saw_commit_mismatch = True
                            continue
                    # Pick higher epoch; tie-break prefers ring entry
                    if best is None or ep > best[0] or (ep == best[0] and from_ring and not best[1]):
                        best = (ep, from_ring, k32, t["token_id"], t["expires_ms"])
            finally:
                del dk

        if best is None:
            if ended_only:
                return {"status": "expired", "expires_ms": active[0]["expires_ms"], "listing_url": listing_url}
            if saw_commit_mismatch:
                return {"status": "head_commit_mismatch", "expires_ms": active[0]["expires_ms"]}
            return {"status": "not_in_ring", "expires_ms": active[0]["expires_ms"]}

        ep, _from_ring, k32, tid_hex, exp_ms = best
        # Verify against cached collection head_commit if present and epoch matches
        col_commit = (col or {}).get("head_commit")
        col_epoch = (col or {}).get("head_epoch")
        if col_commit and col_epoch and ep == col_epoch:
            if not hmac.compare_digest(compute_head_commit(k32).hex(), col_commit):
                return {"status": "head_commit_mismatch", "expires_ms": exp_ms}

        with self._lock:
            if len(self._cache) >= MAX_CACHE_ENTRIES:
                oldest = next(iter(self._cache))
                _zeroize(self._cache[oldest].get("key"))
                del self._cache[oldest]
            self._cache[cache_key] = {
                "epoch": ep,
                "key": bytearray(k32),
                "token_id": tid_hex,
                "expires_ms": exp_ms,
                "head_commit": ring_commit,
            }

        return {
            "status": "ok",
            "epoch": ep,
            "key_b64": base64.b64encode(k32).decode("ascii"),
            "token_id": tid_hex,
            "expires_ms": exp_ms,
            "cached": False,
        }


def _norm_hex64(val):
    if not isinstance(val, str):
        return None
    s = val.strip().lower()
    return s if HEX64_RE.fullmatch(s) else None
