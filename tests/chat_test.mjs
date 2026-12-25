// Chats between LNS names (0.9.0): the page's chat model (app/messages/chat-core.js) against three apps on
// a fake messaging network, without a browser.
//
//   [NAMES_MSG_CRYPTO=<the names project's msg-crypto.js>] [OLD_APP=<an 0.8.1 app folder>] [PORT_SHIFT=<n>] node tests/chat_test.mjs
//
// The messaging identity (an Ed25519 seed, and the X25519 key derived from it); 1:1 chats both ways, with
// history after an app restart; own messages never coming back as incoming; duplicates; delivery states;
// unread counts; a key change; profiles and notes surviving backup and restore (and an 0.8.1 app restoring
// a 0.9 backup); paced sending to many recipients; blocking; the CSP.
import { readFileSync, mkdtempSync, writeFileSync, cpSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { world, app, restart, person, chatOf, check, until, sleep, stopAll, MC, CORE, ID, ED, hex, unhex, b64, ROOT, here } from "./chat_world.mjs";
const { ed25519, x25519 } = ED;
const N_RE = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;

// ---- 1. the identity ---------------------------------------------------------------------------------
for (let i = 0; i < 20; i++) {
  const id = ID.newIdentity();
  const ok = hex(id.publicKey) === hex(ed25519.utils.toMontgomery(ed25519.getPublicKey(id.seed)))
          && hex(x25519.getPublicKey(id.secretKey)) === hex(id.publicKey);
  if (!ok) check("a seed's X25519 key is the Montgomery form of its Ed25519 key", false, hex(id.seed));
}
check("20 random seeds: the X25519 public key is toMontgomery(Ed25519 public key), and the secret gives it", true);
// RFC 8032 test 1: seed 9d61b1... gives Ed25519 public d75a98...; its X25519 form is fixed too
const rfc = ID.identityFromSeed(unhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"));
check("RFC 8032 test 1 seed: the Ed25519 key is the RFC's", hex(rfc.edPublicKey) === "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
{
  const id = ID.newIdentity(), other = MC.newKeyPair();
  const m = MC.openMessage(id.secretKey, MC.sealMessage({ to: id.publicKey, from: "alice", fromSecret: other.secretKey, text: "hi" }));
  check("a message sealed to a seed's key opens with its derived secret", m && m.text === "hi" && m.authentic);
}

// ---- the world -----------------------------------------------------------------------------------------
const PS = Number(process.env.PORT_SHIFT || 0);     // moves every port up by n (when the defaults are busy)
const w = await world(18580 + PS, 5);
const A = await app(w, 8121 + PS, w.NODES[0]), B = await app(w, 8122 + PS, w.NODES[1]), C = await app(w, 8123 + PS, w.NODES[2]);
await person(w, A, "alice", "111222"); await person(w, B, "bob", "222333"); await person(w, C, "carol", "333444");
const rec = JSON.parse(readFileSync(join(A.data, "wallet-msgkey.json"), "utf8"));
check("the key record: version 2 with the seed, the X25519 pair and the name",
  rec.version === 2 && rec.seed === hex(A.id.seed) && rec.secret === hex(A.id.secretKey) && rec.public === hex(A.id.publicKey) && rec.name === "alice", Object.keys(rec));
let r = await A.call("/api/messages/key");
check("the page gets the seed and the key", r.d.seed === hex(A.id.seed) && r.d.public === hex(A.id.publicKey) && r.d.groups === true && r.d.version === 2);
{
  const D = await app(w, 8124 + PS, w.NODES[3]);
  D.session = (await D.call("/api/wallet/setup", { pin: "444555" })).d.session;
  const id = ID.newIdentity(), wrong = ID.newIdentity();
  r = await D.call("/api/messages/key", { seed: hex(wrong.seed), secret: hex(id.secretKey), public: hex(id.publicKey) });
  check("a seed that doesn't give the secret key is refused", r.code === 400, r);
  // a key file as 0.8.1 wrote it: X25519 only
  const kp = MC.newKeyPair();
  D.pin = "444555";
  writeFileSync(join(D.data, "wallet-msgkey.json"), JSON.stringify({ secret: hex(kp.secretKey), public: hex(kp.publicKey), name: "dave", created: "2026-11-01T00:00:00Z" }));
  const D2 = await restart(w, D);              // as after the update from 0.8.1
  r = await D2.call("/api/messages/key");
  check("an 0.8.1 key file still loads", r.code === 200 && r.d.public === hex(kp.publicKey) && r.d.seed === null && r.d.groups === false && r.d.version === 1, r.d);
  const d = JSON.parse(readFileSync(join(D.data, "wallet-msgkey.json"), "utf8"));
  check("and is marked in the file at start: version 1, no groups (nothing replaced)", d.version === 1 && d.groups === false && d.secret === hex(kp.secretKey), d);
  D2.proc.kill();
}

// ---- an 0.8.1 phone updating: its key file and inbox become a chat ----
{
  const H = await app(w, 8129 + PS, w.NODES[4]);
  H.pin = "121212"; H.session = (await H.call("/api/wallet/setup", { pin: H.pin })).d.session;
  const kp = MC.newKeyPair();
  const sealed = MC.sealMessage({ to: kp.publicKey, from: "bob", fromSecret: B.id.secretKey, text: "sent to the 0.8.1 phone" });
  writeFileSync(join(H.data, "wallet-msgkey.json"), JSON.stringify({ secret: hex(kp.secretKey), public: hex(kp.publicKey), name: "hank", created: "2026-11-10T00:00:00Z" }));
  writeFileSync(join(H.data, "wallet-inbox.json"), JSON.stringify({ version: 1, next: 2, seen: ["p:x"],
    items: [{ n: 1, payload: b64(sealed), source: "live", received: "2026-11-10T10:00:00Z" }] }));
  const H2 = await restart(w, H);
  const h = await chatOf(w, H2);
  const got = h.messages("d:bob");
  check("after the update, an 0.8.1 inbox shows as a chat with the sender, verified and unread",
    got.length === 1 && got[0].text === "sent to the 0.8.1 phone" && h.trust(got[0]) === "ok" && h.unread.has(got[0].n) && h.conversations().length === 1, got);
  H2.proc.kill();
}

// ---- 2. 1:1 both ways -------------------------------------------------------------------------------------
const a = await chatOf(w, A), b = await chatOf(w, B);
check("no chats at first", a.conversations().length === 0);
r = await A.call("/api/messages/status");
check("status: nothing unread", r.d.unread === 0);
const id = await a.startDirect("bob");
check("a chat with bob: direct, one member, bob's key pinned", id === "d:bob" && a.convo(id).kind === "direct" && a.convo(id).members.length === 1 && a.pinned("bob") === hex(B.id.publicKey));
await a.send(id, "hi bob");
await until("alice's message gets to stored", async () => { await a.sync(); const m = a.messages(id)[0]; return m && m.sends[0].state === "sent"; }, 10000);
// (0.9.22) bob never wrote to alice: her first message is a request on bob's phone until he accepts it
await until("bob's app gets it, as a request from alice (no chat yet)", async () => { await b.sync(); return b.requests().length === 1 && !b.convo("d:alice") && b.conversations().length === 0; });
const count = (data) => execFileSync("python3", ["-c", "import sys; sys.path.insert(0, sys.argv[1]); import server; print(server.messaging_inbox_count())", join(ROOT, "app")],
  { env: { ...process.env, APP_DATA: data, WAKU_API: "http://127.0.0.1:1" } }).toString().trim();
check("a request counts nowhere: bob's status, messaging_inbox_count(), the page", (await B.call("/api/messages/status")).d.unread === 0 && count(B.data) === "0" && b.unreadTotal() === 0);
await b.checkRequests();
check("Requests shows it is from alice's LNS name (her address on chain)", b.requests()[0].proof === "name" && b.requests()[0].name === "alice");
check("bob accepts it: a chat with alice", await b.acceptRequest(b.requests()[0].id) === "d:alice" && b.messages("d:alice").length === 1);
let m = b.messages("d:alice")[0];
check("it is alice's text, from alice, verified, and read (seen in Requests)", m.text === "hi bob" && m.sender === "alice" && b.trust(m) === "ok" && !b.unread.has(m.n));
check("bob pinned alice's key at first contact (it matched the chain)", b.pinned("alice") === hex(A.id.publicKey));
await b.send("d:alice", "hi alice");
await b.send("d:alice", "how are you?");
await until("alice gets both replies", async () => { await a.sync(); return a.messages(id).filter(x => x.dir === "in").length === 2; });
check("in alice's chat with bob (she wrote first), both unread", a.messages(id).filter(x => x.dir === "in").every(x => a.unread.has(x.n)) && a.unreadTotal() === 2);
r = await A.call("/api/messages/status");
check("alice's status: 2 unread", r.d.unread === 2, r.d);
check("messaging_inbox_count() is the unread count", count(A.data) === "2");
await a.markRead(id);
check("read: the count goes to 0", count(A.data) === "0" && (await A.call("/api/messages/status")).d.unread === 0);
const list = a.messages(id);
check("alice's chat: her message, then bob's two, in order", list.map(x => x.dir + ":" + x.text).join("|") === "out:hi bob|in:hi alice|in:how are you?", list.map(x => x.text));
check("her own message never came back as incoming", [...a.inbox.values()].filter(Boolean).every(x => x.sender === "bob"));
await sleep(1500);
await a.sync();
check("still not, after the node handed her own copy back (the send subscribed her node to bob's topic)", a.messages(id).length === 3);
// a note to herself
await a.startDirect("alice");
await a.send("d:alice", "remember the milk");
await sleep(1500); await a.sync();
check("a note to self shows once", a.messages("d:alice").length === 1 && a.messages("d:alice")[0].dir === "out");

// ---- interop: the names project's build opens a 1:1 message from this app ----
if (process.env.NAMES_MSG_CRYPTO) {
  const THEIRS = await import(pathToFileURL(process.env.NAMES_MSG_CRYPTO));
  const item = (await B.call("/api/messages/inbox")).d.items[0];
  const o = THEIRS.openMessage(B.id.secretKey, new Uint8Array(Buffer.from(item.payload, "base64")));
  check("the names project's build opens a chat message sent by this app (1:1 format unchanged)", o && o.text === "hi bob" && o.from === "alice" && THEIRS.isVerified(o, hex(A.id.publicKey)), o);
} else console.log("     (NAMES_MSG_CRYPTO not set: the check against the names project's build is skipped)");

// ---- duplicates: the same record twice, and history replay after a node restart ----
await w.control("dup/1"); await sleep(1200);
await w.control("restart/1"); await sleep(2500);
await b.sync();
check("a duplicate and a history replay are kept once", b.messages("d:alice").filter(x => x.dir === "in").length === 1);

// ---- 3. history after an app restart ----
const B2 = await restart(w, B);
const b2 = await chatOf(w, B2);
check("after a restart bob's chat has all three messages, both ways", b2.messages("d:alice").map(x => x.dir + ":" + x.text).join("|") === "in:hi bob|out:hi alice|out:how are you?");
check("and the delivery states", b2.messages("d:alice").filter(x => x.dir === "out").every(x => x.sends[0].state === "sent"));
check("and the read state", b2.unread.size === 0);
const cold = await B2.call("/api/messages/inbox", undefined, "0".repeat(64));
check("history needs an unlocked session", cold.code === 401);
const onDisk = readFileSync(join(B2.data, "wallet-outbox.json"), "utf8") + readFileSync(join(B2.data, "wallet-chat.json"), "utf8") + readFileSync(join(B2.data, "wallet-inbox.json"), "utf8");
check("nothing readable on disk: no text, no names, no notes", !/hi alice|how are you|alice|hi bob/.test(onDisk));

// ---- 4. profiles and notes ----
await a.setProfile("bob", { nickname: "Bobby", note: "met at the meetup; likes sourdough" });
const a2 = await chatOf(w, A);
check("a note and a nickname are kept (encrypted) and come back", a2.profile("bob").note === "met at the meetup; likes sourdough" && a2.title(a2.convo("d:bob")) === "Bobby");
check("a note is never sent", !(await B2.call("/api/messages/inbox")).d.items.some(i => Buffer.from(i.payload, "base64").toString("latin1").includes("sourdough")));
r = await A.call("/api/messages/store", { rev: 0, blob: "AAAA" });
check("a stale store write is refused (another page changed it)", r.code === 409, r);

// ---- 5. a key change ----
const C2key = ID.newIdentity();
await w.register("bob", { msg: hex(C2key.publicKey) });
await a.lookup("bob", true);
check("bob's key changed: the chat says so", a.keyState("bob").changed === true);
let why = await a.sendBlocker("d:bob");
check("and won't send to the new key before it's accepted", why && why.code === "changed", why);
let threw = null; try { await a.send("d:bob", "x"); } catch (e) { threw = e; }
check("send refuses", threw && threw.code === "changed");
const newMsg = MC.sealMessage({ to: A.id.publicKey, from: "bob", fromSecret: C2key.secretKey, text: "new phone" });
await w.control("inject/0", { topic: MC.inboxTopic(A.id.publicKey), payload: b64(newMsg) });
await until("the new-key message arrives", async () => { await a.sync(); return a.messages("d:bob").some(x => x.text === "new phone"); });
check("it is marked new-key, the old ones stay verified", a.trust(a.messages("d:bob").find(x => x.text === "new phone")) === "new-key" && a.trust(a.messages("d:bob").find(x => x.text === "hi alice")) === "ok");
await a.acceptKey("bob");
check("accepted: the new one is verified, the old ones say earlier key", a.trust(a.messages("d:bob").find(x => x.text === "new phone")) === "ok" && a.trust(a.messages("d:bob").find(x => x.text === "hi alice")) === "old");
check("and sending works again", (await a.sendBlocker("d:bob")) === null);
await w.register("bob", { msg: hex(B.id.publicKey) });      // back to bob's phone for the rest
await a.lookup("bob", true); await a.acceptKey("bob");

// ---- 6. an impostor ----
const stranger = MC.newKeyPair();
const forged = MC.sealMessage({ to: A.id.publicKey, from: "carol", fromSecret: stranger.secretKey, text: "it's carol, honest" });
await w.control("inject/0", { topic: MC.inboxTopic(A.id.publicKey), payload: b64(forged) });
const xid = "x:" + hex(stranger.publicKey);
// (0.9.22) alice never wrote to it: a request, shown as a claim, never as carol
const sreq = () => a.requests().find(g => g.key === hex(stranger.publicKey));
await until("a message claiming to be carol", async () => { await a.sync(); return !!sreq(); });
check("is unverified, and nothing is pinned from it", a.trust(sreq().list[0]) === "unverified" && a.pinned("carol") === null);
await a.checkRequests();
check("it is never carol's: no chat with carol, no row in the list; in Requests it is a claim the chain doesn't back",
  !a.convo("d:carol") && a.messages("d:carol").length === 0 && a.messages(xid).length === 0 && !a.conversations().some(c => c.convo.id === xid)
  && sreq().proof === "claim" && sreq().claimed === "carol" && sreq().chainRead);
check("and it can't be answered: it can't become a chat", (await a.acceptRequest(sreq().id).catch(e => e)).code === "unproven" && (await a.sendBlocker(xid)).code === "gone");

// ---- 6b. someone with no LNS name, by messaging address ----
{
  const parse = CORE.parseAddress;
  const kx = hex(MC.newKeyPair().publicKey);
  check("an address shared as msg:<hex>, with spaces and line breaks, is taken", parse("msg: " + kx.slice(0, 20) + "\n" + kx.slice(20)).address === kx && parse("msg:" + kx).sure === true);
  check("bare hex on the curve is taken, with a reminder to check", parse(kx).address === kx && parse(kx).sure === false);
  check("this wallet's own address is a wallet address", parse(kx, [kx]).wallet === true);
  let off = null; for (let i = 0; i < 64 && !off; i++) { const h = createHash("sha256").update("w" + i).digest("hex"); if (!CORE.onCurve(h)) off = h; }
  check("bare hex that can't be a messaging address is called a wallet address", parse(off).wallet === true && parse("msg:" + off).bad === true);
  check("a name isn't an address", parse("alice") === null);
}
const F = await app(w, 8127 + PS, w.NODES[3]);
F.session = (await F.call("/api/wallet/setup", { pin: "777888" })).d.session;
F.id = ID.newIdentity();
await F.call("/api/messages/key", { seed: hex(F.id.seed), secret: hex(F.id.secretKey), public: hex(F.id.publicKey) });
const f = await chatOf(w, F);
check("no name: messages go out as from the address", f.fromName() === "msg-" + hex(F.id.publicKey).slice(0, 16) && N_RE.test(f.fromName()));
await f.startDirect("alice");
await f.send("d:alice", "hello from someone with no name");
const fid = "k:" + hex(F.id.publicKey);
// (0.9.22) a first message from an address alice never wrote to: a request, which she accepts
const freq = () => a.requests().find(g => g.key === hex(F.id.publicKey));
await until("alice gets it, as a request from the address", async () => { await a.sync(); return !!freq(); });
check("Requests shows it as an address with no name, proven", freq().proof === "address" && freq().authentic);
check("alice accepts it: a chat with the address", await a.acceptRequest(freq().id) === fid && a.messages(fid).length === 1);
m = a.messages(fid)[0];
check("from the address, proven, not verified by any name", m.sender === fid && a.trust(m) === "address" && a.convo(fid).members[0].key === hex(F.id.publicKey) && a.convo(fid).members[0].name === null);
check("it is never titled with hex: Unnamed contact until it gets a nickname", a.title(a.convo(fid)) === "Unnamed contact");
await a.send(fid, "hi address");
await until("the reply reaches the nameless app", async () => { await f.sync(); return f.messages("d:alice").some(x => x.text === "hi address" && f.trust(x) === "ok"); });
if (process.env.NAMES_MSG_CRYPTO) {
  const THEIRS = await import(pathToFileURL(process.env.NAMES_MSG_CRYPTO));
  const raw = (await A.call("/api/messages/inbox")).d.items.map(i => THEIRS.openMessage(A.id.secretKey, new Uint8Array(Buffer.from(i.payload, "base64")))).find(o => o && o.text === "hello from someone with no name");
  check("the names project's build opens a message from someone with no name (from: msg-<16 hex>), unverified", raw && raw.from === f.fromName() && !THEIRS.isVerified(raw, null), raw);
}
const pretender = MC.newKeyPair();
const forgedAddr = MC.sealMessage({ to: A.id.publicKey, from: f.fromName(), fromSecret: pretender.secretKey, text: "not really them" });
await w.control("inject/0", { topic: MC.inboxTopic(A.id.publicKey), payload: b64(forgedAddr) });
await sleep(1200); await a.sync();
check("someone else can't write as that address (the stand-in name is bound to the key)", !a.messages(fid).some(x => x.text === "not really them"));
check("and the pretender gets no chat of its own", !a.convo("k:" + hex(pretender.publicKey)));
await a.setProfile(fid, { nickname: "Flyer person", note: "met at the market" });
check("an address chat takes a nickname", a.title(a.convo(fid)) === "Flyer person");
// later the address turns out to be a name's
// a backup made before Messages was turned on: the page can tell (the nudge to make a new one)
writeFileSync(join(F.data, "wallet-backup.json"), JSON.stringify({ last: "2026-01-01T00:00:00Z" }));
{ const b = (await F.call("/api/messages/status")).d.backup;
  check("an older backup without the Messages flag is older than the messaging key", b.last === "2026-01-01T00:00:00Z" && b.messaging == null && b.key_created > b.last, b); }
// a name typed in but not linked is never used as the sender: not someone else's, not one's own yet
await F.call("/api/messages/name", { name: "bob" }); f.me.name = "bob";
await f.send("d:alice", "typed bob as my name");
await until("it arrives from the address, not from bob", async () => { await a.sync(); return a.messages(fid).some(x => x.text === "typed bob as my name"); });
check("bob's chat has nothing from it", !a.messages("d:bob").some(x => x.text === "typed bob as my name") && !a.conversations().some(c => c.last && c.last.text === "typed bob as my name" && c.convo.id !== fid));
await F.call("/api/messages/name", { name: "frank" }); f.me.name = "frank";
await f.send("d:alice", "frank, not linked yet");
await until("before frank is linked it still comes from the address", async () => { await a.sync(); return a.messages(fid).some(x => x.text === "frank, not linked yet"); });
await w.register("frank", { msg: hex(F.id.publicKey) });
await a.lookup("frank", true);
check("looking up frank finds the address chat to merge", a.addressChatFor(hex(F.id.publicKey)) === fid);
const merged = await a.mergeAddress(hex(F.id.publicKey), "frank");
check("merged: one chat with frank, with the earlier messages, nickname and note", merged === "d:frank" && !a.convo(fid) && a.messages("d:frank").length === 4 && a.profile("frank").note === "met at the market" && a.title(a.convo("d:frank")) === "Flyer person");
await f.lookup("frank", true);                  // the app reads its own name again (it keeps a reading a minute)
await f.send("d:alice", "now with a name");
await until("frank's named message lands in the same chat, verified", async () => { await a.sync(); const x = a.messages("d:frank").find(y => y.text === "now with a name"); return x && a.trust(x) === "ok"; });
let mergeErr = null; try { await a.mergeAddress(hex(MC.newKeyPair().publicKey), "frank"); } catch (e) { mergeErr = e; }
check("an address that isn't the name's can't be merged into it", mergeErr !== null);

// ---- the name service is out when a new person writes: no lasting "Not verified" ----
// (0.9.22: the first message is a request; Requests says it isn't checked yet, then shows the name)
{
  const real = a.resolveRaw;
  a.resolveRaw = async () => { throw new Error("name service unreachable"); };
  const G = await app(w, 8130 + PS, w.NODES[4]);
  await person(w, G, "gina", "343434");
  const g = await chatOf(w, G);
  await g.startDirect("alice"); await g.send("d:alice", "hello from gina");
  const gx = "x:" + hex(G.id.publicKey);
  const greq = () => a.requests().find(x => x.key === hex(G.id.publicKey));
  await until("while the name service is out, gina's message waits in Requests", async () => { await a.sync(); return !!greq(); });
  await a.checkRequests();
  check("as a name not checked yet, and nowhere else", greq().proof === "claim" && greq().claimed === "gina" && !greq().chainRead && a.messages(gx).length === 0 && !a.conversations().some(c => c.convo.id === gx));
  a.resolveRaw = real; a.failed.clear();
  await a.checkRequests();
  check("once it answers, Requests shows gina's LNS name", greq().proof === "name" && greq().name === "gina");
  await a.acceptRequest(greq().id);
  check("accepted: a chat with gina, verified, and no not-verified row",
    a.messages("d:gina").length === 1 && a.trust(a.messages("d:gina")[0]) === "ok" && !a.conversations().some(c => c.convo.id === gx) && a.pinned("gina") === hex(G.id.publicKey));
  G.proc.kill();
}

// ---- 7. blocking ----
const c = await chatOf(w, C);
await c.startDirect("alice"); await c.send("d:alice", "real carol here");
const creq = () => a.requests().find(x => x.key === hex(C.id.publicKey));
await until("carol's real message, a request", async () => { await a.sync(); return !!creq(); });
await a.checkRequests();
check("the real carol proves her name in Requests, apart from the one claiming it", creq().proof === "name" && sreq().proof === "claim" && creq().id !== sreq().id);
await a.acceptRequest(creq().id);
check("the real carol gets her own chat, verified and pinned; the stranger stays apart (still a request)",
  a.trust(a.messages("d:carol").find(x => x.text === "real carol here")) === "ok" && a.pinned("carol") === hex(C.id.publicKey)
  && a.messages("d:carol").length === 1 && !!sreq() && a.messages(xid).length === 0);
await a.setProfile("carol", { blocked: true });
check("blocked: her messages are hidden and read", a.messages("d:carol").filter(x => x.dir === "in").length === 0 && a.conversations().find(x => x.convo.id === "d:carol").unread === 0);
check("and nothing can be sent", (await a.sendBlocker("d:carol")).code === "blocked");
await a.setProfile("carol", { blocked: false });

// ---- 8. many recipients: one at a time, paced ----
const many = Array.from({ length: 12 }, () => MC.newKeyPair());
const before = (await w.ctlGet("posts/0")).length;
r = await A.call("/api/messages/outbox", { copy: b64(new Uint8Array(40)), sends: many.map(k => ({ topic: MC.inboxTopic(k.publicKey), payload: b64(MC.sealMessage({ to: k.publicKey, from: "alice", fromSecret: A.id.secretKey, text: "all of you" })) })) });
check("a message to 12 recipients is queued", r.code === 200, r);
const n12 = r.d.n;
await until("all 12 posted", async () => (await w.ctlGet("posts/0")).length - before >= 12, 15000);
const times = (await w.ctlGet("posts/0")).slice(before).map(p => p[0]);
const gaps = times.slice(1).map((t, i) => t - times[i]);
check("posted one at a time, at least the send gap apart (0.2 s here)", gaps.every(g => g >= 0.18), gaps.map(g => g.toFixed(2)));
await until("each recipient's state is followed to stored", async () => {
  const o = (await A.call("/api/messages/outbox?after=" + (n12 - 1))).d.items.find(i => i.n === n12);
  return o && o.sends.length === 12 && o.sends.every(x => x.state === "sent") && o;
}, 20000);
r = await A.call("/api/messages/outbox", { copy: b64(new Uint8Array(40)), sends: Array.from({ length: 17 }, () => ({ topic: MC.inboxTopic(many[0].publicKey), payload: "AAAA" })) });
check("more than 16 recipients is refused", r.code === 400);
await A.call("/api/messages/outbox/delete", { ids: [n12] });

// ---- 9. the node is off: a message waits, then goes; a failure can be retried ----
await w.control("down/0");
await until("alice's app sees the node off", async () => (await A.call("/api/messages/status")).d.node.reachable === false, 8000);
await a.send("d:bob", "sent while the node was off");
await sleep(800); await a.sync();
let waiting = a.messages("d:bob").find(x => x.text === "sent while the node was off");
check("it waits in the outbox", waiting.sends[0].state === "queued");
await w.control("up/0");
await until("and goes once the node is back", async () => { await a.sync(); return a.messages("d:bob").find(x => x.text === "sent while the node was off").sends[0].state === "sent"; }, 15000);
await until("bob gets it", async () => { await b2.sync(); return b2.messages("d:alice").some(x => x.text === "sent while the node was off"); });

// ---- 10. backup and restore: profiles, notes, history ----
for (let i = 0; i < 130; i++) {                 // enough history for a backup over 64 KiB
  const p = MC.sealMessage({ to: A.id.publicKey, from: "bob", fromSecret: B.id.secretKey, text: "filler message number " + i + " ".repeat(200) });
  await w.control("inject/0", { topic: MC.inboxTopic(A.id.publicKey), payload: b64(p) });
  if (i % 30 === 29) await sleep(800);           // the node keeps 50 between two reads
}
await until("the filler arrives", async () => (await A.call("/api/messages/status")).d.unread >= 130, 15000);
r = await A.call("/api/wallet/backup", { password: "alice backup password", pin: A.pin });
check("the backup has the chats", r.code === 200 && r.d.backup.version === 2, r.code);
const full = r.d.backup;
check("the app remembers that this backup holds Messages", (await A.call("/api/messages/status")).d.backup.messaging === true);
r = await A.call("/api/wallet/backup", { password: "alice backup password", pin: A.pin, history: false });
const small = r.d.backup;
check("without history it is smaller", JSON.stringify(small).length < JSON.stringify(full).length && JSON.stringify(full).length > 65536 && JSON.stringify(small).length < 65536, [JSON.stringify(small).length, JSON.stringify(full).length]);
{
  const G = await app(w, 8128 + PS, null, { WAKU_API: null });
  G.session = (await G.call("/api/wallet/setup", { pin: "888999" })).d.session;
  r = await G.call("/api/wallet/restore", { backup: full, password: "alice backup password", pin: "888999" });
  check("an app without messages restores the keys from a backup with history (over 64 KiB), and leaves the chats", r.code === 200 && r.d.ok && !("messages_restored" in r.d), r);
  G.proc.kill();
}
const E = await app(w, 8125 + PS, w.NODES[4]);
E.session = (await E.call("/api/wallet/setup", { pin: "555666" })).d.session;
r = await E.call("/api/wallet/restore", { backup: full, password: "alice backup password", pin: "555666" });
check("restoring alice's backup on a new phone brings the key and the messages", r.code === 200 && r.d.messaging_key_restored && r.d.messages_restored > 0, r);
E.session = (await E.call("/api/wallet/unlock", { pin: "555666" })).d.session;
const e = await chatOf(w, E);
check("the restored key is alice's, with its seed", (await E.call("/api/messages/key")).d.seed === hex(A.id.seed));
check("the note and nickname came back", e.profile("bob") && e.profile("bob").note === "met at the meetup; likes sourdough" && e.title(e.convo("d:bob")) === "Bobby");
check("and the chat with bob, both ways", e.messages("d:bob").some(x => x.dir === "in" && x.text === "hi alice") && e.messages("d:bob").some(x => x.dir === "out" && x.text === "hi bob"));
check("the restored copy of a sent message isn't sent again", e.messages("d:bob").filter(x => x.dir === "out").every(x => x.sends.every(s => s.state !== "queued")));
check("and says it can't be (no Retry for it)", e.messages("d:bob").filter(x => x.dir === "out").every(x => x.sends.every(s => s.resend === false)));
{
  const restoredOut = e.messages("d:bob").find(x => x.dir === "out");
  r = await E.call("/api/messages/outbox/retry", { n: restoredOut.n });
  check("retrying one queues nothing", r.code === 200 && r.d.queued === 0, r);
}
r = await E.call("/api/wallet/restore", { backup: full, password: "alice backup password", pin: "555666" });
await e.sync();
check("restoring the same backup again adds nothing twice", e.messages("d:bob").filter(x => x.text === "hi alice").length === 1, r.d);

// an 0.8.1 app restores the keys from a 0.9 backup without history
if (process.env.OLD_APP) {
  const O = await app(w, 8126 + PS, w.NODES[4], {}, null, join(process.env.OLD_APP, "server.py"));
  O.session = (await O.call("/api/wallet/setup", { pin: "666777" })).d.session;
  r = await O.call("/api/wallet/restore", { backup: small, password: "alice backup password", pin: "666777" });
  check("an 0.8.1 app restores a 0.9 backup (without history): keys and messaging key", r.code === 200 && r.d.messaging_key_restored, r);
  const k = JSON.parse(readFileSync(join(O.data, "wallet-msgkey.json"), "utf8"));
  check("with alice's messaging key (0.8.1 keeps the X25519 pair; the seed comes back with a 0.9 restore)", k.secret === hex(A.id.secretKey));
  O.proc.kill();
} else console.log("     (OLD_APP not set: the 0.8.1 restore check is skipped)");

// ---- the name service can't be reached (no internet, a local mesh): a pinned contact (carol) still gets it ----
{
  const off = await chatOf(w, A);                  // a page opened with no internet: no chain reading in memory
  off.lookupWait = 300;
  off.resolveRaw = () => Promise.reject(new Error("no route to the name service"));
  off.chain.clear();                               // (its first sync read names: as if that had failed too)
  const why = await off.sendBlocker("d:carol");
  check("offline: sendBlocker says offline, naming carol, and nothing else stands in the way", why && why.code === "offline" && JSON.stringify(why.names) === '["carol"]', why);
  let info = {};
  await off.send("d:carol", "sent with no name service", info);
  const pq = off.pinnedPq("carol"), lastOut = () => off.messages("d:carol").filter(x => x.dir === "out").pop();
  check("…sent to carol's pinned address, said so (carol has no post-quantum key here: classic, as online; v2 offline is in msg_v2_test)",
    !pq && JSON.stringify(info.saved) === '["carol"]' && JSON.stringify(info.classic) === "[]" && lastOut().wireV === 1, { info, pq });
  check("(my name's link to this phone's address, kept from the last reading for this)", off.store.me && off.store.me.name === "alice" && off.fromName() === "alice");
  await until("carol gets it, in her chat with alice (from her name, not a nameless address), verified", async () => { await c.sync(); const x = c.messages("d:alice").find(y => y.text === "sent with no name service"); return x && c.trust(x) === "ok"; });
  // a name service that never answers: the send doesn't wait for it past lookupWait
  off.resolveRaw = () => new Promise(() => {});
  const t0 = Date.now(); info = {};
  await off.send("d:carol", "sent while the name service hangs", info);
  check("a name service that never answers: sent after lookupWait, not stuck", Date.now() - t0 < 5000 && JSON.stringify(info.saved) === '["carol"]', Date.now() - t0);
  // …and the refresh after it doesn't ask that same name service again (it held "Sending…" for up to two more waits)
  {
    const api = off.api, me = off.store.me; let gone = false, asked = 0;
    const hang = () => { if (gone) asked++; return new Promise(() => {}); };
    off.resolveRaw = off.bgResolve = hang;
    off.api = async (path, body) => { const r = await api.call(off, path, body); if (path === "/api/messages/outbox" && body) { gone = true; off.failed.clear(); off.store.me = null; } return r; };
    await off.send("d:carol", "sent, then refreshed", {});
    check("the refresh after such a send asks the name service nothing", gone && asked === 0, { gone, asked });
    off.api = api; off.store.me = me; off.bgResolve = null;
  }
  await until("carol gets that one too", async () => { await c.sync(); return c.messages("d:alice").some(y => y.text === "sent while the name service hangs"); });
  // a reading from earlier on this page that shows a different address: a changed key still needs accepting
  off.resolveRaw = () => Promise.reject(new Error("down"));
  off.chain.set("carol", { registered: true, key: "ab".repeat(32), pqEk: null, pqHash: null, at: Date.now() - 120000 });
  let err = null; try { await off.send("d:carol", "must not go", {}); } catch (e) { err = e; }
  check("offline with an earlier reading showing a new address: not sent, 'changed' as when online", err && err.code === "changed", err && err.message);
  off.chain.delete("carol");
  // a name with nothing pinned: never sent to without reading it
  await off.mutate(s => { s.convos["d:zara"] = { id: "d:zara", kind: "direct", title: "zara", members: [{ name: "zara" }], created: Date.now() }; });
  check("(zara: a chat, nothing pinned)", off.pinned("zara") === null);
  err = null; try { await off.send("d:zara", "must not go either", {}); } catch (e) { err = e; }
  check("offline, nothing pinned: not sent, a plain reason", err && err.code === "offline-new" && /no messaging address is saved for zara/.test(err.message), err && err.message);
  check("…and nothing went into the outbox for it", !off.messages("d:zara").length);
  await off.mutate(s => { delete s.convos["d:zara"]; delete s.profiles.zara; });
  await a.loadStore();
}

// ---- a send the messaging node never answers for (its runner restarted: on a local mesh, at each network change) ----
{
  F.proc.kill(); E.proc.kill(); await sleep(300);    // (their nodes are free for two new phones)
  const U = await app(w, 8131 + PS, w.NODES[3], { MESSAGING_SEND_WAIT_SECONDS: "3" }), V = await app(w, 8132 + PS, w.NODES[4]);
  await person(w, U, "uma", "515151"); await person(w, V, "vic", "616161");
  const u = await chatOf(w, U), v = await chatOf(w, V);
  await u.startDirect("vic"); await v.startDirect("uma");
  const sendsOf = (text) => { const x = u.messages("d:vic").find(y => y.dir === "out" && y.text === text); return x ? x.sends.map(y => y.state) : []; };
  await w.control("sendmode/3", { mode: "silent" });
  await u.send("d:vic", "said while the runner restarts");
  await until("no answer from the node: 'unconfirmed' after the wait, not 'failed'", async () => { await u.sync(); return sendsOf("said while the runner restarts")[0] === "unconfirmed"; }, 20000);
  let mu = u.messages("d:vic").find(y => y.text === "said while the runner restarts");
  check("…kept to send again, no error text", mu.sends[0].resend === true && mu.sends[0].error === "" && JSON.stringify(u.sendStates(mu)) === '["unconfirmed"]');
  await until("…and it did go: vic has it", async () => { await v.sync(); return v.messages("d:uma").some(y => y.text === "said while the runner restarts"); });
  // Send again: the same sealed message; vic keeps it once
  await w.control("sendmode/3", { mode: "ok" });
  check("Send again queues it", await u.retry(mu.n));
  await until("…and this time it is confirmed: sent", async () => { await u.sync(); return sendsOf("said while the runner restarts")[0] === "sent"; }, 15000);
  await sleep(1500); await v.sync();
  const vInbox = (await V.call("/api/messages/inbox")).d.items.length;
  check("vic still has it once (the receiver drops the same payload twice)", v.messages("d:uma").filter(y => y.text === "said while the runner restarts").length === 1 && vInbox === 1, vInbox);
  // unconfirmed, then vic writes back: shown as sent
  await w.control("sendmode/3", { mode: "silent" });
  await u.send("d:vic", "another one, unanswered");
  await until("unconfirmed again", async () => { await u.sync(); return sendsOf("another one, unanswered")[0] === "unconfirmed"; }, 20000);
  mu = u.messages("d:vic").find(y => y.text === "another one, unanswered");
  check("…shown as not confirmed while vic hasn't written since", JSON.stringify(u.sendStates(mu)) === '["unconfirmed"]');
  await sleep(1100);                                   // (vic's reply is later than it)
  await v.send("d:uma", "got both");
  await until("vic's reply comes", async () => { await u.sync(); return u.messages("d:vic").some(y => y.dir === "in" && y.text === "got both"); });
  mu = u.messages("d:vic").find(y => y.text === "another one, unanswered");
  check("…once vic wrote after it, it shows as sent (the server's state stays 'unconfirmed')", JSON.stringify(u.sendStates(mu)) === '["sent"]' && mu.sends[0].state === "unconfirmed");
  // a real restart of the runner while a send is on its way (it forgets the send): unconfirmed, and it went
  await w.control("sendmode/3", { mode: "slow" });
  await u.send("d:vic", "sent as the runner restarts");
  const posted = async () => { for (let k = 0; k < 40; k++) { if ((await U.call("/api/messages/outbox")).d.items.some(i => i.sends.some(x => x.state === "sending"))) return true; await sleep(100); } return false; };
  check("(the app posted it to the node; its events not there yet)", await posted());
  await w.control("restart/3", {});
  await until("the runner restarted mid-send: 'unconfirmed', not 'failed'", async () => { await u.sync(); return sendsOf("sent as the runner restarts")[0] === "unconfirmed"; }, 20000);
  await until("…and vic has it", async () => { await v.sync(); return v.messages("d:uma").some(y => y.text === "sent as the runner restarts"); });
  await w.control("sendmode/3", { mode: "ok" });
  // a real error from the network: failed, with its words
  await w.control("sendmode/3", { mode: "error" });
  await u.send("d:vic", "this one the network refuses");
  await until("an 'error' event: failed, red 'Not sent'", async () => { await u.sync(); return sendsOf("this one the network refuses")[0] === "failed"; }, 15000);
  mu = u.messages("d:vic").find(y => y.text === "this one the network refuses");
  check("…with the network's words", mu.sends[0].error === "no peers to send to", mu.sends[0]);
  await w.control("sendmode/3", { mode: "ok" });
  U.proc.kill(); V.proc.kill();
}

// ---- one chat per person: a named contact's address (scanned, typed or a message with no name) is their chat ----
{
  const X = await app(w, 8133 + PS, w.NODES[3]), Y = await app(w, 8134 + PS, w.NODES[4]);
  await person(w, X, "xena", "717171"); await person(w, Y, "yuri", "818181");
  const x = await chatOf(w, X), y = await chatOf(w, Y), yKey = hex(Y.id.publicKey), xKey = hex(X.id.publicKey);
  await x.startDirect("yuri"); await y.startDirect("xena");
  const kChats = () => Object.keys(x.store.convos).filter(id => id.startsWith("k:"));
  // with no internet: nothing here may read the name service
  x.lookupWait = 300; x.resolveRaw = () => Promise.reject(new Error("no route to the name service")); x.chain.clear();
  check("yuri's address, scanned or typed into New chat: yuri's chat, not a second one (no name-service read)", await x.startAddress(yKey) === "d:yuri" && !kChats().length && x.nameForKey(yKey) === "yuri");
  // yuri writes with no name (his phone can't read the name service, so his messages carry no name)
  const y2 = await chatOf(w, Y); y2.me.name = null;
  check("(yuri's page with no name: its messages come from his address)", y2.fromName() === "k:" + yKey || /^msg-|^k:/.test(y2.fromName()), y2.fromName());
  const yid = await y2.startAddress(xKey);
  check("(on yuri's side too: xena's address opens his chat with xena)", yid === "d:xena", yid);
  await y2.send(yid, "yuri, with no name");
  await until("a message from yuri's address with no name lands in the chat with yuri", async () => { await x.sync(); return x.messages("d:yuri").some(m => m.text === "yuri, with no name"); });
  check("…no address chat made for it, nothing in Requests", !kChats().length && !x.requests().length, kChats());
  // a chat already forked (made before this fix): an address chat for yuri's pinned address, with a nickname
  await x.mutate(s => { s.convos["k:" + yKey] = { id: "k:" + yKey, kind: "direct", title: "Pixel8", members: [{ name: null, key: yKey }], created: Date.now() };
    s.profiles["k:" + yKey] = x.newProfile("k:" + yKey, yKey); s.profiles["k:" + yKey].nickname = "Pixel8"; s.profiles["k:" + yKey].note = "met at the meetup"; });
  check("(a forked chat: 'Pixel8', yuri's address)", kChats().length === 1);
  await x.sync();
  check("a sync merges it into yuri's chat, from the pin alone (offline): one chat, its nickname and note kept",
    !kChats().length && x.thread("k:" + yKey) === "d:yuri" && x.profile("yuri").nickname === "Pixel8" && /met at the meetup/.test(x.profile("yuri").note) && x.conversations().filter(c => c.convo.id === "d:yuri").length === 1,
    { k: kChats(), p: x.profile("yuri") });
  check("…and the messages from before are in it", x.messages("d:yuri").some(m => m.text === "yuri, with no name"));
  // a forked chat the user blocked as an address (yuri not blocked): left alone
  const zKey = hex(MC.newKeyPair().publicKey);
  await x.mutate(s => { s.profiles.zoe = x.newProfile("zoe", zKey); s.convos["d:zoe"] = { id: "d:zoe", kind: "direct", title: "zoe", members: [{ name: "zoe" }], created: Date.now() };
    s.convos["k:" + zKey] = { id: "k:" + zKey, kind: "direct", title: "z", members: [{ name: null, key: zKey }], created: Date.now() };
    s.profiles["k:" + zKey] = Object.assign(x.newProfile("k:" + zKey, zKey), { blocked: true }); });
  await x.sync();
  check("a forked chat blocked as an address while the name isn't: not merged (the user decides)", kChats().includes("k:" + zKey) && !x.profile("zoe").blocked);
  X.proc.kill(); Y.proc.kill();
}

// ---- 11. the page: CSP and what's served ----
const head = await fetch(A.base + "/"); await head.text();      // read every body: Node 20's fetch trips on unread ones
check("the page may show inline (data:) pictures, nothing remote", head.headers.get("content-security-policy").includes("img-src 'self' data:;"));
for (const f of ["messages.js", "chat-core.js", "icon.js", "identity.js"]) { const res = await fetch(A.base + "/messages/" + f); await res.text(); check(`the module ${f} is served`, res.ok); }
const log = readFileSync(join(A.data, "wallet-events.log"), "utf8");
check("the event log has no text, names or counts of messages", !/hi bob|sourdough|bob|carol|Bobby/.test(log.split("\n").filter(l => l.includes("message")).join("\n")) && log.includes(" message sent "), log.slice(-300));
stopAll();
console.log("all checks passed");
process.exit(0);
