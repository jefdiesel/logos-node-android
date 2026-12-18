// WCAG AA text contrast on the app's screens (tests/contrast_check.mjs), in light and dark, in a real browser at phone
// width with the stand-ins of tests/ui_app.py: the lock screen, the Wallet (Logos: Activity, Send, Receive; LEZ and its
// Receive), Settings, NFTs and Messages. Jef 2026-11-28: "WCAG AA contrast in light and dark"; the LNS browser's own
// screen and dialogs are native and checked by BrowserPaletteTest.
//
//   CHROME=<path to chrome> SHOTS=<folder, optional> node tests/contrast_ui.mjs
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { aaContrast } from "./contrast_check.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 8171 + Number(process.env.PORT_SHIFT || 0), BASE = `http://127.0.0.1:${PORT}`, PIN = "246813";
const OWN = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin";        // the phone's LEZ 0.4 account (tests/ui_app.py)
const BASECAMP = "CCVd76Tk3WvFb63Wbuu4exMeLRTbSuMWHqxuvysapKnk";   // the account recorded in tests/fixtures/net04
const LATE = "US517G5965aydkZ46HS38QLi7UQiSojurfbQfKCELFx";       // an id watched while the page locks
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));
const procs = [];
let prof = "";
const stop = () => { for (const p of procs) { try { p.kill(p === app ? "SIGTERM" : "SIGKILL"); } catch {} } if (prof) { try { rmSync(prof, { recursive: true, force: true }); } catch {} } };
process.on("uncaughtException", e => { console.error(e); stop(); process.exit(1); });     // Chrome and its profile go too
const check = (name, ok, detail) => { console.log((ok ? "ok   " : "FAIL ") + name + (!ok && detail !== undefined ? " - " + JSON.stringify(detail).slice(0, 400) : "")); if (!ok) { stop(); process.exit(1); } };

const app = spawn("python3", [join(here, "ui_app.py"), String(PORT)], { stdio: ["ignore", "pipe", "inherit"] });
procs.push(app);
const NET = await new Promise((ok) => app.stdout.on("data", (d) => { const m = /net04 (\d+)/.exec(String(d)); if (m) ok(Number(m[1])); }));
const net04 = (mode) => fetch(`http://127.0.0.1:${NET}/ctl/net04/${mode}`, { method: "POST", body: "{}", headers: { "Content-Type": "application/json" } });
const post = async (path, body, session) => (await fetch(BASE + path, { method: "POST", headers: { "Content-Type": "application/json", Origin: BASE, ...(session ? { "X-Session": session } : {}) }, body: JSON.stringify(body) })).json();
const session = (await post("/api/wallet/setup", { pin: PIN })).session;

const cport = 9373 + Number(process.env.PORT_SHIFT || 0); prof = mkdtempSync(join(tmpdir(), "chrome-"));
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
const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + JSON.stringify(r.result.exceptionDetails)); return r.result.result.value; };
const click = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); if (!e) throw new Error("no ${sel}"); e.click(); return true; })()`);
const text = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).innerText || ""`);
const words = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).textContent || ""`);
const shown = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.offsetParent !== null; })()`);
const waitFor = async (name, expr, ms = 15000) => { const end = Date.now() + ms; let v; while (Date.now() < end) { try { v = await js(expr); } catch { v = false; } if (v) return check(name, true); await sleep(150); } check(name, false, { errors, page: (await text("#v-open")).slice(0, 500) }); };
const val = (sel, v) => js(`(() => { const i = document.querySelector(${JSON.stringify(sel)}); i.value = ${JSON.stringify(v)}; i.dispatchEvent(new Event("input")); return true; })()`);

await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.LogosAndroid = { scanQr() {}, openNode() {}, openBrowser() {}, unlockWithFingerprint() {}, setTheme() {} };" });
const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
let shotN = 0;
const scheme = (s) => cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: s }] });
const screen = async (name) => { await sleep(300); await aaContrast(js, check, name);
  if (SHOTS) { const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `contrast-${String(++shotN).padStart(2, "0")}-${name.replace(/[^a-z0-9]+/gi, "-")}.png`), Buffer.from(r.result.data, "base64")); } };

for (const s of ["light", "dark"]) {
  await scheme(s);
  await js(`try { sessionStorage.clear(); } catch (e) {} true`);
  await cdp("Page.navigate", { url: BASE + "/" });
  await waitFor(s + ": the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
  await screen(s + ": the lock screen");
  await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); sessionStorage.removeItem("token-picked"); true`);
  await cdp("Page.navigate", { url: BASE + "/" });
  await waitFor(s + ": unlocked", `!document.getElementById("v-open").hidden && !!document.getElementById("tok-lez04")`);
  await sleep(1500);
  await screen(s + ": Wallet, Logos, Activity");
  await click("#t-send"); await screen(s + ": Wallet, Logos, Send");
  await click("#t-recv"); await screen(s + ": Wallet, Logos, Receive");
  await click("#tok-lez04"); await sleep(1500); await screen(s + ": Wallet, LEZ");
  await click("#n4-receive"); await screen(s + ": Wallet, LEZ, Receive");
  await click("#tok-logos");
  await js(`openSettings(); true`); await waitFor(s + ": Settings", `!document.getElementById("page-settings").hidden`);
  await screen(s + ": Settings (every section)");
  await js(`closeSettings(); true`);
  await click("#nav-wallet"); await click("#wv-nft"); await sleep(1500); await screen(s + ": NFTs (in the Wallet)");
  await js(`openSettings("wallet"); true`); await waitFor(s + ": Wallet settings", `!document.getElementById("s-whome").hidden`);
  await screen(s + ": Wallet settings"); await js(`closeSettings(); true`);
  await click("#nav-msg"); await sleep(1000); await screen(s + ": Messages");
  await click("#nav-wallet");
}
check("no page errors", errors.length === 0, errors);
console.log("all checks passed" + (SHOTS ? " (screenshots in " + SHOTS + ")" : ""));
stop(); process.exit(0);
