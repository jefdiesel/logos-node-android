#!/usr/bin/env node
// A phone for Names Remote on the command line, for live tests against Names in Basecamp: the same remote-core.js and
// frames as the app (app/remote/), with a transport chosen here. Node 20 or newer; nothing to install.
//
//   node tools/remote-peer.mjs init                      makes a new throwaway messaging identity (a 0600 state file)
//   node tools/remote-peer.mjs pair "names-pair:1:..."   asks to connect; "-" reads the code from standard input, which
//                                                        keeps it out of the shell's history. Prints the six digits when
//                                                        the computer has sent its check and asks on the terminal if
//                                                        the computer shows the same ("no" cancels), then waits for
//                                                        the answer; not answered in time, it is cancelled
//   node tools/remote-peer.mjs accounts                  the balances the computer allows
//   node tools/remote-peer.mjs send <to> <amount>        asks for a payment and follows it to its end. A REAL payment
//                                                        once somebody approves it on that computer
//   node tools/remote-peer.mjs status <id>               asks what became of a payment
//   node tools/remote-peer.mjs unpair                    disconnects (also while waiting for an answer)
//   node tools/remote-peer.mjs listen                    prints what comes in, until --wait or Ctrl-C; also finishes a
//                                                        pairing that `pair --wait 0`, or a stopped `pair`, left waiting
//
// Options:
//   --state FILE       default ./remote-peer.json. It holds this phone's keys: throw it away after the test
//   --transport T      files:DIR            a file per inbox in DIR (named as the topic's third part, msg-<16 hex>), one
//                                           base64 frame per line, only ever added to
//                      waku-rest:URL        a Logos Messaging node's REST API, as the app uses it (default
//                                           waku-rest:http://127.0.0.1:8645). Reading its events takes them away from
//                                           every other reader: give this phone a node of its own, not the computer's
//   --name TEXT        what the computer calls this phone (pair; default "Test phone")
//   --yes-same-code    says "It's the same code" by itself when the digits come (pair, listen), for scripts that compare
//                      the printed digits themselves. Without it and without a terminal, pair doesn't start
//   --wait SECONDS     how long to wait for an answer (pair 840, send 1500, others 120); 0 doesn't wait
//
// One JSON object per line on stdout, never a key, a link or the pairing code's text. Exit: 0 it worked, 1 refused or
// not possible, 2 no answer or nobody knows.
import { appendFileSync, chmodSync, cpSync, existsSync, mkdtempSync, mkdirSync, openSync, readFileSync, renameSync, rmSync, writeFileSync, writeSync } from "node:fs";
import { createInterface } from "node:readline";
import { ReadStream } from "node:tty";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createHash } from "node:crypto";

const APP = join(dirname(fileURLToPath(import.meta.url)), "..", "app"), copy = mkdtempSync(join(tmpdir(), "remote-peer-"));
process.on("exit", () => rmSync(copy, { recursive: true, force: true }));
for (const d of ["remote", "messages", "noble-curves"]) cpSync(join(APP, d), join(copy, d), { recursive: true });   // the app's ES modules, as Node modules
writeFileSync(join(copy, "package.json"), '{"type":"module"}');
const { Remote, isFinal } = await import(pathToFileURL(join(copy, "remote", "remote-core.js")));
const { inboxTopic, publicKeyOf, toHex, fromHex } = await import(pathToFileURL(join(copy, "messages", "msg-crypto.js")));

