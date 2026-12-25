// The chat model behind the Messages screen, without any page code, so the tests run the same logic.
//
// What is kept where (all of it on this device, in the app's data folder):
//   - incoming messages: the server's inbox, the sealed payloads exactly as they came off the network;
//   - my sent messages: an outbox item per message, holding a copy encrypted here (below) and, until the
//     network has it, the sealed payload for each recipient;
//   - profiles, notes, conversations: one blob encrypted here.
// The encryption key is made from this device's messaging secret key (HKDF-SHA256, info
// "logos-node/chat/v1/store"), and XChaCha20-Poly1305 with a random nonce seals each blob:
//   base64( nonce (24) ‖ ciphertext ), associated data "logos-node/chat/v1/<kind>" (kind "store" or "copy").
// The server only stores and returns these blobs; it never decrypts them. The messaging key itself is
// stored on the device like the node's own keys, so the chats are as safe at rest as that key file.
//
// People: a person is an LNS name ("alice"), or a messaging address with no name ("k:<64 hex>"), the
// X25519 key that a name publishes as its `msg` entry. Profiles are keyed by that id.
// Conversations are general: { id, kind: "direct" | "group", title, members: [{ name } or { name: null, key }],
// created }. A direct conversation's id is "d:<name>" or "k:<hex>". Each message carries its sender's id.
// Nothing here assumes a conversation has two parties; only send() and the incoming threading know which
// kinds exist (direct for now).
//
// Sending without an LNS name: the names format needs a name-shaped `from`, so a sender with no name puts
// "msg-" + the first 16 hex of its own messaging address there. A receiver that sees exactly that (it is
// bound to the sender's key, which the message proves) treats the sender as an address, not as a name. So an
// LNS name of that exact shape is always taken as an address.

//
// Requests (from 0.9.22): a message from someone who isn't in your chats (no chat, no profile with a pinned
// address, and an address that isn't any contact's) is a request. It shows nowhere but Requests, never counts
// as unread, and is capped (REQ below); messages over a cap, from a blocked address, or (with "Only people
// I've written to") from anyone new are deleted from the server unread. Messages that arrived before this
// version (the server's `sort_from`) keep the earlier rules: a first message started a chat.
//
// Padding (from 0.9.22): sent messages are sealed by sealPadded() below, which is the names format version 1
// byte for byte, plus a "p" field of spaces in the sealed JSON so the plaintext is exactly one of PAD_CLASSES
// bytes. Readers of version 1 (msg-crypto.js openMessage, here and in the Names web app) take only the fields
// they know and ignore "p"; it is inside the AEAD and outside the `auth` HMAC.
//
// Safety codes (from 0.9.22): safetyCode() gives 60 digits from the two messaging addresses, the same on both
// phones. A contact is "checked" only when the user compared it or scanned it; the profile keeps the address
// it was checked for, and a later change of that address stops sending until it's compared again or accepted
// on purpose.

import { openMessage, sealV2, mlkemKeysFromSeed, pqKeyFromEntries, isValidFrom, inboxTopic, toHex, fromHex, parseMsgKey, MAX_TEXT, PAD_CLASSES, padClass } from "./msg-crypto.js";
import { x25519 } from "../noble-curves/ed25519.js";
import { xchacha20poly1305 } from "./noble-ciphers/chacha.js";
import { hkdf } from "./noble-hashes/hkdf.js";
import { hmac } from "./noble-hashes/hmac.js";
import { sha256, sha512 } from "./noble-hashes/sha2.js";

export { MAX_TEXT, PAD_CLASSES, padClass };
/** The first byte of a Names Remote frame (../remote/remote-crypto.js): never a message. The server keeps frames apart. */
export const REMOTE_FRAME = 0x10;
export const STORE_VERSION = 1;
const enc = new TextEncoder(), dec = new TextDecoder();
const cat = (...parts) => { const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0)); let at = 0; for (const p of parts) { out.set(p, at); at += p.length; } return out; };

// ---- padding: the names format version 1, with the plaintext padded to a size class ----
const V1_INFO = enc.encode("names/msg/v1"), V1_AUTH = enc.encode("names/msg/v1/auth");
/** X25519, refusing the all-zero result of a low-order key (as msg-crypto.js does). */
function dh(secretKey, publicKey) {
  const shared = x25519.getSharedSecret(secretKey, publicKey);
  if (shared.every(b => b === 0)) throw new Error("bad public key");
  return shared;
}
/**
 * msg-crypto.js sealMessage, with the plaintext JSON padded by a "p" field of spaces to a PAD_CLASSES size.
 * Wire: 0x01 ‖ ephemeral public (32) ‖ nonce (24) ‖ XChaCha20-Poly1305(key, nonce, ad = 0x01 ‖ ephemeral public)
 * of JSON { v: 1, from, fromKey, text, ts, auth, p }; key and auth exactly as msg-crypto.js makes them.
 */
export function sealPadded({ to, from, fromSecret, text, ts = Date.now() }) {
  if (!(to instanceof Uint8Array) || to.length !== 32) throw new Error("recipient key must be 32 bytes");
  if (!isValidFrom(from)) throw new Error("from must be a name");
  if (typeof text !== "string" || text.length === 0 || text.length > MAX_TEXT) throw new Error("bad text");
  const fromKey = x25519.getPublicKey(fromSecret);
  const ephSecret = x25519.utils.randomSecretKey(), ephPublic = x25519.getPublicKey(ephSecret);
  const nonce = crypto.getRandomValues(new Uint8Array(24));
  const header = cat([1], ephPublic, nonce);
  const key = hkdf(sha256, dh(ephSecret, to), cat(ephPublic, to), V1_INFO, 32);
  const authKey = hkdf(sha256, dh(fromSecret, to), new Uint8Array(0), V1_AUTH, 32);
  const auth = toHex(hmac(sha256, authKey, cat(header, enc.encode(from), [0], fromKey, enc.encode(String(ts)), [0], enc.encode(text))));
  const body = { v: 1, from, fromKey: toHex(fromKey), text, ts, auth };
  const bare = enc.encode(JSON.stringify({ ...body, p: "" })).length;     // spaces are one byte each in JSON
  const size = padClass(bare);
  const plain = enc.encode(JSON.stringify({ ...body, p: " ".repeat(size ? size - bare : 0) }));
  return cat(header, xchacha20poly1305(key, nonce, cat([1], ephPublic)).encrypt(plain));
}

// ---- safety codes ----
const SAFETY_DOMAIN = enc.encode("names/safety-code/v1"), SAFETY_ROUNDS = 5200;
/** 30 digits for one messaging address: SHA-512 iterated (as Signal's safety numbers), 6 groups of 5. */
function safetyHalf(key) {
  let h = sha512(cat(SAFETY_DOMAIN, key));
  for (let i = 0; i < SAFETY_ROUNDS; i++) h = sha512(cat(h, key));
  let out = "";
  for (let i = 0; i < 6; i++) { let v = 0; for (let j = 0; j < 5; j++) v = v * 256 + h[5 * i + j]; out += String(v % 100000).padStart(5, "0"); }
  return out;
}
const safetyCache = new Map();
/** The safety code of two messaging addresses (64 hex each): 60 digits, the same whichever side computes it. */
export function safetyCode(aHex, bHex) {
  const id = [aHex, bHex].sort().join(":");
  if (!safetyCache.has(id)) {
    if (![aHex, bHex].every(h => /^[0-9a-f]{64}$/.test(h))) throw new Error("a messaging address is 64 hex");
    if (safetyCache.size > 64) safetyCache.clear();
    safetyCache.set(id, [safetyHalf(fromHex(aHex)), safetyHalf(fromHex(bHex))].sort().join(""));
  }
  return safetyCache.get(id);
}
/** 12 groups of 5 digits, for people to read. */
export const safetyGroups = code => code.match(/\d{5}/g) || [];
/** What the safety-code QR holds. */
export const safetyQr = code => "names-safety:1:" + code;
/** What a scanned code says, for a safety check: { code } (a safety-code QR), { key } (a messaging address QR), or null. */
export function readSafetyScan(text) {
  if (typeof text !== "string" || text.length > 200) return null;
  const t = text.trim().toLowerCase();
  let m;
  if ((m = /^names-safety:1:(\d{60})$/.exec(t))) return { code: m[1] };
  if ((m = /^msg:([0-9a-f]{64})$/.exec(t))) return { key: canonKey(m[1]) };
  return null;
}

// ---- requests: the caps ----
// Per sender: one request, its first 3 messages. In all: 50 requests (the newest kept; a proven LNS name kept
// before an address, an address before a message that can't prove where it's from), 1 MiB of sealed bytes, and
// nothing older than 30 days. (The counts are the design's; the bytes and the age are this app's choice.)
export const REQ = { PER_SENDER: 3, SENDERS: 50, BYTES: 1048576, AGE_MS: 30 * 864e5, HOLD: 10 };
/** How long a name read on chain counts for a request (then it is read again before it decides anything). */
export const NAME_TTL = 864e5;
/** How long a "this name has no messaging address" answer counts. */
export const NAME_TTL_NONE = 36e5;
export const BLOCKED_MAX = 500;
/** Payloads opened per sync at most (a flood waits for the next syncs instead of stalling one). */
export const OPEN_BUDGET = 300;
/** Background reads of names that requests claim: at most this many a day, the first not before a random 1–5 minutes
 *  after the page starts, then a random 1–5 minutes apart; each name at most once (the answer is kept). */
export const LAZY = { PER_DAY: 20, FIRST: [60000, 300000], GAP: [60000, 300000], NAMES: 500 };
const jitter = ([lo, hi]) => lo + Math.floor(Math.random() * (hi - lo));
const b64 = bytes => { let s = ""; for (let i = 0; i < bytes.length; i += 8192) s += String.fromCharCode(...bytes.subarray(i, i + 8192)); return btoa(s); };
const unb64 = text => Uint8Array.from(atob(text), c => c.charCodeAt(0));
export const NAME_RE = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;
export const isAddressId = pid => typeof pid === "string" && pid.startsWith("k:");
export const convoIdOf = pid => isAddressId(pid) ? pid : "d:" + pid;
export const directId = convoIdOf;
export const memberId = m => m.name || "k:" + m.key;
export const nameless = hex => "msg-" + hex.slice(0, 16);            // the `from` of a sender with no name
/**
 * A messaging address as one identity: X25519 ignores the top bit of the last byte, so the same key has two
 * spellings; this clears it. Every key compared, pinned, blocked or shown goes through it.
 */
export const canonKey = hex => { const b = fromHex(hex); b[31] &= 0x7f; return toHex(b); };
/** A short fingerprint of a messaging address, for people to compare: "1a2b3c…7d8e". */
export const shortFp = hex => hex ? hex.slice(0, 6) + "…" + hex.slice(-4) : "";
/** The form a messaging address is shared in: "msg:" and 64 hex. */
export const shareable = hex => "msg:" + hex;
/**
 * The store's maps (profiles, conversations, aliases, blocked addresses) are keyed by strings a stranger chooses
 * (an LNS name in a message's `from`), so they have no prototype: "constructor" and the like are never found on
 * a plain object's prototype, and "__proto__" is an ordinary key. Lookups also go through own() (Object.hasOwn).
 */
