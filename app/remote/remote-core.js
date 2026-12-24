// Names Remote v1, the phone's half, without any page code: pairing with one Basecamp by its QR code, reading the
// balances it allows, and asking for payments that are approved on that computer. The page (remote-ui.js), the tests
// and tools/remote-peer.mjs all run this file. The contract is REMOTE-V1.md (logos-names, docs/remote).
//
// Given from outside: storage, transport, clock, random.
//   storage.get() -> the saved state or null (live: another page may have changed it)
//   storage.update(fn, bg) -> runs fn(copy of the state) and saves the result as a whole; may run fn again when another
//     page saved in between; fn returning false saves nothing. Gives whether it saved. Throws when it couldn't be
//     saved, and then get() is as it was. The app keeps this in the encrypted saved chats (chat-core.js mutate), so the
//     server never sees it.
//   transport(topic, frame, bg) -> { sent: true | false | null, error }. false: surely not sent. null: nobody knows.
//
// A payment is saved before its frame goes out, and its frame goes out once. After that the phone only ever asks
// `status`. What it can't find out is "unknown", never "not sent".
import { inboxTopic, publicKeyOf, toHex, fromHex } from "../messages/msg-crypto.js";
import { onCurve, canonKey, shortFp } from "../messages/chat-core.js";
import { decodeOffer, linkKey, openFrame, pairCode, sealFrame, QR_PREFIX } from "./remote-crypto.js";

const MIN = 60000, HOUR = 60 * MIN;
export const LIFE = 15 * MIN;            // of a request (the longest the computer takes)
export const GRACE = 10 * MIN;           // after a payment's request ends: how long its outcome is still waited for
const KEEP_ASKING = 24 * HOUR;           // the computer forgets a request this long after it ends
const OFFER_MAX = 12 * MIN;              // an offer lives 10 minutes; one ending later than this means a wrong clock
const POLL = [45000, 90000, 3 * MIN, 5 * MIN];    // between status questions, by how many were asked; the last repeats
const POLLS_HOUR = 40;                   // status questions an hour, below the computer's 60
const READ_AGAIN = MIN;                  // between two balance questions, answered or not
const READS_HOUR = 20;                   // balance questions an hour: payments share the computer's 30 with them
const ARRIVE = 2 * MIN;                  // a pairing request may still arrive this long after the offer ends
const GONE_KEEP = HOUR;                  // a pairing given up here: a late "allowed" is answered with unpair this long
const SENDS_KEPT = 10, ASKS_KEPT = 8, GONE_KEPT = 4;

const OK_STATES = ["pending", "running", "done"];
const STATES = [...OK_STATES, "rejected", "failed", "expired", "refused", "unknown"];
/** Nothing changes these any more. "unknown" isn't one: it may still become "done". */
export const FINAL = ["done", "rejected", "failed", "expired", "refused"];
export const isFinal = s => FINAL.includes(s);

export const WORDS = {
  not_pair: "That isn't a code from Names on your computer. On the computer, open Names and choose to connect a phone.",
  newer: "That code is from a newer version of Names. Update this app first.",
  damaged: "That code can't be read. Make a new one on your computer.",
  offer_expired: "That code has expired. Make a new one on your computer.",
  offer_clock: "The clocks on this phone and your computer don't match. Check the date and time on both, then scan again.",
  own: "That code is this phone's own. Scan the one on your computer.",
  already: "This phone is already connected to a computer. Disconnect it first.",
  not_linked: "This phone isn't connected to a computer.",
  busy: "Your last request isn't finished yet.",
  read_wait: "You can refresh once a minute. Try again in a moment.",
  read_hour: "You've refreshed many times this hour. Wait a while, then try again.",
  no_ask: "Your computer doesn't let this phone ask to send. You can allow it on the computer.",
  no_read: "Your computer doesn't let this phone see balances. You can allow it on the computer.",
  paused: "This phone is paused on your computer.",
  to: "Enter an LNS name or a LEZ account.",
  wallet: "That's a Logos wallet address. LEZ goes to an LNS name or a LEZ account.",
  private: "That's a private account, which can't be paid by its address. Use an LNS name or a public account.",
};
/** Why the computer refused a payment request, before anything was queued. */
export const REFUSED = {
  expired: "It reached your computer too late. Nothing was sent.",
  clock: "The clocks on this phone and your computer don't match. Check the date and time on both. Nothing was sent.",
  not_allowed: "Your computer doesn't allow this now. Nothing was sent.",
  too_many: "Too many requests. Wait a while, then ask again. Nothing was sent.",
  bad_request: "Your computer didn't understand the request. Nothing was sent.",
};
const own = (o, k) => (o && Object.prototype.hasOwnProperty.call(o, k) ? o[k] : undefined);
const fail = (code, text) => { throw Object.assign(new Error(text || WORDS[code] || code), { code }); };

