// Settings > Your computer in a real browser (headless Chrome), at phone width: turning messages on, scanning, the
// six digits, waiting, refused, connected, balances, asking to send and every end of it, a lock in the middle, and
// disconnecting from both sides; and that no other scanner takes a computer's pairing code.
//
//   CHROME=<path to chrome> SHOTS=<folder for screenshots, optional> PORT_SHIFT=<n, optional> node tests/remote_ui.mjs
//
// The app is the real server on a fake messaging node; the computer is tests/remote_computer.mjs on another one.
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { world, app, check, until, sleep, procs, stopAll } from "./chat_world.mjs";
import { wakuComputer } from "./remote_computer.mjs";
import { inboxTopic, publicKeyOf } from "../app/messages/msg-crypto.js";
import { noGreenOrBlue } from "./hue_check.mjs";
import { aaContrast } from "./contrast_check.mjs";

const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const SHOTS = process.env.SHOTS || "", PS = Number(process.env.PORT_SHIFT || 0), PIN = "111222";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const w = await world(18710 + PS, 2);
const A = await app(w, 8181 + PS, w.NODES[0]);
await w.register("alice", {});
A.session = (await A.call("/api/wallet/setup", { pin: PIN })).d.session;
const ACCT = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin";
let answers = {};
const pc = await wakuComputer(w.NODES[1], async (b, c) => { const f = answers[b.op || b.t]; if (f) await f(b, c); });

const port = 9393 + PS, prof = mkdtempSync(join(tmpdir(), "chrome-"));
process.on("exit", () => { stopAll(); try { rmSync(prof, { recursive: true, force: true, maxRetries: 5 }); } catch {} });
// never drive a browser this test didn't start: a DevTools port that already answers may be an adb forward to a phone
if (await fetch(`http://127.0.0.1:${port}/json/version`).then(() => true, () => false)) { console.error(`port ${port} already has a DevTools endpoint; set PORT_SHIFT or free it`); process.exit(1); }
procs.push(spawn(CHROME, ["--headless=new", `--remote-debugging-port=${port}`, `--user-data-dir=${prof}`, "--no-first-run", "--no-default-browser-check", "--disable-gpu", "--hide-scrollbars",
  ...(process.env.CI ? ["--no-sandbox"] : []), "about:blank"], { stdio: "ignore" }));
let target;
for (let i = 0; i < 600 && !target; i++) { try { target = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find(t => t.type === "page"); } catch {} if (!target) await sleep(100); }
check("Chrome starts", !!target);
const ws = new WebSocket(target.webSocketDebuggerUrl); await new Promise(ok => ws.addEventListener("open", ok));
let seq = 0; const waiting = new Map(), errors = [];
ws.addEventListener("message", e => { const m = JSON.parse(e.data); if (m.id && waiting.has(m.id)) { waiting.get(m.id)(m); waiting.delete(m.id); }
  if (m.method === "Runtime.exceptionThrown") errors.push(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text); });
const cdp = (method, params = {}) => new Promise(ok => { const id = ++seq; waiting.set(id, ok); ws.send(JSON.stringify({ id, method, params })); });
await cdp("Runtime.enable"); await cdp("Page.enable");
await cdp("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await cdp("Emulation.setUserAgentOverride", { userAgent: "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP2A.1; wv) AppleWebKit/537.36 Chrome/140 Mobile Safari/537.36" });
const js = async expr => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + JSON.stringify(r.result.exceptionDetails)); return r.result.result.value; };
const Q = JSON.stringify, text = sel => js(`(document.querySelector(${Q(sel)}) || {}).innerText || ""`);
const click = sel => js(`(() => { const e = document.querySelector(${Q(sel)}); if (!e || e.disabled || !e.getClientRects().length) throw new Error("can't tap ${sel}"); e.click(); return true; })()`);
const vis = sel => js(`(() => { const e = document.querySelector(${Q(sel)}); return !!e && e.getClientRects().length > 0; })()`);
const waitFor = async (name, f, ms = 20000) => { const stop = Date.now() + ms; while (Date.now() < stop) { if (await Promise.resolve(f()).catch(() => false)) return check(name, true); await sleep(120); }
  check(name, false, { errors, page: (await text("#s-remote")).slice(0, 500) }); };