export const dict = o => Object.assign(Object.create(null), o && typeof o === "object" && !Array.isArray(o) ? o : {});
export const own = (o, k) => (o && Object.prototype.hasOwnProperty.call(o, k) ? o[k] : undefined);

// ---- encryption of what the page keeps ----
export function storeKey(secret) {
  return hkdf(sha256, secret, new Uint8Array(0), enc.encode("logos-node/chat/v1/store"), 32);
}
export function encryptBlob(key, kind, obj) {
  const nonce = crypto.getRandomValues(new Uint8Array(24));
  const ct = xchacha20poly1305(key, nonce, enc.encode("logos-node/chat/v1/" + kind)).encrypt(enc.encode(JSON.stringify(obj)));
  const out = new Uint8Array(24 + ct.length); out.set(nonce); out.set(ct, 24);
  return b64(out);
}
export function decryptBlob(key, kind, text) {
  try {
    const raw = unb64(text);
    const plain = xchacha20poly1305(key, raw.subarray(0, 24), enc.encode("logos-node/chat/v1/" + kind)).decrypt(raw.subarray(24));
    return JSON.parse(dec.decode(plain));
  } catch (e) { return null; }
}

// ---- what someone typed or pasted as a recipient ----
const P25519 = (1n << 255n) - 19n;
const modpow = (b, e, m) => { let r = 1n; b %= m; while (e > 0n) { if (e & 1n) r = r * b % m; b = b * b % m; e >>= 1n; } return r; };
/** Whether 64 hex can be an X25519 public key: a u-coordinate below p on Curve25519 itself (not its twist). */
export function onCurve(hex) {
  let u = 0n;
  for (let i = 31; i >= 0; i--) u = (u << 8n) | BigInt(parseInt(hex.slice(2 * i, 2 * i + 2), 16));
  if (u >= P25519 || u < 2n) return false;
  const rhs = (u * u % P25519 * u + 486662n * u % P25519 * u + u) % P25519;
  return modpow(rhs, (P25519 - 1n) / 2n, P25519) === 1n;
}
/**
 * A messaging address in what was typed, or why it isn't one, or null when it doesn't look like an address
 * at all (then it may be a name). { address, sure } | { wallet: true } | null.
 * Messaging addresses are shared as "msg:<64 hex>"; bare 64 hex is accepted too, but a Logos Blockchain wallet
 * address is also 64 hex, so bare hex that is one of this wallet's own addresses, or that can't be an X25519
 * key, is called a wallet address, and other bare hex is accepted with a reminder to check (sure: false).
 */
export function parseAddress(input, walletKeys = []) {
  let s = String(input ?? "").replace(/\s+/g, "").toLowerCase();
  const prefixed = /^(?:msg:|logos-msg:)/.test(s);
  s = s.replace(/^(?:msg:|logos-msg:|0x)/, "");
  if (!/^[0-9a-f]{64}$/.test(s)) return null;
  if (!prefixed && walletKeys.includes(s)) return { wallet: true };
  if (!onCurve(s)) return prefixed ? { bad: true } : { wallet: true };
  return { address: s, sure: prefixed };
}

// ---- a name's picture and colour, as the Names SPEC has them ----
export const AVATAR_MAX = 65536;           // decoded bytes; the SPEC keeps a whole record within 12 KiB
export function safeAvatar(value) {
  const m = typeof value === "string" && /^data:image\/(png|jpeg|gif|webp);base64,([A-Za-z0-9+/]+={0,2})$/.exec(value);
  if (!m || m[2].length > Math.ceil(AVATAR_MAX / 3) * 4) return null;
  return value;                            // inline only: showing it fetches nothing
}
export const safeColor = value => typeof value === "string" && /^#[0-9a-fA-F]{6}$/.test(value.trim()) ? value.trim().toLowerCase() : null;

// ---- the model ----
export class Chat {
  /**
   * me: { secret: Uint8Array, public: hex, name }; api(path, body) -> { ok, status, data } (the page's api());
   * resolve(name) -> null (not registered) or { texts, lapsed } (names.js resolveName against the chain).
   */
  /**
   * bgApi / bgResolve (optional): the same as api / resolve, for what the page does on its own (reading the inbox,
   * sorting it, the chain reads that follow): the server must not count those as the user being active, or a
   * stranger writing every few seconds would keep the wallet from locking. Without them, api / resolve are used.
   */
  constructor({ me, api, resolve, bgApi = null, bgResolve = null, lazy = null }) {
    this.me = me; this.api = api; this.resolveRaw = resolve; this.bgApi = bgApi || api; this.bgResolve = bgResolve;
    const seedBytes = me && me.seed instanceof Uint8Array ? me.seed
      : (me && typeof me.seed === "string" && /^[0-9a-fA-F]{64}$/.test(me.seed) ? fromHex(me.seed) : null);
    this.pq = seedBytes && seedBytes.length === 32 ? mlkemKeysFromSeed(seedBytes) : null;
    this.key = storeKey(me.secret);
    this.store = this.emptyStore();
    this.rev = 0; this.storeUnreadable = false;
    this.inbox = new Map();                // n -> message (or null: doesn't open with this key)
    this.outbox = new Map();               // n -> message
    this.unread = new Set();
    this.inAfter = 0; this.outAfter = 0; this.outSince = 0;
    this.chain = new Map();                // name -> { registered, key, avatar, color, display, at }
    this.lookupWait = 5000;                // ms a send waits for the name service before going on without it (lookupSoon)
    this.failed = new Map();               // name -> when reading it from the chain last failed
    this.tags = new Map();                 // n -> the server's sort of an incoming message: "c" chat, "r" request, "" not yet
    this.own = new Set();                  // n of incoming copies of my own messages
    this.sortFrom = Infinity;              // messages numbered below this came before Requests (the server says)
    this.held = new Set();                 // n of messages that are requests: shown nowhere but Requests
    this.reqs = [];                        // the requests, newest first (see sortIncoming)
    // Fail closed: only a message sortIncoming put in the chats is shown or counted anywhere (chatN); one it
    // dropped stays dropped (dropping, kept in the store too until the server has deleted it), and one that was
    // ever a request (reqEver) never starts a chat by itself.
    this.chatN = new Set();
    this.dropping = new Set();
    this.reqEver = new Set();
    this.wasDropped = new Set();           // n of messages put back from "dropped" (never start a chat by themselves)
    this.keptN = new Set();                // n of requests the server keeps longest (keep)
    this.openedReq = new Set();            // ids of requests the user opened this session
    this.cancelledFor = new Set();         // checked addresses whose queued sends were cancelled this session
    this.guarded = new Map();              // name -> when guardQueued last read it
    // Nothing is sorted, dropped or started from the store until it was loaded and opened in this session:
    // an empty store (it didn't load, or it is from another messaging address) would make every contact a
    // stranger. Until then only what the server already has as chat messages shows.
    this.storeOk = false;
    this.lazy = Object.assign({}, LAZY, lazy || {});      // tests may shorten the waits
    this.frames = new Set();               // n of Names Remote frames found among the messages (none is expected)
    this.bad = new Set();                  // n of messages that made the code throw: set aside, never shown or sorted
  }
  emptyStore() { return { v: STORE_VERSION, profiles: dict(), convos: dict(), aliases: dict() }; }
  /** What goes in `from` on the wire: my LNS name once its msg entry is this phone's address (read on chain),
   *  otherwise the stand-in for a sender with no name. A name typed in but not linked is never used. */
  fromName() { return this.nameLinked() ? this.me.name : nameless(this.me.public); }
  /** With no reading of my name on this page yet (no internet: the name service can't be reached), the last
   *  reading that linked it, kept in the store (store.me, keepReadings), stands in for it. */
  nameLinked() {
    const n = this.me.name; if (!n) return false;
    const c = this.chain.get(n);
    if (c) return c.key === this.me.public;
    const saved = this.store && this.store.me;
    return Boolean(saved && saved.name === n && saved.key === this.me.public);
  }

  // -- store --
  async loadStore() {
    const r = await this.api("/api/messages/store");
    if (!r.ok) throw Object.assign(new Error("store"), { status: r.status, unreadable: Boolean(r.data && r.data.unreadable), prev: Boolean(r.data && r.data.prev) });
    if (!r.data.blob && this.hadBlob) {
      // the saved chats this page had were set aside under it (Start fresh elsewhere, or a restore): it must not
      // take the new empty store as its own, with every contact a stranger. The page builds a new Chat (stale).
      this.storeOk = false; this.stale = true;
      throw Object.assign(new Error("Your saved chats were changed elsewhere. Loading them again."), { code: "store-changed" });
    }
    this.rev = r.data.rev || 0;
    if (r.data.blob) this.hadBlob = true;
    const got = r.data.blob ? decryptBlob(this.key, "store", r.data.blob) : null;
    this.storeUnreadable = Boolean(r.data.blob) && !(got && got.v === STORE_VERSION);
    this.storeOk = !this.storeUnreadable;                // loaded, and opened (or there is none yet)
    this.store = got && got.v === STORE_VERSION ? got : this.emptyStore();
    this.store.profiles = dict(this.store.profiles); this.store.convos = dict(this.store.convos); this.store.aliases = dict(this.store.aliases);
    if (this.store.blockedKeys) this.store.blockedKeys = dict(this.store.blockedKeys);
    for (const n of (this.store.req && Array.isArray(this.store.req.dropping) ? this.store.req.dropping : [])) if (Number.isSafeInteger(n)) this.dropping.add(n);
  }
  /**
   * Changes the store with fn(store) and saves it; another page's change in between is loaded and fn runs again.
   * `bg`: a change the page makes on its own (not the user's doing), saved without counting as activity.
   */
  async mutate(fn, bg = false) {
    for (let i = 0; i < 3; i++) {
      // never write a store this page didn't open (also after a 409 whose re-read doesn't open): the user chooses
      // "Start fresh" (startFresh) or a restore first
      if (!this.storeOk) throw Object.assign(new Error("Your saved chats can't be opened on this phone, so nothing can be saved now."), { code: "store" });
      fn(this.store);
      const r = await (bg ? this.bgApi : this.api)("/api/messages/store", { rev: this.rev, blob: encryptBlob(this.key, "store", this.store) });
      if (r.ok) { this.rev = r.data.rev; this.hadBlob = true; return true; }   // this page has saved chats now (SF-7)
      if (r.status !== 409) throw Object.assign(new Error(r.data.error || "couldn't save"), { status: r.status });
      await this.loadStore();
    }
    throw new Error("couldn't save");
  }

  /** Starts with empty saved chats: the server keeps the ones this key can't open aside (never deletes them). */
  async startFresh() {
    const r = await this.api("/api/messages/store/fresh", { rev: this.rev });   // the store this page saw and couldn't open
    if (r.status === 409) this.stale = true;           // changed meanwhile (another tab): the page loads it again
    if (!r.ok) throw Object.assign(new Error(r.data.error || "Couldn't start fresh."), { status: r.status });
    this.hadBlob = false;                     // the empty store is the one asked for here
    await this.loadStore();
    if (!this.storeOk) throw new Error("Couldn't start fresh.");
    await this.sync();
  }

