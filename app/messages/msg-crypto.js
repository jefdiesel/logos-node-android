// Vendored for the Logos node web app. Source: https://github.com/jefdiesel/logos-names
// path gateway/app-src/msg-crypto.js at commit 27029987a81e703c88876d967c04a25f4c841681 (main), extended with
// Names Messages v2 (X25519 + ML-KEM-768 hybrid). The import paths below point at the copies beside this file
// (noble-ciphers/, noble-hashes/, noble-post-quantum/) and at ../noble-curves/ (@noble/curves, @noble/ciphers
// and @noble/hashes 2.4.0, @noble/post-quantum 0.7.1 from npm, MIT, each with its LICENSE). Licence of this
// file: MIT or Apache-2.0, see ../names/LICENSE-MIT and ../names/LICENSE-APACHE. To re-vendor, see VENDORED.txt.
// Names Messages, versions 1 and 2: end-to-end encrypted messages to a name.
//
// One module for the phone app and for anything else that speaks the format (the
// test bot imports the same bundled file). Build both browser files from here:
//   cd gateway/app-src && npm install
//   npx rolldown msg-crypto.js --format esm --file ../public/app/msg-crypto.js
//   npx rolldown waku.js --platform browser --format esm --file ../public/app/waku.js
// (rolldown is gateway's; dependencies are pinned in app-src/package.json.)
//
// A name turns messages on with the text entry `msg` = its device's X25519 public
// key in hex (64 characters):  names set-text <name> msg <hex>
// For v2 (post-quantum hybrid), it also publishes `msg.pq.1`..`msg.pq.4` = the
// unpadded base64url of its 1,184-byte ML-KEM-768 encapsulation key (395/395/395/394 chars).
//
// Wire payload v1 (one Waku message):
//   0x01 ‖ ephemeral X25519 public key (32) ‖ nonce (24) ‖ XChaCha20-Poly1305 ciphertext
// Key: HKDF-SHA256(ikm = X25519(ephemeral secret, recipient key),
//                  salt = ephemeral public ‖ recipient public, info = "names/msg/v1"), 32 bytes.
// Associated data: 0x01 ‖ ephemeral public key.
//
// Wire payload v2 (one Waku message):
//   0x02 ‖ ephemeral X25519 public key (32) ‖ ML-KEM-768 ciphertext (1,088) ‖ nonce (24) ‖ XChaCha20-Poly1305 ciphertext
// Key: HKDF-SHA256(ikm = X25519(ephemeral secret, recipient key) ‖ ML-KEM-768 shared secret,
//                  salt = ephemeral public ‖ recipient public ‖ SHA-256(recipient ek), info = "names/msg/v2"), 32 bytes.
// Associated data: 0x02 ‖ ephemeral public key ‖ ML-KEM-768 ciphertext.
//
// Plaintext: JSON { v: 1, from, fromKey, text, ts, auth } (with `p` padding in padded v1 and v2).
//   `auth` proves the sender holds the secret key of `fromKey` (otherwise anyone
//   could write anyone's published key there): HMAC-SHA256 with key
//   HKDF-SHA256(ikm = X25519(sender secret, recipient public), salt = empty,
//   info = "names/msg/v1/auth"), over
//   0x01 ‖ ephemeral public ‖ nonce ‖ utf8(from) ‖ 0x00 ‖ fromKey (32) ‖ utf8(ts) ‖ 0x00 ‖ utf8(text).
//   The recipient can compute the same key, so it proves who sent it to the
//   recipient only, not to anyone else (like a signature would).
// Waku content topic: /names/1/msg-<first 16 hex of SHA-256(recipient public key, 32 raw bytes)>/proto

import { x25519 } from "../noble-curves/ed25519.js";
import { xchacha20poly1305 } from "./noble-ciphers/chacha.js";
import { hkdf } from "./noble-hashes/hkdf.js";
import { hmac } from "./noble-hashes/hmac.js";
import { sha256 } from "./noble-hashes/sha2.js";
import { ml_kem768 } from "./noble-post-quantum/ml-kem.js";

export const MSG_VERSION = 1;
export const MSG_VERSION_V2 = 2;
export const MSG_TEXT_KEY = "msg";
export const PQ_TEXT_KEYS = Object.freeze(["msg.pq.1", "msg.pq.2", "msg.pq.3", "msg.pq.4"]);
export const PQ_PIECE_LENS = Object.freeze([395, 395, 395, 394]);
export const MLKEM_EK_LEN = 1184;
export const MLKEM_DK_LEN = 2400;
export const MLKEM_CT_LEN = 1088;
export const PAD_CLASSES = Object.freeze([512, 2048, 8192, 15872]);
export const MAX_TEXT = 2000;
export const DEFAULT_PEER =
  "/dns4/msg.buggers.online/tcp/443/wss/p2p/16Uiu2HAkxrwXguVQUCPqMyXrn9VuPNce2xoK9Nr7AW2zcHQeS6dg";
