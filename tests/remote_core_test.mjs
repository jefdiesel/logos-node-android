// Names Remote, the phone's half (app/remote/remote-core.js), against a computer written here from REMOTE-V1.md:
// every refusal, duplicate, late and out-of-order frames, a wrong sender key, a restart, clocks that differ, and
// unpairing from both sides. No network, no page: node tests/remote_core_test.mjs
import assert from "node:assert/strict";
import * as C from "../app/remote/remote-crypto.js";
import { Remote, readTo, readAmount, cleanText, sendWords, LIFE, GRACE } from "../app/remote/remote-core.js";
import { publicKeyOf, toHex, inboxTopic, fromHex } from "../app/messages/msg-crypto.js";
import { REMOTE_FRAME } from "../app/messages/chat-core.js";

const rnd = n => crypto.getRandomValues(new Uint8Array(n)), MIN = 60000;
const code = async (f, c, why) => { let e; try { await f(); } catch (x) { e = x; } assert.equal(e && e.code, c, why || c); assert.ok(e.message.length > 10 && !/\.lez/.test(e.message)); };
let ran = 0;
const test = async (name, f) => { await f(); ran++; console.log("ok   " + name); };

/** A phone and a computer with one clock (each may be off by some ms), and what went between them. */
function world({ skew = 0 } = {}) {
  const w = { t: 1798069000000, out: [], saved: null, saves: 0, answer: { sent: true }, failSave: false };
  w.pc = rnd(32); w.pcPub = publicKeyOf(w.pc); w.ph = rnd(32); w.phPub = publicKeyOf(w.ph);
  const storage = {
    get: () => w.saved && structuredClone(w.saved),
    update: async fn => { const s = structuredClone(w.saved || {}); if (fn(s) === false) return false; if (w.failSave) throw new Error("disk full"); w.saved = s; w.saves++; return true; },
  };
  w.open = () => new Remote({ me: { secret: w.ph }, storage, now: () => w.t + skew,
    transport: async (topic, frame, bg) => { assert.ok([w.pcPub, w.pc2Pub].some(k => k && topic === inboxTopic(k))); w.out.push({ frame, topic, bg, savedThen: structuredClone(w.saved) }); if (w.answer instanceof Error) throw w.answer; return w.answer; } });
  w.p = w.open();
  w.offer = (left = 10 * MIN) => { w.secret = rnd(32); return C.encodeOffer({ computer: w.pcPub, secret: w.secret, exp: Math.floor((w.t + left) / 1000) }); };
  w.link = () => C.linkKey(w.secret, w.pcPub, w.phPub);
  w.read = (o, psk = w.link()) => C.openFrame({ secret: w.pc, psk, frame: o.frame });
  w.last = () => w.read(w.out.at(-1)).body;
  w.frame = (body, { psk = w.link(), from = w.pc } = {}) => C.sealFrame({ to: w.phPub, fromSecret: from, psk, body: { v: 1, ...body } });
  w.give = (body, how) => w.p.receive(w.frame(body, how));
  w.nonce = rnd(32); w.code = () => C.pairCode(w.secret, w.pcPub, w.phPub, w.nonce);
  /** The computer's check, and the person's "It's the same code". */
  w.check = async id => { assert.equal(await w.give({ t: "pair.check", re: id, nonce: toHex(w.nonce) }), "check"); assert.equal(await w.p.confirm(), true); };
  w.pair = async (perms = { read: true, ask: true }) => {
    w.p.scan(w.offer()); const id = await w.p.connect("Pixel 8"); await w.check(id);
    assert.equal(await w.give({ t: "pair.accept", re: id, name: "Mac mini", perms }), "accept"); return id;
  };
  w.res = (re, at, state, more = {}) => w.give({ t: "res", re, at, ok: ["pending", "running", "done"].includes(state), state, ...more });
  w.send = () => w.p.view().send;
  /** Another computer from here on; w.swap() again goes back. */
  w.swap = () => { w.pc2 ||= rnd(32); w.pc2Pub ||= publicKeyOf(w.pc2); [w.pc, w.pc2] = [w.pc2, w.pc]; [w.pcPub, w.pc2Pub] = [w.pc2Pub, w.pcPub]; };
  return w;
}
const ACCT = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin";

await test("the frame byte is the one Messages leaves alone", () => assert.equal(REMOTE_FRAME, C.FRAME));

