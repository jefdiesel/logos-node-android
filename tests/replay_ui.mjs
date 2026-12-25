// While the node is starting or re-checking its saved blocks (after every start; 10 minutes and more on a slow phone,
// and its API takes requests and answers nothing meanwhile), the app keeps working from what it knows. In a real
// browser (headless Chrome over the DevTools protocol), at phone width:
//
//  1. The app of tests/ui_app.py started with its node replaying (a cold start), the Logos balance read earlier:
//     the Wallet shows it at once, marked "Last known · node catching up (re-checking 45,102 saved blocks)"; LEZ shows
//     its balance from the LEZ network; Receive shows the address and its QR code; Send's button says "Opens when the
//     node has caught up" and a press says so at once and sends nothing; Settings > Node says what the node is doing,
//     not "-"; the NFTs screen opens. Then the node comes online (fresh balance, Send is "Review" again), and restarts:
//     the Node screen shows the height it had when it last answered.
//  2. Messages while the node replays: two apps on the fake messaging network of tests/chat_world.mjs; the browser's
//     app has its node replaying; a chat goes both ways.
//
//   CHROME=<path to chrome> SHOTS=<folder, optional> PORT_SHIFT=<n, optional> node tests/replay_ui.mjs
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PS = Number(process.env.PORT_SHIFT || 0);
const PIN = "246813", KEY = "a1".repeat(32);           // the wallet's account (tests/ui_app.py)
const LAST = "Last known · node catching up (re-checking 45,102 saved blocks)";
const SEND_WAIT = "Opens when the node has caught up";
const SEND_WAIT_SAYS = "Sending opens when the blockchain node on this phone has caught up. Nothing was sent.";
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));
const procs = [], profs = [];
const stop = () => {
  for (const p of procs) { try { p.kill(p.spawnargs && /ui_app\.py|server\.py/.test(p.spawnargs.join(" ")) ? "SIGTERM" : "SIGKILL"); } catch {} }
  for (const d of profs) { try { rmSync(d, { recursive: true, force: true }); } catch {} }
};
process.on("uncaughtException", e => { console.error(e); stop(); process.exit(1); });
process.on("exit", stop);                           // (also when a check of chat_world.mjs ends the run)
const check = (name, ok, detail) => { console.log((ok ? "ok   " : "FAIL ") + name + (!ok && detail !== undefined ? " - " + JSON.stringify(detail).slice(0, 600) : "")); if (!ok) { stop(); process.exit(1); } };
const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
let shotN = 0;