const says = (name, sel, re, ms) => waitFor(name, async () => await vis(sel) && re.test(await text(sel)), ms);      // (a hidden element still has its text)
const val = (sel, v) => js(`(() => { const i = document.querySelector(${Q(sel)}); i.value = ${Q(v)}; i.dispatchEvent(new Event("input")); return true; })()`);
let shotN = 0;
/** The screen as it is, in light and dark: colours, contrast, targets, nothing sideways, words; a picture with SHOTS. */
async function look(name) {
  for (const theme of ["light", "dark"]) {
    await cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: theme }] }); await sleep(120);
    await noGreenOrBlue(js, check, `${name} (${theme})`); await aaContrast(js, check, `${name} (${theme})`);
    if (SHOTS) { const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `remote-${String(++shotN).padStart(2, "0")}-${name.replace(/[^a-z0-9]+/gi, "-")}-${theme}.png`), Buffer.from(r.result.data, "base64")); }
  }
  await cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: "light" }] });
  const bad = await js(`(() => { const out = []; if (document.documentElement.scrollWidth > innerWidth) out.push("sideways");
    for (const e of document.querySelectorAll("#s-remote button, #s-remote input, .sheet button")) { const r = e.getBoundingClientRect(); if (r.width && (r.height < 43.5 || r.width < 43.5)) out.push(e.id + " " + r.width + "x" + r.height); }
    for (const e of document.querySelectorAll("#s-remote p, #s-remote h3")) if (e.getClientRects().length && !/^(left|start)$/.test(getComputedStyle(e).textAlign)) out.push("not left: " + e.id);
    if (/\\.lez/i.test(document.body.innerText)) out.push(".lez"); return out; })()`);
  check(`${name}: 44 px controls, left aligned, nothing sideways, no ".lez"`, bad.length === 0, bad);
}
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__scans = []; window.LogosAndroid = { scanQr() { __scans.push(''); }, scanQrFor(p) { __scans.push(p); }, setTheme() {}, openNode() { window.__nodeOpened = (window.__nodeOpened || 0) + 1; } };" });
// the page's clock can be put forward (__ahead, kept over a reload), and what the server says waits in the inbox replaced:
// "none" (the page doesn't see what came), "flood" (more than one page of junk, every time)
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: `{ const now = Date.now.bind(Date), f = window.fetch.bind(window);
  Date.now = () => { try { return now() + Number(sessionStorage.getItem("ahead") || 0); } catch { return now(); } };
  window.__got = []; window.fetch = async (u, o) => { __got.push(String(u));
    if (window.__nodeOff && String(u).startsWith("/api/messages/status")) { const r = await f(u, o), d = await r.json(); if (d.node) d.node.reachable = false; return new Response(JSON.stringify(d), { status: r.status, headers: { "Content-Type": "application/json" } }); }
    if (String(u) !== "/api/messages/remote/inbox" || !window.__inbox) return f(u, o);
    return new Response(JSON.stringify({ frames: window.__inbox === "flood" ? Array.from({ length: 45 }, (_, i) => ({ n: 1e6 + i, payload: btoa("x".repeat(585)) })) : [] }), { status: 200, headers: { "Content-Type": "application/json" } }); }; }` });
const ahead = ms => js(`sessionStorage.setItem("ahead", String(Number(sessionStorage.getItem("ahead") || 0) + ${ms})); true`);
const scan = async (sel, t) => { await click(sel); const busy = await text(sel); await js(`window.logosScanned(${Q(t)}); true`); return busy; };
const openPage = async () => { await cdp("Page.navigate", { url: A.base + "/" }); await sleep(300); await js(`sessionStorage.setItem("session", ${Q(A.session)}); true`); await cdp("Page.navigate", { url: A.base + "/" });
  await waitFor("the wallet is open", () => js(`document.readyState === "complete" && !document.getElementById("v-open").hidden && !!document.getElementById("s-remote")`)); };
const openRemote = async () => { await js(`document.getElementById("b-gear").click(); true`); await waitFor("Settings has the row", () => vis("#go-remote")); await click("#go-remote"); await waitFor("its page opens", () => vis("#s-remote")); };

