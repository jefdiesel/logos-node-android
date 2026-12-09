// Sending on LEZ 0.4 (app/net04/sign04.js, and Collectibles' Claim / Send / Receive in app/net04/nft.js) in a real
// browser (headless Chrome over the DevTools protocol) at 360 px, with the stand-ins of tests/ui_app.py run with
// WITH_SIGNER04=1 (the stand-in LEZ 0.4 tool and network): the recovery-phrase card, Send before it ("restore first"),
// "Add a LEZ 0.4 account" (a small row; the phrase box only after a tap, Cancel closes it emptied),
// the restore ("Restoring…" at once, the box emptied as the request goes, the phrase in no request but that one and
// nowhere in the page after), "Get free test LEZ" ("Asking the faucet…", then the amount, then gone), Send ("Sending…",
// then in a block), Scan beside Send's To (the Android app's scanner stood in: scanQr counts, the test answers with
// logosScanned / logosScanFailed as the app does): another phone's LEZ Receive code fills To and sends, a Logos address,
// a messaging address, other text or this phone's own account get one plain line, a cancel changes nothing; the same
// on an NFT's Send sheet, kept open with what was scanned while the list is drawn again;
// Receive (the account and its public key as one item: one Copy, one QR code), Your name (a name
// registered for the phone's own account, the name only: checked first, then the job's own lines), NFTs: "Claim NFT
// (free)" on a name
// the wallet holds with no NFT, "Claiming…" with the job's progress, then the card; an NFT's Send sheet and the
// Receive sheet; a send whose answer is lost ("It may have been sent", the fields emptied); the phrase box asking the
// Android app to secure the screen and empty the clipboard after a paste; Remove with the PIN; 44 px targets, nothing
// wider than the screen, no green or blue outside the card; a lock leaving nothing behind.
//
//   CHROME=<path to chrome> SHOTS=<folder, optional> node tests/sign04_ui.mjs
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { noGreenOrBlue } from "./hue_check.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const CHROME = process.env.CHROME || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const PORT = 8161 + Number(process.env.PORT_SHIFT || 0), BASE = `http://127.0.0.1:${PORT}`, PIN = "246813";
const PHRASE = "legal winner thank year wave sausage worth useful legal winner thank yellow";   // a public BIP-39 test vector
const PROGRAM = "ErycMYqXUUtducaYmpHZjRgdbLXchrMiV4NZRnmRDNmu", ART = "HA47ERcmfSbDChGcYfBcC4SKaPQ8pJJnv4wxCLu1ejL5";
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));
const procs = [];
let prof = "";
const stop = () => { for (const p of procs) { try { p.kill(p === app ? "SIGTERM" : "SIGKILL"); } catch {} } if (prof) { try { rmSync(prof, { recursive: true, force: true }); } catch {} } };
process.on("uncaughtException", e => { console.error(e); stop(); process.exit(1); });
const check = (name, ok, detail) => { console.log((ok ? "ok   " : "FAIL ") + name + (!ok && detail !== undefined ? " - " + JSON.stringify(detail).slice(0, 2500) : "")); if (!ok) { stop(); process.exit(1); } };

const app = spawn("python3", [join(here, "ui_app.py"), String(PORT)], { stdio: ["ignore", "pipe", "inherit"], env: { ...process.env, WITH_SIGNER04: "1" } });
procs.push(app);
const NET = await new Promise((ok) => app.stdout.on("data", (d) => { const m = /net04 (\d+)/.exec(String(d)); if (m) ok(Number(m[1])); }));
const ctl = (what, body) => fetch(`http://127.0.0.1:${NET}/ctl/chain04/${what}`, { method: "POST", body: JSON.stringify(body), headers: { "Content-Type": "application/json" } });
const post = async (path, body, session) => (await fetch(BASE + path, { method: "POST", headers: { "Content-Type": "application/json", Origin: BASE, ...(session ? { "X-Session": session } : {}) }, body: JSON.stringify(body) })).json();
const get = async (path, session) => (await fetch(BASE + path, { headers: { "X-Session": session } })).json();
const session = (await post("/api/wallet/setup", { pin: PIN })).session;

const cport = 9393 + Number(process.env.PORT_SHIFT || 0); prof = mkdtempSync(join(tmpdir(), "chrome-"));
if (await fetch(`http://127.0.0.1:${cport}/json/version`).then(() => true, () => false)) { console.error(`port ${cport} already has a DevTools endpoint (an adb forward?); set PORT_SHIFT or free it`); stop(); process.exit(1); }
const chrome = spawn(CHROME, ["--headless=new", `--remote-debugging-port=${cport}`, `--user-data-dir=${prof}`, "--no-first-run",
  "--no-default-browser-check", "--disable-gpu", ...(process.env.CI ? ["--no-sandbox"] : []), "about:blank"], { stdio: "ignore" });
procs.push(chrome);
let target;
for (let i = 0; i < 600 && !target; i++) { try { target = (await (await fetch(`http://127.0.0.1:${cport}/json/list`)).json()).find(t => t.type === "page"); } catch {} if (!target) await sleep(100); }
check("Chrome starts", !!target);
const ws = new WebSocket(target.webSocketDebuggerUrl);
await new Promise((ok) => ws.addEventListener("open", ok));
let seq = 0; const waiting = new Map(), errors = [], bodies = [];
ws.addEventListener("message", (e) => {
  const m = JSON.parse(e.data);
  if (m.id && waiting.has(m.id)) { waiting.get(m.id)(m); waiting.delete(m.id); }
  if (m.method === "Runtime.exceptionThrown") errors.push(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text);
  if (m.method === "Network.requestWillBeSent") bodies.push({ url: m.params.request.url, body: m.params.request.postData || "" });
});
const cdp = (method, params = {}) => new Promise((ok) => { const id = ++seq; waiting.set(id, ok); ws.send(JSON.stringify({ id, method, params })); });
await cdp("Runtime.enable"); await cdp("Page.enable"); await cdp("Network.enable");
await cdp("Emulation.setDeviceMetricsOverride", { width: 360, height: 780, deviceScaleFactor: 2, mobile: true });
if (process.env.SHOTS) await cdp("Emulation.setEmulatedMedia", { features: [{ name: "prefers-color-scheme", value: process.env.DARK ? "dark" : "light" }] });
const js = async (expr) => { const r = await cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); if (r.result.exceptionDetails) throw new Error(expr + ": " + JSON.stringify(r.result.exceptionDetails)); return r.result.result.value; };
const click = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); if (!e) throw new Error("no ${sel}"); e.click(); return true; })()`);
const text = (sel) => js(`(document.querySelector(${JSON.stringify(sel)}) || {}).innerText || ""`);
const shown = (sel) => js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.offsetParent !== null; })()`);
const waitFor = async (name, expr, ms = 15000) => { const end = Date.now() + ms; let v; while (Date.now() < end) { try { v = await js(expr); } catch { v = false; } if (v) return check(name, true); await sleep(120); } check(name, false, { errors, names: (await text("#n4-names")).slice(0, 600), state: (await text("#n4-col-state")),
  server: await fetch(BASE + "/api/wallet/net04/nft", { headers: { "X-Session": session } }).then(r => r.json()).then(v => ({ names: v.names, read_at: v.read_at, unreachable: v.unreachable })).catch(e => String(e)),
  page: (await text("#v-open")).slice(0, 300) }); };
