// Names Remote v1: sealed frames between a phone and the Basecamp it is paired with.
// Reference implementation of docs/remote/REMOTE-V1.md (logos-names). Rust twin: remote_crypto.rs.
// Frames travel on the ordinary Names inbox topic. Their first byte (0x10) is one no Names Messages
// version uses, so a build that doesn't know them drops them and they never look like a chat.
import { x25519 } from "../noble-curves/ed25519.js";
import { xchacha20poly1305 } from "../messages/noble-ciphers/chacha.js";
import { hkdf } from "../messages/noble-hashes/hkdf.js";
import { hmac } from "../messages/noble-hashes/hmac.js";
import { sha256 } from "../messages/noble-hashes/sha2.js";
import { toHex, toBase64Url, fromBase64Url } from "../messages/msg-crypto.js";

export const FRAME = 0x10;
export const PAD = Object.freeze([512, 2048, 8192]);
export const QR_PREFIX = "names-pair:1:";
const HEAD = 1 + 32 + 24, INNER = 32 + 32 + 4;
const utf8 = s => new TextEncoder().encode(s);
const L = { frame: utf8("names/remote/v1/frame"), auth: utf8("names/remote/v1/auth"), link: utf8("names/remote/v1/link"), code: utf8("names/remote/v1/code") };
const join = (...p) => { const o = new Uint8Array(p.reduce((n, x) => n + x.length, 0)); let i = 0; for (const x of p) { o.set(x, i); i += x.length; } return o; };
const u32 = n => new Uint8Array([n >>> 24, n >>> 16, n >>> 8, n]);
const random = n => crypto.getRandomValues(new Uint8Array(n));
const is32 = b => b instanceof Uint8Array && b.length === 32;
const same = (a, b) => { if (a.length !== b.length) return false; let d = 0; for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i]; return d === 0; };

function frameKey(ephShared, psk, eph, to) { return hkdf(sha256, join(ephShared, psk), join(eph, to), L.frame, 32); }
function authTag(shared, head, from, len, body) { return hmac(sha256, hkdf(sha256, shared, new Uint8Array(0), L.auth, 32), join(head, from, len, body)); }

/** Seals `body` (a JSON-able object). `eph` and `nonce` are only for test vectors. */
export function sealFrame({ to, fromSecret, psk, body, eph = random(32), nonce = random(24) }) {
  if (!is32(to) || !is32(fromSecret) || !is32(psk)) throw new Error("bad key");
  const text = utf8(typeof body === "string" ? body : JSON.stringify(body));
  const size = PAD.find(n => n >= INNER + text.length);
  if (!size) throw new Error("too long");
  const ephPub = x25519.getPublicKey(eph), from = x25519.getPublicKey(fromSecret);
  const head = join(new Uint8Array([FRAME]), ephPub, nonce), len = u32(text.length);
  const plain = new Uint8Array(size);
  plain.set(join(from, authTag(x25519.getSharedSecret(fromSecret, to), head, from, len, text), len, text));
  return join(head, xchacha20poly1305(frameKey(x25519.getSharedSecret(eph, to), psk, ephPub, to), nonce, head).encrypt(plain));
}

/** Opens a frame with one psk. Null for anything wrong; `from` is proven, but the caller must still match it to its pin. */
export function openFrame({ secret, psk, frame }) {
  try {
    if (!(frame instanceof Uint8Array) || frame[0] !== FRAME || !PAD.includes(frame.length - HEAD - 16)) return null;
    const me = x25519.getPublicKey(secret), head = frame.slice(0, HEAD), eph = frame.slice(1, 33);
    const plain = xchacha20poly1305(frameKey(x25519.getSharedSecret(secret, eph), psk, eph, me), frame.slice(33, HEAD), head).decrypt(frame.slice(HEAD));
    const from = plain.slice(0, 32), tag = plain.slice(32, 64), len = plain.slice(64, 68);
    const n = new DataView(len.buffer).getUint32(0);
    if (n > plain.length - INNER) return null;
    const text = plain.slice(INNER, INNER + n);
    if (plain.slice(INNER + n).some(b => b !== 0)) return null;
    if (!same(tag, authTag(x25519.getSharedSecret(secret, from), head, from, len, text))) return null;
    const body = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(text));
    return body && typeof body === "object" && !Array.isArray(body) ? { from, body, id: toHex(eph) } : null;
  } catch { return null; }
}

/** The QR: computer's messaging key (32) ‖ one-time secret (32) ‖ expiry in unix seconds (8, big endian). */
export function encodeOffer({ computer, secret, exp }) {
  const e = new Uint8Array(8); new DataView(e.buffer).setBigUint64(0, BigInt(exp));
  return QR_PREFIX + toBase64Url(join(computer, secret, e));
}
export function decodeOffer(text) {
  const raw = typeof text === "string" && text.startsWith(QR_PREFIX) ? fromBase64Url(text.slice(QR_PREFIX.length)) : null;
  if (!raw || raw.length !== 72) return null;
  const exp = Number(new DataView(raw.buffer, raw.byteOffset + 64, 8).getBigUint64(0));
  return Number.isSafeInteger(exp) ? { computer: raw.slice(0, 32), secret: raw.slice(32, 64), exp } : null;
}
const derive = (secret, computer, phone, info, n) => hkdf(sha256, secret, join(computer, phone), info, n);
/** The key every frame after pair.request is sealed with. */
export const linkKey = (secret, computer, phone) => derive(secret, computer, phone, L.link, 32);
/** Six digits shown on both screens; the person compares them. `check` is the computer's random 32 bytes (pair.check),
 *  made only once the phone's key is fixed, so nobody can search for a key that gives another phone's code. */
export function pairCode(secret, computer, phone, check) {
  if (!is32(check)) throw new Error("bad check");
  const b = derive(join(secret, check), computer, phone, L.code, 8);
  return String(new DataView(b.buffer, b.byteOffset, 8).getBigUint64(0) % 1000000n).padStart(6, "0");
}