/** A headless Chrome on DevTools port `cport`, its page at phone width; the page's fetches are listed in window.__req. */
async function browser(cport) {
  const prof = mkdtempSync(join(tmpdir(), "chrome-")); profs.push(prof);
  // never drive a browser this test didn't start: a DevTools port that already answers may be an adb forward to a phone
  if (await fetch(`http://127.0.0.1:${cport}/json/version`).then(() => true, () => false)) { console.error(`port ${cport} already has a DevTools endpoint (an adb forward?); set PORT_SHIFT or free it`); stop(); process.exit(1); }
  const chrome = spawn(CHROME, ["--headless=new", `--remote-debugging-port=${cport}`, `--user-data-dir=${prof}`, "--no-first-run",
    "--no-default-browser-check", "--disable-gpu", ...(process.env.CI ? ["--no-sandbox"] : []), "about:blank"], { stdio: "ignore" });
  procs.push(chrome);
  let target;
  for (let i = 0; i < 600 && !target; i++) { try { target = (await (await fetch(`http://127.0.0.1:${cport}/json/list`)).json()).find(t => t.type === "page"); } catch {} if (!target) await sleep(100); }
  check("Chrome starts", !!target);
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((ok) => ws.addEventListener("open", ok));
  let seq = 0; const waiting = new Map(), errors = [];
  ws.addEventListener("message", (e) => {
    const m = JSON.parse(e.data);
    if (m.id && waiting.has(m.id)) { waiting.get(m.id)(m); waiting.delete(m.id); }
    if (m.method === "Runtime.exceptionThrown") errors.push(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text);
  });
  const cdp = (method, params = {}) => new Promise((ok) => { const id = ++seq; waiting.set(id, ok); ws.send(JSON.stringify({ id, method, params })); });
  await cdp("Runtime.enable"); await cdp("Page.enable");
  await cdp("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
  await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.LogosAndroid = { scanQr() {}, openNode() {}, unlockWithFingerprint() {}, setTheme() {} };" });
  await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__req = []; const __f = window.fetch; window.fetch = (u, o) => { window.__req.push(((o && o.method) || 'GET') + ' ' + String(u)); return __f(u, o); };" });
  const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr.slice(0, 200) + ": " + JSON.stringify(r.result.exceptionDetails).slice(0, 300)); return r.result.result.value; };
  const b = { cdp, js, errors };
  b.click = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); if (!e) throw new Error("no ${sel}"); e.click(); return true; })()`);
  b.text = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).innerText || ""`);
  b.waitFor = async (name, expr, ms = 15000) => { const end = Date.now() + ms; let v; while (Date.now() < end) { try { v = await js(expr); } catch { v = false; } if (v) return check(name, true); await sleep(150); } check(name, false, { errors, page: (await b.text("body")).slice(0, 900) }); };
  b.shot = async (name) => { if (!SHOTS) return; const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `replay-${String(++shotN).padStart(2, "0")}-${name}.png`), Buffer.from(r.result.data, "base64")); };
  b.open = async (base, session) => {      // the page, unlocked with `session`
    await cdp("Page.navigate", { url: base + "/" });
    await b.waitFor("the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
    await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`);
    await cdp("Page.navigate", { url: base + "/" });
    await b.waitFor("unlocked", `!document.getElementById("v-open").hidden`);
  };
  return b;
}
const rowLine = (b) => b.js(`(document.querySelector("#tok-logos .tok-when") || {}).textContent || ""`);
const visible = (sel) => `(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.offsetParent !== null; })()`;

// ================= 1. the wallet, cold start with the node replaying =================
{
  const PORT = 8181 + PS, BASE = `http://127.0.0.1:${PORT}`;
  const app = spawn("python3", [join(here, "ui_app.py"), String(PORT)], { stdio: ["ignore", "pipe", "inherit"], env: { ...process.env, UI_NODE: "replaying" } });
  procs.push(app);
  const NET = await new Promise((ok) => app.stdout.on("data", (d) => { const m = /net04 (\d+)/.exec(String(d)); if (m) ok(Number(m[1])); }));
  const ctl = (path) => fetch(`http://127.0.0.1:${NET}/ctl/${path}`, { method: "POST", body: "{}", headers: { "Content-Type": "application/json" } });
  const post = async (path, body, session) => (await fetch(BASE + path, { method: "POST", headers: { "Content-Type": "application/json", Origin: BASE, ...(session ? { "X-Session": session } : {}) }, body: JSON.stringify(body) })).json();
  const session = (await post("/api/wallet/setup", { pin: PIN })).session;
  // the balance as the page read it before this start (kept in the app's own data folder)
  const kept = await post("/api/wallet/last-balances", { token: "logos", amount: "30,400,000" }, session);
  check("an earlier read's Logos balance is kept", kept.logos?.amount === "30,400,000", kept);

  const b = await browser(9383 + PS);
  const t0 = Date.now();
  await b.open(BASE, session);
  await b.waitFor("the Logos row shows the last balance read at once", `document.getElementById("bal-total").textContent.trim() === "30,400,000"`, 4000);
  check(`... within 4 s of opening, though the node answers nothing (${Date.now() - t0} ms)`, Date.now() - t0 < 4000);
  await b.waitFor(`marked with one quiet line: "${LAST}"`, `document.querySelector("#tok-logos .tok-when").textContent === ${JSON.stringify(LAST)}`, 20000);
  check("the row reads the same to TalkBack", (await b.js(`document.getElementById("tok-logos").getAttribute("aria-label")`)) === "Logos, balance 30,400,000, " + LAST);
  await b.waitFor("LEZ shows its balance (from the LEZ network, not this node)", `!!document.getElementById("tok-lez04") && document.querySelector("#tok-lez04 .tok-amt").textContent.trim() === "23,786,858"`);
  const note = await b.text("#m-sync");
  check("the note under the rows says it takes a while, and what works", /10 minutes or more/.test(note) && /Everything else works meanwhile/.test(note) && !/under a minute/.test(note), note);
  check("the header's node icon: catching up", (await b.js(`document.getElementById("pill").textContent`)) === "catching up");
  await b.shot("wallet-cached");

  // Receive: the address and its QR code, from the key file (no node needed)
  await b.click("#t-recv");
  await b.waitFor("Receive: the account's address", `document.getElementById("accts").innerText.includes(${JSON.stringify(KEY)})`, 8000);
  await b.waitFor("Receive: its QR code", `!!document.querySelector("#recv-qr .qr svg") && document.querySelector("#recv-qr .qr").dataset.text === ${JSON.stringify(KEY)}`, 8000);
  await b.shot("receive");

  // Send: the button says when it opens; a press says it at once and sends nothing
  await b.click("#t-send");
  await b.waitFor(`Send's button: "${SEND_WAIT}", marked unavailable`, `(() => { const x = document.getElementById("b-review"); return x.textContent === ${JSON.stringify(SEND_WAIT)} && x.getAttribute("aria-disabled") === "true" && x.offsetParent !== null; })()`);
  await b.js(`document.getElementById("to").value = ${JSON.stringify("cd".repeat(32))}; document.getElementById("amount").value = "4321"; true`);
  const said = await b.js(`(() => { document.getElementById("b-review").click(); return document.getElementById("m-send").textContent; })()`);
  check("a press says it at once (never a silent press)", said === SEND_WAIT_SAYS, said);
  await sleep(800);
  check("nothing was sent, no review", !(await b.js(`window.__req.some(r => /\\/api\\/wallet\\/send/.test(r))`)) && (await b.js(`document.getElementById("v-review").hidden`)));
  await b.js(`document.getElementById("m-send").scrollIntoView({ block: "end" }); true`);
  await b.shot("send-waiting");

  // Settings > Node: what it is doing, not "-" everywhere
  await b.click("#node-ic");
  await b.waitFor("Settings > Node opens", visible("#s-nodec"));
  await b.waitFor("its state: catching up, re-checking the saved blocks, with the count", `document.getElementById("state").textContent === "Catching up: re-checking saved blocks (45,102)"`);
  const nodeCard = { line: await b.text("#nodeline"), peers: await b.text("#peers"), rate: await b.text("#rate") };
  check("no height known yet: no lone '-' for it", await b.js(`document.getElementById("height").offsetParent === null`));
  check("the other fields say 'Not yet', the line what it does", nodeCard.peers === "Not yet" && nodeCard.rate === "Not yet" && /re-checking 45,102 saved blocks/.test(nodeCard.line) && /10 minutes or more/.test(nodeCard.line), nodeCard);
  await b.shot("node-replaying");
  await b.click("#b-settings-back");

  // the NFTs screen opens (the LEZ network, not this node)
  await b.click("#nav-wallet"); await b.click("#wv-nft");   // (NFTs: in the Wallet)
  await b.waitFor("NFTs open", `document.getElementById("page-nft").offsetParent !== null && /No NFTs/.test(document.getElementById("n4-grid").innerText)`);
  await b.click("#nav-wallet");
  check("no page errors", b.errors.length === 0, b.errors);

  // ---- the node comes online: a fresh balance, Send is Review again ----
  await ctl("node/online");
  await b.waitFor("online: the balance is read fresh, the line goes", `document.getElementById("bal-total").textContent.trim() === "30,400,000" && document.querySelector("#tok-logos .tok-when").hidden`, 30000);
  await b.click("#t-send");
  await b.waitFor("Send's button is Review again", `(() => { const x = document.getElementById("b-review"); return x.textContent === "Review" && x.getAttribute("aria-disabled") === "false"; })()`);
  check("the waiting words are gone", (await b.text("#m-send")) === "");
  await b.shot("online");

  // ---- the node restarts: the Node screen shows the height it had when it last answered ----
  await ctl("node/replaying");
  await b.waitFor("replaying again: the row is marked again", `document.querySelector("#tok-logos .tok-when").textContent === ${JSON.stringify(LAST)}`, 30000);
  await b.click("#node-ic");
  await b.waitFor("the last known height (the stand-in node was at block 500)", `document.getElementById("height").textContent === "500" && /^blocks when it last answered/.test(document.getElementById("nodeline").textContent)`);
  await b.shot("node-last-height");
  check("no page errors", b.errors.length === 0, b.errors);
  await ctl("node/online");      // (the stand-in's process goes)
  app.kill("SIGTERM");
}

