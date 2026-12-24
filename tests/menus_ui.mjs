// The app's menus (Jef 2026-12-09, "the menus are a disaster") in a real browser (headless Chrome over the DevTools
// protocol) at 360 px, with the stand-ins of tests/ui_app.py: the bar (Wallet, Messages, Browser), the Wallet's
// Tokens | NFTs switch (the NFTs screen inside the Wallet), the one main gear (main Settings: Connections, Node,
// Network, Security, Backup & restore, Updates, Appearance, About), Wallet settings with "All settings" at its end,
// Back up one level on screen and through the page's history, the Browser's gear coming back, and a lock bringing
// back Wallet > NFTs (an old saved "nft" tab too) and Wallet settings.
//
//   CHROME=<path to chrome> SHOTS=<folder, optional> PORT_SHIFT=<n, optional> node tests/menus_ui.mjs
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { noGreenOrBlue } from "./hue_check.mjs";
import { aaContrast } from "./contrast_check.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 8193 + Number(process.env.PORT_SHIFT || 0), BASE = `http://127.0.0.1:${PORT}`, PIN = "246813";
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

const cport = 9427 + Number(process.env.PORT_SHIFT || 0); prof = mkdtempSync(join(tmpdir(), "chrome-"));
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
await cdp("Emulation.setDeviceMetricsOverride", { width: 360, height: 780, deviceScaleFactor: 2, mobile: true });
if (process.env.SHOTS) await cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: process.env.DARK ? "dark" : "light" }] });   // (screenshots)
const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + JSON.stringify(r.result.exceptionDetails)); return r.result.result.value; };
const click = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); if (!e) throw new Error("no ${sel}"); e.click(); return true; })()`);
const text = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).innerText || ""`);
const words = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).textContent || ""`);
const shown = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.offsetParent !== null; })()`);
const waitFor = async (name, expr, ms = 15000) => { const end = Date.now() + ms; let v; while (Date.now() < end) { try { v = await js(expr); } catch { v = false; } if (v) return check(name, true); await sleep(150); } check(name, false, { errors, page: (await text("#v-open")).slice(0, 500) }); };
const val = (sel, v) => js(`(() => { const i = document.querySelector(${JSON.stringify(sel)}); i.value = ${JSON.stringify(v)}; i.dispatchEvent(new Event("input")); return true; })()`);

const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
let shotN = 0;
const shot = async (name) => { await noGreenOrBlue(js, check, name); if (!SHOTS) return; const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `menus-${String(++shotN).padStart(2, "0")}-${name}.png`), Buffer.from(r.result.data, "base64")); };
// the Android app's bridge, as stand-ins: what the menus call is counted (Connections, the Browser), the mesh's line read
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__calls = []; window.LogosAndroid = { scanQr() {}, openNode() { __calls.push('node'); }, unlockWithFingerprint() {}, setTheme() {}, " +
  "openBrowser(u) { __calls.push('browser:' + u); }, openConnections() { __calls.push('connections'); }, mobileMode() { return JSON.stringify({ mode: 'on', now: 'Mobile mode is on.', restart: '', pending: false }); }, setMobileMode() {}, restartNode() {}, meshState() { return JSON.stringify({ mode: 'Bridge', paired: 2 }); } };" });
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__req = []; const __f = window.fetch; window.fetch = (u, o) => { window.__req.push(((o && o.method) || 'GET') + ' ' + String(u)); return __f(u, o); };" });


// shown: laid out on the screen (getClientRects: also for the bar, which is position: fixed and so has no offsetParent)
const vis = (sel) => `(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.getClientRects().length > 0 && getComputedStyle(e).visibility !== "hidden"; })()`;
const title = () => text("#h-settings");
const rowsOf = (list) => js(`[...document.querySelectorAll("#${list} > .grow")].filter(b => !b.hidden).map(b => b.id)`);