await test("who to pay, and how much", async () => {
  assert.equal(readTo(" @Alice ").to, "alice"); assert.equal(readTo("lns:blog.alice").to, "blog.alice");
  assert.equal(readTo(ACCT).to, "Public/" + ACCT); assert.equal(readTo("Public/" + ACCT + " " + "ab".repeat(32)).to, "Public/" + ACCT);
  const key = "00" + "ab".repeat(32);
  assert.equal(readTo("Public/" + ACCT + " " + key).to, key); assert.equal(readTo("Public/" + ACCT + " " + key).who, "key 00ab…abab", "the screen names what is sent, not an account beside it"); assert.equal(readTo(key).to, key);
  for (const t of ["", "a b", "-a", "a--b", "a.b.c", "é", "names-pair:1:AAAA", "msg:" + "ab".repeat(32)]) await code(() => readTo(t), "to", t);
  await code(() => readTo("ab".repeat(32)), "wallet"); await code(() => readTo("Private/" + ACCT), "private");
  // the rules of logos-names' amounts.json
  for (const [a, b] of [["1", "1"], ["1,000", "1000"], [" 3,000 ", "3000"], ["1_000,000", "1000000"], ["007", "7"], ["340282366920938463463374607431768211455", "340282366920938463463374607431768211455"]]) assert.equal(readAmount(a), b);
  for (const a of ["", "0", "000", "1,5", "1,0000", "1,,000", ",5", "5,", "0,001", "1000,000", "-5", ",", "1.5", "1e3", "+5", "1 000", "340282366920938463463374607431768211456"]) await code(() => readAmount(a), "amount", a);
  assert.equal(cleanText("Mac\u202e\u0000 \n mini\u200b", 40), "Mac mini");
});

await test("codes that aren't for connecting are refused in plain words, and nothing is sent", async () => {
  const w = world(), good = w.offer();
  for (const t of ["", null, "msg:" + "ab".repeat(32), "names-safety:1:" + "1".repeat(60), ACCT, "https://example.com"]) await code(() => w.p.scan(t), "not_pair");
  await code(() => w.p.scan("names-pair:2:" + good.slice(13)), "newer");
  await code(() => w.p.scan(good.slice(0, -4)), "damaged");
  await code(() => w.p.scan(w.offer(-1000)), "offer_expired");
  await code(() => w.p.scan(w.offer(60 * MIN)), "offer_clock");
  await code(() => w.p.scan(C.encodeOffer({ computer: w.phPub, secret: rnd(32), exp: w.t / 1000 + 60 })), "own");
  await code(() => w.p.scan(C.encodeOffer({ computer: new Uint8Array(32), secret: rnd(32), exp: w.t / 1000 + 60 })), "damaged", "a low-order key");
  w.p.scan(w.offer()); w.t += 10 * MIN; await code(() => w.p.connect("x"), "offer_expired", "scanned in time, tapped too late");
  await code(() => w.p.connect("x"), "damaged");
  assert.equal(w.out.length, 0); assert.equal(w.saved, null);
});

await test("pairing: the request is right, the code comes with the check and matches, the one-time secret goes then", async () => {
  const w = world(), got = w.p.scan(w.offer());
  assert.deepEqual(Object.keys(got), ["key"], "no code from the QR alone"); assert.deepEqual(Object.keys(w.p.view().offer), ["key"]);
  assert.equal(w.saved, null, "nothing kept before Connect");
  const id = await w.p.connect("Pixel\n8");
  const b = w.read(w.out[0], w.secret).body;
  assert.deepEqual(Object.keys(b), ["v", "t", "id", "iat", "exp", "name"]); assert.equal(b.id, id); assert.equal(b.t, "pair.request"); assert.equal(b.name, "Pixel 8");
  assert.ok(b.exp - b.iat <= LIFE);
  assert.equal(w.p.view().waiting.code, "", "none while waiting"); assert.equal(await w.p.confirm(), false);
  await w.check(id); assert.equal(w.p.view().waiting.code, w.code()); assert.match(w.code(), /^\d{6}$/);
  assert.ok(!JSON.stringify(w.saved).includes(toHex(w.secret)), "not needed any more"); assert.ok(!JSON.stringify(w.p.view()).includes(toHex(w.secret)));
  assert.ok(!JSON.stringify(w.p.view()).includes(toHex(w.link())), "the view holds no key");
  // not from this computer, not for this request, not whole: nothing happens
  const ok = { t: "pair.accept", re: id, name: "Mac", perms: { read: true, ask: false } };
  assert.equal(await w.give(ok, { from: rnd(32) }), "", "another sender key");
  assert.equal(await w.give(ok, { psk: rnd(32) }), "", "another link key");
  assert.equal(await w.give({ ...ok, re: "0".repeat(32) }), ""); assert.equal(await w.give({ ...ok, perms: { read: 1, ask: true } }), ""); assert.equal(await w.give({ ...ok, v: 2 }), "");
  assert.equal(await w.give({ ...ok, t: "constructor" }), "");
  assert.equal(await w.p.receive(rnd(585)), ""); assert.equal(await w.p.receive(new Uint8Array(0)), "");
  assert.ok(w.p.view().waiting);
  assert.equal(await w.give(ok), "accept");
  assert.deepEqual([w.p.view().link.name, w.p.view().link.read, w.p.view().link.ask], ["Mac", true, false]);
  assert.equal(await w.give(ok), "", "the same answer again");
  await code(() => w.p.scan(w.offer()), "already");
});