const val = (sel, v) => js(`(() => { const i = document.querySelector(${JSON.stringify(sel)}); i.value = ${JSON.stringify(v)}; i.dispatchEvent(new Event("input")); return true; })()`);
const pressNow = (sel) => js(`(() => { const b = document.querySelector(${JSON.stringify(sel)}); b.click(); return b.textContent + "|" + b.disabled; })()`);
const tall = (sel) => js(`[...document.querySelectorAll(${JSON.stringify(sel)})].filter(e => e.offsetParent !== null).every(e => e.getBoundingClientRect().height >= 44)`);
const fits = () => js(`document.documentElement.scrollWidth <= innerWidth && [...document.querySelectorAll("#net04 *")].every(e => !e.offsetParent || e.getBoundingClientRect().right <= innerWidth + 1)`);

const SHOTS = process.env.SHOTS || "";
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
let shotN = 0;
const shot = async (name, sel) => { await noGreenOrBlue(js, check, name); if (!SHOTS) return; if (sel) await js(`document.querySelector(${JSON.stringify(sel)}).scrollIntoView({ block: "center" }); true`);
  const r = await cdp("Page.captureScreenshot", { format: "png" }); writeFileSync(join(SHOTS, `sign04-${String(++shotN).padStart(2, "0")}-${name}.png`), Buffer.from(r.result.data, "base64")); };
await cdp("Page.addScriptToEvaluateOnNewDocument", { source: "window.LogosAndroid = { scanQr() { window.__scans = (window.__scans || 0) + 1; }, openNode() {}, unlockWithFingerprint() {}, setTheme() {}, "
  + "secureScreen(on) { (window.__secure = window.__secure || []).push(on); }, clearClipboard() { window.__cleared = (window.__cleared || 0) + 1; } };" });
const secureNow = () => js(`(window.__secure || []).slice(-1)[0] === true`);

await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("the page loads, locked", `document.readyState === "complete" && !document.getElementById("v-locked").hidden`);
await js(`sessionStorage.setItem("session", ${JSON.stringify(session)}); true`);
await cdp("Page.navigate", { url: BASE + "/" });
await waitFor("unlocked", `!document.getElementById("v-open").hidden`);
await js(`document.getElementById("tok-lez04").click(); true`);      // LEZ's row under Tokens: its part (kept over reloads)

// ---- LEZ 0.4, not set up yet: one small card with two choices; no phrase until one is tapped ----
await waitFor("LEZ 0.4: the 'Add a LEZ 0.4 account' card", `document.getElementById("s4-setup").offsetParent !== null`);
check("no phrase box or phrase until a choice is tapped, and nothing asked of the app's screen protection yet",
  !(await shown("#s4-restore")) && !(await shown("#s4-create")) && !(await js(`(window.__secure || []).length > 0`)));
check("the card: its title, then 'Make it from this wallet's keys', 'Create a new account' and 'Use a recovery phrase'",
  await js(`(() => { const c = document.getElementById("s4-setup"), b = [...c.querySelectorAll("button")].map(x => x.textContent);
    return c.querySelector("h3").textContent === "Add a LEZ 0.4 account" && b.join("|") === "Make it from this wallet's keys|Create a new account|Use a recovery phrase"; })()`));
// Jef 2026-11-28 ("it has a wallet"): nothing on the Wallet may say the app has no wallet while it shows the Logos
// coins; the LEZ 0.4 part says it is a separate network with its own account
check("no 'set up your wallet' wording anywhere on the Wallet",
  !(await js(`/set up (your|the) (LEZ 0\.4 )?wallet/i.test(document.getElementById("v-open").innerText)`)));
check("the LEZ 0.4 part says it is a separate network from the Logos coins, with its own account",
  await js(`/separate test network from the Logos coins above, with its own account/.test(document.getElementById("n4-about").textContent)`));
// the Wallet's node line while the node's API doesn't answer (Jef 2026-11-28: "waiting for node to start is confusing"):
// starting / re-checking / stopped, from the server's node_waiting (sync_test.py covers how it decides "stopped")
// (re-checking the saved blocks takes 10 minutes and more on a slow phone: no "usually under a minute" for it; the
// count is in the Logos row's line, tests/replay_ui.mjs)
check("node line: no process yet, not stopped: 'Starting the blockchain node.'",
  await js(`(() => { nodeState = null; nodeInfo = null; nodeWaiting = { running: false, replay: null, stopped: false }; syncNote();
    return /^Starting the blockchain node\. /.test(document.getElementById("m-sync").textContent); })()`));
check("node line: re-checking: says it can take 10 minutes or more on a phone",
  await js(`(() => { nodeWaiting = { running: true, replay: 1032, stopped: false }; syncNote();
    return /^After every start the node re-checks its saved blocks; on a phone this can take 10 minutes or more\./.test(document.getElementById("m-sync").textContent)
      && document.querySelector("#tok-logos .tok-when").textContent.includes("re-checking 1,032 saved blocks"); })()`));
check("node line: stopped on purpose: says stopped, and where to start it (this page has the app's Node button)",
  await js(`(() => { nodeWaiting = { running: false, replay: 1032, stopped: true }; syncNote();
    return document.getElementById("m-sync").textContent === "The blockchain node is stopped, so the balance can't be read. Start it in Settings → Node."; })()`));
check("no 'Waiting for the node to start' anywhere", !(await js(`/Waiting for the node to start/.test(document.documentElement.innerHTML)`)));
check("a small card: no taller than 280 px (three choices)", await js(`document.getElementById("s4-setup").getBoundingClientRect().height <= 280`));
check("44 px, nothing past the screen", (await tall("#net04 button")) && (await fits()));
await shot("setup-card", "#s4-setup");
await click("#n4-send");
await waitFor("Send before the setup: set up first, not 'switch to 0.3'", `document.getElementById("n4-na").offsetParent !== null && document.getElementById("n4-na").textContent === "Add a LEZ 0.4 account first (above)."`);
await click("#n4-na");
check("a tap on that line goes to the card (no phrase box opened)", (await shown("#s4-setup")) && !(await shown("#s4-restore")) && (await js(`document.activeElement && document.activeElement.id === "s4-derive"`)));