export const CLUSTER = { clusterId: 3, numShardsInCluster: 8 };

const INFO = new TextEncoder().encode("names/msg/v1");
const AUTH_INFO = new TextEncoder().encode("names/msg/v1/auth");
const V2_INFO = new TextEncoder().encode("names/msg/v2");
const V2_MLKEM_INFO = new TextEncoder().encode("names/msg/v2/ml-kem-768");
const HEADER_LEN = 1 + 32 + 24;
const V2_AD_LEN = 1 + 32 + MLKEM_CT_LEN;
const V2_HEADER_LEN = V2_AD_LEN + 24;
const TAG_LEN = 16;
const MLKEM_Q = 3329;
const NAME = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;
const utf8 = (text) => new TextEncoder().encode(text);

export const padClass = (n) => PAD_CLASSES.find((c) => c >= n) || null;

/** Valid sender name: a single LNS label (including `msg-<16 hex>`) or a one-level `label.parent` subname. */
export function isValidFrom(from) {
  if (typeof from !== "string") return false;
  if (NAME.test(from)) return true;
  const dot = from.indexOf(".");
  if (dot <= 0 || dot !== from.lastIndexOf(".") || from.length > 62) return false;
  const sub = from.slice(0, dot);
  const parent = from.slice(dot + 1);
  return NAME.test(sub) && NAME.test(parent) && !sub.includes("--") && !parent.includes("--");
}

const B64U = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
const B64U_DEC = new Int8Array(128).fill(-1);
for (let i = 0; i < B64U.length; i++) B64U_DEC[B64U.charCodeAt(i)] = i;

/** Unpadded RFC 4648 base64url encoder. */
export function toBase64Url(bytes) {
  if (!(bytes instanceof Uint8Array)) throw new Error("expected Uint8Array");
  let out = "";
  let i = 0;
  for (; i + 2 < bytes.length; i += 3) {
    const n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
    out += B64U[(n >>> 18) & 63] + B64U[(n >>> 12) & 63] + B64U[(n >>> 6) & 63] + B64U[n & 63];
  }
  const rem = bytes.length - i;
  if (rem === 1) {
    const n = bytes[i];
    out += B64U[n >>> 2] + B64U[(n & 3) << 4];
  } else if (rem === 2) {
    const n = (bytes[i] << 8) | bytes[i + 1];
    out += B64U[n >>> 10] + B64U[(n >>> 4) & 63] + B64U[(n & 15) << 2];
  }
  return out;
}

/** Strict canonical unpadded base64url decoder; returns null on invalid input or non-zero trailing bits. */
export function fromBase64Url(str) {
  if (typeof str !== "string") return null;
  const len = str.length;
  const rem = len & 3;
  if (rem === 1) return null;
  const full = len >>> 2;
  const out = new Uint8Array(full * 3 + (rem === 2 ? 1 : rem === 3 ? 2 : 0));
  let s = 0;
  let o = 0;
  for (let i = 0; i < full; i++) {
    const c0 = str.charCodeAt(s++), c1 = str.charCodeAt(s++), c2 = str.charCodeAt(s++), c3 = str.charCodeAt(s++);
    if ((c0 | c1 | c2 | c3) >= 128) return null;
    const v0 = B64U_DEC[c0], v1 = B64U_DEC[c1], v2 = B64U_DEC[c2], v3 = B64U_DEC[c3];
    if ((v0 | v1 | v2 | v3) < 0) return null;
    out[o++] = (v0 << 2) | (v1 >>> 4);
    out[o++] = ((v1 & 15) << 4) | (v2 >>> 2);
    out[o++] = ((v2 & 3) << 6) | v3;
  }
  if (rem === 2) {
    const c0 = str.charCodeAt(s++), c1 = str.charCodeAt(s++);
    if ((c0 | c1) >= 128) return null;
    const v0 = B64U_DEC[c0], v1 = B64U_DEC[c1];
    if ((v0 | v1) < 0 || (v1 & 15) !== 0) return null;
    out[o++] = (v0 << 2) | (v1 >>> 4);
  } else if (rem === 3) {
    const c0 = str.charCodeAt(s++), c1 = str.charCodeAt(s++), c2 = str.charCodeAt(s++);
    if ((c0 | c1 | c2) >= 128) return null;
    const v0 = B64U_DEC[c0], v1 = B64U_DEC[c1], v2 = B64U_DEC[c2];
    if ((v0 | v1 | v2) < 0 || (v2 & 3) !== 0) return null;
    out[o++] = (v0 << 2) | (v1 >>> 4);
    out[o++] = ((v1 & 15) << 4) | (v2 >>> 2);
  }
  return out;
}