await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`);
await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("unlocked", `!document.getElementById("v-open").hidden`);

// ---- the bar: Wallet, Messages, Browser (NFTs moved into the Wallet) ----
await waitFor("the bar is there", vis("#nav"));
const navIds = await js(`[...document.querySelectorAll("#nav button")].filter(b => b.getClientRects().length > 0).map(b => b.id + ":" + b.innerText.trim())`);
check("the bar has 3 tabs: Wallet, Messages, Browser", JSON.stringify(navIds) === JSON.stringify(["nav-wallet:Wallet", "nav-msg:Messages", "nav-browser:Browser"]), navIds);
check("no NFTs tab", !(await js(`!!document.getElementById("nav-nft")`)));
check("every tab is 44 px or more", await js(`[...document.querySelectorAll("#nav button")].every(b => b.getBoundingClientRect().height >= 44)`));

// ---- Wallet: Tokens | NFTs ----
await waitFor("the Wallet has a Tokens | NFTs switch, Tokens chosen", `${vis("#wsw")} && document.getElementById("wv-tok").getAttribute("aria-selected") === "true" && document.getElementById("wv-nft").getAttribute("aria-selected") === "false"`);
check("the switch is 44 px tall, left of the page's edge, never wider", await js(`(() => { const r = document.getElementById("wsw").getBoundingClientRect(); return r.height >= 44 && r.right <= innerWidth; })()`));
check("Tokens: the tokens show, the NFTs don't", await js(`${vis("#tokens")} && document.getElementById("page-nft").hidden`));
check("the Wallet settings row is at the end of the Wallet", await js(`${vis("#go-wallet-set")} && document.querySelector("#go-wallet-set b").textContent === "Wallet settings"`));
await shot("wallet-tokens");
await click("#wv-nft");
await waitFor("NFTs: the NFTs screen shows inside the Wallet, the tokens step aside", `${vis("#page-nft")} && !${vis("#tokens")} && document.getElementById("page-nft").closest("#v-open") !== null`);
check("still the Wallet tab, its header and gear", await js(`document.getElementById("nav-wallet").getAttribute("aria-current") === "page" && ${vis("#b-gear")} && document.getElementById("wv-nft").getAttribute("aria-selected") === "true"`));
check("everything the NFTs screen had: the tiles and More (receiving, collections, programs)", await js(`${vis("#n4-grid")} && ${vis("#n4-more")} && window.NFT04.open()`));
check("the Wallet settings row stays under the NFTs", await js(vis("#go-wallet-set")));
await waitFor("the NFTs load (no NFT yet here)", `/^No NFTs/.test(document.getElementById("n4-grid").innerText.trim())`);
await shot("wallet-nfts");
await click("#nav-msg"); await sleep(200);
check("Messages: the Wallet and its NFTs go", await js(`document.getElementById("page-main").hidden && !window.NFT04.open()`));
await click("#nav-wallet");
await waitFor("back on the Wallet: still its NFTs", `${vis("#page-nft")} && window.NFT04.open()`);
await click("#nav-wallet");
await waitFor("Wallet tapped again on the Wallet: its Tokens", `${vis("#tokens")} && !window.NFT04.open()`);
await click("#wv-nft"); await waitFor("NFTs", `window.NFT04.open()`);
await click("#wv-tok");
await waitFor("Tokens again", `${vis("#tokens")} && !window.NFT04.open()`);

// ---- the main gear: main Settings, in the owner's order ----
await click("#b-gear");
await waitFor("the gear opens main Settings", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Settings"`);
const main = await rowsOf("s-groups");
check("main Settings: Connections, Node, Network, Your computer, Security, Backup & restore, Updates, Appearance, About", JSON.stringify(main) === JSON.stringify(["go-conn", "go-node", "go-net", "go-remote", "go-sec", "go-bk", "go-upd", "go-look", "go-about"]), main);
check("no page's own settings in it (Messages, Names, Browser)", await js(`!document.querySelector("#s-groups #go-msg, #s-groups #go-name, #s-groups #go-brw")`));
await waitFor("Connections says the mesh's mode and its paired devices", `document.querySelector("#go-conn small").textContent === "Bridge · 2 paired devices"`);
check("rows are left-aligned, 44 px or more, with an icon and a chevron", await js(`[...document.querySelectorAll("#s-groups > .grow:not([hidden])")].every(b => b.getBoundingClientRect().height >= 44 && getComputedStyle(b).textAlign === "left" && b.querySelector(".gi svg") && b.querySelector(".gc svg"))`));
await shot("settings-main");
const opened = await js(`(() => { document.getElementById("go-conn").click(); return document.querySelector("#go-conn small").textContent; })()`);
check("Connections: the tap shows at once ('Opening…') and opens the app's Connections screen", opened === "Opening…" && (await js(`window.__calls.includes("connections")`)), opened);
check("main Settings stays where it was (Connections is the app's own screen)", (await title()) === "Settings");
// (Jef 2026-12-09) Settings > Node: the app's native Node screen at once, no summary page first
const nodeOpened = await js(`(() => { document.getElementById("go-node").click(); return document.querySelector("#go-node small").textContent; })()`);
check("Node: the tap shows at once ('Opening…') and opens the app's Node screen", nodeOpened === "Opening…" && (await js(`window.__calls.includes("node")`)), nodeOpened);
check("main Settings stays where it was (Node is the app's own screen)", (await title()) === "Settings" && !(await js(`${vis("#s-nodec")}`)));
await click("#go-sec");
await waitFor("Security opens", `document.getElementById("h-settings").textContent === "Security" && ${vis("#s-sec")}`);
await click("#b-settings-back");
await waitFor("Back: up to main Settings", `document.getElementById("h-settings").textContent === "Settings" && ${vis("#s-groups")}`);
await click("#b-settings-back");
await waitFor("Back again: the Wallet", `document.getElementById("page-settings").hidden && ${vis("#page-main")} && ${vis("#nav")}`);