await test("the check: only this computer's, for this request, whole, and only the first", async () => {
  const w = world(); w.p.scan(w.offer()); const id = await w.p.connect("P"), ok = { t: "pair.check", re: id, nonce: toHex(w.nonce) };
  assert.equal(await w.give({ ...ok, re: "0".repeat(32) }), "", "another request"); assert.equal(await w.give({ t: "pair.check", nonce: ok.nonce }), "");
  assert.equal(await w.give(ok, { from: rnd(32) }), "", "another sender"); assert.equal(await w.give(ok, { psk: w.secret }), "", "sealed with the QR's secret");
  for (const nonce of [undefined, 5, "", ok.nonce.slice(2), ok.nonce + "00", "zz" + ok.nonce.slice(2), "AB" + ok.nonce.slice(2), [ok.nonce]]) assert.equal(await w.give({ ...ok, nonce }), "", String(nonce));
  assert.equal(w.p.view().waiting.code, "");
  assert.equal(await w.give(ok), "check"); assert.equal(w.p.view().waiting.code, w.code());
  assert.equal(await w.give({ ...ok, nonce: toHex(rnd(32)) }), "", "a second one"); assert.equal(await w.give(ok), "", "the same again");
  w.p = w.open(); assert.equal(await w.give({ ...ok, nonce: toHex(rnd(32)) }), "", "a second one after a restart"); assert.equal(w.p.view().waiting.code, w.code());
  await w.p.confirm(); await w.give({ t: "pair.accept", re: id, name: "M", perms: { read: true, ask: true } });
  assert.equal(await w.give({ ...ok, nonce: toHex(rnd(32)) }), "", "or once connected"); assert.ok(w.p.view().link);
});

await test("nothing connects without the person's tap, whichever of it and the accept comes first, across restarts too", async () => {
  const w = world(); w.p.scan(w.offer()); const id = await w.p.connect("P"), yes = { t: "pair.accept", re: id, name: "Mac", perms: { read: true, ask: false } };
  assert.equal(await w.give(yes), "held"); assert.equal(w.p.view().link, null); assert.deepEqual([w.p.view().waiting.code, w.p.view().waiting.allowed], ["", true]);
  assert.equal(await w.p.confirm(), false, "nothing to compare yet"); await code(() => w.p.send("alice", "5"), "not_linked");
  w.p = w.open(); assert.equal(await w.give({ ...yes, perms: { read: true, ask: true } }), "", "the first answer stands");
  assert.equal(await w.give({ t: "pair.check", re: id, nonce: toHex(w.nonce) }), "check", "after a restart the digits can still be made");
  assert.deepEqual([w.p.view().waiting.code, w.p.view().waiting.same, w.p.view().link], [w.code(), false, null], "showing them isn't comparing them");
  w.p = w.open(); w.t += 60 * MIN; await w.p.tick(); w.t += 2 * MIN; await w.p.tick(); assert.ok(w.p.view().waiting, "it waits for the person");
  assert.equal(await w.p.confirm(), true); assert.deepEqual([w.p.view().link.name, w.p.view().link.read, w.p.view().link.ask], ["Mac", true, false]); assert.equal(await w.p.confirm(), false);
  // the check first, on the screen a while, then the accept: still not before the tap
  const v = world(); v.p.scan(v.offer()); const id2 = await v.p.connect("P"); await v.give({ t: "pair.check", re: id2, nonce: toHex(v.nonce) }); v.t += 5000; await v.p.tick();
  assert.equal(await v.give({ ...yes, re: id2 }), "held"); assert.equal(v.p.view().link, null); await v.p.cancel(); assert.deepEqual(v.last(), { v: 1, t: "unpair" }); assert.equal(v.p.view().link, null);
  assert.equal(await v.give({ ...yes, re: id2 }), "late");
  // the tap first: it waits for the computer, also after a restart, and gives up as usual
  for (const answered of [true, false]) {
    const t = world(); t.p.scan(t.offer()); const id4 = await t.p.connect("P"); await t.check(id4); t.p = t.open();
    assert.deepEqual([t.p.view().waiting.same, t.p.view().waiting.allowed, t.p.view().link], [true, false, null]);
    if (answered) { assert.equal(await t.give({ ...yes, re: id4 }), "accept"); assert.ok(t.p.view().link); }
    else { t.t += 13 * MIN + 1; await t.p.tick(); assert.equal(t.p.view().note, "timeout"); }
  }
  // allowed, and the check never comes
  const u = world(); u.p.scan(u.offer()); const id3 = await u.p.connect("P"); await u.give({ ...yes, re: id3 });
  u.t += 13 * MIN + 1; await u.p.tick(); assert.equal(u.p.view().note, "timeout"); assert.deepEqual(u.last(), { v: 1, t: "unpair" }); assert.equal(u.p.view().link, null);
});