  // -- the chain: a name's msg key, v2 ML-KEM key, and card entries (an address has no chain record) --
  async lookup(pid, fresh = false, bg = false) {
    if (isAddressId(pid)) return { registered: false, address: true, key: pid.slice(2), pqEk: null, pqHash: null, avatar: null, color: null, display: "" };
    const hit = this.chain.get(pid);
    if (hit && !fresh && Date.now() - hit.at < 60000) return hit;
    const found = await (bg && this.bgResolve ? this.bgResolve : this.resolveRaw)(pid);
    const texts = (found && found.texts) || {};
    const k = parseMsgKey(texts.msg);
    const pqEk = k ? pqKeyFromEntries(texts) : null;
    const pqHash = pqEk ? toHex(sha256(pqEk)) : null;
    const out = { registered: found !== null, lapsed: Boolean(found && found.lapsed), key: k ? canonKey(toHex(k)) : null,
                  pqEk, pqHash, avatar: safeAvatar(texts.avatar), color: safeColor(texts.color),
                  display: typeof texts.display === "string" ? texts.display.slice(0, 64) : "", at: Date.now() };
    this.chain.set(pid, out);
    return out;
  }
  /**
   * lookup, given up after `lookupWait` ms: throws { code: "offline" } then (with no internet, on a local mesh, the
   * name service may never answer; a send mustn't wait for it). The read still lands in the cache if it comes later.
   */
  lookupSoon(pid, fresh = false, bg = false) {
    let t;
    const late = new Promise((_, no) => { t = setTimeout(() => no(Object.assign(new Error("Couldn't reach the name service."), { code: "offline" })), this.lookupWait); });
    return Promise.race([this.lookup(pid, fresh, bg), late]).finally(() => clearTimeout(t));
  }
  chainOf(pid) { return isAddressId(pid) ? { registered: false, address: true, key: pid.slice(2), pqEk: null, pqHash: null } : this.chain.get(pid) || null; }

  // -- people --
  profile(pid) { return own(this.store.profiles, pid) || null; }
  pinned(pid) {
    if (isAddressId(pid)) return pid.slice(2);
    const p = this.profile(pid); return p && p.keys.length ? p.keys[p.keys.length - 1].key : null;
  }
  pinnedPq(pid) {
    if (isAddressId(pid)) return null;
    const p = this.profile(pid); return p && p.keys.length ? (p.keys[p.keys.length - 1].pq || null) : null;
  }
  /** How to call someone: the nickname, else the name, else the address's short fingerprint. */
  label(pid) { const p = this.profile(pid); return (p && p.nickname) || (isAddressId(pid) ? "Unnamed contact" : pid); }
  /** { pinned, chain, pinnedPq, chainPq, changed }: changed when the name's msg key or v2 PQ key hash on chain differs from the pinned pair. */
  keyState(pid) {
    const pinned = this.pinned(pid), pinnedPq = this.pinnedPq(pid), c = this.chainOf(pid);
    const chain = c ? c.key : undefined;
    const chainPq = c ? (c.pqHash || null) : undefined;
    return { pinned, chain, pinnedPq, chainPq, changed: Boolean(pinned && chain && (chain !== pinned || (chainPq !== undefined && chainPq !== pinnedPq))) };
  }
  newProfile(pid, key, pq = null) {
    const now = Date.now();
    return { name: pid, keys: key ? [{ key, pq: pq || null, at: now }] : [], nickname: "", note: "", blocked: false, muted: false, created: now, updated: now };
  }
  async setProfile(pid, fields) {
    const allowed = ["nickname", "note", "blocked", "muted"];
    await this.mutate(s => {
      const p = own(s.profiles, pid) || (s.profiles[pid] = this.newProfile(pid, isAddressId(pid) ? pid.slice(2) : null));
      for (const k of allowed) if (k in fields) p[k] = typeof p[k] === "boolean" ? Boolean(fields[k]) : String(fields[k]).slice(0, k === "note" ? 4000 : 40);
      p.updated = Date.now();
    });
    if (fields.blocked) {
      await this.markRead(convoIdOf(pid));
      await this.cancelSendsTo((own(this.store.profiles, pid) || { keys: [] }).keys.map(k => k.key));   // nothing queued goes to them
    }
  }
  /**
   * Accepts the name's current on-chain key pair (msg, sha256(ek)): messages are sent to it from now on. A contact
   * checked for the pinned key isn't moved to a new one by this unless `unchecked` (the user chose to accept without
   * checking); accepting a new key always ends "checked" (the new key wasn't).
   */
  async acceptKey(name, { unchecked = false } = {}) {
    if (this.isChecked(name) && !unchecked) throw Object.assign(new Error("You checked " + name + "'s earlier messaging address. Compare codes again, or accept without checking."), { code: "checked" });
    const c = await this.lookup(name, true);
    if (!c.key) throw new Error(name + " has no messaging address now.");
    await this.mutate(s => {
      const p = own(s.profiles, name) || (s.profiles[name] = this.newProfile(name, null));
      const last = p.keys[p.keys.length - 1];
      if (!last || last.key !== c.key || (last.pq || null) !== (c.pqHash || null)) {
        p.keys.push({ key: c.key, pq: c.pqHash || null, at: Date.now() });
        p.checked = null;
      }
      p.updated = Date.now();
    });
  }

  // -- safety codes and "checked" --
  /** Whether the user checked this contact's current messaging address (code compared, or scanned). */
  isChecked(pid) {
    const p = this.profile(pid), k = this.pinned(pid);
    return Boolean(p && p.checked && k && p.checked.key === k && (!("pq" in p.checked) || (p.checked.pq || null) === this.pinnedPq(pid)));
  }
  /** Whether this contact was checked for an address that is no longer the one on chain (sending stops). */
  checkedButChanged(pid) { const st = this.keyState(pid); return st.changed && this.isChecked(pid); }
  /**
   * The safety code to compare with `pid` now: for the address on chain when it changed (that is the one to
   * check), else for the pinned one. { key, code, changed } or null when there's no address to compare.
   */
  safetyFor(pid) {
    const st = this.keyState(pid), key = st.changed ? st.chain : st.pinned;
    return key ? { key, code: safetyCode(this.me.public, key), changed: st.changed } : null;
  }
  /**
   * The user compared the code for `key` (or scanned their address, `how` "scan"). Marks the contact checked for
   * that key; when it is the name's new on-chain address, that address is accepted too. Refuses any other key.
   */
  async markChecked(pid, key, how = "code") {
    const cur = this.safetyFor(pid);
    if (!cur || cur.key !== key) throw new Error("That isn't " + this.label(pid) + "'s messaging address.");
    let pq = this.pinnedPq(pid);
    if (cur.changed) {                 // the new address on chain: read it again before taking it
      const c = await this.lookup(pid, true);
      if (c.key !== key) throw new Error(this.label(pid) + "'s messaging address changed again. Look again.");
      pq = c.pqHash || null;
    }
    await this.mutate(s => {
      const p = own(s.profiles, pid) || (s.profiles[pid] = this.newProfile(pid, isAddressId(pid) ? pid.slice(2) : null));
      const last = p.keys[p.keys.length - 1];
      if (!last || last.key !== key || (last.pq || null) !== (pq || null)) p.keys.push({ key, pq: pq || null, at: Date.now() });
      p.checked = { key, pq: pq || null, at: Date.now(), how: how === "scan" ? "scan" : "code" };
      p.updated = Date.now();
    });
  }
  async clearChecked(pid) { await this.mutate(s => { const p = own(s.profiles, pid); if (p) { p.checked = null; p.updated = Date.now(); } }); }
  /** Pins `(key, pq)` for `pid` if nothing is pinned yet (first contact). */
  pinFirst(s, pid, key, pq = null) {
    const p = own(s.profiles, pid) || (s.profiles[pid] = this.newProfile(pid, null));
    if (!p.keys.length && key) p.keys.push({ key, pq: pq || null, at: Date.now() });
    return p;
  }
  /** The address chat whose address is `key`, if there is one (to offer merging it into a name). */
  addressChatFor(key) { const id = "k:" + key; return own(this.store.convos, id) && !own(this.store.aliases, id) ? id : null; }
  /**
   * Merges the address chat "k:<key>" into the chat with `name`, once the chain says `key` is that name's
   * messaging address: its messages show in the name's chat, and its nickname and note move over if the
   * name's profile has none.
   */
  async mergeAddress(key, name) {
    const c = await this.lookup(name, true);
    if (c.key !== key) throw new Error(name + "'s messaging address isn't this one.");
    await this.mutate(s => this.mergeInto(s, key, name, c.pqHash || null));
    return convoIdOf(name);
  }
  /** (in a mutate) The address chat "k:<key>" becomes part of `name`'s chat: an alias, its profile's details moved over. */
  mergeInto(s, key, name, pq = null) {
    const aid = "k:" + key, id = convoIdOf(name);
    s.aliases[aid] = name;
    const from = own(s.profiles, aid) || {}, to = this.pinFirst(s, name, key, pq);
    if (!to.nickname && from.nickname) to.nickname = from.nickname;
    if (from.note && from.note !== to.note) to.note = (to.note ? to.note + "\n" + from.note : from.note).slice(0, 4000);
    if (from.blocked) to.blocked = true;
    if (from.muted) to.muted = true;
    if (from.checked && from.checked.key === key && !to.checked && to.keys.length && to.keys[to.keys.length - 1].key === key) {
      to.checked = Object.assign({}, from.checked, { pq: to.keys[to.keys.length - 1].pq || null });
    }
    const ac = own(s.convos, aid);
    delete s.profiles[aid]; delete s.convos[aid];
    if (!own(s.convos, id)) s.convos[id] = { id, kind: "direct", title: name, members: [{ name }], created: Date.now() };
    if (ac && ac.muted && !s.convos[id].muted) s.convos[id] = Object.assign({}, s.convos[id], { muted: ac.muted });
  }
  /**
   * The named contact whose pinned (current) messaging address is `key`, or null: one person, one chat. With
   * `chatOnly`, only a name that has a chat. Two names pinned to the same address with chats: null (no guessing).
   * From the saved chats alone: no name-service read (works with no internet).
   */
  nameForKey(key, chatOnly = false) {
    const sig = this.rev + ":" + Object.keys(this.store.profiles || {}).length + ":" + Object.keys(this.store.convos || {}).length;
    if (!this.keyNames || this.keyNames.sig !== sig) {
      const all = new Map(), withChat = new Map(), add = (m, k, pid) => m.set(k, m.has(k) ? null : pid);
      for (const [pid, p] of Object.entries(this.store.profiles || {})) {
        if (isAddressId(pid) || !p || !p.keys || !p.keys.length) continue;
        const k = p.keys[p.keys.length - 1].key;
        add(all, k, pid);
        if (own(this.store.convos, convoIdOf(pid))) add(withChat, k, pid);
      }
      this.keyNames = { sig, all, withChat };
    }
    const m = chatOnly ? this.keyNames.withChat : this.keyNames.all;
    if (!chatOnly && this.keyNames.withChat.has(key)) return this.keyNames.withChat.get(key);   // (the one with a chat first)
    return m.get(key) || null;
  }
  /**
   * Address chats that are a named contact's (their address is the one pinned for the name, which has a chat of its
   * own): merged into the named chat, as Merge does, from the pin alone. Not one the user blocked (as an address)
   * while the name isn't: that one is left for them. Returns how many were merged.
   */
  async mergeForks(bg = true) {
    if (!this.storeOk) return 0;
    const forks = [];
    for (const [id, c] of Object.entries(this.store.convos || {})) {
      if (!isAddressId(id) || !c || c.kind !== "direct" || own(this.store.aliases, id)) continue;
      const key = id.slice(2), name = this.nameForKey(key, true);
      if (!name) continue;
      const from = this.profile(id) || {}, to = this.profile(name) || {};
      if (from.blocked && !to.blocked) continue;
      forks.push([key, name]);
    }
    if (!forks.length) return 0;
    try { await this.mutate(s => { for (const [key, name] of forks) if (own(s.convos, "k:" + key)) this.mergeInto(s, key, name, this.pinnedPq(name)); }, bg); } catch (e) { return 0; }
    return forks.length;
  }
  /** A message's conversation, after merges. */
  thread(id) {
    const a = own(this.store.aliases, id); if (a) return convoIdOf(a);
    // a message from an address pinned for a named contact (sent with no name: e.g. their phone offline) is theirs
    if (isAddressId(id) && !own(this.store.convos, id)) { const n = this.nameForKey(id.slice(2), true); if (n) return convoIdOf(n); }
    return id;
  }