// ================= 1b. "Get LEZ from your Logos node" (the official v0.4.1 profile) while the node replays =================
{
  const PORT = 8183 + PS, BASE = `http://127.0.0.1:${PORT}`;
  const app = spawn("python3", [join(here, "ui_app.py"), String(PORT)], { stdio: ["ignore", "pipe", "inherit"],
    env: { ...process.env, UI_NODE: "replaying", UI_PROFILE: "official-041", BRIDGE04_FOLLOW_SECONDS: "0" } });
  procs.push(app);
  const NET = await new Promise((ok) => app.stdout.on("data", (d) => { const m = /net04 (\d+)/.exec(String(d)); if (m) ok(Number(m[1])); }));
  const session = (await (await fetch(BASE + "/api/wallet/setup", { method: "POST", headers: { "Content-Type": "application/json", Origin: BASE }, body: JSON.stringify({ pin: PIN }) })).json()).session;
  const b = await browser(9387 + PS);
  await b.open(BASE, session);
  await b.js(`document.getElementById("tok-lez04").click(); true`);
  await b.waitFor("the bridge card shows under LEZ, its keys listed though the node answers nothing", `document.getElementById("b4-card") && document.getElementById("b4-card").offsetParent !== null && document.getElementById("b4-from").options.length > 0`, 30000);
  await b.waitFor(`"Show the plan" says "${SEND_WAIT}"`, `(() => { const x = document.getElementById("b4-plan-go"); return x.textContent === ${JSON.stringify(SEND_WAIT)} && x.getAttribute("aria-disabled") === "true"; })()`, 15000);
  await b.js(`document.getElementById("b4-amt").value = "1000"; true`);
  const said = await b.js(`(() => { document.getElementById("b4-plan-go").click(); return document.getElementById("b4-m").textContent; })()`);
  check("a press says it at once, nothing asked of the node", /opens when the node on this phone has caught up\. Nothing was sent\.$/.test(said) && !(await b.js(`window.__req.some(r => /bridge04\\/(plan|deposit)/.test(r))`)), said);
  await b.js(`document.getElementById("b4-card").scrollIntoView({ block: "center" }); true`);
  await b.shot("bridge-waiting");
  await fetch(`http://127.0.0.1:${NET}/ctl/node/online`, { method: "POST", body: "{}", headers: { "Content-Type": "application/json" } });
  await b.waitFor("online: 'Show the plan' again", `document.getElementById("b4-plan-go").textContent === "Show the plan" && document.getElementById("b4-plan-go").getAttribute("aria-disabled") === "false"`, 30000);
  check("no page errors", b.errors.length === 0, b.errors);
  app.kill("SIGTERM");
}