await test("pairing refused, or never answered", async () => {
  const w = world(); w.p.scan(w.offer()); let id = await w.p.connect("P");
  assert.equal(await w.give({ t: "pair.refuse", re: "1".repeat(32) }), "");
  assert.equal(await w.give({ t: "pair.refuse", re: id }), "refuse");
  assert.equal(w.p.view().note, "refused"); assert.equal(w.p.view().waiting, null);
  assert.equal(await w.give({ t: "pair.accept", re: id, name: "x", perms: { read: true, ask: true } }), "", "refused is refused");
  w.p.scan(w.offer()); id = await w.p.connect("P");
  assert.equal(w.read(w.out.at(-1), w.secret).body.exp, w.t + 12 * MIN, "the offer's end and 2 minutes for it to arrive");
  w.t += 13 * MIN; await w.p.tick(); assert.ok(w.p.view().waiting);
  w.t += 1; const n = w.out.length; await w.p.tick();
  assert.equal(w.p.view().note, "timeout"); assert.equal(w.out.length, n + 1); assert.deepEqual(w.last(), { v: 1, t: "unpair" });
});

await test("a pairing given up here and allowed late is undone on the computer, for an hour", async () => {
  const w = world(); w.p.scan(w.offer()); const id = await w.p.connect("P");
  const late = w.frame({ t: "pair.accept", re: id, name: "Mac", perms: { read: true, ask: true } }), other = w.frame({ t: "perms", at: 5, perms: { read: true, ask: true }, paused: false });
  await w.p.cancel(); assert.deepEqual(w.last(), { v: 1, t: "unpair" }); assert.equal(w.p.view().waiting, null);
  const oldLink = w.link(), n = w.out.length;
  assert.equal(await w.p.receive(other), ""); assert.equal(w.out.length, n, "only an accept is answered");
  assert.equal(await w.p.receive(late), "late"); assert.equal(w.out.length, n + 1); assert.equal(w.p.view().link, null);
  // also after a restart, and while a new pairing waits
  w.p = w.open(); w.p.scan(w.offer()); await w.p.connect("P");
  assert.equal(await w.p.receive(late), "late"); assert.deepEqual(w.read(w.out.at(-1), oldLink).body, { v: 1, t: "unpair" }); assert.ok(w.p.view().waiting);
  w.t += 61 * MIN; const m = w.out.length;
  assert.equal(await w.p.receive(late), ""); assert.equal(w.out.length, m);
  await w.p.tick(); assert.equal(w.saved.gone.some(g => g.id === id), false, "and the old link is forgotten");
});

await test("an answer that waited in the inbox while the app was closed still connects", async () => {
  const w = world(); w.p.scan(w.offer()); const id = await w.p.connect("P");
  w.t += 5 * 60 * MIN; w.p = w.open(); await w.p.tick();
  assert.ok(w.p.view().waiting, "not given up the moment the page opens"); await w.check(id);
  assert.equal(await w.give({ t: "pair.accept", re: id, name: "Mac", perms: { read: false, ask: true } }), "accept");
});

await test("messages offline: a pairing and a payment surely not sent leave nothing behind", async () => {
  const w = world(); w.answer = { sent: false, error: "Messages are offline." };
  w.p.scan(w.offer()); await code(() => w.p.connect("P"), "offline"); assert.equal(w.p.view().waiting, null); assert.ok(w.p.view().offer, "Connect can be tapped again");
  w.answer = { sent: true }; const id = await w.p.connect("P"); await w.check(id); await w.give({ t: "pair.accept", re: id, name: "M", perms: { read: true, ask: true } });
  w.answer = { sent: false, error: "Messages are offline." };
  await code(() => w.p.send("alice", "5"), "offline"); assert.equal(w.send(), null);
  await code(() => w.p.accounts(), "offline"); assert.equal(w.p.view().reading, 0);
});