const opt = { state: "remote-peer.json", transport: "waku-rest:http://127.0.0.1:8645", name: "Test phone", wait: null }, args = [];
let yes = false;
for (let i = 2; i < process.argv.length; i++) {
  const a = process.argv[i], k = a.slice(2);
  if (a === "--yes-same-code") yes = true;
  else if (a.startsWith("--") && Object.hasOwn(opt, k) && i + 1 < process.argv.length) opt[k] = process.argv[++i];
  else if (a.startsWith("--")) { console.error("unknown option, or no value for it: " + a); process.exit(1); }
  else args.push(a);
}
const [cmd, ...rest] = args, say = o => console.log(JSON.stringify(o)), sleep = ms => new Promise(ok => setTimeout(ok, ms));
const FILE = resolve(opt.state), LOCK = FILE + ".lock";
let locked = false;
const end = code => { if (locked) rmSync(LOCK, { force: true }); process.exit(code); };
const stop = (error, code = 1) => { say({ event: "error", error }); end(code); };
const COUNT = { init: 0, pair: 1, accounts: 0, send: 2, status: 1, unpair: 0, listen: 0 };
if (!Object.hasOwn(COUNT, cmd || "") || rest.length !== COUNT[cmd]) { console.error("usage: node tools/remote-peer.mjs init | pair <code or -> | accounts | send <to> <amount> | status <id> | unpair | listen   (see the top of the file)"); process.exit(1); }
const WAIT = 1000 * (opt.wait === null ? { pair: 840, send: 1500, listen: 1e9 }[cmd] ?? 120 : Number(opt.wait));
if (!(WAIT >= 0)) stop("--wait is a number of seconds");
process.on("SIGINT", () => end(130)); process.on("SIGTERM", () => end(143));

// ---- the state file: written whole, one process at a time ----
function save() { const t = FILE + ".tmp"; writeFileSync(t, JSON.stringify(S), { mode: 0o600 }); chmodSync(t, 0o600); renameSync(t, FILE); }
function lock() {
  for (let i = 0; i < 2; i++) {
    try { writeFileSync(LOCK, String(process.pid), { flag: "wx", mode: 0o600 }); locked = true; return; } catch (e) { if (e.code !== "EEXIST") throw e; }
    let alive = true; try { process.kill(Number(readFileSync(LOCK, "utf8")), 0); } catch (e) { alive = e.code === "EPERM"; }
    if (alive) break;
    rmSync(LOCK, { force: true });                       // left by a run that was killed
  }
  stop("another remote-peer is using this state file");
}
let S;
lock();
if (cmd === "init") {
  if (existsSync(FILE)) stop("that state file exists already; use another --state, or delete it");
  S = { v: 1, secret: toHex(crypto.getRandomValues(new Uint8Array(32))), remote: null, read: 0 }; save();
  say({ event: "init", topic: inboxTopic(publicKeyOf(fromHex(S.secret))) }); end(0);
}
try { S = JSON.parse(readFileSync(FILE, "utf8")); } catch (e) { stop("no state file: run init first"); }
const secret = fromHex(S.secret), mine = inboxTopic(publicKeyOf(secret));