/** FIPS 203 Section 7.2 ML-KEM-768 encapsulation key check: 1,184 bytes and every 12-bit coefficient < 3329. */
export function isValidMlkemEk(ek) {
  if (!(ek instanceof Uint8Array) || ek.length !== MLKEM_EK_LEN) return false;
  for (let i = 0; i < 1152; i += 3) {
    const b0 = ek[i], b1 = ek[i + 1], b2 = ek[i + 2];
    const d1 = b0 | ((b1 & 0x0f) << 8);
    const d2 = (b1 >>> 4) | (b2 << 4);
    if (d1 >= MLKEM_Q || d2 >= MLKEM_Q) return false;
  }
  return true;
}

/** Deterministic ML-KEM-768 key pair `{ ek, dk }` from the 32-byte Ed25519 messaging seed. */
export function mlkemKeysFromSeed(seed) {
  if (!(seed instanceof Uint8Array) || seed.length !== 32) throw new Error("seed must be 32 bytes");
  const dz = hkdf(sha256, seed, new Uint8Array(32), V2_MLKEM_INFO, 64);
  try {
    const { publicKey: ek, secretKey: dk } = ml_kem768.keygen(dz);
    return { ek, dk };
  } finally {
    dz.fill(0);
  }
}

/** The four `msg.pq.1`..`msg.pq.4` text entries (395, 395, 395, 394 base64url chars) for `ek`. */
export function pqEntries(ek) {
  if (!isValidMlkemEk(ek)) throw new Error("invalid ML-KEM-768 public key");
  const encoded = toBase64Url(ek);
  return {
    "msg.pq.1": encoded.slice(0, 395),
    "msg.pq.2": encoded.slice(395, 790),
    "msg.pq.3": encoded.slice(790, 1185),
    "msg.pq.4": encoded.slice(1185, 1579),
  };
}

/** Reads and validates a name's v2 ML-KEM-768 encapsulation key from its text entries, or returns null. */
export function pqKeyFromEntries(texts) {
  if (!texts || typeof texts !== "object") return null;
  if (!Object.prototype.hasOwnProperty.call(texts, MSG_TEXT_KEY)) return null;
  if (parseMsgKey(texts[MSG_TEXT_KEY]) === null) return null;
  let joined = "";
  for (const k of PQ_TEXT_KEYS) {
    if (!Object.prototype.hasOwnProperty.call(texts, k)) return null;
    const part = texts[k];
    if (typeof part !== "string" || part.length === 0) return null;
    joined += part;
  }
  const ek = fromBase64Url(joined);
  return ek && isValidMlkemEk(ek) ? ek : null;
}

export function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

export function fromHex(hex) {
  if (typeof hex !== "string" || !/^(?:[0-9a-fA-F]{2})*$/.test(hex)) throw new Error("not hex");
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(2 * i, 2 * i + 2), 16);
  return out;
}

function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) {
    out.set(p, at);
    at += p.length;
  }
  return out;
}