await test("perms: the newest counts, out of order or twice, also one that overtakes the accept", async () => {
  const w = world(); await w.pair({ read: false, ask: false });
  await code(() => w.p.send("alice", "5"), "no_ask"); await code(() => w.p.accounts(), "no_read");
  const P = (at, read, ask, paused = false) => w.give({ t: "perms", at, perms: { read, ask }, paused });
  assert.equal(await P(200, true, true), "perms"); assert.equal(await P(100, false, false), "", "older"); assert.equal(await P(200, false, false), "", "same time");
  assert.ok(w.p.view().link.ask);
  for (const bad of [{ at: 300, perms: { read: true }, paused: false }, { at: 300, perms: { read: true, ask: true } }, { perms: { read: true, ask: true }, paused: false }, { at: "300", perms: { read: true, ask: true }, paused: true }]) assert.equal(await w.give({ t: "perms", ...bad }), "");
  await P(400, true, true, true); await code(() => w.p.send("alice", "5"), "paused"); assert.ok(w.p.view().link.paused && w.p.view().link.ask);
  await P(500, true, true); await w.p.accounts();
  await w.res(w.last().id, 1, "done", { value: { network: "n", accounts: [] } }); assert.ok(w.p.view().balances);
  await P(600, false, true); assert.equal(w.p.view().balances, null, "balances go with the permission");
  const v = world(); v.p.scan(v.offer()); const id = await v.p.connect("P");
  assert.equal(await v.give({ t: "perms", at: 9, perms: { read: true, ask: false }, paused: true }), "perms"); assert.equal(v.p.view().link, null);
  await v.check(id); await v.give({ t: "pair.accept", re: id, name: "M", perms: { read: false, ask: true } });
  assert.deepEqual([v.p.view().link.read, v.p.view().link.ask, v.p.view().link.paused], [true, false, true]);
});

await test("balances: asked once, null is not read yet, junk left out, late and older answers", async () => {
  const w = world(); await w.pair(); const id = await w.p.accounts();
  assert.deepEqual([w.last().op, w.last().args, w.last().exp - w.last().iat], ["accounts", {}, LIFE]);
  assert.equal(await w.p.accounts(), false, "one question at a time");
  const accounts = [{ account: "Public/" + ACCT, label: "Main", balance: "1000" }, { account: "Public/" + ACCT, label: "", balance: null }, { account: "Public/" + ACCT, label: "x", balance: 5 }, { account: "<b>", label: "", balance: "1" }, null];
  assert.equal(await w.res(id, 50, "done", { value: { network: "net", accounts } }), "res");
  assert.deepEqual(w.p.view().balances.list.map(a => a.balance), ["1000", null, null]); assert.equal(w.p.view().reading, 0);
  assert.equal(await w.res(id, 60, "done", { value: { network: "net", accounts: [] } }), "", "answered already");
  w.t += MIN; const b = await w.p.accounts(); w.t += MIN; const c = await w.p.accounts();
  await w.res(c, 90, "done", { value: { network: "net", accounts: accounts.slice(0, 1) } });
  assert.equal(await w.res(b, 80, "done", { value: { network: "net", accounts: [] } }), ""); assert.equal(w.p.view().balances.list.length, 1);
  w.t += MIN; await w.res(await w.p.accounts(), 100, "refused", { error: "too_many" }); assert.equal(w.p.view().readError, "too_many");
  w.t += MIN; await w.p.accounts(); w.t += 16 * MIN; await w.p.tick(); assert.equal(w.p.view().readError, "late");
});

await test("a payment is saved before it goes out, goes out once, and follows the computer to the end", async () => {
  const w = world(); await w.pair(); const n = w.out.length, id = await w.p.send("Alice", "1,000");
  assert.equal(w.out.length, n + 1); assert.equal(w.out.at(-1).savedThen.sends[0].id, id);
  const b = w.last(); assert.deepEqual(b.args, { to: "alice", amount: "1000", asset: "LEZ" }); assert.equal(b.exp - b.iat, LIFE); assert.equal(b.id, id);
  await code(() => w.p.send("bob", "1"), "busy"); assert.equal(await w.p.dismiss(id), false);
  assert.equal(await w.res(id, 10, "pending"), "res"); assert.match(sendWords(w.send()).title, /Approve it on your computer/);
  assert.equal(await w.res(id, 30, "done", { value: { tx: "ab".repeat(32) } }), "res");
  assert.equal(await w.res(id, 20, "running"), "", "late"); assert.equal(await w.res(id, 40, "failed", { error: "no" }), "", "done is done");
  assert.equal(w.send().state, "done"); assert.equal(w.send().tx, "ab".repeat(32));
  const m = w.out.length; w.t += 20 * MIN; await w.p.tick(); assert.equal(w.out.length, m, "nothing is asked once it ended");
  await w.p.dismiss(id); assert.equal(w.send(), null); await w.p.send("bob", "1");
});