// ---- Wallet settings: its own page, "All settings" at its end ----
await click("#go-wallet-set");
await waitFor("Wallet settings opens", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Wallet settings"`);
const wrows = await rowsOf("s-wgroups");
check("Wallet settings: the Wallet's own rows (Hide balances; Names when the signer is here)", wrows.includes("go-bal") && !wrows.includes("go-sec"), wrows);
check("it ends with 'All settings'", await js(`document.getElementById("s-whome").lastElementChild.id === "st-all-wallet" && ${vis("#go-all-wallet")} && document.querySelector("#go-all-wallet b").textContent === "All settings"`));
check("Hide balances is a switch, off", await js(`document.getElementById("go-bal").getAttribute("role") === "switch" && document.getElementById("go-bal").getAttribute("aria-checked") === "false"`));
await shot("settings-wallet");
await click("#go-bal");
await waitFor("Hide balances: on at once, the Wallet's eye with it", `document.getElementById("go-bal").getAttribute("aria-checked") === "true" && document.getElementById("b-eye").getAttribute("aria-pressed") === "true" && /dots/.test(document.querySelector("#go-bal small").textContent)`);
await click("#go-bal");
await waitFor("and off again", `document.getElementById("go-bal").getAttribute("aria-checked") === "false" && document.getElementById("b-eye").getAttribute("aria-pressed") === "false"`);
await click("#go-all-wallet");
await waitFor("All settings: main Settings", `document.getElementById("h-settings").textContent === "Settings" && ${vis("#s-groups")} && !${vis("#s-wgroups")}`);
await click("#b-settings-back");
await waitFor("Back: up to Wallet settings, where it came from", `document.getElementById("h-settings").textContent === "Wallet settings" && ${vis("#s-wgroups")}`);
await click("#go-all-wallet");
await waitFor("All settings again", `document.getElementById("h-settings").textContent === "Settings"`);
await js(`history.back(); true`);
await waitFor("the phone's Back (the page's history) goes the same way: Wallet settings", `document.getElementById("h-settings").textContent === "Wallet settings"`);
await js(`history.back(); true`);
await waitFor("and then out, to the Wallet", `document.getElementById("page-settings").hidden && ${vis("#page-main")}`);

// ---- Messages: the same gear top right (main Settings) ----
await click("#nav-msg");
await sleep(500);
const mgGear = await js(`${vis("#mg-me")}`);
if (mgGear) {
  await click("#mg-me");
  await waitFor("Messages' gear: main Settings", `document.getElementById("h-settings").textContent === "Settings" && ${vis("#s-groups")}`);
  await click("#b-settings-back");
  await waitFor("Back: Messages", `document.getElementById("page-settings").hidden && ${vis("#page-msg")}`);
} else console.log("note Messages isn't on in this stand-in: its gear and Messages settings are checked in chat_ui.mjs");
await click("#nav-wallet");

// ---- the Browser's gear came back (Android app): main Settings; Back opens the Browser again at its site ----
await js(`window.logosOpenSettings({ browser: "lns://alice/docs" }); true`);
await waitFor("the Browser's gear: main Settings", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Settings"`);
await click("#b-settings-back");
await waitFor("Back: the Browser again, at the site it showed", `document.getElementById("page-settings").hidden && window.__calls.includes("browser:lns://alice/docs")`);
await click("#nav-browser");
check("the Browser tab opens the Browser", await js(`window.__calls.filter(c => c === "browser:").length === 1`));

// ---- the node icon still opens Settings > Node here (the node's state), Back straight out ----
await click("#node-ic");
await waitFor("the node icon: Settings > Node", `document.getElementById("h-settings").textContent === "Node" && ${vis("#s-nodec")}`);
await click("#b-settings-back");
await waitFor("Back: the Wallet", `document.getElementById("page-settings").hidden && ${vis("#page-main")}`);

// ---- Settings > Node > the app's Node screen > its "Mobile mode": back here at Settings > Node, on top of the list ----
const browserCalls = () => js(`window.__calls.filter(c => c.startsWith("browser:")).length`);
for (const fromBrowser of [false, true]) {
  const how = fromBrowser ? " (Settings from the Browser's gear)" : "";
  if (fromBrowser) await js(`window.logosOpenSettings({ browser: "lns://alice/docs" }); true`); else await click("#b-gear");
  await waitFor("main Settings" + how, `document.getElementById("h-settings").textContent === "Settings" && ${vis("#s-groups")}`);
  const nb = await browserCalls();
  await click("#go-node");
  await js(`window.logosOpenSettings({ section: "s-nodec" }); true`);
  await waitFor("Mobile mode: Settings > Node, with Mobile mode" + how, `document.getElementById("h-settings").textContent === "Node" && ${vis("#s-nodec")} && ${vis("#mm-sel")}`);
  check("Mobile mode has the cursor" + how, await js(`document.activeElement && document.activeElement.id === "mm-sel"`));
  check("the Browser isn't opened on the way" + how, (await browserCalls()) === nb);
  await js(`history.back(); true`);
  await waitFor("the phone's Back: up to main Settings" + how, `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Settings" && ${vis("#s-groups")}`);
  await js(`history.back(); true`);
  if (fromBrowser) await waitFor("Back again: the Browser, at its site", `document.getElementById("page-settings").hidden && window.__calls.filter(c => c.startsWith("browser:")).length === ${nb + 1}`);
  else await waitFor("Back again: the Wallet, no dead press", `document.getElementById("page-settings").hidden && ${vis("#page-main")}`);
  check("no Settings entry left in the page's history" + how, await js(`!(history.state && history.state.st)`));
}

// ---- a lock: Wallet > NFTs comes back after the unlock (saved as tab "nft", as older versions saved their NFTs tab),
// and Wallet settings; an old saved "brw" opens main Settings ----
const unlockByPin = async (name) => {
  await waitFor("the keypad", `!document.getElementById("lk-pad").hidden || !document.getElementById("b-enter-pin").hidden`);
  await js(`(() => { if (document.getElementById("lk-pad").hidden) document.getElementById("b-enter-pin").click(); const ks = [...document.querySelectorAll("#keypad button")]; for (const d of ${JSON.stringify(PIN)}) ks.find(b => b.textContent === d).click(); document.getElementById("b-pin").click(); return true; })()`);
  await waitFor(name, `!document.getElementById("v-open").hidden`);
};
const lockNow = async () => {
  await js(`lockedNow(); true`);
  await waitFor("locked", `!document.getElementById("v-locked").hidden && !document.documentElement.classList.contains("relock") && !!window.MSG`);
};
await click("#wv-nft");
await waitFor("NFTs", `window.NFT04.open()`);
check("MSG.tab() says 'nft' for the lock to keep", (await js(`window.MSG.tab()`)) === "nft");
await lockNow();
check("the lock kept tab 'nft'", (await js(`JSON.stringify(lockWhere)`)) === JSON.stringify({ tab: "nft", st: null }));
await unlockByPin("unlocked");
await waitFor("after the unlock: Wallet > NFTs", `${vis("#page-nft")} && window.NFT04.open() && document.getElementById("nav-wallet").getAttribute("aria-current") === "page" && document.getElementById("wv-nft").getAttribute("aria-selected") === "true"`);
await click("#wv-tok");
await click("#go-wallet-set");
await waitFor("Wallet settings", `document.getElementById("h-settings").textContent === "Wallet settings"`);
await lockNow();
await unlockByPin("unlocked");
await waitFor("Wallet settings comes back after the unlock", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Wallet settings"`);
await click("#b-settings-back");
await waitFor("Back: the Wallet", `document.getElementById("page-settings").hidden && ${vis("#page-main")}`);
await lockNow();
await js(`lockWhere = { tab: "wallet", st: "brw" }; true`);
await unlockByPin("unlocked");
await waitFor("an old saved 'brw' (Browser settings are in the Browser now): main Settings", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Settings"`);
check("nothing goes past the 360 px screen", await js(`document.documentElement.scrollWidth <= innerWidth`));
check("no page errors", errors.length === 0, errors);
stop();
console.log("all checks passed" + (SHOTS ? ` (screenshots in ${SHOTS})` : ""));
process.exit(0);