// ---- transports: { start(), send(topic, frame) -> { sent, error }, read() -> frames } ----
function files(dir) {
  mkdirSync(dir, { recursive: true });
  const file = topic => join(dir, topic.split("/")[3].replace(/[^a-z0-9-]/gi, "_"));
  return {
    async start() {},
    async send(topic, frame) { appendFileSync(file(topic), Buffer.from(frame).toString("base64") + "\n"); return { sent: true }; },
    async read() {
      if (!existsSync(file(mine))) return [];
      const lines = readFileSync(file(mine), "utf8").split("\n").slice(0, -1), fresh = lines.slice(S.read);
      return fresh.map(l => new Uint8Array(Buffer.from(l, "base64")));
    },
    done(n) { S.read += n; save(); },
  };
}
function wakuRest(base) {
  base = base.replace(/\/+$/, "") + "/messaging/v1";
  const seen = new Set(), queue = [];
  const call = async (method, path, body) => {
    try {
      const r = await fetch(base + path, { method, headers: { "Content-Type": "application/json", Accept: "application/json" }, body: body && JSON.stringify(body), signal: AbortSignal.timeout(10000) });
      const t = await r.text(); let d = null; try { d = JSON.parse(t); } catch {} return { code: r.status, d };
    } catch { return { code: 0, d: null }; }
  };
  const subscribed = async () => {
    const s = await call("GET", "/subscriptions");
    if (s.code !== 200 || !Array.isArray(s.d)) return false;
    return s.d.includes(mine) || (await call("POST", "/subscriptions", [mine])).code === 200;
  };
  return {
    async start() { for (const until = Date.now() + 60000; ; await sleep(1000)) { if (await subscribed()) return; if (Date.now() > until) stop("the messaging node isn't answering, or is still starting"); } },
    async send(topic, frame) {
      const r = await call("POST", "/messages", { payload: Buffer.from(frame).toString("base64"), contentTopic: topic, ephemeral: false });
      if (r.code === 200 && r.d && typeof r.d.requestId === "string") return { sent: true };
      // surely not sent only where the node refuses before it hands anything on; a 503 can be an error in the middle of the send
      return ![400, 404, 413, 429].includes(r.code) ? { sent: null } : { sent: false, error: "The messaging node didn't take it (" + r.code + ")." };
    },
    async read() {
      await subscribed();
      const r = await call("GET", "/events/received");
      for (const x of Array.isArray(r.d) ? r.d : []) {
        const m = x && x.message; if (!m || m.contentTopic !== mine || typeof m.payload !== "string") continue;
        const bytes = new Uint8Array(Buffer.from(m.payload, "base64")), h = createHash("sha256").update(bytes).digest("hex");
        if (!seen.has(h)) { seen.add(h); queue.push(bytes); }
      }
      return [...queue];
    },
    done(n) { queue.splice(0, n); },
  };
}
const [, kind, where] = /^(files|waku-rest):(.+)$/.exec(opt.transport) || [];
if (!kind) stop("--transport is files:DIR or waku-rest:URL");
const net = kind === "files" ? files(resolve(where)) : wakuRest(where);

const core = new Remote({
  me: { secret }, transport: net.send,
  storage: { get: () => S.remote && structuredClone(S.remote), async update(fn) { const next = structuredClone(S.remote || {}); if (fn(next) === false) return false; const was = S.remote; S.remote = next; try { save(); } catch (e) { S.remote = was; throw e; } return true; } },
});
const payment = id => (S.remote && S.remote.sends || []).find(s => s.id === id);
const shown = s => ({ id: s.id, to: s.to, amount: s.amount, state: s.state, ...(s.tx ? { tx: s.tx } : {}), ...(s.error ? { error: s.error } : {}) });
/** The terminal, also when standard input is something else; null without one. */
let tty; const terminal = () => { if (tty === undefined) try { tty = openSync("/dev/tty", "r+"); } catch { tty = null; } return tty; };
let printed = false, compared = false;
/** The six digits, once the computer's check has come: printed, and compared by the person (or --yes-same-code). */
async function digits() {
  const w = core.view().waiting; if (!w || !w.code) return;
  if (!printed) {
    printed = true; say({ event: "code", code: w.code });
    if (yes || w.same) compared = true;
    else if (terminal() === null) say({ event: "not_compared", note: "no terminal to ask on: compare the digits, then run listen --yes-same-code" });
    else {
      writeSync(tty, "Does the computer show " + w.code.slice(0, 3) + " " + w.code.slice(3) + "? Type yes or no: ");
      createInterface({ input: new ReadStream(tty) }).on("line", l => {
        const t = l.trim().toLowerCase();
        if (["y", "yes"].includes(t)) compared = true; else if (["n", "no"].includes(t)) compared = null; else writeSync(tty, "Type yes or no: ");
      });
    }
  }
  if (compared === null) { await core.cancel(); say({ event: "cancelled", note: "not the same code" }); end(1); }
  if (compared && !w.same && await core.confirm()) say({ event: "same_code" });
}
/** Takes in what came. Returns how many frames there were. */
async function take() {
  const frames = await net.read();
  for (const f of frames) {
    const what = f[0] === 0x10 ? await core.receive(f) : ""; net.done(1);
    if (cmd === "listen" && what) { const v = core.view(); say({ event: what, link: v.link, ...(what === "res" ? { balances: v.balances, payments: S.remote.sends.map(shown) } : {}) }); }
  }
  return frames.length;
}
/** Before a request: what waits already, such as the computer's newest permissions. */
async function readFirst() { for (let i = 0; i < 5 && await take(); i++); }
/** Reads what came in and lets time do its part, until `over()` or the wait is up. */
async function follow(over, ms = WAIT) {
  for (const until = Date.now() + ms; ; await sleep(kind === "files" ? 200 : 1000)) {
    const was = core.view().link;
    await take();
    if (cmd === "pair" || cmd === "listen") await digits();
    if (cmd === "listen" && !was && core.view().link) say({ event: "paired", ...core.view().link });
    await core.tick();
    if (over()) return true;
    if (Date.now() >= until) return false;
  }
}