await test("answers out of order: an older `at` never wins; one that doesn't fit is ignored", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5");
  await w.res(id, 30, "running"); assert.equal(await w.res(id, 20, "pending"), ""); assert.equal(await w.res(id, 30, "pending"), ""); assert.equal(w.send().state, "running");
  for (const bad of [{ ok: true, state: "rejected" }, { ok: false, state: "done" }, { ok: true, state: "sent" }, { ok: true, state: "constructor" }]) assert.equal(await w.give({ t: "res", re: id, at: 99, ...bad }), "");
  assert.equal(await w.give({ t: "res", re: id, ok: true, state: "done" }), "", "no time");
  assert.equal(await w.give({ t: "res", re: id, at: 99, ok: true, state: "done" }, { from: rnd(32) }), "", "another sender");
  assert.equal(await w.res("f".repeat(32), 99, "done"), "", "nobody's request"); assert.equal(w.send().state, "running");
});

await test("each way a payment can end without going out", async () => {
  for (const [state, more, re] of [["rejected", {}, /Nothing was sent/], ["expired", {}, /Nothing was sent/], ["failed", { error: "No such name." }, /No such name/],
    ...["expired", "clock", "not_allowed", "too_many", "bad_request", "zzz", undefined, "constructor"].map(error => ["refused", { error }, /Nothing was sent/])]) {
    const w = world(); await w.pair(); const id = await w.p.send("alice", "5");
    assert.equal(await w.res(id, 5, state, more), "res"); const s = sendWords(w.send()); assert.equal(s.cls, "bad"); assert.match(s.title + " " + s.text, re); assert.equal(await w.p.dismiss(id), true);
  }
});

await test("status: spaced out, answered under its own id, and a refused question isn't a refused payment", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"), n = w.out.length;
  await w.p.tick(); assert.equal(w.out.length, n); assert.equal(await w.p.status(id), false, "too soon");
  w.t += 45000; await w.p.tick(); assert.equal(w.out.length, n + 1);
  const q = w.last(); assert.deepEqual([q.op, q.args], ["status", { id }]); assert.notEqual(q.id, id); assert.equal(w.out.at(-1).bg, true);
  assert.equal(await w.res(q.id, 100, "refused", { error: "too_many" }), ""); assert.equal(w.send().state, "asking");
  assert.equal(await w.res(q.id, 101, "unknown"), "res"); assert.equal(w.send().state, "asking", "it may still be on its way");
  assert.equal(await w.res(q.id, 102, "running"), "res"); assert.equal(w.send().state, "running");
  let asked = 0; for (let i = 0; i < 24 * 60; i++) { w.t += 5000; const k = w.out.length; await w.p.tick(); asked += w.out.length - k; }
  assert.ok(asked >= 4 && asked <= 8, "asked " + asked); assert.equal(w.send().state, "unknown");
  assert.ok(w.out.slice(n).every(o => w.read(o).body.op === "status"), "never `send` again");
});

await test("unknown: may name a transaction, may still become done, offers no second try", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5");
  await w.res(id, 5, "unknown", { value: { tx: "cd".repeat(32) } });
  assert.equal(w.send().tx, "cd".repeat(32)); const s = sendWords(w.send());
  assert.equal(s.title + " " + s.text.slice(0, 23), "We don't know if it went through. Check on your computer."); assert.ok(!/again/i.test(s.title + s.text));
  await w.res(id, 6, "done"); assert.equal(w.send().state, "done"); assert.equal(w.send().tx, "cd".repeat(32));
});

await test("a restart in the middle keeps the payment and asks status, never send", async () => {
  for (const answer of [{ sent: true }, { sent: null }, new Error("gone")]) {
    const w = world(); await w.pair(); w.answer = answer; const id = await w.p.send("alice", "5"); assert.equal(w.send().state, "asking", "nobody knows: it is waited for");
    w.answer = { sent: true }; w.t += 30000; const n = w.out.length;
    w.p = w.open(); assert.equal(w.send().id, id); await w.p.tick(); await w.p.tick();
    assert.equal(w.out.length, n + 1); assert.equal(w.last().op, "status");
    const q = w.last().id; w.p = w.open();                       // and once more, before the answer
    await w.res(q, 9, "pending"); assert.equal(w.send().state, "pending", "an answer to the question asked before the restart counts");
    await code(() => w.p.send("alice", "5"), "busy");
  }
});

