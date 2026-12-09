// The Wallet's LEZ 0.4 part (app/net04/net04.js) in a real browser (headless Chrome over the DevTools protocol), at
// phone width, with the stand-ins of tests/ui_app.py (the phone's LEZ 0.4 wallet set up already) and LEZ 0.4 answering
// from the answers recorded in tests/fixtures/net04: the Logos coins always on the Wallet with LEZ 0.4 below them (no
// network switch any more), the phone's own LEZ account and watched addresses (view-only), the watch field refusing
// what isn't a 32-byte id and echoing the id it took, Send and Receive opening the signer's panels (Receive: the account
// and its public key as one item), the network unreachable and reset, the eye, no green or blue, and nothing left after
// a lock.
//
//   CHROME=<path to chrome> SHOTS=<folder, optional> node tests/net04_ui.mjs
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { noGreenOrBlue } from "./hue_check.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 8141 + Number(process.env.PORT_SHIFT || 0), BASE = `http://127.0.0.1:${PORT}`, PIN = "246813";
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

const cport = 9363 + Number(process.env.PORT_SHIFT || 0); prof = mkdtempSync(join(tmpdir(), "chrome-"));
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
const shot = async (name) => { await noGreenOrBlue(js, check, name); if (!SHOTS) return; const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `net04-${String(++shotN).padStart(2, "0")}-${name}.png`), Buffer.from(r.result.data, "base64")); };
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.LogosAndroid = { scanQr() {}, openNode() {}, unlockWithFingerprint() {}, setTheme() {} };" });
// every request the page makes, so the test can show what the LEZ 0.4 view asks for
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.__req = []; const __f = window.fetch; window.fetch = (u, o) => { window.__req.push(((o && o.method) || 'GET') + ' ' + String(u)); return __f(u, o); };" });

