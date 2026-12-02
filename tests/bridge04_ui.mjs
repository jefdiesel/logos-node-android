// "Get LEZ from your Logos node" (app/net04/bridge04.js, app/bridge04.py) in a real browser (headless Chrome over the
// DevTools protocol) at 360 px, with tests/ui_app.py on the official v0.4.1 profile (UI_PROFILE=official-041): the
// card under LEZ, the node's keys to pay from, "Show the plan" ("Planning…" at once, then the notes, what moves, the
// fee cap and the account credited; nothing sent), Deposit ("Depositing…" at once, then "Sent to your node"), the
// request the node got (`names bridge`'s), the deposit listed "On its way" until LEZ shows it, then "Arrived".
//
//   CHROME=<path to chrome> node tests/bridge04_ui.mjs
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 8171 + Number(process.env.PORT_SHIFT || 0), BASE = `http://127.0.0.1:${PORT}`, PIN = "246813";
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));
const procs = [];
let prof = "";
const stop = () => { for (const p of procs) { try { p.kill(p === app ? "SIGTERM" : "SIGKILL"); } catch {} } if (prof) { try { rmSync(prof, { recursive: true, force: true }); } catch {} } };
process.on("uncaughtException", e => { console.error(e); stop(); process.exit(1); });
const check = (name, ok, detail) => { console.log((ok ? "ok   " : "FAIL ") + name + (!ok && detail !== undefined ? " - " + JSON.stringify(detail).slice(0, 2500) : "")); if (!ok) { stop(); process.exit(1); } };

const app = spawn("python3", [join(here, "ui_app.py"), String(PORT)], { stdio: ["ignore", "pipe", "inherit"], env: { ...process.env, UI_PROFILE: "official-041", BRIDGE04_FOLLOW_SECONDS: "0" } });
procs.push(app);
const NET = await new Promise((ok) => app.stdout.on("data", (d) => { const m = /net04 (\d+)/.exec(String(d)); if (m) ok(Number(m[1])); }));
const post = async (path, body, session) => (await fetch(BASE + path, { method: "POST", headers: { "Content-Type": "application/json", Origin: BASE, ...(session ? { "X-Session": session } : {}) }, body: JSON.stringify(body) })).json();
const session = (await post("/api/wallet/setup", { pin: PIN })).session;

const cport = 9403 + Number(process.env.PORT_SHIFT || 0); prof = mkdtempSync(join(tmpdir(), "chrome-"));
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
await cdp("Emulation.setDeviceMetricsOverride", { width: 360, height: 780, deviceScaleFactor: 2, mobile: true });
const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + JSON.stringify(r.result.exceptionDetails)); return r.result.result.value; };
const text = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).innerText || ""`);
const waitFor = async (name, expr, ms = 15000) => { const end = Date.now() + ms; let v; while (Date.now() < end) { try { v = await js(expr); } catch { v = false; } if (v) return check(name, true); await sleep(120); }
  check(name, false, { errors, card: (await text("#b4-card")).slice(0, 800), m: await text("#b4-m"), box: await js(`!!document.getElementById("s4-box") && document.getElementById("s4-box").hidden`) }); };
const val = (sel, v) => js(`(() => { const i = document.querySelector(${JSON.stringify(sel)}); i.value = ${JSON.stringify(v)}; i.dispatchEvent(new Event("input")); return true; })()`);
const pressNow = (sel, msg) => js(`(() => { document.querySelector(${JSON.stringify(sel)}).click(); return document.querySelector(${JSON.stringify(msg)}).textContent; })()`);
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.LogosAndroid = { scanQr() {}, openNode() {}, unlockWithFingerprint() {}, setTheme() {}, secureScreen() {}, clearClipboard() {} };" });

await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`);
await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("unlocked", `!document.getElementById("v-open").hidden`);
await js(`document.getElementById("tok-lez04").click(); true`);
await waitFor("the card 'Get LEZ from your Logos node' under LEZ", `document.getElementById("b4-card") && document.getElementById("b4-card").offsetParent !== null`, 30000);
check("it names this phone's LEZ account", /Public\/C23hoo…/.test(await text("#b4-to")), await text("#b4-to"));
await waitFor("the node's keys to pay from, the one holding the most first", `document.getElementById("b4-from").value === "a1".repeat(32)`);

check("an amount of 0: said at once, nothing asked", (await pressNow("#b4-plan-go", "#b4-m")).startsWith("Enter an amount above 0"));
await val("#b4-amt", "1,000,000");
check("Show the plan: 'Planning…' at once", (await pressNow("#b4-plan-go", "#b4-m")).startsWith("Planning…"));
await waitFor("the plan: one 30,000,000 note for the 1,000,000 asked", `/Deposits 30,000,000 \\(1 note\\) for the 1,000,000 asked/.test(document.getElementById("b4-plan").innerText)`);
const plan = await text("#b4-plan");
check("the plan says the fee cap, the key, and the account credited", /at most 100,000/.test(plan) && /a1a1a1…a1a1/.test(plan) && /Public\/C23hoo/.test(plan) && /LEZ 0\.4\.1/.test(plan), plan);
check("nothing was sent for a plan", (await (await fetch(`${BASE}/api/wallet/bridge04`, { headers: { "X-Session": session } })).json()).items.length === 0);
await val("#b4-amt", "2,000,000");
check("changing the amount drops the plan", await js(`document.getElementById("b4-plan").hidden && document.getElementById("b4-confirm").hidden`));
await val("#b4-amt", "1,000,000");
await js(`document.getElementById("b4-plan-go").click(); true`);
await waitFor("the plan again", `!document.getElementById("b4-confirm").hidden`);
check("Deposit: 'Depositing…' at once, the buttons off", (await pressNow("#b4-go", "#b4-m")).startsWith("Depositing…") && await js(`document.getElementById("b4-go").disabled`));
await waitFor("then: 'Sent to your node'", `/Sent to your node/.test(document.getElementById("b4-m").textContent)`);
await waitFor("listed: on its way", `/30,000,000 from your Logos node/.test(document.getElementById("b4-list").innerText) && /On its way/.test(document.getElementById("b4-list").innerText)`);
const v = await (await fetch(`${BASE}/api/wallet/bridge04`, { headers: { "X-Session": session } })).json();
check("the server keeps it as sent, to the phone's account", v.items[0].state === "sent" && v.items[0].to === "C23hoo3Y1qZi3NQkjZzv2NgyhT9DNsyYhKzFQ4PxhnVY" && v.items[0].total === "30000000", v.items[0]);
await fetch(`http://127.0.0.1:${NET}/ctl/bridge04/arrive`, { method: "POST", body: JSON.stringify({ amount: 30000000 }), headers: { "Content-Type": "application/json" } });
await waitFor("LEZ shows it: 'Arrived in your LEZ account'", `/Arrived in your LEZ account/.test(document.getElementById("b4-list").innerText)`, 30000);
check("44 px buttons, nothing past the screen", await js(`[...document.querySelectorAll("#b4-card button")].filter(e => e.offsetParent).every(e => e.getBoundingClientRect().height >= 44) && document.documentElement.scrollWidth <= innerWidth`));
check("no script errors", errors.length === 0, errors);
console.log("all checks passed");
stop();
process.exit(0);