/** Text from the computer, for the screen: one line, nothing invisible or direction-changing, at most `max` characters. */
export function cleanText(v, max) {
  if (typeof v !== "string") return "";
  return [...v.replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\p{Cs}]+/gu, " ").replace(/\s+/g, " ").trim()].slice(0, max).join("").trim();
}

const LABEL = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;
const isLabel = s => LABEL.test(s) && !s.includes("--");
const shortId = id => id.slice(0, 4) + "…" + id.slice(-4);
/** Who to pay, as typed or scanned: { to (what the computer is sent), who (for the screen), name? }. Throws in plain words. */
export function readTo(text) {
  const raw = String(text ?? "").trim();
  if (/^Private\//i.test(raw)) fail("private");
  // an account, "Public/" or not, maybe with its key as a Receive code has it. A LEZ 0.4 initial key (66 hex, "00"
  // first) pays an account the network hasn't seen yet, so it is the better address; an older key is left out.
  const m = /^(Public\/)?([1-9A-HJ-NP-Za-km-z]{32,44})(?:\s+([0-9a-fA-F]{64}|[0-9a-fA-F]{66}))?$/.exec(raw);
  if (m && (m[1] || m[3] || m[2].length >= 40)) {
    const key = m[3] && m[3].length === 66 ? m[3].toLowerCase() : "";
    // (nothing here checks that the two belong together: what is shown is always what is sent)
    return key.startsWith("00") ? { to: key, who: "key " + shortId(key) } : { to: "Public/" + m[2], who: shortId(m[2]) };
  }
  if (/^00[0-9a-fA-F]{64}$/.test(raw)) return { to: raw.toLowerCase(), who: "key " + shortId(raw.toLowerCase()) };
  if (/^[0-9a-fA-F]{64}$/.test(raw)) fail("wallet");
  const name = raw.replace(/[A-Z]/g, c => c.toLowerCase()).replace(/^lns:(?:\/\/)?/, "").replace(/^@/, "").replace(/\.lez$/, "");
  const parts = name.split(".");
  if (name.length > 62 || parts.length > 2 || !parts.every(isLabel)) fail("to");
  return { to: name, who: name, name };
}
/** An amount as typed, as plain digits; read as Names reads it (commas or _ only between groups of three). */
export function readAmount(text) {
  const t = String(text ?? "").trim(), bad = s => fail("amount", s);
  if (!t) bad("Enter an amount, such as 1,000.");
  if (!/^[0-9,_]*[0-9][0-9,_]*$/.test(t)) bad("Enter a whole number above 0, such as 1000 or 1,000.");
  const g = t.split(/[,_]/);
  if (g.length > 1 && !(/^[1-9][0-9]{0,2}$/.test(g[0]) && g.slice(1).every(x => /^[0-9]{3}$/.test(x)))) bad("Commas go only between groups of three digits, such as 1,000.");
  const n = g.join("").replace(/^0+/, "");
  if (!n) bad("Enter an amount above 0.");
  if (n.length > 39 || BigInt(n) >= 1n << 128n) bad("That is more than an amount can be.");
  return n;
}

const HEX32 = /^[0-9a-f]{32}$/, stamp = v => (Number.isSafeInteger(v) && v > 0 ? v : null);
const readPerms = p => (p && typeof p === "object" && typeof p.read === "boolean" && typeof p.ask === "boolean" ? { read: p.read, ask: p.ask } : null);
const readTx = v => { const t = v && typeof v === "object" ? own(v, "tx") : null; return typeof t === "string" && /^[0-9A-Za-z]{8,128}$/.test(t) ? t : ""; };
function readAccounts(v) {
  if (!v || typeof v !== "object" || !Array.isArray(v.accounts)) return null;
  const list = [];
  for (const a of v.accounts.slice(0, 100)) {
    if (!a || typeof a !== "object" || typeof a.account !== "string" || !/^Public\/[1-9A-HJ-NP-Za-km-z]{32,44}$/.test(a.account)) continue;
    list.push({ account: a.account, label: cleanText(a.label, 60), balance: typeof a.balance === "string" && /^[0-9]{1,39}$/.test(a.balance) ? a.balance : null });
  }
  return { network: cleanText(v.network, 80), list };
}
const fresh = () => ({ v: 1, pair: null, link: null, gone: [], balances: null, reads: [], readError: "", asked: [], sends: [], polls: [], note: "" });
const norm = r => Object.assign(fresh(), r && r.v === 1 ? r : {});

export class Remote {
  /** me: { secret: Uint8Array }; storage and transport as above; now() in ms; random(n) -> n random bytes. */
  constructor({ me, storage, transport, now = Date.now, random = n => crypto.getRandomValues(new Uint8Array(n)) }) {
    Object.assign(this, { storage, transport, now, random });
    this.secret = me.secret; this.pub = publicKeyOf(me.secret); this.hex = toHex(this.pub);
    this.started = now();
    this.offer = null;                    // a scanned code, until Connect: in memory only
    this.askedHere = new Set();           // payments made or asked about since this page opened
    this.queue = Promise.resolve();
  }
  state() { return norm(this.storage.get()); }
  update(fn, bg = false) {
    return this.storage.update(old => { const r = norm(old); if (fn(r) === false) return false; for (const k of Object.keys(old)) delete old[k]; Object.assign(old, r); }, bg);
  }
  /** One thing at a time: a frame coming in never lands in the middle of a request going out. */
  alone(fn) { const p = this.queue.then(fn); this.queue = p.catch(() => {}); return p; }
  id() { return toHex(this.random(16)); }
  seal(to, psk, body) { return sealFrame({ to: fromHex(to), fromSecret: this.secret, psk, body, eph: this.random(32), nonce: this.random(24) }); }
  async post(to, frame, bg) { try { return (await this.transport(inboxTopic(fromHex(to)), frame, bg)) || { sent: null }; } catch (e) { return { sent: null }; } }

  /** The payments asked of the computer that is linked now. Another computer's keep their last state until it is linked again. */
  sendsOf(r) { return r.link ? r.sends.filter(s => s.computer === r.link.computer) : []; }
  /** Why no balance question can go out now: "" | "read_wait" | "read_hour". */
  readWait(r, now = this.now()) {
    const last = r.asked[r.asked.length - 1];
    return last && Math.abs(now - last) < READ_AGAIN ? "read_wait" : r.asked.filter(t => t <= now && now - t < HOUR).length >= READS_HOUR ? "read_hour" : "";
  }

  /** What the screen shows. Nothing secret in it. */
  view() {
    const r = this.state(), l = r.link, now = this.now(), mine = this.sendsOf(r), s = mine.filter(x => !x.seen).pop();
    const left = r.sends.filter(x => !x.seen && !isFinal(x.state) && !mine.includes(x) && now <= x.exp + KEEP_ASKING).pop();
    return {
      offer: this.offer ? { key: shortFp(this.offer.computer) } : null,
      waiting: r.pair ? { code: r.pair.code, same: r.pair.same, allowed: !!r.pair.accept, exp: r.pair.exp } : null,
      link: l ? { name: l.name, read: l.perms.read, ask: l.perms.ask, paused: l.paused, since: l.since } : null,
      balances: l && l.perms.read ? r.balances : null, reading: r.reads.length ? r.reads[r.reads.length - 1].at : 0, readError: r.readError, readWait: l ? this.readWait(r) : "",
      send: s ? { id: s.id, to: s.to, who: s.who, amount: s.amount, at: s.iat, exp: s.exp, asked: s.asked, state: s.state, tx: s.tx, error: s.error } : null,
      // one asked of a computer this phone isn't connected to now, whose end isn't known here
      elsewhere: left ? { who: left.who, amount: left.amount, name: left.name } : null,
      note: r.note,
      active: Boolean(r.pair || (l && (r.reads.length || mine.some(x => !isFinal(x.state) && now <= x.exp + GRACE)))),
    };
  }

  // ---- pairing ----
  /** A scanned code: checked, kept in memory, nothing sent. Returns { key } to show; throws in plain words. */
  scan(text) {
    this.offer = null;
    const r = this.state(), t = typeof text === "string" ? text.trim() : "";
    if (r.link || r.pair) fail("already");
    if (!t.startsWith(QR_PREFIX)) fail(/^names-pair:/.test(t) ? "newer" : "not_pair");
    const o = decodeOffer(t);
    if (!o) fail("damaged");
    const computer = toHex(o.computer);
    if (computer === this.hex) fail("own");
    if (canonKey(computer) !== computer || !onCurve(computer)) fail("damaged");
    this.offerClock(o.exp);
    this.offer = { computer, secret: o.secret, exp: o.exp };
    return { key: shortFp(computer) };
  }
  offerClock(exp) {
    const left = exp * 1000 - this.now();
    if (left <= 0) fail("offer_expired");
    if (left > OFFER_MAX) fail("offer_clock");
  }
  dropOffer() { this.offer = null; }
  /** The person tapped Connect: asks the computer, which answers with what the six digits are made from. `name` is what the computer calls this phone. */
  connect(name) {
    return this.alone(async () => {
      const o = this.offer;
      if (!o) fail("damaged");
      try { this.offerClock(o.exp); } catch (e) { this.offer = null; throw e; }
      const id = this.id(), iat = this.now(), exp = Math.min(o.exp * 1000 + ARRIVE, iat + LIFE);
      const frame = this.seal(o.computer, o.secret, { v: 1, t: "pair.request", id, iat, exp, name: cleanText(name, 40) || "Phone" });
      const link = toHex(linkKey(o.secret, fromHex(o.computer), this.pub));
      // (the one-time secret is kept only until the computer's check has come: the six digits need it, a reload in between too)
      if (!await this.update(r => { if (r.link || r.pair) return false; r.pair = { id, computer: o.computer, link, secret: toHex(o.secret), code: "", same: false, exp, perms: null, accept: null }; r.note = ""; })) fail("already");
      const out = await this.post(o.computer, frame, false);
      if (out.sent === false) {
        await this.update(r => { if (!r.pair || r.pair.id !== id) return false; r.pair = null; });
        fail("offline", out.error || "Messages are offline. Try again in a moment.");
      }
      this.offer = null;
      return id;
    });
  }
  /**
   * The person compared the six digits and tapped "It's the same code". Nothing connects without this, whichever of the
   * tap and the computer's "allowed" comes first. False when there are no digits yet, or it was tapped already.
   */
  confirm() { return this.alone(() => this.update(r => { const p = r.pair; if (!p || !p.code || p.same) return false; p.same = true; if (p.accept) this.join(r); })); }
  /** Stops waiting for the computer's answer, and tells it. */
  cancel() { return this.alone(() => this.end("")); }
  /** Disconnects: at once here, whether or not the computer hears it. */
  unpair() { return this.alone(() => this.end("")); }
  async end(note, bg = false) {
    const r = this.state(), p = r.link || r.pair;
    this.offer = null;
    if (!p) return false;
    const frame = this.seal(p.computer, fromHex(r.link ? r.link.key : r.pair.link), { v: 1, t: "unpair" });
    await this.update(x => {
      x.gone = x.gone.filter(g => this.now() <= g.until);
      if (x.pair) x.gone = [...x.gone, { id: x.pair.id, computer: x.pair.computer, link: x.pair.link, until: this.now() + GONE_KEEP }].slice(-GONE_KEPT);
      this.clear(x, note);
    }, bg);
    await this.post(p.computer, frame, bg);
    return true;
  }
  clear(r, note) {
    // (the payments keep their last state: connecting to the same computer again goes on asking about them)
    r.pair = null; r.link = null; r.balances = null; r.reads = []; r.readError = ""; r.asked = []; r.note = note;
  }
  clearNote() { return this.alone(() => this.update(r => { if (!r.note) return false; r.note = ""; })); }

  // ---- requests ----
  linked(need) {
    const l = this.state().link;
    if (!l) fail("not_linked");
    if (l.paused) fail("paused");
    if (!l.perms[need]) fail(need === "ask" ? "no_ask" : "no_read");
    return l;
  }
  request(l, op, args) {
    const id = this.id(), iat = this.now(), exp = iat + LIFE;
    return { id, iat, exp, frame: this.seal(l.computer, fromHex(l.key), { v: 1, t: "req", id, iat, exp, op, args }) };
  }
  /** Asks for the balances, at most once a minute. False when a question is already on its way. */
  accounts(bg = false) {
    return this.alone(async () => {
      const l = this.linked("read"), q = this.request(l, "accounts", {});
      let wait = "";
      const go = await this.update(r => {
        wait = this.readWait(r, q.iat);
        if (!r.link || r.link.key !== l.key || wait) { if (r.reads.some(x => Math.abs(q.iat - x.at) < READ_AGAIN)) wait = ""; return false; }
        r.asked = [...r.asked.filter(t => t <= q.iat && q.iat - t < HOUR), q.iat];
        r.reads = [...r.reads, { id: q.id, at: q.iat, exp: q.exp }].slice(-ASKS_KEPT); r.readError = "";
      }, bg);
      if (!go) { if (wait) fail(wait); return false; }
      const out = await this.post(l.computer, q.frame, bg);
      if (out.sent === false) {
        await this.update(r => { r.reads = r.reads.filter(x => x.id !== q.id); r.asked = r.asked.filter(t => t !== q.iat); }, bg);
        fail("offline", out.error || "Messages are offline. Try again in a moment.");
      }
      return q.id;
    });
  }
  /** Asks the computer to pay. Saved first, sent once. Returns the request's id. Only an open payment of this same computer is in the way. */
  send(to, amount) {
    return this.alone(async () => {
      const l = this.linked("ask"), who = readTo(to), n = readAmount(amount);
      const q = this.request(l, "send", { to: who.to, amount: n, asset: "LEZ" });
      const go = await this.update(r => {
        if (!r.link || r.link.key !== l.key || this.sendsOf(r).some(s => !s.seen)) return false;
        while (r.sends.length >= SENDS_KEPT) { const i = r.sends.findIndex(s => s.seen || isFinal(s.state)); r.sends.splice(Math.max(i, 0), 1); }     // (an open one goes last)
        r.sends = [...r.sends, { id: q.id, computer: l.computer, name: l.name, to: who.to, who: who.who, amount: n, iat: q.iat, exp: q.exp, state: "asking", at: 0, tx: "", error: "", asks: [], asked: q.iat, count: 0, seen: false }];
      });
      if (!go) fail("busy");
      this.askedHere.add(q.id);
      const out = await this.post(l.computer, q.frame, false);
      if (out.sent === false) {
        await this.update(r => { r.sends = r.sends.filter(s => s.id !== q.id); });
        fail("offline", (out.error || "Messages are offline.") + " Nothing was sent.");
      }
      return q.id;
    });
  }
  /** Asks what became of a payment. Never sends it again. False when it is too soon to ask, or there is nothing to ask. */
  status(id, bg = false) { return this.alone(() => this.ask(id, bg)); }
  async ask(id, bg) {
    const l = this.state().link;
    if (!l) return false;
    const q = this.request(l, "status", { id });
    const go = await this.update(r => {
      const s = this.sendsOf(r).find(x => x.id === id);
      r.polls = r.polls.filter(t => t <= q.iat && q.iat - t < HOUR);
      if (!s || isFinal(s.state) || !r.link || r.link.key !== l.key || r.polls.length >= POLLS_HOUR || q.iat > s.exp + KEEP_ASKING) return false;
      if (Math.abs(q.iat - s.asked) < 20000) return false;
      r.polls.push(q.iat); s.asks = [...s.asks, q.id].slice(-ASKS_KEPT); s.asked = q.iat; s.count++;
    }, bg);
    if (go) this.askedHere.add(id);
    return go ? (await this.post(l.computer, q.frame, bg)).sent !== false : false;
  }
  /** The person has read how a payment ended (or that nobody knows): the screen is free for the next one. */
  dismiss(id) {
    return this.alone(() => this.update(r => {
      const s = r.sends.find(x => x.id === id);
      if (!s || s.seen || !(isFinal(s.state) || s.state === "unknown")) return false;
      s.seen = true;
    }));
  }

  // ---- what comes in ----
  /**
   * One frame off the inbox. Returns what it was ("check", "accept", "held" for an accept that waits for the person's tap, "refuse", "perms", "unpair", "res", "late") or "" when it
   * isn't from this phone's computer, is old, or came before. Throws only when the change couldn't be saved: the
   * caller keeps the frame and tries it again.
   */
  receive(frame) {
    return this.alone(async () => {
      const r = this.state(), p = r.link || r.pair, key = p && (r.link ? p.key : p.link);
      const open = (psk, computer) => {
        const got = openFrame({ secret: this.secret, psk: fromHex(psk), frame });
        return got && toHex(got.from) === computer && got.body.v === 1 ? got.body : null;
      };
      const b = p && open(key, p.computer);
      if (!b) {                           // a pairing given up here that the computer allowed after all: undone there too
        for (const g of r.gone) {
          if (this.now() > g.until) continue;
          const late = open(g.link, g.computer);
          if (!late) continue;
          if (late.t !== "pair.accept" || late.re !== g.id) return "";
          await this.post(g.computer, this.seal(g.computer, fromHex(g.link), { v: 1, t: "unpair" }), true);
          return "late";
        }
        return "";
      }
      const on = { "pair.check": this.onCheck, "pair.accept": this.onAccept, "pair.refuse": this.onRefuse, perms: this.onPerms, unpair: this.onUnpair, res: this.onRes };
      const act = typeof b.t === "string" ? own(on, b.t) : null;
      let what = "";
      if (act) await this.update(x => {
        const q = x.link || x.pair;                   // still the same pairing, whatever another page did meanwhile
        what = (q && (x.link ? q.key : q.link) === key && act.call(this, x, b)) || "";
        if (!what) return false;
      }, true);
      return what;
    });
  }
  onCheck(r, b) {                                      // the first one counts; the digits never change after that
    const p = r.pair;
    if (!p || b.re !== p.id || p.code || typeof b.nonce !== "string" || !/^[0-9a-f]{64}$/.test(b.nonce)) return "";
    p.code = pairCode(fromHex(p.secret), fromHex(p.computer), this.pub, fromHex(b.nonce));
    p.secret = "";
    return "check";
  }
  onAccept(r, b) {
    const perms = readPerms(b.perms), p = r.pair;
    if (!p || b.re !== p.id || !perms || p.accept) return "";
    p.accept = { name: cleanText(b.name, 40) || "Your computer", perms };
    if (!p.same) return "held";                       // never connected before the person has compared the digits
    this.join(r);
    return "accept";
  }
  join(r) {
    const p = r.pair, now = p.perms;                  // (a `perms` that overtook the accept)
    r.link = { computer: p.computer, key: p.link, name: p.accept.name, perms: now ? now.perms : p.accept.perms,
               paused: now ? now.paused : false, permsAt: now ? now.at : 0, since: this.now() };
    r.pair = null; r.note = "";
    for (const s of this.sendsOf(r)) this.askedHere.delete(s.id);                // asked about at once
  }
  onRefuse(r, b) {
    if (!r.pair || b.re !== r.pair.id) return "";
    this.clear(r, "refused");
    return "refuse";
  }
  onPerms(r, b) {
    const perms = readPerms(b.perms), at = stamp(b.at);
    if (!perms || !at || typeof b.paused !== "boolean") return "";
    if (r.pair) {
      if (r.pair.perms && r.pair.perms.at >= at) return "";
      r.pair.perms = { at, perms, paused: b.paused };
      return "perms";
    }
    if (r.link.permsAt >= at) return "";
    Object.assign(r.link, { perms, paused: b.paused, permsAt: at });
    if (!perms.read) { r.balances = null; r.reads = []; r.readError = ""; }
    return "perms";
  }
  onUnpair(r) {
    const open = this.sendsOf(r).some(s => !s.seen && !isFinal(s.state));
    this.clear(r, !r.link ? "refused" : open ? "ended_send" : "ended"); return "unpair";
  }
  onRes(r, b) {
    const at = stamp(b.at);
    if (!r.link || !at || typeof b.re !== "string" || !HEX32.test(b.re) || !STATES.includes(b.state) || b.ok !== OK_STATES.includes(b.state)) return "";
    const i = r.reads.findIndex(x => x.id === b.re);
    if (i >= 0) {
      const x = r.reads[i], got = b.state === "done" ? readAccounts(b.value) : null;
      if (this.now() > x.exp) return "";               // too old to show as now; tick says that no answer came
      if (!got) { r.reads.splice(i, 1); r.readError = b.state === "refused" && typeof b.error === "string" && own(REFUSED, b.error) ? b.error : "failed"; }
      else { r.balances = { at: x.at, ...got }; r.readError = ""; r.reads.splice(0, i + 1); }      // (an older question's answer counts no more)
      return "res";
    }
    const s = this.sendsOf(r).find(x => x.id === b.re || x.asks.includes(b.re));
    if (!s || isFinal(s.state) || at <= s.at) return "";
    const byStatus = s.id !== b.re;
    // the question was refused, not the payment; or a copy of the request was, after an answer to the request itself
    if (b.state === "refused" && (byStatus || s.state !== "asking" || s.at !== 0)) return "";
    s.at = at;
    s.tx = readTx(b.value) || s.tx;
    // the computer doesn't have it: it may still be on its way there, until it is too late for it to be taken
    if (byStatus && b.state === "unknown" && s.state === "asking" && !s.tx && this.now() < s.exp) return "res";
    s.state = b.state;
    s.error = b.state === "refused" ? (typeof b.error === "string" && own(REFUSED, b.error) ? b.error : "bad_request") : b.state === "failed" ? cleanText(b.error, 200) : "";
    return "res";
  }

  /**
   * What time does: gives up on a pairing nobody answered, says "unknown" for a payment whose time is over, and asks
   * `status` now and then (at once for a payment from before this page opened). Called after each look at the inbox, so
   * an answer that was already here comes first. Background work: never the user being active.
   */
  tick() {
    return this.alone(async () => {
      const now = this.now(), r = this.state();
      // (an answer may still be on its way in when the page has just opened; an allowed one waits for the person)
      if (r.pair && !(r.pair.code && r.pair.accept) && now > r.pair.exp + MIN && now - this.started > 90000) { await this.end("timeout", true); return; }
      const over = (x, s) => s.computer === (x.link && x.link.computer) && !isFinal(s.state) && s.state !== "unknown" && now > s.exp + GRACE;
      if (r.sends.some(s => over(r, s)) || r.reads.some(x => now > x.exp) || r.gone.some(g => now > g.until)) await this.update(x => {
        for (const s of x.sends) if (over(x, s)) s.state = "unknown";
        const n = x.reads.length; x.reads = x.reads.filter(q => now <= q.exp);
        if (n && !x.reads.length) x.readError = "late";
        x.gone = x.gone.filter(g => now <= g.until);
      }, true);
      if (!r.link) return;
      for (const s of this.sendsOf(this.state())) {
        if (isFinal(s.state) || now > s.exp + KEEP_ASKING) continue;
        const gap = POLL[Math.min(s.count, POLL.length - 1)];
        if (!this.askedHere.has(s.id) || (now <= s.exp + GRACE && now - s.asked >= gap)) await this.ask(s.id, true);
      }
    });
  }
}
/** How a payment stands, in the words the phone uses: { title, text, cls }. */
export function sendWords(s) {
  const what = BigInt(s.amount).toLocaleString("en-US") + " LEZ to " + s.who;
  switch (s.state) {
    case "asking": return { title: "Asking your computer…", text: what + ". This can take a minute or more. Keep Names open on the computer.", cls: "" };
    case "pending": return { title: "Approve it on your computer", text: what + ".", cls: "" };
    case "running": return { title: "Approved. Sending…", text: what + ".", cls: "" };
    case "done": return { title: "Sent", text: what + ".", cls: "ok" };
    case "rejected": return { title: "Rejected on your computer", text: what + ". Nothing was sent.", cls: "bad" };
    case "expired": return { title: "Not approved in time", text: what + ". Nothing was sent.", cls: "bad" };
    case "refused": return { title: "Not sent", text: REFUSED[s.error] || REFUSED.bad_request, cls: "bad" };
    case "failed": return { title: "Not sent", text: s.error || "Your computer couldn't send it. Nothing was sent.", cls: "bad" };
    default: return { title: "We don't know if it went through.", text: "Check on your computer. " + what + ".", cls: "warn" };
  }
}