  // -- conversations --
  convo(id) {
    if (!id.startsWith("x:")) return own(this.store.convos, id) || null;
    // messages that claim a name but didn't come from its messaging address: a thread of their own, never
    // the real person's, keyed by the address they did come from (a request's never: those are in Requests)
    const m = this.shown().find(x => this.threadOf(x) === id);
    return m ? { id, kind: "direct", unverified: true, claimed: m.sender, title: m.sender, members: [{ name: null, key: m.senderKey }], created: m.received } : null;
  }
  /** Starts (or opens) the direct chat with `name`, after a lookup that found its messaging address. */
  async startDirect(name) {
    const c = await this.lookup(name, true);
    if (!c.registered) throw Object.assign(new Error(name + " isn't a registered name."), { code: "unregistered" });
    if (!c.key) throw Object.assign(new Error(name + " hasn't turned on messages."), { code: "nokey" });
    const id = convoIdOf(name);
    await this.mutate(s => {
      this.pinFirst(s, name, c.key, c.pqHash || null);
      if (!own(s.convos, id)) s.convos[id] = { id, kind: "direct", title: name, members: [{ name }], created: Date.now() };
    });
    try { await this.loadDropped(); } catch (e) {}    // their messages dropped earlier can come back now
    return id;
  }
  /** Starts (or opens) the direct chat with a messaging address that has no name. */
  async startAddress(key) {
    if (!/^[0-9a-f]{64}$/.test(key)) throw new Error("That isn't a messaging address.");
    const aid = "k:" + key;
    if (own(this.store.aliases, aid)) return convoIdOf(own(this.store.aliases, aid));
    const named = this.nameForKey(key);              // a named contact's address: their chat, not a second one
    if (named) {
      const id = convoIdOf(named);
      if (!own(this.store.convos, id)) await this.mutate(s => { if (!own(s.convos, id)) s.convos[id] = { id, kind: "direct", title: named, members: [{ name: named }], created: Date.now() }; });
      return id;
    }
    await this.mutate(s => {
      this.pinFirst(s, aid, key);
      if (!own(s.convos, aid)) s.convos[aid] = { id: aid, kind: "direct", title: shortFp(key), members: [{ name: null, key }], created: Date.now() };
    });
    try { await this.loadDropped(); } catch (e) {}    // their messages dropped earlier can come back now
    return aid;
  }
  peer(convo) { return convo.kind === "direct" ? memberId(convo.members[0]) : null; }
  title(convo) {
    if (convo.unverified) return "Not verified: " + (isAddressId(convo.claimed) ? "unnamed" : convo.claimed);
    return convo.kind === "direct" ? this.label(this.peer(convo)) : convo.title;
  }
  /** The conversation a message shows in: its own, or for an unverified one, "x:<the address it came from>". */
  threadOf(m) { return m.dir === "in" && this.trust(m) === "unverified" ? "x:" + m.senderKey : this.thread(m.convo); }
  /** A member's messaging address that is on the Blocked list (block wins over a chat), or null. */
  blockedKeyOf(convo) {
    const b = this.store.blockedKeys || {};
    for (const m of convo.members || []) { const k = m.name ? this.pinned(m.name) : m.key; if (k && b[k]) return k; }
    return null;
  }
  isBlocked(convo) { return convo.kind === "direct" && Boolean((this.profile(this.peer(convo)) || {}).blocked); }
  isMuted(convo) { return Boolean(convo.muted) || (convo.kind === "direct" && Boolean((this.profile(this.peer(convo)) || {}).muted)); }

  // -- messages --
  /**
   * Reads what came in and what was sent since last time. Returns true when anything changed. `names` false: without
   * reading names on chain (the name service just didn't answer: each read would wait lookupWait); the next sync does.
   */
  async sync(names = true) {
    let changed = false;
    // the outbox first: an incoming copy of something sent from here is recognised by it
    const ro = await this.api(`/api/messages/outbox?after=${this.outAfter}&since=${this.outSince}`);
    if (!ro.ok) throw Object.assign(new Error("outbox"), { status: ro.status });
    for (const item of ro.data.items) {
      this.outAfter = Math.max(this.outAfter, item.n);
      const m = this.openCopy(item);
      if (m) this.outbox.set(item.n, m);
      changed = true;
    }
    for (const ch of ro.data.changed) {
      const m = this.outbox.get(ch.n);
      if (m) { m.sends = m.sends.map((x, i) => Object.assign({}, x, ch.sends[i] || {})); changed = true; }
    }
    this.outSince = ro.data.rev || this.outSince;

    const ri = await this.api("/api/messages/inbox?after=" + this.inAfter);
    if (!ri.ok) throw Object.assign(new Error("inbox"), { status: ri.status });
    const fresh = [];
    this.sortFrom = Number.isSafeInteger(ri.data.sort_from) ? ri.data.sort_from : Infinity;   // an older server: the old rules
    // Only unsorted messages count against OPEN_BUDGET (chat messages and requests were decided already and all
    // open at once, so the newest history is there from the first sync). Past the budget, an unsorted message is
    // left for the next sync, and reading starts again from the first one left.
    let opened = 0, left = null;
    for (const item of ri.data.items.slice().sort((a, b) => a.n - b.n)) {
      const tag = ["c", "r", "d"].includes(item.k) ? item.k : "";
      if (this.inbox.has(item.n)) { this.tags.set(item.n, tag); if (item.keep) this.keptN.add(item.n); continue; }   // seen on an earlier, budgeted round
      if (!tag && opened++ >= OPEN_BUDGET) { if (left === null) left = item.n; continue; }
      const m = this.openIncoming(item);
      this.inbox.set(item.n, m);
      this.tags.set(item.n, tag);
      if (item.keep) this.keptN.add(item.n);
      if (m) fresh.push(m);
      changed = true;
    }
    const top = ri.data.items.reduce((x, i) => Math.max(x, i.n), this.inAfter);
    this.inAfter = left === null ? top : Math.max(this.inAfter, left - 1);
    // the guard's chain reads run beside the sync, never in front of the inbox
    if (!this.guarding) this.guarding = this.guardQueued().catch(() => {}).finally(() => { this.guarding = null; });
    const unread = new Set(ri.data.unread || []);
    if (unread.size !== this.unread.size || [...unread].some(n => !this.unread.has(n))) changed = true;
    this.unread = unread;
    // read the chain for names whose message came from an address not pinned for them, to tell a new
    // address from a stranger: only for people in your chats (and messages from before Requests). A stranger's
    // claimed name is never looked up here, so strangers can't make this phone work: Requests looks them up
    // when it is opened (checkRequests).
    // (over every message, not only new ones: a name the chain couldn't be asked about is tried again later)
    // one message that makes something here throw is set aside (this.bad), and the others go on
    const each = f => m => { try { return f(m); } catch (e) { this.bad.add(m.n); return false; } };
    let all = [...this.inbox.values()].filter(m => m && !this.bad.has(m.n));
    const unknown = [...new Set(all.filter(each(m => !isAddressId(m.sender) && !this.chainOf(m.sender)
      && !((this.profile(m.sender) || {}).keys || []).some(k => k.key === m.senderKey)
      && (m.n < this.sortFrom || this.isContactName(m.sender)))).map(m => m.sender))];
    // (all at once, each given up after lookupWait: with no internet the name service may never answer, and a sync
    // that waited on it would hold up everything after it, a send's result included)
    if (names) await Promise.all(unknown.filter(pid => Date.now() - (this.failed.get(pid) || 0) >= 30000).map(pid =>
      this.lookupSoon(pid, false, true).then(() => { this.failed.delete(pid); }, () => { this.failed.set(pid, Date.now()); })));
    if (await this.sortIncoming()) changed = true;
    all = this.storeOk ? all.filter(m => this.chatN.has(m.n) && !this.reqEver.has(m.n) && !this.wasDropped.has(m.n)) : [];
    // chats for people who wrote first: from before Requests, or someone already known (their chat was deleted
    // but the profile kept, or a contact's address writing under its name); only if the message is theirs, and
    // only from messages sorted into the chats (never one that was dropped or was ever a request)
    const newcomers = [...new Set(all.filter(each(m => m.kind === "direct" && this.trust(m) !== "unverified" && !this.convo(this.thread(m.convo)))).map(m => m.sender))];
    if (newcomers.length) {
      await this.mutate(s => {
        for (const pid of newcomers) try {
          const first = all.find(m => m.sender === pid && !this.bad.has(m.n) && this.trust(m) !== "unverified");
          if (!first) continue;
          const c = this.chainOf(pid);
          const id = convoIdOf(pid);
          if (own(s.convos, id)) continue;
          if (isAddressId(pid)) {
            if (!first.authentic) continue;               // an address that can't prove itself gets no chat
            this.pinFirst(s, pid, first.senderKey);
            s.convos[id] = { id, kind: "direct", title: shortFp(first.senderKey), members: [{ name: null, key: first.senderKey }], created: Date.now() };
          } else {
            const matched = first.authentic && c && c.key === first.senderKey;
            this.pinFirst(s, pid, matched ? first.senderKey : null, matched ? (c.pqHash || null) : null);
            s.convos[id] = { id, kind: "direct", title: pid, members: [{ name: pid }], created: Date.now() };
          }
        } catch (e) { for (const m of all) if (m.sender === pid) this.bad.add(m.n); }
      }, true);
    }
    if (names && await this.lazyCheck()) changed = true;
    // a blocked sender's messages count as read straight away
    const quiet = fresh.filter(m => this.chatN.has(m.n) && !this.bad.has(m.n)).filter(each(m => this.unread.has(m.n) && this.convo(this.threadOf(m)) && this.isBlocked(this.convo(this.threadOf(m)))));
    if (quiet.length) await this.markRead(null, quiet.map(m => m.n));
    // my own name, read once a page while what's kept for no internet doesn't match it yet (keepReadings)
    const meName = this.me.name, kept = this.store.me;
    if (names && meName && this.storeOk && this.hadBlob && !this.chain.get(meName) && !(kept && kept.name === meName && kept.key === this.me.public)
        && Date.now() - (this.failed.get(meName) || 0) >= 30000) {
      try { await this.lookupSoon(meName, false, true); this.failed.delete(meName); } catch (e) { this.failed.set(meName, Date.now()); }
    }
    await this.keepReadings();
    if (await this.mergeForks()) changed = true;
    return changed;
  }
  /**
   * Keeps in the saved chats what a send needs with no internet (the name service can't be reached; send() then goes
   * to the pinned address): whether my name's msg entry is this phone's address (store.me, for fromName), and the
   * full post-quantum key of each contact's pinned address (store.pq, by its hash: a pin keeps only the hash; a key
   * that doesn't hash to it is never used, savedPqEk). From this page's chain readings; written only on a change.
   */
  async keepReadings(bg = true) {
    if (!this.storeOk || !this.hadBlob) return;      // (never makes saved chats just for this: with none, there's no one to write to)
    const st = this.store, mine = this.me.name ? this.chain.get(this.me.name) : null;
    const meNow = mine ? (mine.key === this.me.public ? { name: this.me.name, key: this.me.public } : null) : undefined;   // undefined: not read
    const meChange = meNow !== undefined && JSON.stringify(meNow) !== JSON.stringify(st.me || null);
    const want = dict(), prev = dict(st.pq);
    for (const pid of Object.keys(st.profiles || {})) {
      const h = this.pinnedPq(pid); if (!h) continue;
      if (this.savedPqEk(h)) { want[h] = prev[h]; continue; }
      const c = this.chain.get(pid);
      if (c && c.pqEk && c.pqHash === h) want[h] = toHex(c.pqEk);
    }
    const pqChange = Object.keys(want).length !== Object.keys(prev).length || Object.keys(want).some(h => prev[h] !== want[h]);
    if (!meChange && !pqChange) return;
    try { await this.mutate(s => { if (meChange) { if (meNow) s.me = meNow; else delete s.me; } if (pqChange) s.pq = Object.assign({}, want); }, bg); } catch (e) {}
  }
  /** The post-quantum key kept for a pinned hash (keepReadings), or null; only a key that hashes to it. */
  savedPqEk(hash) {
    const hx = hash && own(this.store.pq, hash);
    if (typeof hx !== "string") return null;
    try { const ek = fromHex(hx); return toHex(sha256(ek)) === hash ? ek : null; } catch (e) { return null; }
  }