function equal(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

/** X25519 shared secret, refusing the all-zero result of a low-order key. */
function dh(secretKey, publicKey) {
  const shared = x25519.getSharedSecret(secretKey, publicKey);
  if (shared.every((b) => b === 0)) throw new Error("bad public key");
  return shared;
}

/** A new device messaging key pair: { secretKey, publicKey }, 32 bytes each. */
export function newKeyPair() {
  const secretKey = x25519.utils.randomSecretKey();
  return { secretKey, publicKey: x25519.getPublicKey(secretKey) };
}

export function publicKeyOf(secretKey) {
  return x25519.getPublicKey(secretKey);
}

/** The 32-byte key in a name's `msg` entry, or null when it isn't one. */
export function parseMsgKey(value) {
  const hex = typeof value === "string" ? value.trim().toLowerCase() : "";
  return /^[0-9a-f]{64}$/.test(hex) ? fromHex(hex) : null;
}

/** The Waku content topic of the inbox of `publicKey`. */
export function inboxTopic(publicKey) {
  return `/names/1/msg-${toHex(sha256(publicKey)).slice(0, 16)}/proto`;
}

function authTag(staticShared, header, from, fromKey, ts, text) {
  const key = hkdf(sha256, staticShared, new Uint8Array(0), AUTH_INFO, 32);
  const data = concat(header, utf8(from), [0], fromKey, utf8(String(ts)), [0], utf8(text));
  return hmac(sha256, key, data);
}

/**
 * Seals `text` from the name `from` (whose device key is `fromSecret`) to the
 * device key `to`. Returns the wire payload.
 */
export function sealMessage({ to, from, fromSecret, text, ts = Date.now() }) {
  if (!(to instanceof Uint8Array) || to.length !== 32) throw new Error("recipient key must be 32 bytes");
  if (!NAME.test(from)) throw new Error("from must be a name");
  if (typeof text !== "string" || text.length === 0 || text.length > MAX_TEXT) throw new Error("bad text");
  const fromKey = publicKeyOf(fromSecret);
  const eph = newKeyPair();
  const nonce = crypto.getRandomValues(new Uint8Array(24));
  const header = concat([MSG_VERSION], eph.publicKey, nonce);
  const key = hkdf(sha256, dh(eph.secretKey, to), concat(eph.publicKey, to), INFO, 32);
  const auth = toHex(authTag(dh(fromSecret, to), header, from, fromKey, ts, text));
  const plain = utf8(JSON.stringify({ v: MSG_VERSION, from, fromKey: toHex(fromKey), text, ts, auth }));
  const sealed = xchacha20poly1305(key, nonce, concat([MSG_VERSION], eph.publicKey)).encrypt(plain);
  return concat(header, sealed);
}

/**
 * Seals `text` from `from` (whose device key is `fromSecret`) to a v2 recipient
 * (`to` X25519 public key and `toEk` ML-KEM-768 encapsulation key), padded to a
 * `PAD_CLASSES` plaintext size. Optional `ephSecret` (32), `kemM` (32), and
 * `nonce` (24) allow deterministic sealing for test vectors.
 */
export function sealV2({
  to,
  toEk,
  from,
  fromSecret,
  text,
  ts = Date.now(),
  ephSecret = null,
  kemM = null,
  nonce = null,
}) {
  if (!(to instanceof Uint8Array) || to.length !== 32) throw new Error("recipient key must be 32 bytes");
  if (!isValidMlkemEk(toEk)) throw new Error("invalid ML-KEM-768 public key");
  if (!isValidFrom(from)) throw new Error("from must be a name");
  if (!(fromSecret instanceof Uint8Array) || fromSecret.length !== 32) throw new Error("sender key must be 32 bytes");
  if (typeof text !== "string" || text.length === 0 || text.length > MAX_TEXT) throw new Error("bad text");
  if (!Number.isSafeInteger(ts)) throw new Error("bad ts");
  if (ephSecret !== null && (!(ephSecret instanceof Uint8Array) || ephSecret.length !== 32)) {
    throw new Error("ephSecret must be 32 bytes");
  }
  if (kemM !== null && (!(kemM instanceof Uint8Array) || kemM.length !== 32)) {
    throw new Error("kemM must be 32 bytes");
  }
  if (nonce !== null && (!(nonce instanceof Uint8Array) || nonce.length !== 24)) {
    throw new Error("nonce must be 24 bytes");
  }

  const fromKey = publicKeyOf(fromSecret);
  const ownEph = ephSecret === null;
  const ephSec = ownEph ? x25519.utils.randomSecretKey() : ephSecret;
  const ephPub = publicKeyOf(ephSec);
  const n = nonce === null ? crypto.getRandomValues(new Uint8Array(24)) : nonce;

  let ssX, ssK, key, staticShared;
  try {
    ssX = dh(ephSec, to);
    const encap = kemM !== null ? ml_kem768.encapsulate(toEk, kemM) : ml_kem768.encapsulate(toEk);
    const kemCt = encap.cipherText;
    ssK = encap.sharedSecret;
    key = hkdf(sha256, concat(ssX, ssK), concat(ephPub, to, sha256(toEk)), V2_INFO, 32);

    const authHeader = concat([MSG_VERSION], ephPub, n);
    staticShared = dh(fromSecret, to);
    const auth = toHex(authTag(staticShared, authHeader, from, fromKey, ts, text));
    const body = { v: MSG_VERSION, from, fromKey: toHex(fromKey), text, ts, auth };
    const bare = utf8(JSON.stringify({ ...body, p: "" })).length;
    const size = padClass(bare);
    const plain = utf8(JSON.stringify({ ...body, p: " ".repeat(size ? size - bare : 0) }));

    const ad = concat([MSG_VERSION_V2], ephPub, kemCt);
    const sealed = xchacha20poly1305(key, n, ad).encrypt(plain);
    return concat(ad, n, sealed);
  } finally {
    if (ownEph) ephSec.fill(0);
    if (ssX) ssX.fill(0);
    if (ssK) ssK.fill(0);
    if (key) key.fill(0);
    if (staticShared) staticShared.fill(0);
  }
}

function parsePlaintext(secretKey, authHeader, ephPub, plain, wireVersion) {
  const msg = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(plain));
  const { v, from, fromKey, text, ts, auth } = msg ?? {};
  if (v !== MSG_VERSION || typeof from !== "string" || !isValidFrom(from)) return null;
  if (typeof text !== "string" || text.length > MAX_TEXT || !Number.isSafeInteger(ts)) return null;
  const senderKey = parseMsgKey(fromKey);
  if (senderKey === null) return null;
  let authentic = false;
  try {
    const expected = authTag(dh(secretKey, senderKey), authHeader, from, senderKey, ts, text);
    authentic = typeof auth === "string" && /^[0-9a-f]{64}$/.test(auth) && equal(expected, fromHex(auth));
  } catch {
    authentic = false;
  }
  return { id: toHex(ephPub), from, fromKey: toHex(senderKey), text, ts, authentic, v: wireVersion };
}