// ================= 2. Messages while the node replays =================
{
  const { world, app, person, chatOf, until, stopAll } = await import("./chat_world.mjs");
  procs.push({ kill: stopAll });                    // (the messaging network and its apps)
  const w = await world(18670 + PS, 2);
  const NODE_PORT = 18696 + PS;
  procs.push(spawn("python3", [join(here, "fake_node_api.py"), String(NODE_PORT), "replaying"], { stdio: "ignore" }));
  const A = await app(w, 8181 + PS, w.NODES[0], { NODE_API: `http://127.0.0.1:${NODE_PORT}` }), B = await app(w, 8182 + PS, w.NODES[1]);
  // the browser's app (alice): its node started and is re-checking its saved blocks (its log says how many)
  mkdirSync(join(A.data, "logs")); mkdirSync(join(A.data, "state", "db"), { recursive: true });
  writeFileSync(join(A.data, "node-wanted.txt"), "on");
  writeFileSync(join(A.data, "logs", "node.log"), "INFO logos_blockchain::chain::service: found 45102 stored blocks to replay during chain recovery\n");
  procs.push(spawn("/bin/sleep", ["100000"], { argv0: "logos-blockchain-node-standin", stdio: "ignore" }));   // what pgrep finds
  await person(w, A, "alice", "111222"); await person(w, B, "bob", "222333");
  await A.call("/api/wallet/last-balances", { token: "logos", amount: "12,500" });

  const bob = await chatOf(w, B);
  await bob.startDirect("alice");          // (bob has a chat with alice: her message isn't a request)
  const b = await browser(9393 + PS);
  await b.open(A.base, A.session);
  await b.waitFor("the wallet: the last balance, marked", `document.getElementById("bal-total").textContent.trim() === "12,500" && document.querySelector("#tok-logos .tok-when").textContent === ${JSON.stringify(LAST)}`, 20000);
  await b.waitFor("Messages has loaded", `!!window.MSG && !!document.getElementById("nav-msg")`);
  await b.click("#nav-msg");
  await b.waitFor("Messages opens", `!document.getElementById("mg-home").hidden`);
  // a new chat with bob, by his name (read on the LEZ network), and a message to him
  await b.click("#mg-new");
  await b.js(`document.getElementById("mg-to").value = "bob"; document.getElementById("mg-find").requestSubmit(); true`);
  await b.waitFor("bob is found", `[...document.querySelectorAll("#mg-found button")].some(x => x.textContent === "Start chat")`);
  await b.js(`[...document.querySelectorAll("#mg-found button")].find(x => x.textContent === "Start chat").click(); true`);
  await b.waitFor("the chat opens", `!!document.querySelector(".ov .cmp")`);
  await b.js(`(() => { const t = document.querySelector(".cmp textarea"); t.value = "Sent while my node catches up"; t.dispatchEvent(new Event("input")); document.querySelector(".cmp .go").click(); return true; })()`);
  await b.waitFor("the message is sent (its tick)", `!!document.querySelector(".cv-in [aria-label=Sent]")`, 20000);
  await bob.lookup("alice", true);
  await until("bob gets it", async () => { await bob.sync(); return bob.messages("d:alice").some(m => m.dir === "in" && m.text.includes("catches up")); }, 20000);
  check("bob got alice's message", true);
  await bob.send("d:alice", "And this one reached you too.");
  await b.waitFor("bob's reply shows in alice's chat", `document.querySelector(".cv-in").innerText.includes("reached you too")`, 20000);
  await b.shot("chat-while-replaying");
  check("the node is still replaying all along", (await (await fetch(A.base + "/api/status")).json()).waiting.replay === 45102);
  check("no page errors", b.errors.length === 0, b.errors);
}
stop();
console.log("all checks passed" + (SHOTS ? " (screenshots in " + SHOTS + ")" : ""));
process.exit(0);