  // -- requests --
  /**
   * The dropped messages still on the server (the normal inbox read leaves them out), for when someone became a
   * contact: their messages from the last 7 days can come back (sortIncoming, at most REQ.PER_SENDER each).
   */
  async loadDropped() {
    let after = 0;
    for (let page = 0; page < 20; page++) {             // all of them (the server keeps at most 2000), 300 a read
      const r = await this.bgApi(`/api/messages/inbox?dropped=1&after=${after}&limit=${OPEN_BUDGET}`);
      if (!r.ok) return false;
      const items = (r.data.items || []).slice().sort((a, b) => a.n - b.n);
      for (const item of items) {
        after = Math.max(after, item.n);
        if (this.inbox.has(item.n)) continue;
        const m = this.openIncoming(item);
        this.inbox.set(item.n, m); this.tags.set(item.n, "d");
      }
      if (items.length < OPEN_BUDGET) break;
    }
    await this.sortIncoming();
    return true;
  }
  /** Incoming messages shown in chats: opened, and not a request. */
  shown() { return [...this.inbox.values()].filter(m => m && this.chatN.has(m.n)); }
  /** Whether `name` is someone in your chats: a chat with it, or its profile with a pinned address. */
  isContactName(name) {
    if (isAddressId(name)) return false;
    const p = this.profile(name);
    return Boolean(own(this.store.convos, this.thread(convoIdOf(name))) || (p && p.keys && p.keys.length));
  }
  /** Every messaging address of someone in your chats: pinned in a profile, an address chat's, a merged one. */
  knownKeys() {
    const s = new Set();
    for (const p of Object.values(this.store.profiles)) for (const k of p.keys || []) s.add(k.key);
    for (const c of Object.values(this.store.convos)) for (const m of c.members || []) if (m.key) s.add(m.key);
    for (const a of Object.keys(this.store.aliases)) if (isAddressId(a)) s.add(a.slice(2));
    return s;
  }
  /**
   * Whether an incoming message goes to the chats (true) or to Requests (false). Chats: everything that came
   * before Requests; then only a message that proves its address (authentic) and either is from someone in your
   * chats under their name or address (any trust but "unverified"), or comes from an address that is a contact's.
   */
  fromContact(m, keys = this.knownKeys()) {
    if (m.n < this.sortFrom) return true;
    if (!m.authentic) return false;
    if (this.trust(m) !== "unverified") {
      if (own(this.store.convos, this.thread(convoIdOf(m.sender)))) return true;
      if (isAddressId(m.sender) ? Boolean(this.profile(m.sender)) : this.isContactName(m.sender)) return true;
    }
    return keys.has(m.senderKey);
  }
  /**
   * How a request's sender shows: "name" (an authentic message from the address that LNS name has on chain),
   * "address" (an authentic message from a messaging address, no name), "claim" (authentic, names a name the
   * chain doesn't give this address for, or that wasn't read yet: `chainRead` false), "none" (can't prove its
   * address: anyone could have written it).
   */
  proofOf(m) {
    if (!m.authentic) return { proof: "none", claimed: isAddressId(m.sender) ? null : m.sender };
    if (isAddressId(m.sender)) return { proof: "address" };
    const c = this.chain.get(m.sender), was = own((this.store.req || {}).names, m.sender), now = Date.now();
    // a read this session, or the one kept from before, each for NAME_TTL; older answers count as not read
    // ("no address" answers last an hour only: a name may get its address soon after a stranger first claimed it)
    const ttl = k => k ? NAME_TTL : NAME_TTL_NONE;
    const key = c && now - c.at < ttl(c.key) ? c.key : was && typeof was === "object" && now - was.at < ttl(was.k) ? was.k : undefined;
    if (key && key === m.senderKey) return { proof: "name", name: m.sender, lookalike: this.lookalike(m.sender) };
    return { proof: "claim", claimed: m.sender, chainRead: key !== undefined };
  }
  /**
   * The name of someone in your chats that `name` could be mistaken for (another name that reads the same: rn/m,
   * vv/w, 1/l/i, 0/o, hyphens; or one letter added, removed or changed in a name of 4 or more), or null.
   */
  lookalike(name) {
    const skel = x => x.replace(/rn/g, "m").replace(/vv/g, "w").replace(/[1i]/g, "l").replace(/0/g, "o").replace(/-/g, "");
    const near = (a, b) => {                   // edit distance at most 1
      if (Math.abs(a.length - b.length) > 1) return false;
      let i = 0; while (i < a.length && i < b.length && a[i] === b[i]) i++;
      return a.slice(i + (a.length >= b.length ? 1 : 0)) === b.slice(i + (b.length >= a.length ? 1 : 0));
    };
    const mine = new Set([...Object.values(this.store.convos).flatMap(c => (c.members || []).map(m => m.name).filter(Boolean)),
      ...Object.keys(this.store.profiles).filter(p => !isAddressId(p) && (this.profile(p).keys || []).length)]);
    for (const c of mine) if (c !== name && (skel(c) === skel(name) || (Math.min(c.length, name.length) >= 4 && near(c, name)))) return c;
    return null;
  }
  /**
   * Sorts what came in: chats, requests, and what is deleted unread. Deleted (from the server, unread, counted
   * by reason in the store): an unopenable message the server hadn't sorted yet ("unreadable"); a request from a
   * blocked address ("blocked"), from anyone while "Only people I've written to" is on ("only": except one that
   * names someone in your chats while the chain couldn't be read, so a contact's new phone isn't lost), over the
   * caps ("caps"), older than REQ.AGE_MS ("age"). The server is told which are chats and which are requests (a
   * request is marked read there: it never counts). Returns whether anything changed.
   */
  async sortIncoming() {
    if (!this.storeOk) {                     // no good store this session: decide nothing, show only chat messages
      this.chatN = new Set([...this.inbox.keys()].filter(n => this.tags.get(n) === "c" && this.inbox.get(n)));
      this.reqs = []; this.held = new Set();
      return false;
    }
    const keys = this.knownKeys(), drop = new Map(), toChat = [], cands = [], chatN = new Set(), back = new Map();
    const blocked = this.store.blockedKeys || {}, only = Boolean((this.store.req || {}).onlyKnown), now = Date.now();
    for (const [n, m] of this.inbox) try {                // one message that throws is set aside, the rest go on
      if (this.bad.has(n) || this.frames.has(n)) continue;       // a frame is no message: not sorted, dropped or counted
      const tag = this.tags.get(n) || "";
      // a blocked address is hidden even when it is a contact's (block wins over a chat); kept, not dropped
      const hide = Boolean(m && m.authentic && blocked[m.senderKey]);
      if (tag === "c") { if (m && !hide) chatN.add(n); continue; }      // a chat message stays one, whatever else changed
      if (tag === "d") {                     // dropped (the server deletes it after a grace period): back only if
        this.dropping.delete(n);
        if (m && !hide && this.fromContact(m, keys)) (back.get(m.senderKey) || back.set(m.senderKey, []).get(m.senderKey)).push(n);   // it is a contact's
        continue;
      }
      if (this.dropping.has(n)) { drop.set(n, null); continue; }      // dropped before: stays dropped (tell the server again)
      if (!m) { if (n >= this.sortFrom && !tag && !this.own.has(n)) drop.set(n, "unreadable"); continue; }
      if (this.fromContact(m, keys)) { if (!hide) chatN.add(n); toChat.push(n); continue; }
      if (tag === "r") this.reqEver.add(n);
      cands.push(m);
    } catch (e) { this.bad.add(n); }
    // dropped messages that come back (their sender is a contact now): the newest REQ.PER_SENDER of each, as new
    const toUnread = [];
    // once per sender: the rest of their dropped messages stay dropped (and go after the grace period)
    const came = dict((this.store.req || {}).cameBack), cameNow = [];
    for (const [key, ns] of back) {
      if (own(came, key)) continue;
      cameNow.push(key);
      for (const n of ns.sort((a, b) => a - b).slice(-REQ.PER_SENDER)) { chatN.add(n); toChat.push(n); this.wasDropped.add(n); toUnread.push(n); }
    }
    for (const n of this.dropping) if (!this.inbox.has(n)) this.dropping.delete(n);    // gone from the server already
    const groups = new Map();
    for (const m of cands.sort((a, b) => a.n - b.n)) try {
      const pr = this.proofOf(m);
      if (blocked[m.senderKey]) { drop.set(m.n, "blocked"); continue; }
      if (only && !(pr.proof === "claim" && !pr.chainRead && this.isContactName(m.sender))) { drop.set(m.n, "only"); continue; }
      if (now - m.received > REQ.AGE_MS) { drop.set(m.n, "age"); continue; }
      const gid = (m.authentic ? "a:" : "u:") + m.senderKey;      // one that can't prove its address is never mixed with one that can
      const g = groups.get(gid) || groups.set(gid, { id: gid, key: m.senderKey, authentic: m.authentic, list: [] }).get(gid);
      if (g.list.length >= REQ.PER_SENDER) { drop.set(m.n, "caps"); continue; }
      g.list.push(m);
    } catch (e) { this.bad.add(m.n); }
    // a request shows as its first message's sender (its rank is set below)
    const reqs = [...groups.values()].flatMap(g => { try {
      const pr = this.proofOf(g.list[0]);
      const kept = this.openedReq.has(g.id) || g.list.some(m => this.keptN.has(m.n));
      return [Object.assign(g, { name: null, claimed: null, chainRead: true }, pr, { rank: !g.authentic ? 0 : kept ? 3 : pr.proof === "name" ? 2 : 1,
        first: g.list[0].n, at: g.list[g.list.length - 1].received, size: g.list.reduce((s, m) => s + (m.size || 0), 0) })];
    } catch (e) { for (const m of g.list) this.bad.add(m.n); return []; } });
    reqs.sort((a, b) => b.rank - a.rank || b.first - a.first);
    // Ranks: a request the user opened (or the server keeps) 3, a proven name 2, any other that proves its
    // address 1, the rest 0; within a rank the newest first. Requests claiming a name that hasn't been read for
    // them are held: never dropped by the caps before one read (lazyCheck reads held names first, in the
    // background; checkRequests when Requests is opened). "Read for them" means an answer that names an address,
    // or a "no address" answer newer than the request: one a stranger caused before she wrote doesn't count, so
    // claiming her name first costs her nothing. Held: up to REQ.HOLD names (the oldest half and the newest
    // half), up to 3 senders each (the first and the 2 newest). What this can't stop: REQ.HOLD / 2 other claimed
    // names on each side of hers, or 3 more senders claiming her name around her, then a burst, before a read.
    const names = dict((this.store.req || {}).names);
    const answer = name => { const c = this.chain.get(name), w = own(names, name);
      return c ? { k: c.key || "", at: c.at } : w && typeof w === "object" ? w : undefined; };
    const holdable = g => { if (!(g.authentic && g.proof === "claim")) return false;
      const a = answer(g.claimed); return !a || (a.k === "" && a.at < g.list[0].received); };
    const byName = new Map();
    for (const g of reqs.filter(holdable).sort((a, b) => a.first - b.first)) (byName.get(g.claimed) || byName.set(g.claimed, []).get(g.claimed)).push(g);
    const nameList = [...byName.values()], half = Math.ceil(REQ.HOLD / 2);
    const heldNames = [...nameList.slice(0, half), ...nameList.slice(Math.max(half, nameList.length - (REQ.HOLD - half)))];
    const hold = new Set(heldNames.flatMap(gs => gs.length <= 3 ? gs : [gs[0], ...gs.slice(-2)]));
    this.holdIds = new Set([...hold].map(g => g.id));
    let bytes = 0, counted = 0;
    this.reqs = [];
    for (const g of reqs) {
      if (hold.has(g)) { this.reqs.push(g); continue; }
      if (counted >= REQ.SENDERS || bytes + g.size > REQ.BYTES) { for (const m of g.list) drop.set(m.n, "caps"); continue; }
      bytes += g.size; counted++; this.reqs.push(g);
    }
    // near the caps (4 in 5 of them used): names start being read, so a real one is proven before it would be pushed out
    this.pressure = reqs.length > REQ.SENDERS * 0.8 || reqs.reduce((t, g) => t + g.size, 0) > REQ.BYTES * 0.8 || (hold.size > 0 && reqs.length > REQ.SENDERS);
    this.reqs.sort((a, b) => b.first - a.first);
    this.held = new Set(this.reqs.flatMap(g => g.list.map(m => m.n)));
    for (const n of this.held) this.reqEver.add(n);
    // decided, before anything is sent to the server: only these show in the chats or count as unread
    this.chatN = chatN;
    const toReq = [...this.held].filter(n => this.tags.get(n) !== "r");
    // requests the server should keep longest when its room fills: a proven name's, and ones the user opened
    const toKeep = this.reqs.filter(g => g.proof === "name" || this.openedReq.has(g.id)).flatMap(g => g.list.map(m => m.n)).filter(n => !this.keptN.has(n));
    let changed = false;
    if (drop.size) {
      const counts = {};
      for (const [n, why] of drop) {
        if (why && !this.dropping.has(n) && why !== "unreadable") counts[why] = (counts[why] || 0) + 1;   // counted once
        this.dropping.add(n); this.unread.delete(n);
      }
      // not inbox/delete: no user action. Whatever the server answers, the decision stands (dropping).
      const r = await this.bgApi("/api/messages/inbox/sort", { drop: [...drop.keys()] });
      if (r.ok) for (const n of drop.keys()) { this.tags.set(n, "d"); this.dropping.delete(n); }
      const keep = [...this.dropping].slice(-2000), had = ((this.store.req || {}).dropping || []).length;
      if (Object.keys(counts).length || had || keep.length) {
        try {
          await this.mutate(s => {
            const q = s.req = Object.assign({}, s.req); q.dropped = Object.assign({}, q.dropped);
            for (const [k, v] of Object.entries(counts)) q.dropped[k] = (q.dropped[k] || 0) + v;
            if (keep.length) q.dropping = keep; else delete q.dropping;     // until the server has deleted them
          }, true);
        } catch (e) {}                           // kept in memory; saved with the next change
      }
      changed = true;
    }
    if (toChat.length || toReq.length || toKeep.length) {
      const r = await this.bgApi("/api/messages/inbox/sort", { chat: toChat, request: toReq, unread: toUnread, keep: toKeep });
      if (r.ok) {
        for (const n of toChat) this.tags.set(n, "c");
        for (const n of toReq) { this.tags.set(n, "r"); this.unread.delete(n); }
        for (const n of toUnread) this.unread.add(n);
        for (const n of toKeep) this.keptN.add(n);
        if (cameNow.length) try {
          await this.mutate(st => {
            const q = st.req = Object.assign({}, st.req), c = dict(q.cameBack);
            for (const k of cameNow) c[k] = Date.now();
            const ks = Object.keys(c); for (const k of ks.slice(0, Math.max(0, ks.length - 500))) delete c[k];
            q.cameBack = c;
          }, true);
        } catch (e) {}
      }
    }
    return changed;
  }
  /** The requests, newest first: { id, key, authentic, proof, name, claimed, chainRead, list, at, size }. */
  requests() { return this.reqs; }
  /**
   * The user opened a request that claims a name the chain gave another address for: read it again (the name may
   * have been registered, or moved to a new phone, since). Returns whether that changed what it shows.
   */
  async recheck(id) {
    const g = this.reqs.find(x => x.id === id);
    if (!g || g.proof !== "claim" || !g.chainRead) return false;
    try { await this.lookup(g.claimed, true); } catch (e) { return false; }
    await this.readClaim(g.claimed, false);
    await this.sortIncoming();
    const now = this.reqs.find(x => x.id === id);
    return !!now && now.proof !== "claim";
  }
  /** The user opened a request: the server keeps it longest when its room fills (after unsorted messages). */
  async markOpened(id) {
    const g = this.reqs.find(x => x.id === id);
    if (!g || this.openedReq.has(id)) return;
    this.openedReq.add(id);
    const ns = g.list.map(m => m.n).filter(n => !this.keptN.has(n));
    if (ns.length && (await this.bgApi("/api/messages/inbox/sort", { keep: ns })).ok) for (const n of ns) this.keptN.add(n);
  }
  /**
   * While the requests near their caps (or claimed names are held unread past them), reads on chain the oldest
   * name a request claims that wasn't read yet, so a real LNS name ranks above addresses. In the background, at
   * most LAZY.PER_DAY a day (counted in the store before the read), the first a random LAZY.FIRST after the
   * pressure is first seen in this page, then a random LAZY.GAP apart; none otherwise.
   */
  async lazyCheck() {
    if (!this.storeOk || !this.pressure) return false;
    const now = Date.now();
    if (this.lazyAt === undefined) this.lazyAt = now + jitter(this.lazy.FIRST);   // never right at unlock
    if (now < this.lazyAt) return false;
    const today = new Date(now).toISOString().slice(0, 10), q = this.store.req || {};
    const used = q.lookups && q.lookups.day === today ? q.lookups.n : 0;
    if (used >= this.lazy.PER_DAY) return false;
    const held = this.holdIds || new Set();
    const g = this.reqs.filter(x => x.authentic && x.proof === "claim" && (!x.chainRead || held.has(x.id)))
      .sort((a, b) => (held.has(b.id) - held.has(a.id)) || a.first - b.first)[0];  // held ones first, then the oldest
    if (!g) return false;
    this.lazyAt = now + jitter(this.lazy.GAP);
    try { await this.mutate(s => { s.req = Object.assign({}, s.req, { lookups: { day: today, n: used + 1 } }); }, true); } catch (e) { return false; }
    await this.readClaim(g.claimed, true);
    await this.sortIncoming();
    return true;
  }
  /**
   * Reads a claimed name on chain and keeps what it gave (its messaging address, or "" for none) with the time,
   * so the name isn't read again while the answer counts (NAME_TTL; NAME_TTL_NONE for ""). False when the read
   * failed (it may be tried again later).
   */
  async readClaim(name, bg) {
    let c;
    try { c = await this.lookupSoon(name, false, bg); this.failed.delete(name); } catch (e) { this.failed.set(name, Date.now()); return false; }
    try {
      await this.mutate(s => {
        const q = s.req = Object.assign({}, s.req), names = dict(q.names);
        delete names[name]; names[name] = { k: c && c.key ? c.key : "", at: Date.now() };
        const ks = Object.keys(names);
        for (const k of ks.slice(0, Math.max(0, ks.length - this.lazy.NAMES))) delete names[k];
        q.names = names;
      }, true);
    } catch (e) {}
    return true;
  }
  /** How many messages "Only people I've written to", Block and the caps deleted unread, by reason. */
  dropped() { return Object.assign({ blocked: 0, only: 0, caps: 0, age: 0 }, (this.store.req || {}).dropped); }
  /** Reads from the chain the names that requests claim (at most `limit` not read yet), to show which are proven. */
  async checkRequests(limit = 10, keepGoing = () => true) {
    const names = [...new Set(this.reqs.filter(g => g.authentic && g.proof === "claim" && !g.chainRead).map(g => g.claimed))].slice(0, limit);
    let any = false;
    for (const name of names) {                // one at a time; stops when Requests is closed (keepGoing)
      if (!keepGoing()) break;
      if (Date.now() - (this.failed.get(name) || 0) < 30000) continue;
      if (await this.readClaim(name, true)) any = true;
    }
    if (any) await this.sortIncoming();
    return any;
  }
  async setOnlyKnown(on) { await this.mutate(s => { s.req = Object.assign({}, s.req, { onlyKnown: Boolean(on) }); }); await this.sortIncoming(); }
  onlyKnown() { return Boolean((this.store.req || {}).onlyKnown); }
  /**
   * Accepts a request: a chat with the proven name, or with the messaging address. A message that claims a
   * name it doesn't prove, or can't prove its address, can't be accepted (Delete or Block it).
   */
  async acceptRequest(id) {
    const g = this.reqs.find(x => x.id === id);
    if (!g) throw new Error("That request isn't there any more.");
    let cid;
    if (g.proof === "name") {
      const c = await this.lookup(g.name, true);
      if (c.key !== g.key) throw new Error(g.name + "'s messaging address on chain isn't the one this came from.");
      cid = convoIdOf(g.name);
      await this.mutate(s => {
        this.pinFirst(s, g.name, g.key, c.pqHash || null);
        if (!own(s.convos, cid)) s.convos[cid] = { id: cid, kind: "direct", title: g.name, members: [{ name: g.name }], created: Date.now() };
      });
    } else if (g.proof === "address") {
      cid = "k:" + g.key;
      await this.mutate(s => {
        this.pinFirst(s, cid, g.key);
        if (!own(s.convos, cid)) s.convos[cid] = { id: cid, kind: "direct", title: shortFp(g.key), members: [{ name: null, key: g.key }], created: Date.now() };
      });
    } else throw Object.assign(new Error("This one doesn't prove who sent it, so it can't become a chat."), { code: "unproven" });
    await this.loadDropped();                 // their messages dropped earlier can come back now
    return this.thread(cid);
  }
  /** Deletes a request's messages from this phone. */
  async deleteRequest(id) {
    const g = this.reqs.find(x => x.id === id);
    if (!g) return;
    const ns = g.list.map(m => m.n);
    const r = await this.api("/api/messages/inbox/delete", { ids: ns });
    if (r.ok) for (const n of ns) { this.inbox.delete(n); this.tags.delete(n); }
    await this.sortIncoming();
  }
  /** Blocks a request's messaging address (only one that proves it: anyone can write any address into a message). */
  async blockRequest(id) {
    const g = this.reqs.find(x => x.id === id);
    if (!g) return;
    if (!g.authentic) throw new Error("This one doesn't prove its address, so blocking it would block nobody.");
    await this.mutate(s => {
      const b = s.blockedKeys = dict(s.blockedKeys);
      b[g.key] = { at: Date.now(), name: g.proof === "name" ? g.name : null, claimed: g.proof === "claim" ? g.claimed : null };
      const ks = Object.keys(b);
      if (ks.length > BLOCKED_MAX) for (const k of ks.sort((x, y) => b[x].at - b[y].at).slice(0, ks.length - BLOCKED_MAX)) delete b[k];
    });
    await this.cancelSendsTo([g.key]);
    await this.sortIncoming();
  }
  /** Everyone blocked: addresses blocked from Requests, and people in your chats blocked on their profile. */
  blockedList() {
    const out = Object.entries(this.store.blockedKeys || {}).map(([key, b]) => ({ kind: "key", key, at: b.at, name: b.name || null, claimed: b.claimed || null }));
    for (const [pid, p] of Object.entries(this.store.profiles)) if (p.blocked) out.push({ kind: "profile", pid, at: p.updated || 0 });
    return out.sort((a, b) => b.at - a.at);
  }
  async unblock(entry) {
    if (entry.kind === "profile") return this.setProfile(entry.pid, { blocked: false });
    await this.mutate(s => { s.blockedKeys = dict(s.blockedKeys); delete s.blockedKeys[entry.key]; });
    await this.loadDropped();
  }