await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`);
await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("unlocked", `!document.getElementById("v-open").hidden`);

// Settings > Network, and back to the Wallet
const netPage = async () => { await js(`openSettings("s-net"); true`); await waitFor("Settings > Network", `!document.getElementById("page-settings").hidden && document.getElementById("s-net").offsetParent !== null`); };
const toWallet = async () => { await js(`closeSettings(); true`); await waitFor("the Wallet", `!document.getElementById("page-main").hidden && document.getElementById("page-settings").hidden`); };
const tall = (sel) => js(`[...document.querySelectorAll(${JSON.stringify(sel)})].every(e => e.getBoundingClientRect().height >= 44)`);
const again = async () => { await js(`openSettings(); true`); await toWallet(); };      // the Wallet shown again: it reads at once

// ---- the Wallet: the Logos coins, then LEZ 0.4 below them; no network switch any more ----
// LEZ is a row under Tokens, after the Logos coins (Jef 2026-11-28); its part shows in place of Logos' tabs when picked
await waitFor("the Logos coins and LEZ, both rows under Tokens", `(() => { const r = [...document.querySelectorAll("#tokens .tok")].map(b => b.id);
  return r.join(",") === "tok-logos,tok-lez04" && document.getElementById("tok-lez04").offsetParent !== null; })()`);
// every row (Jef 2026-11-28): icon on the left, the name above, the balance big and wide under it, no unit after it,
// no network line ("LEZ 0.4, a separate test network" is gone from the row; LEZ 0.4 is said in its part)
check("rows: no network line on any row", !/separate test network|Logos blockchain/.test(await js(`document.getElementById("tokens").innerText`)));
await waitFor("the Logos row: its balance with no 'Logos' after it, and its TalkBack label", `(() => { const a = document.querySelector("#tok-logos .tok-amt").textContent.trim();
  return /^[0-9][0-9,]*$/.test(a) && document.getElementById("tok-logos").getAttribute("aria-label") === "Logos, balance " + a; })()`);
check("rows: the icon left of the name, the name above the balance, the balance as wide as the row", await js(`[...document.querySelectorAll("#tokens .tok")].every(r => {
  const ic = r.querySelector(".tok-ic").getBoundingClientRect(), nm = r.querySelector(".tok-t b").getBoundingClientRect(), am = r.querySelector(".tok-amt").getBoundingClientRect();
  return ic.right <= nm.left && ic.right <= am.left && nm.bottom <= am.top + 1 && am.width >= r.getBoundingClientRect().width * 0.6
    && parseFloat(getComputedStyle(r.querySelector(".tok-amt")).fontSize) >= parseFloat(getComputedStyle(r.querySelector(".tok-t b")).fontSize) * 1.4; })`));
await waitFor("Logos' Activity: no 'History starts here' row (Jef 2026-11-28), a plain line instead", `(() => { const h = document.getElementById("hist").innerText;
  return !/History starts here/.test(h) && !/Earlier activity isn't listed/.test(h) && /No activity yet\./.test(h); })()`, 15000);
check("Logos picked first: its tabs show, LEZ 0.4's part doesn't", await js(`document.querySelector(".wtabs").offsetParent !== null && document.getElementById("net04").offsetParent === null`));
await js(`document.getElementById("tok-lez04").click(); true`);
await waitFor("LEZ picked: its part shows under the list, Logos' tabs and node line go", `document.getElementById("net04").offsetParent !== null && document.querySelector(".wtabs").offsetParent === null
  && document.getElementById("tok-lez04").getAttribute("aria-checked") === "true" && document.getElementById("m-sync").hidden`);
// (no heading or paragraph about the network on the Wallet since 2026-12-09: one quiet "Test" tag on the card)
check("LEZ's part comes after the token list, with no 'LEZ 0.4' heading", await js(`(() => { const t = document.getElementById("tokens").getBoundingClientRect(), v = document.getElementById("net04"); return v.getBoundingClientRect().top >= t.bottom && !v.querySelector(".n4-head") && !/LEZ 0\\.4/.test(v.innerText); })()`));
check("no network switch anywhere, no LEZ 0.3", !(await js(`!!document.querySelector("#nw-03, #nw-04, #net-line, #net-sw")`)) && !/LEZ 0\.3/.test(await js(`document.body.textContent`)));
await waitFor("the phone's own LEZ account: LEZ big first, then the tokens as rows (a 'test' tag on the demo one), 'Updated', the address short", `(() => { const c = document.querySelector('#n4-accts [data-id=${JSON.stringify(OWN)}]'); if (!c) return false;
  const rows = [...c.querySelectorAll(".n4-tok")].map(r => r.querySelector(".n4-tn").firstChild.textContent + ((r.querySelector(".n4-tn .n4-tag") || {}).textContent ? " [" + r.querySelector(".n4-tn .n4-tag").textContent + "]" : "") + "=" + r.querySelector(".n4-ta").textContent);
  return c.querySelector(".n4-big").textContent === "23,786,858LEZ" && rows.includes("Wrapped Sepolia ETH [test]=0.1 wETH") && rows.some(r => /=0 dUSDC$/.test(r))
    && /^Updated \\d{1,2}:\\d{2}/.test(c.querySelector(".n4-when").textContent) && c.querySelector(".n4-sh").textContent === ${JSON.stringify(OWN.slice(0, 4) + "…" + OWN.slice(-4))}
    && !c.innerText.includes(${JSON.stringify(OWN)}) && !/LEZ 0\\.4/.test(c.innerText); })()`, 20000);
check("the LEZ row under Tokens shows the phone's own LEZ balance, no unit after it", (await js(`document.querySelector("#tok-lez04 .tok-amt").textContent`)).trim() === "23,786,858");
check("the LEZ row's TalkBack label: 'LEZ, balance 23,786,858'", (await js(`document.getElementById("tok-lez04").getAttribute("aria-label")`)) === "LEZ, balance 23,786,858");
// every state of a row's balance (Jef 2026-11-28): a number, "0" when there is nothing, the last one read (with
// "Updated 12:03, refreshing…") until a fresh one lands, "Updating…" under an empty slot only when nothing was ever
// read, plain words when the network can't be reached; hidden: the same mask on both rows, loading or not
const lezRow = (d, pre) => js(`(() => { ${pre || ""}; NET04.render(Object.assign({ accounts: [], private: "", read_at: 1 }, ${JSON.stringify(d)}));
  const r = document.getElementById("tok-lez04"), w = r.querySelector(".tok-when");
  return { text: r.querySelector(".tok-amt").textContent.trim(), line: w && !w.hidden ? w.textContent : "", label: r.getAttribute("aria-label") }; })()`);
const acct = (status, extra) => ({ id: OWN, short: "x", own: true, view_only: false, status, ...extra });
await waitFor("the fresh balances were saved for next time (the server's last-balances)", `fetch("/api/wallet/last-balances", { headers: { "X-Session": sessionStorage.getItem("session") } }).then(r => r.json())
  .then(d => d.logos && d.logos.amount === document.querySelector("#tok-logos .tok-amt").textContent.trim() && d.lez04 && d.lez04.amount === "23,786,858")`);
let st = await lezRow({ accounts: [acct("nothing", { text: "Nothing on this network" })] });
check("LEZ row: the account holds nothing (the network hasn't seen it): '0', no line", st.text === "0" && st.line === "" && st.label === "LEZ, balance 0", st);
st = await lezRow({ accounts: [acct("not read yet")] }, `lastBal = { lez04: { amount: "5,000", at: Math.floor(Date.now() / 1000) - 60 } }`);
check("LEZ row: being read, read before: the last number, 'Updated …, refreshing…'", st.text === "5,000" && /^Updated .+, refreshing…$/.test(st.line) && /^LEZ, balance 5,000, Updated /.test(st.label), st);
st = await lezRow({ accounts: [acct("not read yet")] }, `lastBal = {}`);
check("LEZ row: never read: an empty slot, 'Updating…' under it (never a sign in the slot)", st.text === "" && st.line === "Updating…" && st.label === "LEZ, balance not read yet, Updating…", st);
st = await lezRow({ unreachable: "Can't reach LEZ 0.4 now.", accounts: [acct("not read yet")] }, `lastBal = {}`);
check("LEZ row: can't be reached, never read: says so in the slot", st.text === "Can't reach the network" && st.line === "", st);
st = await lezRow({ unreachable: "Can't reach LEZ 0.4 now.", accounts: [acct("not read yet")] }, `lastBal = { lez04: { amount: "5,000", at: Math.floor(Date.now() / 1000) - 60 } }`);
check("LEZ row: can't be reached, read before: the last number, 'Can't reach the network · updated …'", st.text === "5,000" && /^Can't reach the network · updated /.test(st.line), st);
st = await lezRow({ accounts: [acct("ok", { native: "23,786,858", tokens: [] })] });
check("LEZ row: read fresh: the number, no line", st.text === "23,786,858" && st.line === "", st);
check("no state is a dash or a loading sign in the slot", !(await js(`/^[—…-]$/.test(document.querySelector("#tok-lez04 .tok-amt").textContent.trim())`)));
// the Logos row: the same
const logosRow = (expr) => js(`(() => { ${expr}; logosRowWait(); const r = document.getElementById("tok-logos"), w = r.querySelector(".tok-when");
  return { text: r.querySelector(".tok-amt").textContent.trim(), line: w && !w.hidden ? w.textContent : "", label: r.getAttribute("aria-label") }; })()`);
st = await logosRow(`logosUnreachable = false; nodeWaiting = { running: true, replay: 1000, stopped: false }; lastBal = { logos: { amount: "30,400,000", at: Math.floor(Date.now() / 1000) - 120 } }`);
check("Logos row after a restart, the node re-checking blocks: the last balance at once, 'Updated …, refreshing…'", st.text === "30,400,000" && /^Updated .+, refreshing…$/.test(st.line), st);
// (no answer from the node at all, as /api/status gives it while the node re-checks its saved blocks: the last balance
// is marked "Last known", the count in the line; then the node answering again, for the checks below)
st = await logosRow(`window.__ni = nodeInfo; nodeInfo = null`);
check("... with no answer from the node: 'Last known · node catching up (re-checking 1,000 saved blocks)'", st.text === "30,400,000" && st.line === "Last known · node catching up (re-checking 1,000 saved blocks)", st);
st = await logosRow(`lastBal = {}`);
check("... never read: 'Not read yet', the line says why", st.text === "Not read yet" && st.line === "Node catching up (re-checking 1,000 saved blocks)", st);
await js(`nodeInfo = window.__ni; true`);
st = await logosRow(`lastBal = {}`);
check("Logos row: never read: an empty slot, 'Updating…'", st.text === "" && st.line === "Updating…" && st.label === "Logos, balance not read yet, Updating…", st);
st = await logosRow(`nodeWaiting = { running: false, replay: null, stopped: true }; lastBal = {}`);
check("Logos row: the node stopped, never read: says so", st.text === "Node stopped" && st.line === "", st);
st = await logosRow(`nodeWaiting = { running: false, replay: null, stopped: true }; lastBal = { logos: { amount: "30,400,000", at: Math.floor(Date.now() / 1000) - 120 } }`);
check("Logos row: the node stopped, read before: the last balance, 'Node stopped · updated …'", st.text === "30,400,000" && /^Node stopped · updated /.test(st.line), st);
st = await logosRow(`logosUnreachable = true; lastBal = {}`);
check("Logos row: the app's server not answering: 'Can't reach the node'", st.text === "Can't reach the node", st);
// hidden (the eye): the same mask on both rows, the same size; loading shows the mask too, the line says Updating…
const masks = await js(`(() => { balHidden = true; logosUnreachable = false; nodeWaiting = { running: true, stopped: false }; lastBal = {}; logosRowWait();
  NET04.render({ accounts: [{ id: ${JSON.stringify(OWN)}, short: "x", own: true, view_only: false, status: "ok", native: "23,786,858", tokens: [] }], private: "", read_at: 1 });
  const g = id => { const r = document.getElementById(id), m = r.querySelector(".tok-amt .mask"), w = r.querySelector(".tok-when");
    return { mask: m ? m.textContent : null, px: m ? getComputedStyle(m).fontSize : null, w: m ? Math.round(m.getBoundingClientRect().width) : null, line: w && !w.hidden ? w.textContent : "", label: r.getAttribute("aria-label") }; };
  return { logos: g("tok-logos"), lez: g("tok-lez04") }; })()`);
check("hidden: both rows show the same mask at the same size and width", masks.logos.mask === "••••••" && masks.lez.mask === "••••••" && masks.logos.px === masks.lez.px && masks.logos.w === masks.lez.w, masks);
check("hidden + loading: the mask too, 'Updating…' under it; TalkBack 'balance hidden'", masks.logos.line === "Updating…" && /^Logos, balance hidden, Updating…$/.test(masks.logos.label) && masks.lez.label === "LEZ, balance hidden", masks);
await js(`balHidden = false; logosUnreachable = false; nodeWaiting = null; loadAccounts(); NET04.reload(); true`);
await waitFor("…and back to the numbers once read", `/^[0-9][0-9,]*$/.test(document.querySelector("#tok-logos .tok-amt").textContent.trim()) && document.querySelector("#tok-lez04 .tok-amt").textContent.trim() === "23,786,858"`);
const all = (await words("#v-open")).toLowerCase();
check("never 'official', never 'bridge test network'", !/official|bridge test network/.test(all));
check("the Logos send screens name their network", /Network\s*Logos blockchain, public Logos testnet/.test(await words("#v-review")) && /Network\s*Logos blockchain, public Logos testnet/.test(await words("#v-sent")));
await shot("wallet-logos-and-lez-0.4");

// ---- Settings > Network: the LEZ 0.4 network in use and what it sees ----
await netPage();
check("no choice of network: only LEZ 0.4's", !(await js(`!!document.querySelector("#s-net .seg")`)));
await waitFor("what LEZ 0.4 tells its endpoint (the stand-in's host here)",
  `/^The wallet asks 127\\.0\\.0\\.1:\\d+ about this phone's LEZ 0\\.4 account, the addresses you watch, their NFTs and the LNS names it looks up; it sees them and your IP address\\.$/.test(document.getElementById("nw-asks").innerText)`);
check("the network in use is said", /^In use: our LEZ network \(127\.0\.0\.1:\d+, LEZ 0\.4\.0-rc3\)\.$/.test(await text("#n4-net-now")), await text("#n4-net-now"));
check("the watch field is there", await shown("#n4-watch"));
await toWallet();
await js(`openSettings(); true`);
await waitFor("Settings' list has a Network row saying which network", `!document.getElementById("go-net").hidden && document.querySelector("#go-net b").textContent === "Network" && /^LEZ 0\\.4 · 127\\.0\\.0\\.1:\\d+$/.test(document.querySelector("#go-net small").textContent)`);
await toWallet();

// ---- Send and Receive on LEZ 0.4: the signer's panels ----
check("the 'set up first' line is hidden", !(await shown("#n4-na")));
await click("#n4-send");
await waitFor("Send opens LEZ 0.4's Send", `document.getElementById("s4-send").offsetParent !== null`);
await click("#n4-receive");
await waitFor("Receive: its QR code, the account and its public key (under Details), one Copy for both", `document.getElementById("s4-recv").offsetParent !== null && !!document.querySelector("#s4-qr svg") && document.getElementById("s4-acct").textContent === "Public/${OWN}" && document.getElementById("s4-pk").textContent === "${"ab".repeat(32)}" && document.querySelectorAll("#s4-copy button").length === 1`);
check("Send is closed when Receive opens", !(await shown("#s4-send")));
await shot("lez-0.4-receive");
await click("#n4-receive");

// ---- watch an address, in Settings > Network ----
await netPage();
await val("#n4-watch", "hello");
await click("#n4-add");
await waitFor("a word that isn't an id is refused, plainly", `/isn't a public account id/.test(document.getElementById("n4-watch-m").textContent) && /32 bytes/.test(document.getElementById("n4-watch-m").textContent)`);
await val("#n4-watch", BASECAMP.slice(0, 40));
await click("#n4-add");
await waitFor("a cut-off id is refused", `/isn't a public account id/.test(document.getElementById("n4-watch-m").textContent) && document.getElementById("n4-watch").value.length === 40`);
await val("#n4-watch", "  Public/" + BASECAMP + " ");
await click("#n4-add");
await waitFor("a Basecamp account id (with Public/) is taken, and the canonical id is shown back to compare", `document.getElementById("n4-watch-m").textContent.includes(${JSON.stringify(BASECAMP)}) && /view-only/.test(document.getElementById("n4-watch-m").textContent) && document.getElementById("n4-watch").value === ""`);
await waitFor("Settings > Network lists it, with Stop watching", `(() => { const r = [...document.querySelectorAll("#n4-watched .n4-watched")]; return r.length === 1 && r[0].textContent.includes(${JSON.stringify(BASECAMP)}) && /Stop watching/.test(r[0].textContent); })()`, 20000);
check("the field, Watch and Stop watching are 44 px", await tall("#n4-watch, #n4-add, #n4-watched button"));
check("nothing in Settings > Network goes past the screen's edge (the ids break; the page never scrolls sideways)", await js(`document.documentElement.scrollWidth <= innerWidth && [...document.querySelectorAll("#s-net *")].every(e => !e.offsetParent || e.getBoundingClientRect().right <= innerWidth + 1)`));
await shot("settings-network");
await toWallet();
await waitFor("the watched account shows on the Wallet, marked view-only, with its bridged coins", `(() => { const c = [...document.querySelectorAll("#n4-accts .n4-acct")]; const w = c.find(e => e.dataset.id === ${JSON.stringify(BASECAMP)});
  return c.length === 2 && !!w && /Watched, view-only/.test(w.innerText) && /0\\.1 wETH/.test(w.innerText); })()`, 20000);
check("the Wallet's cards have no buttons but Copy (watching is changed in Settings)", await js(`[...document.querySelectorAll("#n4-accts button")].every(b => b.textContent === "Copy")`));
await shot("lez-0.4-watched");

// ---- the 0.4 view reads only while the Wallet shows: not under Settings ----
await js(`openSettings(); window.__req = []; document.dispatchEvent(new Event("visibilitychange")); true`);
await sleep(1500);
check("Settings open: no 0.4 read", !(await js(`window.__req.some(r => r.includes("/api/wallet/net04"))`)), await js(`window.__req`));
await js(`closeSettings(); window.__req = window.__req.filter(r => !r.includes("/api/wallet/visibility")); true`);   // (the page's own report of the test's event)
await waitFor("back on the Wallet: it reads again", `window.__req.some(r => r.includes("GET /api/wallet/net04"))`, 5000);

// ---- the eye (beside the Logos coins) hides LEZ 0.4's numbers too ----
await click("#b-eye"); await again();
await waitFor("the eye: no number shows on LEZ 0.4", `!/23,786,858|0\\.1\\b/.test(document.getElementById("n4-accts").innerText) && document.querySelector("#n4-accts .n4-big").textContent === "••••••LEZ"`);
await click("#b-eye"); await again();

// ---- the network unreachable, then reset ----
await net04("down");
await sleep(1200);
await again();
await waitFor("unreachable: says so plainly, keeps the last numbers with their time", `/^Can't reach the network now\\./.test(document.getElementById("n4-state").textContent) && !document.getElementById("n4-state").hidden && /23,786,858/.test(document.getElementById("n4-accts").innerText) && /Updated /.test(document.getElementById("n4-accts").innerText)`, 20000);
await shot("lez-0.4-unreachable");
await net04("reset");
await sleep(6500);                         // a 503 makes the reader wait 5 s before asking again
await again();
await waitFor("reset: says the network was reset", `/^The test network was reset\\./.test(document.getElementById("n4-state").textContent)`, 20000);
await shot("lez-0.4-reset");

// ---- Stop watching, in Settings > Network ----
await netPage();
await js(`[...document.querySelectorAll("#n4-watched .n4-watched")].find(e => e.textContent.includes(${JSON.stringify(BASECAMP)})).querySelector("button").click(); true`);
await waitFor("Stop watching takes it off the list", `![...document.querySelectorAll("#n4-watched .n4-watched")].some(e => e.textContent.includes(${JSON.stringify(BASECAMP)}))`);
await toWallet();
await waitFor("and off the Wallet", `![...document.querySelectorAll("#n4-accts .n4-acct")].some(e => e.dataset.id === ${JSON.stringify(BASECAMP)})`);

// ---- what the 0.4 view asked for: only its own routes ----
const reqs = await js(`window.__req.slice()`);
// (the Wallet's own background reads go on as before: status, accounts, history, and the receipts it pops up)
const other = reqs.filter(r => /^POST /.test(r) && !["POST /api/wallet/net04/watch", "POST /api/wallet/receipts"].includes(r));
check("the page posted only to the watch route (no send, no name)", other.length === 0 && reqs.some(r => /net04/.test(r)), other);
check("never a send route", !reqs.some(r => /send|bridge|register|faucet/.test(r)), reqs);

// ---- a lock with LEZ 0.4 showing: nothing of it stays in the page ----
const relock = async () => { await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`); await cdp("Page.navigate", { url: BASE + "/" });
  await waitFor("unlocked again", `!document.getElementById("v-open").hidden`); };
await netPage();
await val("#n4-watch", BASECAMP); await click("#n4-add");
await waitFor("watching one", `document.getElementById("n4-watch-m").textContent.includes(${JSON.stringify(BASECAMP)})`, 20000);
await toWallet();
await waitFor("LEZ 0.4 with the phone's account and a watched one", `document.querySelectorAll("#n4-accts .n4-acct").length === 2 && /23,786,858/.test(document.getElementById("n4-accts").innerText)`, 20000);
await val("#n4-watch", "typed, not sent");
await js(`lockedNow(); true`);
await waitFor("locked: the page loaded again, into the lock screen", `!document.getElementById("v-locked").hidden && !document.documentElement.classList.contains("relock")`);
const left = await js(`(() => { const h = document.documentElement.outerHTML, v = document.getElementById("net04");
  return { own: h.includes(${JSON.stringify(OWN)}), watched: h.includes(${JSON.stringify(BASECAMP)}), amounts: /23,786,858|wETH/.test(v.textContent),
    accts: document.getElementById("n4-accts").textContent, msg: document.getElementById("n4-watch-m").textContent, state: document.getElementById("n4-state").textContent,
    typed: document.getElementById("n4-watch").value }; })()`);
check("locked: no account id, watched id, amount, message or typed text of LEZ 0.4 left in the page",
  !left.own && !left.watched && !left.amounts && !left.accts && !left.msg && !left.state && !left.typed, left);
await relock();
await waitFor("after the unlock: LEZ 0.4 reads again", `/23,786,858/.test(document.getElementById("n4-accts").innerText)`, 20000);
// a Watch answered after a lock writes nothing
await js(`document.getElementById("n4-watch").value = ${JSON.stringify(LATE)}; document.getElementById("n4-add").click(); lockedNow(); true`);
await waitFor("locked with the Watch on its way", `!document.getElementById("v-locked").hidden && !document.documentElement.classList.contains("relock")`);
await sleep(1500);
const lateW = await js(`({ html: document.documentElement.outerHTML.includes(${JSON.stringify(LATE)}), msg: document.getElementById("n4-watch-m").textContent, accts: document.getElementById("n4-accts").textContent })`);
check("a Watch answered after the lock writes nothing behind it", !lateW.html && !lateW.msg && !lateW.accts, lateW);
await relock();
await post("/api/wallet/net04/watch", { remove: LATE }, session);

// ---- a read still on its way when the page locks renders nothing behind the lock ----
// (relockPage, the reload, held back so the page that is locking can be looked at)
const late = await js(`(async () => { relockPage = () => {}; document.getElementById("accts").replaceChildren();
  const p = api("/api/wallet/accounts"), q = loadAccounts(); lockedNow(); const r = await p; await q;
  await new Promise(ok => setTimeout(ok, 300));
  return { status: r.status, ok: r.ok, stale: r.stale, accts: document.querySelectorAll("#accts .acct").length, hidden: document.documentElement.classList.contains("relock") }; })()`);
check("a read answered after a lock is dropped: stale, nothing rendered, the page hidden", late.stale && !late.ok && late.status === 0 && late.accts === 0 && late.hidden, late);

check("no page errors", errors.length === 0, errors);
stop();
console.log("all checks passed");
process.exit(0);
