// tools/remote-peer.mjs (the phone on the command line) against tests/remote_computer.mjs, over both of its
// transports: files, and a messaging node's REST API (tests/fake_waku.py). Ports 18693-18695. Nothing leaves this machine.
//   node tests/remote_peer_test.mjs
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { appendFileSync, existsSync, mkdtempSync, readFileSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Computer, wakuComputer } from "./remote_computer.mjs";

const here = import.meta.dirname, sleep = ms => new Promise(ok => setTimeout(ok, ms)), dir = mkdtempSync(join(tmpdir(), "remote-"));
const PS = Number(process.env.PORT_SHIFT || 0), CTL = 18693 + PS, NODES = [18694 + PS, 18695 + PS];
const fake = spawn("python3", [join(here, "fake_waku.py"), String(CTL), ...NODES.map(String)], { stdio: "ignore" });
process.on("exit", () => { fake.kill(); rmSync(dir, { recursive: true, force: true }); });
let n = 0; const ok = (name, c = true, d) => { assert.ok(c, name + " " + JSON.stringify(d ?? "")); n++; console.log("ok   " + name); };

async function fileComputer(on) {
  const box = join(dir, "net"), pc = new Computer({ on, post: async (topic, f) => appendFileSync(join(box, topic.split("/")[3]), Buffer.from(f).toString("base64") + "\n") });
  let read = 0, busy = false; const file = join(box, pc.topic.split("/")[3]);
  const t = setInterval(async () => { if (busy || !existsSync(file)) return; busy = true;
    for (const l of readFileSync(file, "utf8").split("\n").slice(0, -1).slice(read)) { read++; await pc.frame(new Uint8Array(Buffer.from(l, "base64"))); } busy = false; }, 50);
  pc.stop = () => clearInterval(t); return pc;
}
for (const kind of ["files", "waku-rest"]) {
  const state = join(dir, kind + ".json"), transport = kind === "files" ? "files:" + join(dir, "net") : "waku-rest:http://127.0.0.1:" + NODES[0];
  let output = "";
  const run = (args, input) => new Promise(done => {
    const p = spawn(process.execPath, [join(here, "../tools/remote-peer.mjs"), ...args, "--state", state, "--transport", transport], { stdio: ["pipe", "pipe", "pipe"] });
    let out = "", err = ""; p.stdout.on("data", d => out += d); p.stderr.on("data", d => err += d); p.stdin.end(input || "");
    p.on("exit", code => { output += out + err; done({ code, err, lines: out.trim().split("\n").filter(Boolean).map(l => JSON.parse(l)) }); });
  });
  let mode = "accept";
  const on = async (b, pc) => {
    if (b.t === "pair.request") return mode === "accept" ? pc.accept() : mode === "refuse" ? pc.refuse() : null;
    if (b.op === "accounts") return pc.res(b.id, "done", { value: { network: "test", accounts: [{ account: "Public/9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin", label: "Main", balance: "1000" }] } });
    if (b.op === "send" && mode === "pay") { await pc.res(b.id, "pending"); await sleep(400); await pc.res(b.id, "running"); await sleep(400); await pc.res(b.id, "done", { value: { tx: "ab".repeat(32) } }); }
    if (b.op === "send" && mode === "reject") await pc.res(b.id, "rejected");
    if (b.op === "status") await pc.res(b.id, "unknown", { value: { tx: "cd".repeat(32) } });
  };
  const pc = kind === "files" ? await fileComputer(on) : (await sleep(500), await wakuComputer(NODES[1], on));
  const secrets = [];
  let r = await run(["init"]); ok(kind + ": init", r.code === 0 && r.lines[0].event === "init", r);
  ok(kind + ": the state file is for its owner only", (statSync(state).mode & 0o777) === 0o600);
  secrets.push(JSON.parse(readFileSync(state, "utf8")).secret);
  ok(kind + ": init never replaces a phone", (await run(["init"])).code === 1);
  r = await run(["accounts"]); ok(kind + ": nothing before pairing", r.code === 1 && /isn't connected/.test(r.lines[0].error), r);
  r = await run(["pair", "msg:" + "ab".repeat(32)]); ok(kind + ": another code is refused", r.code === 1 && r.lines[0].event === "error", r);
  mode = "refuse"; let qr = pc.offer(); secrets.push(qr);
  r = await run(["pair", qr]); ok(kind + ": refused on the computer", r.code === 1 && r.lines.at(-1).event === "refused", r);
  mode = "silent"; qr = pc.offer(); secrets.push(qr);
  r = await run(["pair", qr, "--wait", "1"]); ok(kind + ": not answered", r.code === 2 && r.lines.at(-1).event === "timeout", r);
  await sleep(700); ok(kind + ": and the computer hears that it is off", pc.got.at(-1).t === "unpair", pc.got.at(-1));
  mode = "accept"; qr = pc.offer(); secrets.push(qr);
  r = await run(["pair", "-", "--name", "Pixel"], qr + "\n");
  ok(kind + ": paired, with the computer's code", r.code === 0 && r.lines[0].event === "waiting" && !r.lines[0].code && r.lines[1].event === "code" && r.lines[1].code === pc.code() && r.lines[2].event === "paired" && r.lines[2].name === "Mac mini" && pc.got.findLast(b => b.t === "pair.request").name === "Pixel", r);
  if (kind === "files") {                       // a pairing left waiting is finished by listen
    await run(["unpair"]); mode = "silent"; qr = pc.offer(); secrets.push(qr);
    r = await run(["pair", qr, "--wait", "0"]); ok("files: pair, not waited for", r.code === 2 && r.lines.length === 1 && r.lines[0].event === "waiting", r);
    await sleep(500); await pc.accept();        // (the check and the accept are both there before anybody looks)
    r = await run(["listen", "--wait", "2"]);
    ok("files: listen prints the code, then connects", r.lines.some(l => l.event === "code" && l.code === pc.code()) && r.lines.at(-1).event === "paired", r);
  }
  secrets.push(JSON.parse(readFileSync(state, "utf8")).remote.link.key);
  r = await run(["accounts"]); ok(kind + ": accounts", r.code === 0 && r.lines.at(-1).accounts[0].balance === "1000", r);
  mode = "pay"; r = await run(["send", "alice", "1,000"]);
  ok(kind + ": a payment to its end", r.code === 0 && r.lines.at(-1).state === "done" && r.lines.at(-1).tx === "ab".repeat(32) && pc.last("send").args.amount === "1000", r);
  mode = "reject"; r = await run(["send", "alice", "5"]); ok(kind + ": rejected", r.code === 1 && r.lines.at(-1).state === "rejected", r);
  mode = "silent"; r = await run(["send", "bob", "5", "--wait", "0"]); const id = r.lines[0].id;
  ok(kind + ": sent, not waited for", r.code === 2 && id && r.lines.at(-1).event === "sent_not_waiting", r);
  if (kind === "files") {                       // (20 s: once is enough)
    ok(kind + ": a second one is refused meanwhile", (await run(["send", "bob", "5"])).code === 1);
    r = await run(["status", id]); const s = r.lines.at(-1);
    ok(kind + ": status asks about it and never sends it again", pc.last("status").args.id === id && pc.got.filter(b => b.op === "send" && b.args.to === "bob").length === 1, r);
    ok(kind + ": and says what the computer knows", s.id === id && s.tx === "cd".repeat(32) && r.code === 2, r);
  }
  r = await run(["unpair"]); await sleep(700); ok(kind + ": unpair", r.code === 0 && pc.got.at(-1).t === "unpair", r);
  ok(kind + ": nothing secret was printed", !secrets.some(x => output.includes(x)));
  pc.stop();
}
console.log(`remote peer: ${n} checks ok`);
process.exit(0);