try {
  await net.start();
  if (cmd === "pair") {
    if (!yes && WAIT && terminal() === null) stop("no terminal to ask on whether the computer shows the same code: use --yes-same-code");
    const got = core.scan(rest[0] === "-" ? readFileSync(0, "utf8") : rest[0]);
    const id = await core.connect(opt.name);
    say({ event: "waiting", id, computer: got.key });
    if (!WAIT) end(2);
    await follow(() => !core.view().waiting, WAIT);
    const v = core.view();
    if (v.link) { say({ event: "paired", ...v.link }); end(0); }
    if (v.waiting) await core.cancel();
    say({ event: v.waiting || v.note === "timeout" ? "timeout" : "refused" }); end(v.note === "refused" ? 1 : 2);
  } else if (cmd === "accounts") {
    await readFirst();
    const id = await core.accounts();
    if (!id) stop("asked less than a minute ago and not answered yet");
    say({ event: "asked", id });
    const ok = await follow(() => !S.remote.reads.some(r => r.id === id)), v = core.view();
    if (!ok) { say({ event: "timeout", id }); end(2); }
    if (v.readError || !v.balances) stop(v.readError || "no answer");
    say({ event: "accounts", network: v.balances.network, accounts: v.balances.list }); end(0);
  } else if (cmd === "send" || cmd === "status") {
    let id = rest[0], at = 0;
    if (cmd === "send") {
      await readFirst();
      const old = core.view().send; if (old) await core.dismiss(old.id);       // (one still under way stays, and refuses this)
      id = await core.send(rest[0], rest[1]);
      say({ event: "asked", id });
    } else {
      if (!payment(id)) stop("this phone never asked for that");
      at = payment(id).at;
      if (!isFinal(payment(id).state)) {
        const soon = payment(id).asked + 20500 - Date.now();                   // the least time between two questions
        if (soon > 0) await follow(() => isFinal(payment(id).state), soon);
        if (!isFinal(payment(id).state) && !await core.status(id) && !payment(id).asks.length) stop("couldn't ask: not connected, or asked too often");
      }
    }
    let last = "";
    const over = () => { const s = payment(id), line = JSON.stringify(shown(s)); if (line !== last && (s.state !== "asking" || (cmd === "status" && s.at > at))) { last = line; say({ event: "payment", ...shown(s) }); }
      return isFinal(s.state) || s.state === "unknown" || (cmd === "status" && s.at > at); };
    if (!over() && WAIT) await follow(over);
    const s = payment(id);
    if (!last) say({ event: cmd === "send" && !WAIT ? "sent_not_waiting" : "no_answer", ...shown(s) });
    end(s.state === "done" || (cmd === "status" && ["pending", "running"].includes(s.state)) ? 0 : isFinal(s.state) ? 1 : 2);
  } else if (cmd === "unpair") {
    if (!await core.unpair()) stop("not connected");
    say({ event: "unpaired" }); end(0);
  } else {
    say({ event: "listening", topic: mine, link: core.view().link });
    await follow(() => false); end(0);
  }
} catch (e) { stop(e.message); }