// ---- Create a new wallet, then Cancel: shown once, secured, not copyable; gone after Cancel ----
const before = bodies.length;
await click("#s4-new");
await waitFor("Create a new wallet: the 24 words, in place of the card", `document.getElementById("s4-create").offsetParent !== null && document.querySelectorAll("#s4-words li").length === 24
  && document.getElementById("s4-setup").offsetParent === null`);
check("the screen is secured before the words show (no screenshots, recents picture or autofill)", await secureNow());
check("the words can't be selected or copied: user-select none, no copy button", await js(`(() => { const s = getComputedStyle(document.getElementById("s4-words"));
  return (s.userSelect === "none" || s.webkitUserSelect === "none") && ![...document.querySelectorAll("#s4-create button")].some(b => /copy/i.test(b.textContent)); })()`));
check("only the new-phrase request went out (nothing made yet)", bodies.slice(before).every(b => !/\/lez04\/(restore|remove)/.test(b.url)) && !(await get("/api/wallet/lez04", session)).stored);
check("the words fit: 44 px buttons, nothing past the screen", (await tall("#s4-create button")) && (await fits()));
await shot("create-words", "#s4-create");
await click("#s4-c-done");
await waitFor("'I've written it down': two of the words asked back, the words off the screen", `document.getElementById("s4-c-check").offsetParent !== null && document.querySelectorAll("#s4-words li").length === 0
  && /^Word \\d+$/.test(document.getElementById("s4-c-l1").textContent) && /^Word \\d+$/.test(document.getElementById("s4-c-l2").textContent)`);
await val("#s4-c-w1", "wrong"); await val("#s4-c-w2", "words");
await click("#s4-c-go");
await waitFor("wrong words: said, nothing made", `/^That doesn't match the phrase\\./.test(document.getElementById("s4-c-m").textContent)`);
check("…nothing went to the restore route", !bodies.slice(before).some(b => b.url.includes("/lez04/restore")));
await shot("create-check", "#s4-create");
await click("#s4-c-again");
check("'Show the words again': the same 24 words", (await js(`document.querySelectorAll("#s4-words li").length`)) === 24);
await click("#s4-c-cancel");
await waitFor("Cancel: the words are gone from the page, the card is back", `document.querySelectorAll("#s4-words li").length === 0 && document.getElementById("s4-create").offsetParent === null
  && document.getElementById("s4-setup").offsetParent !== null`);
check("…the screen back to normal, and the server made nothing", !(await secureNow()) && !(await get("/api/wallet/lez04", session)).stored);

// ---- Use a recovery phrase: the phrase box ----
await click("#s4-use");
await waitFor("'Use a recovery phrase' opens the phrase box", `document.getElementById("s4-restore").offsetParent !== null && document.getElementById("s4-setup").offsetParent === null`);
await val("#s4-phrase", "typed then cancelled");
check("typing in it: the app is asked to keep the screen out of screenshots and recents", await secureNow());
await click("#s4-restore-cancel");
await waitFor("Cancel: the box closes, emptied, the card is back", `document.getElementById("s4-restore").offsetParent === null && document.getElementById("s4-setup").offsetParent !== null
  && document.getElementById("s4-phrase").value === ""`);