/**
 * Opens a v1 (`0x01`) or v2 (`0x02`) wire payload with this device's secret key
 * (and ML-KEM-768 decapsulation key `dk` for v2). Returns null when it isn't
 * for this key or isn't well formed, otherwise
 *   { id, from, fromKey (hex), text, ts, authentic, v }
 * where `authentic` says the sender holds the secret key of `fromKey`. Whether
 * `fromKey` belongs to the name `from` is for the caller to check on chain.
 * `id` (the ephemeral key, hex) tells repeats apart.
 */
export function openMessage(secretKey, payload, dk = null) {
  try {
    if (secretKey && typeof secretKey === "object" && !(secretKey instanceof Uint8Array)) {
      dk = secretKey.dk ?? dk;
      secretKey = secretKey.secretKey;
    }
    if (!(secretKey instanceof Uint8Array) || secretKey.length !== 32) return null;
    if (!(payload instanceof Uint8Array) || payload.length === 0) return null;
    if (payload[0] === MSG_VERSION) {
      if (payload.length < HEADER_LEN + TAG_LEN) return null;
      const header = payload.subarray(0, HEADER_LEN);
      const ephPub = payload.subarray(1, 33);
      const nonce = payload.subarray(33, HEADER_LEN);
      const me = publicKeyOf(secretKey);
      const key = hkdf(sha256, dh(secretKey, ephPub), concat(ephPub, me), INFO, 32);
      const plain = xchacha20poly1305(key, nonce, concat([MSG_VERSION], ephPub)).decrypt(payload.subarray(HEADER_LEN));
      return parsePlaintext(secretKey, header, ephPub, plain, MSG_VERSION);
    }
    if (payload[0] === MSG_VERSION_V2) {
      if (!(dk instanceof Uint8Array) || dk.length !== MLKEM_DK_LEN) return null;
      if (payload.length < V2_HEADER_LEN + TAG_LEN + 2) return null;
      const ad = payload.subarray(0, V2_AD_LEN);
      const ephPub = payload.subarray(1, 33);
      const kemCt = payload.subarray(33, V2_AD_LEN);
      const nonce = payload.subarray(V2_AD_LEN, V2_HEADER_LEN);
      const me = publicKeyOf(secretKey);
      const myEk = ml_kem768.getPublicKey(dk);
      let ssX, ssK, key;
      try {
        ssX = dh(secretKey, ephPub);
        ssK = ml_kem768.decapsulate(kemCt, dk);
        key = hkdf(sha256, concat(ssX, ssK), concat(ephPub, me, sha256(myEk)), V2_INFO, 32);
        const plain = xchacha20poly1305(key, nonce, ad).decrypt(payload.subarray(V2_HEADER_LEN));
        const authHeader = concat([MSG_VERSION], ephPub, nonce);
        return parsePlaintext(secretKey, authHeader, ephPub, plain, MSG_VERSION_V2);
      } finally {
        if (ssX) ssX.fill(0);
        if (ssK) ssK.fill(0);
        if (key) key.fill(0);
      }
    }
    return null;
  } catch {
    return null;
  }
}

/**
 * Whether a message opened by openMessage really comes from the name it claims:
 * authentic, and `onChainKey` (the `msg` entry of `from`, as read from the chain)
 * is its `fromKey`.
 */
export function isVerified(message, onChainKey) {
  const key = parseMsgKey(onChainKey ?? "");
  return Boolean(message?.authentic && key && toHex(key) === message.fromKey);
}