await test("what couldn't be saved isn't sent, and a frame that couldn't be saved is tried again", async () => {
  const w = world(); await w.pair(); const n = w.out.length; w.failSave = true;
  await assert.rejects(() => w.p.send("alice", "5"), /disk full/); assert.equal(w.out.length, n); assert.equal(w.send(), null);
  await assert.rejects(() => w.p.unpair(), /disk full/); assert.equal(w.out.length, n);
  w.failSave = false; const id = await w.p.send("alice", "5"), f = w.frame({ t: "res", re: id, at: 3, ok: true, state: "pending" });
  w.failSave = true; await assert.rejects(() => w.p.receive(f), /disk full/); w.failSave = false; assert.equal(await w.p.receive(f), "res");
});

await test("clocks that differ: the request says the phone's time; the computer's word on it is shown", async () => {
  for (const skew of [5 * MIN, -20 * MIN]) {
    const w = world({ skew }); if (skew < 0) { await code(() => w.p.scan(w.offer()), "offer_clock"); continue; }
    await w.pair(); const id = await w.p.send("alice", "5"); assert.equal(w.last().iat, w.t + skew);
    await w.res(id, w.t, "refused", { error: "clock" }); assert.match(sendWords(w.send()).text, /clocks/);
  }
  const w = world(); await w.pair(); await w.p.send("alice", "5"); w.t -= 3 * MIN; await w.p.tick(); assert.equal(w.send().state, "asking");   // the clock set back
});

await test("unpairing, from either side, ends it at once", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"), old = w.frame({ t: "res", re: id, at: 9, ok: true, state: "done" });
  w.answer = { sent: false }; await w.p.unpair(); assert.equal(w.p.view().link, null); assert.deepEqual(w.last(), { v: 1, t: "unpair" });
  assert.equal(w.send(), null); assert.deepEqual(w.p.view().elsewhere, { who: "alice", amount: "5", name: "Mac mini" }, "its last state is kept"); assert.equal(await w.p.receive(old), ""); await code(() => w.p.accounts(), "not_linked");
  assert.ok(!JSON.stringify(w.saved).includes(toHex(w.link())), "the link key is gone");
  assert.equal(await w.p.unpair(), false); assert.equal(w.p.view().active, false);
  w.answer = { sent: true }; const first = w.link(); await w.pair(); await w.res(id, 9, "done");
  assert.equal(await w.give({ t: "unpair" }, { psk: first }), "", "an earlier pairing's unpair ends nothing"); assert.equal(await w.give({ t: "unpair" }, { from: rnd(32) }), "");
  const n = w.out.length; assert.equal(await w.give({ t: "unpair" }), "unpair"); assert.equal(w.p.view().note, "ended"); assert.equal(w.p.view().link, null); assert.equal(w.out.length, n);
  await w.p.clearNote(); assert.equal(w.p.view().note, "");
});
await test("a payment belongs to the computer it was asked of: another one can't answer for it, and isn't asked", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); assert.equal(w.saved.sends[0].computer, toHex(w.pcPub)); await w.res(id, 10, "running");
  await w.p.unpair(); w.swap(); w.nonce = rnd(32); await w.pair(); const n = w.out.length;
  assert.equal(w.send(), null); assert.equal(w.p.view().active, false, "nothing to look for here"); assert.equal(w.p.view().elsewhere.who, "alice");
  for (const state of ["done", "rejected", "unknown"]) assert.equal(await w.res(id, 99, state), "", state);
  w.t += 60 * MIN; w.p = w.open(); await w.p.tick(); assert.equal(await w.p.status(id), false); assert.equal(w.out.length, n, "not asked about");
  assert.equal(w.saved.sends[0].state, "running", "its last state stays, whatever the time");
  // and it isn't in the way of a new one
  const two = await w.p.send("bob", "7"); assert.equal(w.send().id, two); await code(() => w.p.send("carol", "1"), "busy"); await w.res(two, 5, "pending");
  // the first computer again: its payment goes on where it was, asked about at once
  await w.p.unpair(); w.swap(); w.nonce = rnd(32); await w.pair(); assert.equal(w.send().id, id); assert.equal(w.p.view().elsewhere.who, "bob"); await code(() => w.p.send("carol", "1"), "busy");
  await w.p.tick(); assert.deepEqual([w.last().op, w.last().args.id], ["status", id]); assert.equal(await w.res(w.last().id, 100, "done", { value: { tx: "ab".repeat(32) } }), "res");
  assert.equal(w.send().state, "done"); await w.p.dismiss(id); await w.p.send("carol", "1");
  w.t += 26 * 60 * MIN; assert.equal(w.p.view().elsewhere, null, "the computer has forgotten it by now");
});

await test("connected to the same computer again, without a restart: it is asked at once, and nobody is stuck", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); await w.p.unpair(); w.t += 40 * MIN; await w.pair();
  const n = w.out.length; await w.p.tick(); assert.equal(w.out.length, n + 1); assert.equal(w.last().op, "status"); assert.equal(w.send().state, "unknown");
  assert.equal(await w.p.dismiss(id), true); await w.p.send("bob", "1");
});