// ---- messages off ----
await openPage(); await openRemote();
await waitFor("messages off: it says so, with one button", async () => await vis("#rm-off") && !await vis("#rm-idle"));
await look("messages off");
await click("#rm-on"); check("the button answers at once", /Turning on/.test(await text("#rm-on")));
await waitFor("messages on: Connect", () => vis("#rm-scan"));
await waitFor("and the node has the inbox", async () => { const d = (await A.call("/api/messages/status")).d; return d.subscribed && d.node.reachable; });
await look("not connected");
check("the messaging node is fine: no button to it", !await vis("#rm-fix"));
await js("window.__nodeOff = true"); await waitFor("the messaging node is off: it says so, with a way to it", async () => await vis("#rm-fix") && /offline/.test(await text("#rm-node")));
await look("node off");
await click("#rm-fix"); check("the button opens the Node screen", (await js("window.__nodeOpened")) === 1);
await js("window.__nodeOff = false"); await waitFor("on again: both go", async () => !await vis("#rm-fix") && !await vis("#rm-node"));

// ---- codes ----
check("Connect says it is scanning, for its own purpose", /Scanning/.test(await scan("#rm-scan", "msg:" + "ab".repeat(32))) && (await js("__scans.at(-1)")) === "computer");
await says("another code is refused in plain words", "#rm-idle-m", /isn't a code from Names on your computer/);
await scan("#rm-scan", pc.offer(-1)); await says("an old code", "#rm-idle-m", /has expired/);
await js(`window.logosScanFailed("The camera is off."); true`);
const qr = pc.offer();
await scan("#rm-scan", qr);
await waitFor("a right one: Connect?", () => vis("#rm-confirm"));
check("no digits yet", !await vis("#rm-digits") && !/\d{3} \d{3}/.test(await text("#rm-code")));
check("nothing has gone out yet", pc.got.length === 0);
check("the phone's own name is filled in", (await js(`document.getElementById("rm-name").value`)) === "Pixel 8");
await look("confirm");
await click("#rm-no"); await waitFor("Cancel: back, nothing sent", async () => await vis("#rm-scan") && pc.got.length === 0);

// ---- waiting, refused ----
await scan("#rm-scan", qr); await waitFor("scanned again", () => vis("#rm-confirm"));
pc.checks = false;
await click("#rm-yes"); check("Connect answers at once", /Connecting/.test(await text("#rm-yes")) || await vis("#rm-wait"));
await waitFor("the computer gets the request", () => pc.got.length === 1 && pc.got[0].name === "Pixel 8");
await says("waiting, and no digits before the computer's check", "#rm-code-h", /^Waiting for your computer/);
check("(none on the screen)", !await vis("#rm-digits") && !await vis("#rm-same")); await look("waiting");
await pc.check();
await says("the check came: both show the same six digits", "#rm-digits", new RegExp("^" + pc.code().slice(0, 3) + "\\s" + pc.code().slice(3) + "$"));
await says("it says to check them", "#rm-code-n", /Check that your computer shows the same code/);
check("and asks if it is the same", /Is it the same code\?/.test(await text("#rm-code-h")) && await vis("#rm-same")); await look("code");
await click("#rm-same"); await says("tapped: it waits for the computer, the digits stay", "#rm-code-h", /^Waiting for your computer/);
check("and says what to do there", /Now allow this phone on the computer/.test(await text("#rm-code-n")) && !await vis("#rm-same") && await vis("#rm-digits") && await vis("#rm-stop")); await look("same code tapped");
await openPage(); await openRemote(); await says("the same after a reload", "#rm-code-n", /Now allow this phone on the computer/);
await pc.refuse(); await says("refused", "#rm-note", /said no/); await look("refused");

// ---- connected ----
// allowed before the check came: held until the person has compared the digits, over a reload too
await scan("#rm-scan", pc.offer()); await click("#rm-yes"); await waitFor("asked again", () => pc.got.filter(b => b.t === "pair.request").length === 2);
await pc.accept({ read: true, ask: true }, "Mac\u202e mini"); await until("the early answer is read", async () => (await A.call("/api/messages/remote/inbox")).d.frames.length === 0);
await sleep(4500); check("allowed before the check: not connected, still waiting, no digits", !await vis("#rm-pc") && await vis("#rm-wait") && !await vis("#rm-digits") && !await vis("#rm-same"));
await openPage(); await openRemote(); await says("the same after a reload", "#rm-code-h", /^Waiting for your computer/);
await pc.check(); await says("then the check: the digits, to compare first", "#rm-digits", new RegExp("^" + pc.code().slice(0, 3)));
check("not connected before the person says so", await vis("#rm-same") && !await vis("#rm-pc")); await look("compare first");
await pc.check(new Uint8Array(32).fill(9)); await until("a second check is read", async () => (await A.call("/api/messages/remote/inbox")).d.frames.length === 0);
await sleep(300); check("and changes nothing", (await text("#rm-digits")).replace(/\s/g, "") === pc.code());
pc.checks = true;
answers = {
  accounts: (b, c) => c.res(b.id, "done", { value: { network: "test", accounts: [{ account: "Public/" + ACCT, label: "Main <b>x</b>", balance: "1234567" }, { account: "Public/" + ACCT, label: "", balance: null }] } }) };
await click("#rm-same");
await says("connected, with the computer's name cleaned", "#rm-pc", /^Connected to Mac mini$/);
await says("the balances come by themselves", "#rm-rows", /1,234,567 LEZ[\s\S]*Not read yet/);
check("a label is text, never markup", /Main <b>x<\/b>/.test(await text("#rm-rows")) && await js(`!document.querySelector("#rm-rows b")`));
await says("with the time it asked and the network", "#rm-bal-n", /Asked your computer at \d{1,2}:\d\d [AP]M\. Network: test\./);
check("Refresh waits a minute", (await text("#rm-refresh")) === "Wait a minute to refresh again" && await js(`document.getElementById("rm-refresh").disabled`)); await look("connected");
await ahead(61000); await waitFor("then it is there again", async () => (await text("#rm-refresh")) === "Refresh");
answers.accounts = (b, c) => c.res(b.id, "refused", { error: "too_many" });
await click("#rm-refresh"); check("Refresh answers at once", /Asking/.test(await text("#rm-refresh")));
await says("an unanswerable refresh says why", "#rm-bal-m", /Too many requests/);
check("back in front: it looks at once", await js(`(() => { const n = __got.length; document.dispatchEvent(new Event("visibilitychange")); return __got.slice(n).includes("/api/messages/status"); })()`));
// what came while the page wasn't looking is read before a request, not after it
await ahead(61000); await waitFor("Refresh again", async () => (await text("#rm-refresh")) === "Refresh");
const hold = async () => { await js(`window.__inbox = "none"; true`); await sleep(500); }, waits = () => until("the server has it", async () => (await A.call("/api/messages/remote/inbox")).d.frames.length > 0);
const reqs = () => pc.got.filter(b => b.t === "req").length;
await hold(); await pc.perms(true, true, true); await waits(); let asked = reqs();
await js(`window.__inbox = ""; document.getElementById("rm-refresh").click(); true`); await says("paused meanwhile: Refresh reads that first", "#rm-perms", /Paused on the computer/);
await sleep(700); check("and asks nothing", reqs() === asked);
await pc.perms(true, true); await waitFor("resumed", () => vis("#rm-ask"));
await js(`document.getElementById("b-eye").click(); true`);
await says("hidden balances are hidden here too", "#rm-rows", /••••/); await js(`document.getElementById("b-eye").click(); true`);

// ---- asking to send ----
const ask = async (to, amt) => { await val("#rm-to", to); await val("#rm-amt", amt); await click("#rm-review"); };
await ask("", "5"); await says("no name", "#rm-ask-m", /Enter an LNS name or a LEZ account/);
await ask("alice", "1.5"); await says("no whole amount", "#rm-ask-m", /whole number/);
await ask("nobodyhere", "5"); await says("a name this phone can't find is said, not refused", "#rm-q-w", /can't find the LNS name nobodyhere/); await click("#rm-back");
await scan("#rm-to-scan", qr); await says("a computer's code isn't somebody to pay", "#rm-ask-m", /connecting this phone to your computer/);
await scan("#rm-to-scan", ACCT + " 00" + "ab".repeat(32)); check("an account's Receive code is", (await js(`document.getElementById("rm-to").value`)).startsWith("Public/" + ACCT));
await ask("alice", "1,000"); await says("Review", "#rm-q", /send 1,000 LEZ to alice\?/); check("no warning for a name that is there", (await text("#rm-q-w")) === "");
await look("review");
await hold(); await pc.perms(true, false); await waits(); asked = reqs();
await js(`window.__inbox = ""; document.getElementById("rm-go").click(); true`); await waitFor("not allowed any more: Ask to send reads that first", async () => !await vis("#rm-ask")); await sleep(700); check("and asks for nothing", reqs() === asked);
await pc.perms(true, true); await waitFor("allowed again: the question is still there", () => vis("#rm-go"));
await click("#rm-go"); await waitFor("the computer is asked", () => pc.last("send"));
const s1 = pc.last("send"); check("for exactly that", s1.args.to === "alice" && s1.args.amount === "1000" && s1.args.asset === "LEZ", s1);
await says("asking", "#rm-st", /Asking your computer/);
await pc.res(s1.id, "pending"); await says("waiting for the approval", "#rm-st", /Approve it on your computer/); await look("approve");
// more frames waiting than one look reads, every time: time still does its part
await js(`window.__inbox = "flood"; true`); await sleep(5000); check("(no question about it yet)", !pc.last("status")); await ahead(61000);
await waitFor("asked about the payment, with the inbox always full", () => pc.last("status"), 15000); await js(`window.__inbox = ""; true`);
check("no way to ask again meanwhile", !await vis("#rm-ask") && !await vis("#rm-ok"));

// ---- a lock and a reload in the middle ----
await A.call("/api/wallet/lock", {}); await waitFor("locked: nothing of it stays", async () => !await vis("#s-remote") && !(await js("document.body.innerHTML")).includes("Mac mini"));
A.session = (await A.call("/api/wallet/unlock", { pin: PIN })).d.session;
answers.status = (b, c) => c.res(b.id, "running");
await sleep(20500);                       // (the least time between the request and a question about it)
const before = pc.got.filter(b => b.op === "send").length;
await openPage(); await openRemote();
await says("after the unlock it asks about it, and shows the answer", "#rm-st", /Approved. Sending/, 25000);
check("and never sends it again", pc.last("status").args.id === s1.id && pc.got.filter(b => b.op === "send").length === before);
await pc.res(s1.id, "done", { value: { tx: "ab".repeat(32) } }); await says("sent", "#rm-st", /Sent/); await look("sent");
await click("#rm-ok"); await waitFor("OK: the form is back", () => vis("#rm-review"));
for (const [state, more, re] of [["rejected", {}, /Rejected on your computer/], ["failed", { error: "There is no name bob." }, /Not sent[\s\S]*There is no name bob/], ["unknown", {}, /We don't know if it went through\.[\s\S]*Check on your computer/]]) {
  const n = pc.got.length; await ask("alice", "5"); await waitFor("Review (" + state + ")", () => vis("#rm-go")); await click("#rm-go"); await waitFor("asked (" + state + ")", () => pc.got.length > n && pc.got.at(-1).op === "send");
  await pc.res(pc.last("send").id, state, more); await says(state, "#rm-sent", re); await look(state);
  if (state === "unknown") check("unknown offers no second try", !/again/i.test(await text("#rm-sent")));
  await click("#rm-ok"); await waitFor("OK (" + state + ")", () => vis("#rm-review"));
}
await pc.perms(true, true, true); await says("paused", "#rm-perms", /Paused on the computer/); check("paused: nothing to use", !await vis("#rm-ask") && !await vis("#rm-bal"));
await pc.perms(false, true); await waitFor("balances not allowed: they go, asking stays", async () => await vis("#rm-ask") && !await vis("#rm-bal") && (await text("#rm-rows")) === "");

// ---- the other scanners, and Messages ----
const box = (await A.call("/api/messages/inbox")).d, st = (await A.call("/api/messages/status")).d;
check("no frame is a message, a request or an unread one", box.items.length === 0 && box.unread.length === 0 && st.unread === 0, st);
await until("read frames are gone from the server", async () => (await A.call("/api/messages/remote/inbox")).d.frames.length === 0);
const parsed = await js(`JSON.stringify(parseScan(${Q(qr)}))`);
check("no scanner takes a computer's code as an address", JSON.parse(parsed).pair === true && !JSON.parse(parsed).kind && !parsed.includes("names-pair"), parsed);
await js(`closeSettings(); window.MSG.setTab("msg"); true`); await waitFor("Messages: no chat, no badge", async () => await js(`!document.getElementById("mg-home").hidden && !document.querySelector("#mg-rows .crow, #mg-req-line:not([hidden])")`));
await js(`document.getElementById("mg-new").click(); true`); await js(`document.getElementById("mg-scan").click(); window.logosScanned(${Q(qr)}); true`);
await waitFor("New chat's Scan refuses it in plain words", async () => /connecting this phone to your computer/.test(await text("#page-msg")));
await js(`window.MSG.setTab("wallet"); document.getElementById("b-scan").click(); window.logosScanned(${Q(qr)}); true`);
check("Send's Scan refuses it too, and fills nothing", /connecting this phone to your computer/.test(await js(`document.getElementById("m-scan").textContent`)) && (await js(`document.getElementById("to").value`)) === "");

// ---- disconnecting ----
await openRemote(); await waitFor("connected still", () => vis("#rm-unpair")); await click("#rm-unpair");
await waitFor("Disconnect asks first", async () => /Disconnect from Mac mini\?/.test(await text(".sheet"))); await look("disconnect");
await js(`[...document.querySelectorAll(".sheet button")].find(b => b.textContent === "Cancel").click(); true`); await sleep(300); check("Cancel keeps it", await vis("#rm-unpair") && pc.got.at(-1).t !== "unpair");
await click("#rm-unpair"); await js(`[...document.querySelectorAll(".sheet button")].find(b => b.textContent === "Disconnect").click(); true`);
await waitFor("disconnected", () => vis("#rm-scan")); await waitFor("and the computer is told", () => pc.got.at(-1).t === "unpair");
const again = async () => { await scan("#rm-scan", pc.offer()); await click("#rm-yes"); await says("the digits", "#rm-digits", new RegExp("^\\d{3}\\s\\d{3}$")); };
await again(); await sleep(500); await pc.accept(); await until("the accept is read", async () => (await A.call("/api/messages/remote/inbox")).d.frames.length === 0); await sleep(4500);
check("allowed after the digits showed: still not without the tap", await vis("#rm-same") && !await vis("#rm-pc")); await click("#rm-same"); await says("connected again", "#rm-pc", /Connected to/);
await pc.send({ t: "unpair" }); await says("the computer can end it too", "#rm-note", /^Your computer disconnected this phone\.$/);
// with a payment open
await again(); await click("#rm-same"); await says("tapped first", "#rm-code-h", /^Waiting/); await pc.accept(); await says("connected by the accept", "#rm-pc", /Connected to/);
answers.status = null; await ask("alice", "7"); await waitFor("Review (7)", () => vis("#rm-go")); await click("#rm-go"); await waitFor("asked (7)", () => pc.last("send").args.amount === "7"); const s7 = pc.last("send").id;
await pc.res(s7, "running"); await says("on its way", "#rm-st", /Approved/); await pc.send({ t: "unpair" });
await says("disconnected with a payment open: said plainly", "#rm-note", /A payment you asked for may still have gone out\. Check on your computer\./); check("once, not twice", !await vis("#rm-left")); await look("disconnected with a payment open");
// another computer: the payment is no hindrance there, and isn't forgotten
const first = { secret: pc.secret, pub: pc.pub, topic: pc.topic }, listen = () => fetch(`http://127.0.0.1:${w.NODES[1]}/messaging/v1/subscriptions`, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify([pc.topic]) });
pc.secret = crypto.getRandomValues(new Uint8Array(32)); pc.pub = publicKeyOf(pc.secret); pc.topic = inboxTopic(pc.pub); await listen();
await again(); await click("#rm-same"); await pc.accept({ read: false, ask: true }, "Laptop"); await says("another computer", "#rm-pc", /Connected to Laptop/);
await says("says what the first one still has open", "#rm-left2", /You asked Mac mini to send 7 LEZ to alice\. This phone doesn't know how it ended/); check("and can ask this one", await vis("#rm-ask") && !await vis("#rm-sent")); await look("another computer");
await pc.send({ t: "unpair" }); await says("ended there", "#rm-note", /^Your computer disconnected this phone\.$/); check("still said", await vis("#rm-left"));
Object.assign(pc, first); answers.status = (b, c) => c.res(b.id, "done", { value: { tx: "ef".repeat(32) } });
await again(); await click("#rm-same"); await pc.accept(); await says("the first one again: it goes on, to its end", "#rm-st", /Sent/, 30000); check("asked about, never sent again", pc.last("status").args.id === s7 && pc.last("send").id === s7 && !await vis("#rm-left2"));

const kept = readdirSync(A.data).filter(f => /\.(json|log)$/.test(f)).map(f => readFileSync(join(A.data, f), "utf8")).join("\n");
check("the server's files hold no link key, no name and no code", !kept.includes(Buffer.from(pc.link).toString("hex")) && !kept.includes("Mac mini") && !kept.includes("names-pair"));
check("nothing key-like in the page's own storage", !/names-pair|link/.test(await js(`JSON.stringify([Object.keys(localStorage), Object.values(sessionStorage), history.state])`)));
check("no page errors", errors.length === 0, errors);
console.log("remote screen: all checks passed");
pc.stop(); process.exit(0);