check("…and the screen back to normal", !(await secureNow()));
await click("#s4-use");
await waitFor("the phrase box again", `document.getElementById("s4-restore").offsetParent !== null`);
const card = await text("#s4-restore");
check("it says what the phrase is for and what is kept", /Type a recovery phrase you already have \(your desktop Names Wallet's/.test(card) && /The phrase itself isn't kept or sent anywhere/.test(card)
  && /Anyone who has the phrase controls these accounts/.test(card));
check("the phrase box doesn't autocomplete, capitalise, correct or spellcheck", await js(`(() => { const t = document.getElementById("s4-phrase");
  return t.getAttribute("autocomplete") === "off" && t.getAttribute("autocapitalize") === "off" && t.getAttribute("autocorrect") === "off" && t.spellcheck === false; })()`));
await js(`document.getElementById("s4-phrase").dispatchEvent(new FocusEvent("focus")); true`);
check("the phrase box in use: the app is asked to keep the screen out of screenshots and recents", await secureNow());
await js(`document.getElementById("s4-phrase").dispatchEvent(new Event("paste")); true`);
await waitFor("a paste into it: the app is asked to empty the clipboard", `window.__cleared === 1`);
await js(`document.getElementById("s4-phrase").dispatchEvent(new FocusEvent("blur")); true`);
check("left empty: the screen goes back to normal", !(await secureNow()));
check("buttons 44 px, nothing past the screen", (await tall("#net04 button, #net04 textarea")) && (await fits()));
await shot("restore-card", "#s4-restore");

// ---- restore ----
await val("#s4-phrase", "legal winner thank");
await click("#s4-restore-go");
await waitFor("too few words: said, nothing sent", `document.getElementById("s4-restore-m").textContent === "A recovery phrase is 12 to 24 words."`);
check("…and nothing went out", !bodies.some(b => b.url.includes("/lez04/restore")));
await val("#s4-phrase", PHRASE.toUpperCase().replace(/ /g, "  "));
const p1 = await pressNow("#s4-restore-go");
check("Restore: 'Restoring…' at once, can't be pressed twice", p1 === "Restoring…|true", p1);
check("the box is emptied as the request goes", (await js(`document.getElementById("s4-phrase").value`)) === "");
await waitFor("Restored: this phone sends from the desktop's first account", `/^Restored\\. This phone sends from Public\\/[1-9A-HJ-NP-Za-km-z]{32,44}, the phrase's first account\\.$/.test(document.getElementById("s4-restore-m").textContent)`, 20000);
const v = await get("/api/wallet/lez04", session);
const MAIN = v.account;
check("the phrase went out once, to the restore route, lowercase, single-spaced", bodies.filter(b => b.body.includes("sausage")).length === 1
  && bodies.find(b => b.body.includes("sausage")).url.endsWith("/api/wallet/lez04/restore") && bodies.find(b => b.body.includes("sausage")).body === JSON.stringify({ phrase: PHRASE }));
check("the box emptied as the restore went: the screen back to normal", !(await secureNow()) && (await js(`(window.__secure || []).includes(true)`)));
check("the phrase is nowhere in the page now", !(await js(`document.documentElement.outerHTML.includes("sausage") || [...document.querySelectorAll("textarea,input")].some(i => /sausage/i.test(i.value))`)));
await waitFor("the card and the row go; Get free test LEZ shows, once per wallet", `document.getElementById("s4-restore").offsetParent === null && document.getElementById("s4-setup").offsetParent === null && document.getElementById("s4-faucet").offsetParent !== null
  && /^Once per wallet: 10,000,000 test LEZ, to this phone's account\\./.test(document.getElementById("s4-faucet-n").textContent)`);
await waitFor("the Wallet shows the restored account as this phone's", `document.getElementById("n4-accts").innerText.includes(${JSON.stringify(MAIN)}) && /This phone's LEZ account/.test(document.getElementById("n4-accts").innerText)`, 20000);
check("private: not on this phone yet (under 'About this LEZ account', closed)", (await js(`document.getElementById("s4-private").textContent`)) === "Private sends and balances: not on this phone yet."
  && (await shown("#s4-about")) && !(await js(`document.getElementById("s4-about").open`)) && !(await js(`document.getElementById("s4-private").checkVisibility()`)));
await shot("restored", "#s4-fund");

// ---- the faucet ----
const p2 = await pressNow("#s4-faucet");
check("Get free test LEZ: 'Asking the faucet…' at once", p2 === "Asking the faucet…|true", p2);
await waitFor("then: the amount, sent to this phone's account", `document.getElementById("s4-faucet-m").textContent === "10,000,000 test LEZ sent to this phone's account. The balance shows them in a moment." && document.getElementById("s4-faucet-m").className === "msg ok"`);
check("the 'restore first' line is gone", !(await shown("#n4-na")));
await js(`document.querySelector("#s4-about summary").click(); true`);
check("one line about private, not two (About this LEZ account, opened)", (await shown("#s4-private")) && !(await shown("#n4-private")) && (await shown("#s4-rm-open")));
await js(`document.querySelector("#s4-about summary").click(); true`);
await shot("faucet", "#s4-fund");
await waitFor("the balance shows them", `document.getElementById("n4-accts").innerText.includes("LEZ: 10,000,000")`, 20000);
check("the faucet's answer stays, its button doesn't come back", (await shown("#s4-faucet-m")) && !(await shown("#s4-faucet")));

// ---- Send ----
await click("#n4-send");
await waitFor("Send opens its panel (no 'not available' line)", `document.getElementById("s4-send").offsetParent !== null && document.getElementById("n4-na").offsetParent === null`);
check("…right under the Send and Receive buttons, as the Logos Send opens under its own", await js(`(() => { const r = document.getElementById("n4-send").parentElement, s = document.getElementById("s4-send");
  return !!(r.compareDocumentPosition(s) & Node.DOCUMENT_POSITION_FOLLOWING) && s.getBoundingClientRect().top >= r.getBoundingClientRect().bottom; })()`));
check("the send card: To (with Scan), Amount, Send, and one short line; no test notes in it", await js(`(() => { const c = document.getElementById("s4-send");
  return [...c.querySelectorAll("label")].map(l => l.textContent).join("|") === "To: an account or a name|Amount, in LEZ" && c.querySelectorAll(".note").length === 0
    && [...c.querySelectorAll("p.runs")].map(p => p.textContent).join("|") === "Public, on the LEZ 0.4 test network."; })()`));
await shot("send-open", "#s4-send");
await ctl("balance", { account: "Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB", amount: 5 });
await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"); await val("#s4-amt", "250,000");
const p3 = await pressNow("#s4-send-go");
check("Send: 'Sending…' at once", p3 === "Sending…|true", p3);
await shot("sending", "#s4-send");
await waitFor("then: in a block, said plainly", `document.getElementById("s4-send-m").textContent === "Sent 250,000 to Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB. It is in a block."`, 20000);
await val("#s4-to", "Public/" + "2".repeat(44)); await val("#s4-amt", "5");
await click("#s4-send-go");
await waitFor("an account the network hasn't seen: refused with what to do instead", `/can only be paid by its public key/.test(document.getElementById("s4-send-m").textContent) && document.getElementById("s4-send-m").className === "msg bad"`);

// ---- Scan: To filled from another phone's LEZ Receive code; anything else gets one plain line ----
const PAIR = "Public/BKgnBsexZxbX4Y1m6b586GEGLTSBgH9V1Vk723tCNLtN " + "cd".repeat(32);   // an account and its key (rc3: 64 hex), as LEZ Receive gives them
const PAIR041 = "Public/4AE9agDJwgaZvPX6Z33erD7uBQ94oafAZGWVyQpeUV9h 00" + "cd".repeat(32);  // the same on LEZ 0.4.1 (66 hex)
check("Send: To has a Scan button beside it, 44 px", (await shown("#s4-scan")) && (await tall("#s4-scan"))
  && (await js(`document.getElementById("s4-scan").previousElementSibling.id === "s4-to"`)));
const scanPress = async (what) => { const n = await js(`window.__scans || 0`); const r = await pressNow("#s4-scan");
  check(what + ": Scan says 'Scanning…' at once and opens the scanner", r === "Scanning…|true" && (await js(`window.__scans`)) === n + 1, r); };
const scanBack = () => js(`(() => { const b = document.getElementById("s4-scan"); return b.textContent === "Scan" && !b.disabled; })()`);
const scanLine = () => js(`(() => { const m = document.getElementById("s4-scan-m"); return m.hidden ? "" : m.className + "|" + m.textContent; })()`);
await val("#s4-to", ""); await val("#s4-amt", "");
await scanPress("a Logos address");
await js(`window.logosScanned(${JSON.stringify("ab".repeat(32))}); true`);
check("…a Logos wallet address: one plain line saying what it is and where it belongs; To stays empty; Scan is back",
  (await scanLine()) === "msg bad|That's a Logos wallet address, for Logos coins: LEZ can't go to it. Ask for their LEZ account (the code on their LEZ Receive)."
  && (await js(`document.getElementById("s4-to").value`)) === "" && (await scanBack()), await scanLine());
await shot("scan-logos-refused", "#s4-send");
await scanPress("a messaging address");
await js(`window.logosScanned("msg:" + "ef".repeat(32)); true`);
check("…a messaging address: refused, plainly", /^msg bad\|That's a messaging address, for Messages: LEZ can't go to it\./.test(await scanLine()) && (await scanBack()));
await scanPress("other text");
await js(`window.logosScanned("https://example.com/pay?to=me"); true`);
check("…anything else: 'That code isn't a LEZ account'", (await scanLine()) === "msg bad|That code isn't a LEZ account. Ask them for the code on their LEZ Receive." && (await scanBack()));
await scanPress("this phone's own code");
await js(`window.logosScanned("Public/" + ${JSON.stringify(MAIN)}); true`);
check("…this phone's own account: said, not filled", /^msg bad\|That's this phone's own LEZ account\./.test(await scanLine()) && (await js(`document.getElementById("s4-to").value`)) === "");
await val("#s4-to", "typed before"); await val("#s4-amt", "3");
await scanPress("a cancelled scan");
await js(`window.logosScanFailed(""); true`);
check("…cancelled: nothing changes (To and Amount as they were, no line), Scan is back", (await js(`document.getElementById("s4-to").value + "|" + document.getElementById("s4-amt").value`)) === "typed before|3"
  && (await scanLine()) === "" && (await scanBack()));
await scanPress("the camera refused");
await js(`window.logosScanFailed("The camera isn't allowed for this app."); true`);
check("…the scanner's own reason, when it gives one", (await scanLine()) === "msg bad|The camera isn't allowed for this app." && (await scanBack()));
check("a LEZ 0.4.1 Receive code (its key is 66 hex) is a LEZ account too, here and on the Logos Send's Scan",
  await js(`(() => { const r = window.SIGN04.readScan(${JSON.stringify(PAIR041)}, false), n = window.SIGN04.readScan(${JSON.stringify(PAIR041)}, true);
    return r.value === ${JSON.stringify(PAIR041)} && n.value === "Public/4AE9agDJwgaZvPX6Z33erD7uBQ94oafAZGWVyQpeUV9h" && parseScan(${JSON.stringify(PAIR041)}).kind === "lez"; })()`));
await val("#s4-to", ""); await val("#s4-amt", "");
await scanPress("another phone's LEZ Receive code");
await js(`window.SIGN04.load(); window.NET04.reload(); document.dispatchEvent(new Event("visibilitychange")); true`);   // (the app back from the scanner: the Wallet reads again)
await sleep(800);
await js(`window.logosScanned(${JSON.stringify(PAIR)}); true`);
check("…To filled with the account and its key, said in one line, the amount next; Scan is back",
  (await js(`document.getElementById("s4-to").value`)) === PAIR && (await scanLine()) === "msg ok|Scanned Public/BKgnBs…NLtN, with its key. Check it, then enter the amount."
  && (await js(`document.activeElement && document.activeElement.id === "s4-amt"`)) && (await scanBack()), await scanLine());
await shot("scan-filled", "#s4-send");
await val("#s4-amt", "12");
const p3s = await pressNow("#s4-send-go");
check("Send: 'Sending…' at once", p3s === "Sending…|true", p3s);
await waitFor("then: sent to the scanned account (by its key, a first payment), in a block; the key isn't repeated in the line",
  `document.getElementById("s4-send-m").textContent === "Sent 12 to Public/BKgnBsexZxbX4Y1m6b586GEGLTSBgH9V1Vk723tCNLtN. It is in a block." && document.getElementById("s4-send-m").className === "msg ok"`, 20000);
await shot("scan-sent", "#s4-send");
check("the send panel: 44 px, fits", (await tall("#s4-send button, #s4-send input")) && (await fits()));
await shot("send", "#s4-send");
await ctl("mode", { mode: "lose_send" });           // the network takes it, its answer is lost on the way back
await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"); await val("#s4-amt", "7");
await click("#s4-send-go");
await waitFor("an answer lost after the send went out: 'It may have been sent. Check this account's balance before you try again.'",
  `document.getElementById("s4-send-m").textContent === "It may have been sent. Check this account's balance before you try again." && document.getElementById("s4-send-m").className === "msg bad"`, 20000);
check("…and the same press isn't there to make again: To and Amount are emptied", (await js(`document.getElementById("s4-to").value + "|" + document.getElementById("s4-amt").value`)) === "|");
await ctl("mode", { mode: "ok" });
await sleep(1500);
check("…said once, under the button, not again at the top", !(await shown("#s4-unsure")));
await cdp("Page.navigate", { url: BASE + "/" });             // a page that didn't follow that send (reloaded, or locked meanwhile)
await waitFor("unlocked again after a reload", `!document.getElementById("v-open").hidden`);
await waitFor("…it says at the top what may have been sent", `document.getElementById("s4-unsure").offsetParent !== null && document.getElementById("s4-unsure").textContent
  === "Send of 7 to Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB: It may have been sent. Check this account's balance before you try again."`, 40000);
await shot("send-unsure-after-reload", "#s4-unsure");
await shot("send-unsure", "#s4-send");

// ---- Receive ----
await click("#n4-recv");
await waitFor("Receive: the account and its public key, its QR code", `document.getElementById("s4-recv").offsetParent !== null && document.getElementById("s4-acct").textContent === "Public/" + ${JSON.stringify(MAIN)}
  && document.querySelector("#s4-qr .qr svg") && /^[0-9a-f]{64}$/.test(document.getElementById("s4-pk").textContent)`);
const PK = await text("#s4-pk");
check("the QR code is of the account and its key, as one item", (await js(`document.querySelector("#s4-qr .qr").dataset.text`)) === "Public/" + MAIN + " " + PK);
check("one Copy for both", (await js(`[...document.querySelectorAll("#s4-recv button")].map(b => b.textContent).join("|")`)) === "Copy the address and key");
check("Copy, 44 px, fits", (await tall("#s4-recv button")) && (await fits()));
await shot("receive", "#s4-recv");

// ---- no name yet: a one-line card on the Wallet (one chevron, from the CSS) and a dot on Wallet settings; ✕ puts both away ----
await waitFor("no LNS name yet: 'Add a name so people can pay you by name' on the Wallet, a dot on the gear", `document.getElementById("n-name").offsetParent !== null
  && document.getElementById("n-name-go").textContent === "Add a name so people can pay you by name" && document.getElementById("go-wallet-set").classList.contains("dot")
  && document.getElementById("go-wallet-set").getAttribute("aria-label") === "Wallet settings: a name to add"`);
check("one chevron on the card (the CSS adds it; none in the text)", (await js(`(document.getElementById("n-name-go").textContent + getComputedStyle(document.getElementById("n-name-go"), "::after").content).split("\u203a").length - 1`)) === 1);
check("the card and its ✕: 44 px, ✕ labelled for TalkBack", (await tall("#n-name button")) && (await js(`document.getElementById("n-name-x").getAttribute("aria-label")`)) === "Dismiss the reminder to add a name");
await click("#n-name-go");
await waitFor("it opens Settings > Names", `!document.getElementById("page-settings").hidden && document.getElementById("h-settings").textContent === "Names" && document.getElementById("s-lns").offsetParent !== null`);
await js(`closeSettings(); true`);
await click("#n-name-x");
check("✕: the card and the dot go", (await js(`document.getElementById("n-name").hidden && !document.getElementById("go-wallet-set").classList.contains("dot") && document.getElementById("go-wallet-set").getAttribute("aria-label") === "Wallet settings"`)));
check("…and stay away on this device", (await js(`localStorage.getItem("name-nudge-off")`)) === "1");
await js(`localStorage.removeItem("name-nudge-off"); nameNudgeOff = false; true`);
// a name the phone holds on another registry (the card's own LEZ 0.4 account has none, Your name says "No name yet"):
// Settings > Names lists it, so no card and no dot (Jef 2026-11-28: the card showed while Names listed `android`)
await post("/api/wallet/net04/nft", { add_name: "android" }, session);
await click("#nav-wallet"); await click("#wv-nft");   // (NFTs: in the Wallet)
await waitFor("(NFTs read: Names lists android)", `(window.NFT04.namesKnown() || []).includes("android")`);
await click("#nav-wallet");
await waitFor("Names lists a name (another registry): no 'Add a name' card, no dot", `document.getElementById("n-name").hidden && !document.getElementById("go-wallet-set").classList.contains("dot")
  && (window.NFT04.namesKnown() || []).includes("android")`);
check("…while this phone's own LEZ 0.4 account still has no name of its own", !(await get("/api/wallet/lez04", session)).name);
await post("/api/wallet/net04/nft", { remove_name: "android" }, session);
await click("#nav-wallet"); await click("#wv-nft");   // (NFTs: in the Wallet)
await waitFor("(NFTs read: Names lists none)", `Array.isArray(window.NFT04.namesKnown()) && window.NFT04.namesKnown().length === 0`);
await click("#nav-wallet");
await waitFor("…and with that name gone (Names lists none): the card again", `!document.getElementById("n-name").hidden && document.getElementById("go-wallet-set").classList.contains("dot")`);

// ---- Your name: a name for this phone's own account, the name only ----
await js(`openSettings("s-lns"); true`);
await waitFor("Settings > Your name: the phone's account, the name box, what it takes", `document.getElementById("n4n-none").offsetParent !== null
  && document.getElementById("n4n-acct").textContent === "Public/" + ${JSON.stringify(MAIN)} && /About 20 minutes/.test(document.getElementById("n4n-what").innerText)
  && /deposit of 1,000,000 test LEZ/.test(document.getElementById("n4n-what").innerText)`, 15000);
check("no public key asked: one box, the name", (await js(`[...document.querySelectorAll("#n4n-none input")].map(i => i.id).join()`)) === "lns-in");
check("the 61 MB list's line is left out once the list is on the phone (the stand-in's is)", await js(`document.getElementById("n4n-list").hidden`));
check("Your name: 44 px, fits", (await tall("#s-lns button:not([hidden]), #s-lns input")) && (await js(`document.documentElement.scrollWidth <= innerWidth`)));
await shot("your-name", "#s-lns");
await val("#lns-in", "abcd");
await click("#n4n-go");
await waitFor("a four-character name: refused before anything is sent", `/5 to 32 characters/.test(document.getElementById("n4n-m").textContent)`);
await val("#lns-in", "phone-name");
const pn = await pressNow("#n4n-go");
check("Register: 'Checking phone-name…' at once", pn === "Checking phone-name…|true", pn);
await waitFor("then registered, and pointed at this phone", `document.getElementById("n4n-has").offsetParent !== null && document.getElementById("n4n-name").textContent === "phone-name"`, 30000);
check("the server has it as the phone's name", (await get("/api/wallet/lez04", session)).name === "phone-name");
await shot("your-name-done", "#s-lns");
await js(`closeSettings(); true`);
await js(`openSettings(); true`);
await waitFor("Settings' list says the name", `document.querySelector("#go-name small").textContent === "phone-name"`);
await js(`closeSettings(); true`);

// ---- NFTs: Claim NFT (free) ----
await ctl("register", { name: "slowclaim", owner: MAIN });
await ctl("register", { name: "abcd", owner: MAIN });
await ctl("nft", { account: MAIN, program: PROGRAM, hex: "01" + "f00cbb50684466efb7410aa2097f6bcc3a07d0d2ad8acbe8d655373f619219c2" + "02" + "00".repeat(15) });
await post("/api/wallet/net04/nft", { add_name: "slowclaim" }, session);
await post("/api/wallet/net04/nft", { add_name: "abcd" }, session);
await post("/api/wallet/net04/nft", { add_program: PROGRAM, label: "Test chain NFTs" }, session);
await click("#nav-wallet"); await click("#wv-nft");   // (NFTs: in the Wallet)
await waitFor("NFTs say what they can do here now", `/Receiving and sending NFTs here are public/.test(document.getElementById("n4-col-mode").textContent)`, 45000);
// the names the wallet holds are in Settings > Names now (Jef 2026-11-28); their cards are tiles on NFTs
await js(`openSettings("s-lns"); true`);
await waitFor("Settings > Names: the names you hold", `document.getElementById("n4-names-box").offsetParent !== null`);
await waitFor("a name the wallet holds with no NFT: Claim NFT (free), and who pays the fee", `(() => { const b = document.querySelector('#n4-names [data-name="slowclaim"]');
  return !!b && /No NFT claimed for this name yet\\./.test(b.innerText) && /Held by your account Public .{6}….{4}, which pays the network fee\\. The NFT itself is free\\./.test(b.innerText)
    && [...b.querySelectorAll("button")].some(x => x.textContent === "Claim NFT (free)"); })()`, 70000);   // (the page reads Collectibles every 30 s)
await waitFor("a four-character name: locked, no Claim", `(() => { const b = document.querySelector('#n4-names [data-name="abcd"]'); return !!b && /Locked \\(one to four characters\\)/.test(b.innerText) && !b.querySelector("[data-claim]"); })()`, 70000);   // (the page reads every 30 s; a slow CI runner may need two rounds)
check("the Claim button is 44 px, nothing past the screen", (await tall("#n4-names button")) && (await fits()));
await shot("claim-button", '#n4-names [data-name="slowclaim"]');
const p4 = await pressNow('#n4-names [data-claim="slowclaim"]');
check("Claim: 'Claiming…' at once, can't be pressed twice", p4 === "Claiming…|true", p4);
await waitFor("then the job's progress, in fixed words", `/^(Claiming slowclaim's NFT|Reading the|Sending it with its fixed fee cap|Starting|Sent|Getting the list)/.test(document.querySelector('#n4-names [data-name="slowclaim"] .msg').textContent)`, 10000);
await shot("claiming", '#n4-names [data-name="slowclaim"]');
await waitFor("then: claimed, and the card is drawn", `(() => { const b = document.querySelector('#n4-names [data-name="slowclaim"]'); return !!b && !!b.querySelector("canvas[data-drawn]") && /Its NFT, held for it by the LNS registry/.test(b.innerText); })()`, 45000);
check("the card is labelled with the name", (await js(`document.querySelector('#n4-names [data-name="slowclaim"] canvas').getAttribute("aria-label")`)) === "LNS name card: slowclaim");
await shot("claimed-card", '#n4-names [data-name="slowclaim"] canvas');
await js(`closeSettings(); true`); await click("#nav-wallet"); await click("#wv-nft");   // (NFTs: in the Wallet)
await waitFor("on NFTs: slowclaim's card is a tile", `!!document.querySelector('#n4-grid [data-key="name:slowclaim"] canvas[data-drawn]')`, 20000);

// ---- an NFT the phone holds: Send; Receive ----
await waitFor("the phone's NFT: a tile", `[...document.querySelectorAll("#n4-grid .n4-tile")].some(b => /this phone/.test(b.innerText))`, 45000);
await js(`[...document.querySelectorAll("#n4-grid .n4-tile")].find(b => /this phone/.test(b.innerText)).click(); true`);
await waitFor("the phone's NFT, with Send", `(() => { const t = document.getElementById("n4-groups"); return !document.getElementById("n4-detail").hidden && /this phone/.test(t.innerText) && [...t.querySelectorAll("button")].some(b => b.textContent === "Send"); })()`, 15000);
await js(`[...document.querySelectorAll("#n4-groups button")].find(b => b.textContent === "Send").click(); true`);
await waitFor("the send sheet: To with Scan beside it, and Send NFT", `[...document.querySelectorAll("#n4-groups button")].some(b => b.textContent === "Send NFT" && b.offsetParent !== null)
  && (document.querySelector("#n4-groups [data-sheet] .pwrow button") || {}).textContent === "Scan" && document.querySelector("#n4-groups [data-sheet] .pwrow").offsetParent !== null`);
const nftScan = () => js(`(() => { const b = document.querySelector("#n4-groups [data-sheet] .pwrow button"); b.click(); return b.textContent + "|" + b.disabled; })()`);
const nftNow = () => js(`(() => { const w = document.querySelector("#n4-groups [data-sheet]"), m = w.querySelector("p.msg"), b = w.querySelector(".pwrow button");
  return { to: w.querySelector(".pwrow input").value, said: m.hidden ? "" : m.className + "|" + m.textContent, btn: b.textContent + "|" + b.disabled, open: w.querySelector(".pwrow").offsetParent !== null }; })()`);
const nftRedraw = async (why) => { await js(`document.querySelector("#n4-groups [data-sheet] .pwrow input").dataset.old = "1"; document.dispatchEvent(new Event("visibilitychange")); true`);
  await waitFor(why, `!document.querySelector("#n4-groups input[data-old]") && !!document.querySelector("#n4-groups [data-sheet] .pwrow input")`, 20000); };
let ns = await nftScan();
check("NFT Send's Scan: 'Scanning…' at once", ns === "Scanning…|true", ns);
await js(`window.logosScanned(${JSON.stringify("ab".repeat(32))}); true`);
let nv = await nftNow();
check("…a Logos wallet address: one plain line in the sheet, To empty, Scan back", nv.said === "msg bad|That's a Logos wallet address, for Logos coins: an NFT can't go to it. Ask for their LEZ account (the code on their LEZ Receive)."
  && nv.to === "" && nv.btn === "Scan|false", nv);
await nftScan(); await js(`window.logosScanFailed(""); true`);
nv = await nftNow();
check("…cancelled: nothing changes", nv.to === "" && nv.said === "" && nv.btn === "Scan|false", nv);
await nftScan();
await nftRedraw("(the app back from the scanner: NFTs read again, the details drawn again)");
nv = await nftNow();
check("…drawn again while the scanner is open: the sheet stays open, Scan still 'Scanning…'", nv.open && nv.btn === "Scanning…|true", nv);
await js(`window.logosScanned("Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB " + "cd".repeat(32)); true`);   // (a Receive code: an NFT goes to the account, the key is left out)
nv = await nftNow();
check("…a LEZ Receive code: To filled with the account only, said in one line, Scan back", nv.to === "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"
  && nv.said === "msg ok|Scanned Public/Fx1yhU…r1QB. Check it, then send." && nv.btn === "Scan|false", nv);
await nftRedraw("(NFTs read again with the sheet filled)");
nv = await nftNow();
check("…drawn again: still open, with what was scanned and its line", nv.open && nv.to === "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB" && /^msg ok\|Scanned/.test(nv.said), nv);
check("the sheet: 44 px, fits", (await tall("#n4-groups button, #n4-groups input")) && (await fits()));
await shot("nft-send-sheet", "#n4-groups");
const p5 = await js(`(() => { const b = [...document.querySelectorAll("#n4-groups button")].find(b => b.textContent === "Send NFT"); b.click(); return b.textContent + "|" + b.disabled; })()`);
check("Send NFT: 'Sending…' at once", p5 === "Sending…|true", p5);
await waitFor("then: sent, in a block, said above the list", `document.getElementById("n4-send-m").textContent === "Sent to Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB. It is in a block."`, 20000);
await waitFor("the NFT has left this phone's account", `!/this phone/.test(document.getElementById("n4-groups").innerText)`, 40000);
await shot("nft-sent", "#n4-send-m");
await js(`document.getElementById("n4-more").open = true; true`);                    // (Receive is under More)
await waitFor("Receive an NFT: offered for the listed program", `document.getElementById("n4-recv-open").offsetParent !== null`);
await click("#n4-recv-open");
await val("#n4-recv-def", ART);
const p6 = await pressNow("#n4-recv-go");
check("Make my account ready: 'Getting ready…' at once", p6 === "Getting ready…|true", p6);
await waitFor("then: which account to give the sender", `/^Ready\\. Give the sender Public\\/[1-9A-HJ-NP-Za-km-z]{32,44}: it takes this collection now\\.$/.test(document.getElementById("n4-recv-m").textContent)`, 20000);
check("the Receive sheet: 44 px, fits", (await tall("#n4-recv button, #n4-recv input, #n4-recv select")) && (await fits()));
await shot("nft-receive", "#n4-recv");

// ---- Remove the LEZ 0.4 accounts from this phone: the PIN typed again ----
await click("#nav-wallet");
await js(`document.getElementById("s4-about").open = true; true`);                 // (About this LEZ account)
await waitFor("Remove is offered once the accounts are here", `document.getElementById("s4-rm-open").offsetParent !== null && document.getElementById("s4-rm-f").offsetParent === null`);
await click("#s4-rm-open");
await val("#s4-rm-pin", "135799");
const p7 = await pressNow("#s4-rm-go");
check("Remove: 'Removing…' at once", p7 === "Removing…|true", p7);
await waitFor("a wrong PIN: said, nothing removed", `/^Wrong PIN\./.test(document.getElementById("s4-rm-m").textContent) && document.getElementById("s4-rm-go").textContent === "Remove from this phone"`);
check("…the PIN box is emptied, the server still has the accounts", (await js(`document.getElementById("s4-rm-pin").value`)) === "" && (await get("/api/wallet/lez04", session)).ready);
check("the Remove sheet: 44 px, fits", (await tall("#s4-rm button, #s4-rm input")) && (await fits()));
await shot("remove", "#s4-rm");
await val("#s4-rm-pin", PIN);
await click("#s4-rm-go");
await waitFor("the right PIN: removed, and the set-up card is back (the phrase box only on a tap)", `/^Removed\. This phone has no LEZ 0\.4 accounts now\./.test(document.getElementById("s4-restore-m").textContent)
  && document.getElementById("s4-restore-m").offsetParent !== null && document.getElementById("s4-setup").offsetParent !== null
  && document.getElementById("s4-restore").offsetParent === null && document.getElementById("s4-rm").offsetParent === null`, 15000);
check("the server has none either", (await get("/api/wallet/lez04", session)).stored === false);
await shot("removed", "#s4-setup");

// ---- the phone's own wallet: Create a new wallet, all the way ----
let words = [];
for (let i = 0; i < 5; i++) {                       // (the stand-in tool fails any phrase with "zoo" on purpose: ask again)
  await click("#s4-new");
  await waitFor("a new phrase shown", `document.querySelectorAll("#s4-words li").length === 24`);
  words = await js(`[...document.querySelectorAll("#s4-words li")].map(l => l.textContent)`);
  if (!words.includes("zoo")) break;
  await click("#s4-c-cancel");
}
check("24 words of the BIP-39 list's form, different from the desktop's", words.length === 24 && words.every(w => /^[a-z]{3,8}$/.test(w)) && words.join(" ") !== PHRASE);
await click("#s4-c-done");
await waitFor("asked for two words", `document.getElementById("s4-c-check").offsetParent !== null`);
const at = await js(`[document.getElementById("s4-c-l1").textContent, document.getElementById("s4-c-l2").textContent].map(t => Number(t.split(" ")[1]) - 1)`);
await val("#s4-c-w1", " " + words[at[0]].toUpperCase() + " "); await val("#s4-c-w2", words[at[1]]);
const p9 = await pressNow("#s4-c-go");
check("the right words: 'Creating…' at once", p9 === "Creating…|true", p9);
await waitFor("the phone's own wallet is ready; the backup prompt shows", `/^Your LEZ 0\\.4 wallet is ready\\. This phone sends from Public\\//.test(document.getElementById("s4-restore-m").textContent)
  && document.getElementById("s4-c-bk").offsetParent !== null && document.getElementById("s4-setup").offsetParent === null && document.getElementById("s4-create").offsetParent === null`, 20000);
const own = await get("/api/wallet/lez04", session);
check("a wallet of its own: another account than the desktop's", own.ready && own.account !== MAIN, own.account);
check("the phrase went out once, to the restore route, and is nowhere in the page now", bodies.filter(b => b.body.includes(words.join(" "))).length === 1
  && bodies.find(b => b.body.includes(words.join(" "))).url.endsWith("/api/wallet/lez04/restore")
  && !(await js(`document.documentElement.outerHTML.includes(${JSON.stringify(words.slice(0, 3).join(" "))}) || document.querySelectorAll("#s4-words li").length > 0`)));
check("the screen back to normal", !(await secureNow()));
check("the backup prompt: 44 px, fits", (await tall("#s4-c-bk button")) && (await fits()));
await shot("create-backup-prompt", "#s4-c-bk");
await click("#s4-c-bk-later");
await waitFor("Later: a 'Back up needed' line stays until a backup holds this wallet", `document.getElementById("s4-bk-needed").offsetParent !== null && document.getElementById("s4-c-bk").offsetParent === null`);
await shot("backup-needed", "#s4-bk-needed");

// ---- made from this wallet's own keys (KEY-DERIVATION.md): Remove, then the card's first choice ----
await click("#s4-rm-open"); await val("#s4-rm-pin", PIN); await click("#s4-rm-go");
await waitFor("removed again: the card is back", `document.getElementById("s4-setup").offsetParent !== null`, 15000);
check("after a Remove nothing is made by itself (the server marked it)", (await get("/api/wallet/lez04", session)).auto_off === true);
const p10 = await pressNow("#s4-derive");
check("Make it from this wallet's keys: 'Making…' at once", p10 === "Making…|true", p10);
await waitFor("made: this phone's account, and where it came from", `/^Made\\. This phone sends from Public\\//.test(document.getElementById("s4-restore-m").textContent)
  && /Made from this wallet's own keys: an app backup brings it back together with the Logos coins\\./.test(document.getElementById("s4-origin").textContent)
  && document.getElementById("s4-setup").offsetParent === null`, 20000);
const dv = await get("/api/wallet/lez04", session);
check("the server: ready, derived, the mark cleared", dv.ready && dv.derived === true && dv.auto_off === false, dv);
await shot("derived", "#s4-origin");
await click("#s4-rm-open");
check("Remove on a derived account: says what brings it back (no phrase of its own to type)",
  /"Make it from this wallet's keys" brings them back/.test(await js(`document.getElementById("s4-rm-n").textContent`)));
await val("#s4-rm-pin", PIN); await click("#s4-rm-go");
await waitFor("removed: 'Make it from this wallet's keys' brings it back, not 'Use a recovery phrase'",
  `/^Removed\\. This phone has no LEZ 0\\.4 account now, and none is made by itself\\. "Make it from this wallet's keys"/.test(document.getElementById("s4-restore-m").textContent)`, 15000);
await click("#s4-derive");
await waitFor("…and pressing it brings the same account back", `/^Made\\. This phone sends from Public\\//.test(document.getElementById("s4-restore-m").textContent)`, 20000);
check("…the same account", (await get("/api/wallet/lez04", session)).account === dv.account);

// ---- a lock: nothing of it stays ----
await val("#s4-to", "typed, not sent");
await js(`lockedNow(); true`);
await waitFor("locked: the page loaded again, into the lock screen", `!document.getElementById("v-locked").hidden && !document.documentElement.classList.contains("relock")`);
const left = await js(`(() => { const h = document.documentElement.outerHTML; return { acct: h.includes(${JSON.stringify(MAIN)}), typed: (document.getElementById("s4-to") || {}).value || "", canvas: document.querySelectorAll("canvas").length }; })()`);
check("locked: no account, no typed text, no card left", !left.acct && !left.typed && left.canvas === 0, left);
check("no page errors", errors.length === 0, errors);
stop();
console.log("all checks passed" + (SHOTS ? ` (screenshots in ${SHOTS})` : ""));
process.exit(0);