await test("an open payment is never dropped to make room", async () => {
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); await w.p.unpair(); w.swap(); w.nonce = rnd(32); await w.pair();
  for (let i = 0; i < 12; i++) { const x = await w.p.send("bob", "1"); await w.res(x, 5, "rejected"); await w.p.dismiss(x); }
  assert.equal(w.saved.sends.length, 10); assert.ok(w.saved.sends.some(s => s.id === id));
});

await test("refused is taken only as the first answer", async () => {
  for (const [state, at] of [["pending", 5], ["running", 5], ["unknown", 5]]) {
    const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); await w.res(id, at, state);
    assert.equal(await w.res(id, 50, "refused", { error: "expired" }), ""); assert.equal(w.send().state, state); assert.equal(await w.res(id, 6, "done"), "res", "and it moved nothing");
  }
  const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); w.t += 45000; await w.p.tick(); await w.res(w.last().id, 7, "unknown");
  assert.equal(w.send().state, "asking"); assert.equal(await w.res(id, 50, "refused", { error: "too_many" }), "", "there was an answer");
  const v = world(); await v.pair(); const late = await v.p.send("alice", "5"); v.t += 26 * MIN; await v.p.tick(); assert.equal(v.send().state, "unknown");
  assert.equal(await v.res(late, 50, "refused", { error: "expired" }), ""); assert.equal(v.send().state, "unknown");
});

await test("balances have the time they were asked for; an answer after the question's end is dropped", async () => {
  const w = world(), value = { network: "testnet", accounts: [{ account: "Public/" + ACCT, label: "", balance: "7" }] }; await w.pair();
  const asked = w.t, id = await w.p.accounts(); w.t += 9 * MIN; await w.res(id, 5, "done", { value });
  assert.equal(w.p.view().balances.at, asked); assert.equal(w.p.view().balances.network, "testnet"); assert.equal(w.p.view().balances.got, undefined);
  const b = await w.p.accounts(); w.t += LIFE + 1; assert.equal(await w.res(b, 6, "done", { value: { ...value, accounts: [] } }), ""); assert.equal(w.p.view().balances.at, asked);
  await w.p.tick(); assert.equal(w.p.view().readError, "late");
  const c = await w.p.accounts(); w.t += LIFE; assert.equal(await w.res(c, 7, "done", { value }), "res", "at its very end it counts");
});

await test("an older question's answer doesn't end a newer question", async () => {
  const w = world(), value = { network: "n", accounts: [] }; await w.pair(); const a = await w.p.accounts(); w.t += MIN; const b = await w.p.accounts();
  await w.res(a, 5, "done", { value }); assert.ok(w.p.view().reading); await w.res(b, 4, "done", { value }); assert.equal(w.p.view().balances.at, w.t); assert.equal(w.p.view().reading, 0);
});

await test("one balance question a minute, and never the payments' share of the hour", async () => {
  const w = world(), value = { network: "n", accounts: [] }; await w.pair(); await w.res(await w.p.accounts(), 5, "done", { value });
  assert.equal(w.p.view().readWait, "read_wait"); const n = w.out.length; await code(() => w.p.accounts(), "read_wait"); w.p = w.open(); await code(() => w.p.accounts(), "read_wait"); assert.equal(w.out.length, n);
  w.t += MIN; assert.equal(w.p.view().readWait, "");
  w.answer = { sent: false }; await code(() => w.p.accounts(), "offline"); w.answer = { sent: true }; assert.equal(w.p.view().readWait, "", "what surely didn't go out doesn't count");
  let asked = 1; for (let i = 0; i < 58; i++) { try { await w.res(await w.p.accounts(), 10 + i, "done", { value }); asked++; } catch (e) { assert.equal(e.code, "read_hour"); } w.t += MIN; }
  assert.equal(asked, 20); w.t += 60 * MIN; assert.ok(await w.p.accounts());
});

await test("disconnected by the computer with a payment open: it says the money may have gone out", async () => {
  for (const [state, note] of [["", "ended_send"], ["pending", "ended_send"], ["running", "ended_send"], ["unknown", "ended_send"], ["done", "ended"], ["rejected", "ended"]]) {
    const w = world(); await w.pair(); const id = await w.p.send("alice", "5"); if (state) await w.res(id, 5, state);
    await w.give({ t: "unpair" }); assert.equal(w.p.view().note, note, state); assert.equal(w.p.view().link, null);
  }
});
console.log(`remote core: ${ran} tests ok`);
