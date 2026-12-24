// The computer's half of Names Remote for the tests, written from REMOTE-V1.md (not the real one, which is in
// logos-names): makes a pairing code, answers as it is told to, and never pays anything.
import * as C from "../app/remote/remote-crypto.js";
import { publicKeyOf, inboxTopic, toHex } from "../app/messages/msg-crypto.js";

const rnd = n => crypto.getRandomValues(new Uint8Array(n));
export class Computer {
  /** post(topic, frame): puts a frame on the network. on(body): what to do with the phone's requests. */
  constructor({ post, on = () => {} }) {
    Object.assign(this, { post, on, got: [], checks: true, phone: null, link: null, at: Date.now() });
    this.secret = rnd(32); this.pub = publicKeyOf(this.secret); this.topic = inboxTopic(this.pub);
  }
  offer(minutes = 10) { this.once = rnd(32); this.link = this.phone = null; return C.encodeOffer({ computer: this.pub, secret: this.once, exp: Math.floor(Date.now() / 1000) + minutes * 60 }); }
  code() { return C.pairCode(this.once, this.pub, this.phone, this.nonce); }
  check(nonce = this.nonce) { return this.send({ t: "pair.check", re: this.got.findLast(b => b.t === "pair.request").id, nonce: toHex(nonce) }); }
  async frame(bytes) {
    const psk = this.link || this.once, f = psk && C.openFrame({ secret: this.secret, psk, frame: bytes });
    if (!f) return;
    if (!this.link) {
      if (f.body.t !== "pair.request") return;
      this.phone = f.from; this.link = C.linkKey(this.once, this.pub, this.phone); this.nonce = rnd(32);
      this.got.push(f.body);
      if (this.checks) await this.check();
      return void await this.on(f.body, this);
    } else if (toHex(f.from) !== toHex(this.phone)) return;
    this.got.push(f.body); await this.on(f.body, this);
  }
  send(body) { return this.post(inboxTopic(this.phone), C.sealFrame({ to: this.phone, fromSecret: this.secret, psk: this.link, body: { v: 1, ...body } })); }
  accept(perms = { read: true, ask: true }, name = "Mac mini") { return this.send({ t: "pair.accept", re: this.got.findLast(b => b.t === "pair.request").id, name, perms }); }
  refuse() { return this.send({ t: "pair.refuse", re: this.got.findLast(b => b.t === "pair.request").id }); }
  perms(read, ask, paused = false) { return this.send({ t: "perms", at: ++this.at, perms: { read, ask }, paused }); }
  res(re, state, more = {}) { return this.send({ t: "res", re, at: ++this.at, ok: ["pending", "running", "done"].includes(state), state, ...more }); }
  last(op) { return this.got.findLast(b => b.op === op); }
}
/** Such a computer on a messaging node's REST API (tests/fake_waku.py). Returns it with stop(). */
export async function wakuComputer(node, on) {
  const base = `http://127.0.0.1:${node}/messaging/v1`, json = { "Content-Type": "application/json" };
  const pc = new Computer({ on, post: (topic, frame) => fetch(base + "/messages", { method: "POST", headers: json, body: JSON.stringify({ payload: Buffer.from(frame).toString("base64"), contentTopic: topic, ephemeral: false }) }) });
  await fetch(base + "/subscriptions", { method: "POST", headers: json, body: JSON.stringify([pc.topic]) });
  const seen = new Set(); let busy = false;
  const t = setInterval(async () => {
    if (busy) return; busy = true;
    try { for (const r of await (await fetch(base + "/events/received")).json()) if (r.message.contentTopic === pc.topic && !seen.has(r.messageHash)) { seen.add(r.messageHash); await pc.frame(Uint8Array.from(Buffer.from(r.message.payload, "base64"))); } } catch {}
    busy = false;
  }, 150);
  pc.stop = () => clearInterval(t);
  return pc;
}