  openIncoming(item) {
    let raw;
    try { raw = unb64(item.payload); } catch (e) { return null; }
    if (raw[0] === REMOTE_FRAME) { this.frames.add(item.n); this.unread.delete(item.n); return null; }
    const msg = openMessage(this.me.secret, raw, this.pq ? this.pq.dk : null);
    if (!msg) return null;
    // a copy of something this device sent (a note to self, or a node handing back its own message)
    for (const o of this.outbox.values()) if (o.ids.includes(msg.id)) { this.own.add(item.n); return null; }
    const received = Date.parse(item.received) || Date.now();
    // "msg-<16 hex>" is the stand-in of a sender with no name; it must be the sender's own address, or the
    // message is someone pretending (it is shown as unverified, and starts no chat)
    const shaped = /^msg-[0-9a-f]{16}$/.test(msg.from);
    // one identity per key (canonKey); a key that isn't a point of the curve proves nothing
    const senderKey = canonKey(msg.fromKey), proven = msg.authentic && onCurve(senderKey);
    const pid = shaped ? "k:" + senderKey : msg.from;
    return { key: "i:" + item.n, n: item.n, dir: "in", kind: "direct", convo: convoIdOf(pid), sender: pid,
             senderKey, authentic: proven && (!shaped || msg.from === nameless(senderKey)), id: msg.id, text: msg.text,
             ts: Math.min(msg.ts, received + 300000), received, source: item.source || null, size: raw.length,
             wireV: msg.v || 1 };
  }
  openCopy(item) {
    const c = decryptBlob(this.key, "copy", item.copy);
    if (!c || c.v !== 1 || typeof c.convo !== "string") return null;
    return { key: "o:" + item.n, n: item.n, dir: "out", kind: /^[dk]:/.test(c.convo) ? "direct" : "group", convo: c.convo,
             sender: c.from, to: c.to || [], ids: c.ids || [], text: String(c.text || ""), ts: c.ts,
             wireV: c.wireV === 2 ? 2 : 1,
             sends: item.sends.map(x => ({ state: x.state, error: x.error || "", at: x.at, resend: x.resend !== false })) };
  }
  /**
   * Each send's state as the page shows it: "unconfirmed" (the messaging node gave no answer: it most likely
   * restarted, as it does on a local mesh at each network change, and forgot the send; the message most likely went)
   * counts as "sent" once that recipient wrote in this chat after it. Nothing in the protocol confirms delivery
   * (no receipts), so a later message from them is the only sign.
   */
  sendStates(m) {
    const states = (m.sends || []).map(x => x.state);
    if (!states.includes("unconfirmed")) return states;
    // (after it by this phone's clock: when theirs arrived, not the time their phone put on it, which may be behind)
    const later = this.messages(this.threadOf(m)).filter(x => x.dir === "in" && (x.received || x.ts) > m.ts && this.trust(x) !== "unverified");
    return states.map((st, i) => {
      if (st !== "unconfirmed") return st;
      const t = (m.to || [])[i];                     // (sends and `to` are in the same order)
      const from = x => !t || (t.name ? x.sender === t.name || x.senderKey === t.key : x.senderKey === t.key);
      return later.some(from) ? "sent" : st;
    });
  }
  /** Whether the last message each way in this conversation used Names Messages v2 (post-quantum). */
  isPostQuantum(id) {
    const list = this.messages(id);
    let lastIn = null, lastOut = null;
    for (let i = list.length - 1; i >= 0; i--) {
      const m = list[i];
      if (!lastIn && m.dir === "in") lastIn = m;
      if (!lastOut && m.dir === "out") lastOut = m;
      if (lastIn && lastOut) break;
    }
    return Boolean(lastIn && lastOut && lastIn.wireV === 2 && lastOut.wireV === 2);
  }
  /** Every message of a conversation, oldest first (a blocked person's are left out). */
  messages(id) {
    const convo = this.convo(id);
    const mine = m => m && this.threadOf(m) === id;
    if (convo && this.isBlocked(convo)) return [...this.outbox.values()].filter(mine).sort((a, b) => a.ts - b.ts);
    const seen = new Set(), out = [];
    for (const m of [...this.shown(), ...this.outbox.values()]) {
      if (!mine(m)) continue;
      if (m.dir === "in") { if (seen.has(m.id)) continue; seen.add(m.id); }
      out.push(m);
    }
    return out.sort((a, b) => a.ts - b.ts || a.n - b.n);
  }
  /**
   * How far to trust an incoming message:
   *   "ok"         sent with the key pinned for this name (and the chain agrees, or wasn't read yet);
   *   "old"        sent with a key accepted for this name earlier;
   *   "new-key"    sent with the name's new on-chain key, which isn't accepted yet;
   *   "address"    from a messaging address with no name: it proves it holds that address, nothing more;
   *   "unverified" not sent with any key known for this name, or the sender couldn't prove the key.
   */
  trust(m) {
    if (m.dir !== "in") return "ok";
    if (!m.authentic) return "unverified";
    if (isAddressId(m.sender)) return m.sender === "k:" + m.senderKey ? "address" : "unverified";
    const p = this.profile(m.sender);
    const keys = p ? p.keys.map(k => k.key) : [];
    if (keys.length && keys[keys.length - 1] === m.senderKey) return "ok";
    if (keys.includes(m.senderKey)) return "old";
    const c = this.chainOf(m.sender);
    if (c && c.key === m.senderKey) return keys.length ? "new-key" : "ok";
    return "unverified";
  }
  /** The conversation list: newest first, with the last message and the unread count. */
  conversations() {
    const out = [];
    const strangers = [...new Set(this.shown().filter(m => this.threadOf(m).startsWith("x:")).map(m => this.threadOf(m)))];
    for (const convo of [...Object.values(this.store.convos), ...strangers.map(id => this.convo(id))]) {
      const list = this.messages(convo.id);
      const last = list[list.length - 1] || null;
      const unread = list.filter(m => m.dir === "in" && this.unread.has(m.n)).length;
      out.push({ convo, last, unread, title: this.title(convo), muted: this.isMuted(convo), blocked: this.isBlocked(convo) || Boolean(this.blockedKeyOf(convo)),
                 at: last ? last.ts : convo.created });
    }
    return out.sort((a, b) => b.at - a.at);
  }
  unreadTotal() { return this.conversations().filter(c => !c.muted && !c.blocked).reduce((n, c) => n + c.unread, 0); }
  async markRead(id, ns = null) {
    ns = ns || this.messages(id).filter(m => m.dir === "in" && this.unread.has(m.n)).map(m => m.n);
    if (!ns.length) return;
    const r = await this.api("/api/messages/inbox/read", { ids: ns });
    if (r.ok) for (const n of ns) this.unread.delete(n);
  }

  /**
   * Why sending to this conversation can't happen right now, or null: { code, name, text }.
   * Reads each named member's key on chain (cached a minute), all at once, each given up after `lookupWait`.
   * A name that couldn't be read is { code: "offline", names }, returned only when nothing else stands in the way:
   * send() then goes to the address pinned for it (sendTargets), or says why not.
   */
  async sendBlocker(id, fresh = false, bg = false) {
    const convo = this.convo(id);
    if (!convo) return { code: "gone", text: "This chat was deleted." };
    if (convo.unverified) return { code: "unverified", text: "These messages didn't come from " + (isAddressId(convo.claimed) ? "the address they name" : convo.claimed + "'s messaging address") + ", so you can't reply here." };
    if (this.isBlocked(convo)) { const pid = this.peer(convo); return { code: "blocked", name: pid, text: "You blocked " + this.label(pid) + "." }; }
    const bk = this.blockedKeyOf(convo);
    if (bk) return { code: "blocked-key", key: bk, text: "You blocked this messaging address." };
    const reads = await Promise.all(convo.members.map(m => m.name ? this.lookupSoon(m.name, fresh, bg).then(c => ({ c }), () => ({ c: null })) : null));
    let offline = null;
    for (const [i, m] of convo.members.entries()) {
      if (!m.name) continue;                              // an address: nothing to check on chain
      const name = m.name, c = reads[i].c;
      if (!c) { offline = offline || { code: "offline", name, names: [], text: "Couldn't reach the name service." }; offline.names.push(name); continue; }
      if (!c.registered) return { code: "unregistered", name, text: name + " isn't a registered name any more." };
      if (!c.key) return { code: "nokey", name, text: name + " has turned off messages." };
      const pinned = this.pinned(name), pinnedPq = this.pinnedPq(name);
      if (pinned && (pinned !== c.key || (c.pqHash || null) !== pinnedPq)) {
        if (!this.isChecked(name)) return { code: "changed", name, text: name + "'s messaging address changed." };
        // checked, and the address changed: what is still queued for the checked address doesn't go either
        if (!this.cancelledFor.has(pinned)) { let n = null; try { n = await this.cancelSendsTo([pinned], bg); } catch (e) {} if (n !== null) this.cancelledFor.add(pinned); }
        return { code: "changed-checked", name, text: name + "'s messaging address changed since you checked it." };
      }
    }
    return offline;
  }
  /**
   * The address to seal to for each member, checked again synchronously right before sealing: the convo still
   * there and not blocked; for a name, its pinned address (or, at first contact, the one just read on chain),
   * and the chain's current reading still that same address (and v2 PQ key hash). Throws { code } like sendBlocker otherwise.
   * (A retry resends the payload sealed at the time; nothing is sealed again.)
   * `offline`: the names the name service couldn't be read for just now (sendBlocker). For each, with no reading this
   * session, the pinned address is used (a reading still in memory must agree with it, as above), with the pinned
   * post-quantum key kept in the store (savedPqEk), else classic (v1) sealing; such a target is marked `saved` (and
   * `classic` when a post-quantum key is pinned but none was kept). A name with nothing pinned is never sent to without a reading: { code: "offline-new" }.
   */
  sendTargets(id, offline = []) {
    const convo = this.convo(id), fail = (code, text) => { throw Object.assign(new Error(text), { code }); };
    if (!convo) fail("gone", "This chat was deleted.");
    if (convo.unverified) fail("unverified", "You can't reply here.");
    if (this.isBlocked(convo)) fail("blocked", "You blocked " + this.label(this.peer(convo)) + ".");
    if (this.blockedKeyOf(convo)) fail("blocked-key", "You blocked this messaging address.");
    return convo.members.map(m => {
      if (!m.name) return { name: null, key: m.key, pqEk: null, pqHash: null };
      const c = this.chain.get(m.name), pinned = this.pinned(m.name), pinnedPq = this.pinnedPq(m.name);
      if (offline.includes(m.name) && !pinned) fail("offline-new", "The name service can't be reached, and no messaging address is saved for " + m.name + " on this phone yet. It can be sent once the name service is reached.");
      if (offline.includes(m.name) && !c) {
        const ek = this.savedPqEk(pinnedPq);           // the pinned post-quantum key, kept from an earlier reading
        return { name: m.name, key: pinned, pqEk: ek, pqHash: ek ? pinnedPq : null, saved: true, classic: Boolean(pinnedPq) && !ek };
      }
      if (!c || !c.registered || !c.key) fail("offline", "Couldn't read " + m.name + " from the name service.");
      if (pinned && (c.key !== pinned || (c.pqHash || null) !== pinnedPq)) {
        fail(this.isChecked(m.name) ? "changed-checked" : "changed", m.name + "'s messaging address changed.");
      }
      return { name: m.name, key: pinned || c.key, pqEk: c.pqEk || null, pqHash: c.pqHash || null, saved: offline.includes(m.name) };
    });
  }
  /**
   * Seals `text` to every member, keeps an encrypted copy, and hands both to the server's sender. `info` (optional)
   * gets `saved`: the names sent to their pinned address because the name service couldn't be reached, and `classic`:
   * those of them sealed without their pinned post-quantum key (none kept on this phone yet).
   */
  async send(id, text, info = {}) {
    if (typeof text !== "string" || !text.trim() || text.length > MAX_TEXT) throw new Error("A message is 1 to " + MAX_TEXT + " characters.");
    // the members' names and my own read at once: with no internet each gives up after lookupWait, not one after another
    let down = false;                                     // the name service didn't answer just now
    const mine = this.me.name ? this.lookupSoon(this.me.name).catch(() => { down = true; return null; }) : null;   // (for fromName; kept for no internet by sync: keepReadings)
    const why = await this.sendBlocker(id);
    await mine;
    if (why && why.code !== "offline") throw Object.assign(new Error(why.text), { code: why.code });
    // From here to the last seal nothing awaits: the check sees exactly the state the seals use, so a chain read
    // finishing meanwhile (opening the chat, a sync) can't slip a new, unaccepted address in.
    const targets = this.sendTargets(id, why ? why.names : []);
    info.saved = targets.filter(t => t.saved).map(t => t.name);
    info.classic = targets.filter(t => t.saved && t.classic).map(t => t.name);
    const ts = Date.now(), to = [], ids = [], sends = [], from = this.fromName();
    let allV2 = targets.length > 0;
    for (const { name, key, pqEk, pqHash } of targets) {   // (pqEk null: classic sealing, v1)
      const sealed = pqEk
        ? sealV2({ to: fromHex(key), toEk: pqEk, from, fromSecret: this.me.secret, text, ts })
        : sealPadded({ to: fromHex(key), from, fromSecret: this.me.secret, text, ts });
      if (!pqEk) allV2 = false;
      to.push(name ? { name, key, pq: pqHash || null } : { name: null, key });
      ids.push(toHex(sealed.subarray(1, 33)));
      sends.push({ topic: inboxTopic(fromHex(key)), payload: b64(sealed) });
    }
    const unpinned = to.filter(t => t.name && !this.pinned(t.name));
    if (unpinned.length) await this.mutate(s => { for (const t of unpinned) this.pinFirst(s, t.name, t.key, t.pq || null); });
    const copy = encryptBlob(this.key, "copy", { v: 1, wireV: allV2 ? 2 : 1, convo: id, from, to, ids, text, ts });
    const r = await this.api("/api/messages/outbox", { copy, sends });
    if (!r.ok) throw Object.assign(new Error(r.data.error || "The message wasn't sent."), { status: r.status });
    await this.sync(!down && !why);                       // (here `why` can only be "offline")
    return r.data.n;
  }
  /**
   * Sends a message that wasn't sent again, unless sending to that chat is blocked now (blocked, an address that
   * changed, checked or not): then nothing goes, and the reason comes back as an error with its code.
   */
  async retry(n) {
    const m = this.outbox.get(n);
    if (m && m.convo) {
      const why = await this.sendBlocker(this.thread(m.convo));    // a chat merged into a name since: its chat now
      if (why && why.code !== "offline") throw Object.assign(new Error(why.text), { code: why.code });
    }
    const r = await this.api("/api/messages/outbox/retry", { n }); await this.sync(); return r.ok;
  }
  /** Cancels sends to these messaging addresses that haven't gone out yet (queued, or failed and waiting for Retry). */
  async cancelSendsTo(keys, bg = false) {
    const topics = [...new Set(keys.filter(k => /^[0-9a-f]{64}$/.test(k || "")))].map(k => inboxTopic(fromHex(k)));
    if (!topics.length) return 0;
    const r = await (bg ? this.bgApi : this.api)("/api/messages/outbox/cancel", { topics });
    return r.ok ? r.data.cancelled : null;                // null: it didn't go through (tried again later)
  }
  /**
   * Sends still waiting for a checked contact's address: read that name on chain in the background (at most once
   * every 15 s per name) and cancel them when the address changed, whether or not that chat is open.
   */
  async guardQueued() {
    const now = Date.now(), seen = new Set();
    for (const m of this.outbox.values()) {
      // only sends that go by themselves (queued); a failed one waits for Retry, which checks sendBlocker
      if (!m.sends.some(x => x.state === "queued")) continue;
      for (const t of m.to || []) {
        const p = t.name && this.profile(t.name);
        if (!p || !p.checked || p.checked.key !== t.key || seen.has(t.name)) continue;
        seen.add(t.name);
        if (now - (this.guarded.get(t.name) || 0) < 15000) continue;
        this.guarded.set(t.name, now);
        let c; try { c = await this.lookupSoon(t.name, true, true); } catch (e) { continue; }
        // as sendBlocker: only another address (or v2 PQ key) on chain is a change; "not registered" or "no address" cancels nothing
        const pqChanged = ("pq" in t) && (c.pqHash || null) !== (t.pq || null);
        if (c.registered && c.key && (c.key !== t.key || pqChanged)) { const n = await this.cancelSendsTo([t.key], true); if (n !== null) this.cancelledFor.add(t.key); }
      }
    }
  }

  async deleteMessage(m) {
    const r = await this.api(m.dir === "in" ? "/api/messages/inbox/delete" : "/api/messages/outbox/delete", { ids: [m.n] });
    if (r.ok) (m.dir === "in" ? this.inbox : this.outbox).delete(m.n);
    return r.ok;
  }
  /** Deletes a conversation's messages; with `profile`, the person's profile and note too. */
  async deleteConversation(id, profile = false) {
    const ins = this.shown().filter(m => this.threadOf(m) === id).map(m => m.n);
    const outs = [...this.outbox.values()].filter(m => this.threadOf(m) === id).map(m => m.n);
    if (ins.length) await this.api("/api/messages/inbox/delete", { ids: ins });
    if (outs.length) await this.api("/api/messages/outbox/delete", { ids: outs });
    for (const n of ins) this.inbox.delete(n);
    for (const n of outs) this.outbox.delete(n);
    const convo = this.convo(id);
    if (id.startsWith("x:")) return;
    await this.mutate(s => {
      delete s.convos[id];
      if (profile && convo && convo.kind === "direct") delete s.profiles[this.peer(convo)];
    });
  }
}
