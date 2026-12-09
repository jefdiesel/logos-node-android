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

// what a person sees on the Wallet: the text of every visible element and the value of every visible field, under
// #page-main (a closed Details hides what is in it: checkVisibility, as for "About this LEZ account" below)
const SEEN = `(() => { const out = [], root = document.getElementById("page-main"), w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  for (let n; (n = w.nextNode());) { const p = n.parentElement; if (p && p.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true })) out.push(n.textContent); }
  for (const i of root.querySelectorAll("input, textarea")) if (i.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true })) out.push(i.value);
  return out.join(" "); })()`;
const RAW = /Public\/[1-9A-HJ-NP-Za-km-z]{20,}|[1-9A-HJ-NP-Za-km-z]{32,44}|[0-9a-fA-F]{64}/;
// no full address (with or without "Public/") and no 64-hex string in view, and never "LEZ 0.4", outside Details
const plainView = async (where) => { const t = await js(SEEN), raw = RAW.exec(t), v04 = /LEZ 0\.4/.exec(t);
  check(where + ": no full address or key in view, no 'LEZ 0.4'", !raw && !v04, { raw: raw && raw[0], v04: !!v04, near: (raw || v04) ? t.slice(Math.max(0, (raw || v04).index - 120), (raw || v04).index + 80) : "" }); };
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
check("the card: 'Set up LEZ', then 'Make it from this wallet's keys', 'Create new' and 'Restore with a phrase'",
  await js(`(() => { const c = document.getElementById("s4-setup"), b = [...c.querySelectorAll("button")].map(x => x.textContent);
    return c.querySelector("h3").textContent === "Set up LEZ" && b.join("|") === "Make it from this wallet's keys|Create new|Restore with a phrase"; })()`));
// Jef 2026-11-28 ("it has a wallet"): nothing on the Wallet may say the app has no wallet while it shows the Logos
// coins; the LEZ 0.4 part says it is a separate network with its own account
check("no 'set up your wallet' wording anywhere on the Wallet",
  !(await js(`/set up (your|the) (LEZ 0\.4 )?wallet/i.test(document.getElementById("v-open").innerText)`)));
// (owner 2026-12-09, "too much blabber beta … no init wallet": no paragraph about the network; with no wallet yet, Set up
// leads, and there is no Send or Receive to press that would then show nothing)
check("no wallet yet: Set up leads; Send and Receive aren't offered, so Receive can't show a blank",
  !(await shown("#n4-send")) && !(await shown("#n4-receive")) && !(await shown("#s4-recv")) && !(await shown("#s4-send"))
  && (await js(`document.getElementById("s4-setup").getBoundingClientRect().top < document.getElementById("n4-accts").getBoundingClientRect().top + 1`)));
check("no paragraph about the network on the Wallet", !(await js(`/reset now and then|separate test network|Balances are read/.test(document.getElementById("page-main").innerText)`)));
await plainView("no wallet yet");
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
check("the view can't open Receive before there is a wallet (panel says no)", !(await js(`window.SIGN04.panel("recv")`)) && !(await shown("#s4-recv")));
await js(`window.SIGN04.setup(); true`);
check("'Set up LEZ first' goes to the card (no phrase box opened)", (await shown("#s4-setup")) && !(await shown("#s4-restore")) && (await js(`document.activeElement && document.activeElement.id === "s4-derive"`)));
// when the node wallet's keys aren't here yet (fresh phone): hide "Make it from this wallet's keys", make "Create new" primary, no red error
check("no node keys yet: 'Make it from this wallet's keys' hidden, 'Create new' primary, 'Restore with a phrase' stays, no red line",
  await js(`(() => { const orig = window.SIGN04.view();
    window.SIGN04.render(Object.assign({}, orig, { node_keys: false, auto_error: "This wallet's keys aren't here yet: start the node once (Settings → Node), then try again." }));
    const vis = [...document.querySelectorAll("#s4-setup button")].filter(b => !b.hidden).map(b => b.textContent);
    const ok1 = document.getElementById("s4-auto-m").hidden && document.getElementById("s4-derive").hidden
      && document.getElementById("s4-new").classList.contains("primary") && !document.getElementById("s4-derive").classList.contains("primary")
      && vis.join("|") === "Create new|Restore with a phrase";
    window.SIGN04.render(Object.assign({}, orig, { node_keys: true, auto_error: "Something else went wrong." }));
    const ok2 = !document.getElementById("s4-auto-m").hidden && !document.getElementById("s4-auto-m").classList.contains("bad")
      && !document.getElementById("s4-derive").hidden && document.getElementById("s4-derive").classList.contains("primary")
      && !document.getElementById("s4-new").classList.contains("primary");
    window.SIGN04.render(orig);
    return ok1 && ok2; })()`));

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
check("it says, in one line, what is kept", /The phrase isn't kept: only the keys made from it stay on this phone\./.test(card)
  && /Anyone who has the phrase controls the wallet/.test(card));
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
await waitFor("Restored: 'Wallet ready. Address 72ct…1gp3.' (the address short)", `/^Wallet ready\\. Address [1-9A-HJ-NP-Za-km-z]{4}…[1-9A-HJ-NP-Za-km-z]{4}\\.$/.test(document.getElementById("s4-restore-m").textContent)`, 20000);
const v = await get("/api/wallet/lez04", session);
const MAIN = v.account;
check("the phrase went out once, to the restore route, lowercase, single-spaced", bodies.filter(b => b.body.includes("sausage")).length === 1
  && bodies.find(b => b.body.includes("sausage")).url.endsWith("/api/wallet/lez04/restore") && bodies.find(b => b.body.includes("sausage")).body === JSON.stringify({ phrase: PHRASE }));
check("the box emptied as the restore went: the screen back to normal", !(await secureNow()) && (await js(`(window.__secure || []).includes(true)`)));
check("the phrase is nowhere in the page now", !(await js(`document.documentElement.outerHTML.includes("sausage") || [...document.querySelectorAll("textarea,input")].some(i => /sausage/i.test(i.value))`)));
await waitFor("the card goes; Send and Receive show; Get free test LEZ shows, with no note under it", `document.getElementById("s4-restore").offsetParent === null && document.getElementById("s4-setup").offsetParent === null && document.getElementById("s4-faucet").offsetParent !== null
  && document.getElementById("s4-faucet-n").offsetParent === null && document.getElementById("n4-send").offsetParent !== null && document.getElementById("n4-receive").offsetParent !== null`);
await waitFor("the Wallet shows the restored account's card: its address short, with Copy, and one 'Test' tag", `(() => { const c = document.querySelector('#n4-accts [data-id=${JSON.stringify(MAIN)}]');
  return !!c && c.querySelector(".n4-sh").textContent === ${JSON.stringify(MAIN.slice(0, 4) + "…" + MAIN.slice(-4))} && [...c.querySelectorAll("button")].map(b => b.textContent).join() === "Copy"
    && [...c.querySelectorAll(".n4-tag")].map(t => t.textContent).join() === "Test"; })()`, 20000);
check("private: not on this phone yet (under 'About this LEZ account', closed)", (await js(`document.getElementById("s4-private").textContent`)) === "Private sends and balances: not on this phone yet."
  && (await shown("#s4-about")) && !(await js(`document.getElementById("s4-about").open`)) && !(await js(`document.getElementById("s4-private").checkVisibility()`)));
await shot("restored", "#s4-fund");

// ---- the faucet ----
const p2 = await pressNow("#s4-faucet");
check("Get free test LEZ: 'Asking the faucet…' at once", p2 === "Asking the faucet…|true", p2);
await waitFor("then: the amount, sent to you", `document.getElementById("s4-faucet-m").textContent === "10,000,000 test LEZ sent to you. They show in a moment." && document.getElementById("s4-faucet-m").className === "msg ok"`);
check("the 'restore first' line is gone", !(await shown("#n4-na")));
await js(`document.querySelector("#s4-about summary").click(); true`);
check("one line about private, not two (About this LEZ account, opened)", (await shown("#s4-private")) && !(await shown("#n4-private")) && (await shown("#s4-rm-open")));
await js(`document.querySelector("#s4-about summary").click(); true`);
await shot("faucet", "#s4-fund");
await waitFor("the balance shows them, big, first on the card; 'Updated' and a time under it", `(() => { const c = document.querySelector('#n4-accts [data-id=${JSON.stringify(MAIN)}]');
  return !!c && c.querySelector(".n4-big").textContent === "10,000,000LEZ" && /^Updated \\d{1,2}:\\d{2}/.test(c.querySelector(".n4-when").textContent); })()`, 20000);
await plainView("the account card");
// the visibility check can go red: a full address in view is caught, one under a closed Details is not
await js(`(() => { const s = document.createElement("p"); s.id = "t-raw"; s.textContent = "Public/" + ${JSON.stringify(MAIN)}; document.getElementById("n4-accts").append(s); return true; })()`);
check("(the check catches a full address in view)", RAW.test(await js(SEEN)));
await js(`(() => { const d = document.createElement("details"), p = document.getElementById("t-raw"); d.append(document.createElement("summary"), p); document.getElementById("n4-accts").append(d); return true; })()`);
check("(…and lets one under a closed Details be)", !RAW.test(await js(SEEN)));
await js(`document.getElementById("t-raw").closest("details").remove(); true`);
check("the faucet's answer stays, its button doesn't come back", (await shown("#s4-faucet-m")) && !(await shown("#s4-faucet")));

// ---- Send: To, Amount, Review, Confirm ----
const SHORT = (a) => a.slice(0, 4) + "…" + a.slice(-4);
await click("#n4-send");
await waitFor("Send opens its panel", `document.getElementById("s4-send").offsetParent !== null && document.getElementById("n4-na").offsetParent === null`);
check("…right under the Send and Receive buttons, as the Logos Send opens under its own", await js(`(() => { const r = document.getElementById("n4-send").parentElement, s = document.getElementById("s4-send");
  return !!(r.compareDocumentPosition(s) & Node.DOCUMENT_POSITION_FOLLOWING) && s.getBoundingClientRect().top >= r.getBoundingClientRect().bottom; })()`));
check("the send card: To ('Name or address', with Scan), Amount (with Max), 'You have 10,000,000 LEZ', Review; no network sentence",
  await js(`(() => { const c = document.getElementById("s4-send");
    return [...c.querySelectorAll("label")].map(l => l.textContent).join("|") === "To|Amount" && document.getElementById("s4-to").placeholder === "Name or address"
      && document.getElementById("s4-have").textContent === "You have 10,000,000 LEZ" && document.getElementById("s4-max").offsetParent !== null
      && document.getElementById("s4-review").textContent === "Review" && !/LEZ 0\\.4|test network|Public,/.test(c.innerText); })()`));
await plainView("Send, open");
await shot("send-open", "#s4-send");
await click("#s4-max");
check("Max: the whole balance", (await js(`document.getElementById("s4-amt").value`)) === "10,000,000");
await val("#s4-amt", "20,000,000"); await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB");
await click("#s4-review");
await waitFor("more than you have: said before anything", `document.getElementById("s4-send-m").textContent === "You have only 10,000,000 LEZ." && document.getElementById("s4-step2").offsetParent === null`);
await ctl("balance", { account: "Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB", amount: 5 });
await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"); await val("#s4-amt", "250,000");
await js(`document.getElementById("s4-to").dispatchEvent(new FocusEvent("blur")); true`);
check("a full address pasted: shown short once left, 'To Fx1y…r1QB ✓'", (await js(`document.getElementById("s4-to").value`)) === "Fx1y…r1QB"
  && (await text("#s4-to-line")) === "To Fx1y…r1QB ✓");
const pr = await pressNow("#s4-review");
check("Review: 'Checking…' at once", pr === "Checking…|true", pr);
await waitFor("Review: 'Send 250,000 LEZ to Fx1y…r1QB?', Confirm and Cancel", `document.getElementById("s4-step2").offsetParent !== null && document.getElementById("s4-q").textContent === "Send 250,000 LEZ to Fx1y…r1QB?"
  && [...document.querySelectorAll("#s4-step2 button")].map(b => b.textContent).join("|") === "Confirm|Cancel"`);
check("…nothing was sent by Review (a check only)", !bodies.some(b => b.url.endsWith("/lez04/send") && !b.body.includes('"check":true')));
check("Review: 44 px, fits", (await tall("#s4-step2 button")) && (await fits()));
await plainView("Review");
await shot("send-review", "#s4-send");
await click("#s4-cancel");
check("Cancel: back to the form, as it was", (await shown("#s4-step1")) && !(await shown("#s4-step2")) && (await js(`document.getElementById("s4-to").value`)) === "Fx1y…r1QB");
await click("#s4-review");
await waitFor("Review again", `document.getElementById("s4-step2").offsetParent !== null`);
const p3 = await pressNow("#s4-send-go");
check("Confirm: 'Sending…' at once, can't be pressed twice", p3 === "Sending…|true", p3);
await shot("sending", "#s4-send");
await waitFor("then: 'Sent 250,000 LEZ to Fx1y…r1QB. Confirmed.'", `document.getElementById("s4-send-m").textContent === "Sent 250,000 LEZ to Fx1y…r1QB. Confirmed."`, 20000);
check("…the full address and the transaction under a closed Details", (await js(`(() => { const d = document.getElementById("s4-sent-d");
  return !d.hidden && !d.open && document.getElementById("s4-sent-to").textContent === "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB" && /^[0-9a-f]{64}/.test(document.getElementById("s4-sent-tx").textContent); })()`)));
check("…and the form is back, emptied", (await shown("#s4-step1")) && (await js(`document.getElementById("s4-to").value + "|" + document.getElementById("s4-amt").value`)) === "|");
await plainView("Sent");
await shot("sent", "#s4-send");
await val("#s4-to", "Public/" + "2".repeat(44)); await val("#s4-amt", "5");
await click("#s4-review");
await waitFor("an address the network hasn't seen: refused at Review, in plain words", `/^That address hasn't been used yet, so a payment needs their key too\\./.test(document.getElementById("s4-send-m").textContent) && document.getElementById("s4-send-m").className === "msg bad"
  && document.getElementById("s4-step2").offsetParent === null`);
await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"); await val("#s4-amt", "13");
await click("#s4-review"); await waitFor("(review)", `document.getElementById("s4-step2").offsetParent !== null`);
await click("#s4-send-go");
await waitFor("not enough for the fee: said plainly, with what can be sent", `document.getElementById("s4-send-m").textContent === "Not enough LEZ for this and the network fee (about 900,000 LEZ). Add LEZ first."
  || /^Not enough LEZ for this and the network fee \\(about 900,000 LEZ\\)\\./.test(document.getElementById("s4-send-m").textContent)`, 20000);
check("…back to the form to change it", (await shown("#s4-step1")) && !(await shown("#s4-step2")));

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
check("…To shows it short, 'To BKgn…NLtN ✓', no other line; the amount next; Scan is back",
  (await js(`document.getElementById("s4-to").value`)) === "BKgn…NLtN" && (await text("#s4-to-line")) === "To BKgn…NLtN ✓" && (await scanLine()) === ""
  && (await js(`document.activeElement && document.activeElement.id === "s4-amt"`)) && (await scanBack()), await scanLine());
await plainView("Send, scanned (the key and full address are kept out of view)");
await shot("scan-filled", "#s4-send");
await val("#s4-amt", "12");
await click("#s4-review");
await waitFor("Review: 'Send 12 LEZ to BKgn…NLtN?'", `document.getElementById("s4-q").textContent === "Send 12 LEZ to BKgn…NLtN?" && document.getElementById("s4-step2").offsetParent !== null`);
const p3s = await pressNow("#s4-send-go");
check("Confirm: 'Sending…' at once", p3s === "Sending…|true", p3s);
await waitFor("then: sent to the scanned account (by its key, a first payment); its full address under Details",
  `document.getElementById("s4-send-m").textContent === "Sent 12 LEZ to BKgn…NLtN. Confirmed." && document.getElementById("s4-send-m").className === "msg ok"
   && document.getElementById("s4-sent-to").textContent === "Public/BKgnBsexZxbX4Y1m6b586GEGLTSBgH9V1Vk723tCNLtN"`, 20000);
check("the request carried the account and its key, as scanned", bodies.some(b => b.url.endsWith("/lez04/send") && b.body === JSON.stringify({ to: PAIR, amount: "12" })));
await shot("scan-sent", "#s4-send");
check("the send panel: 44 px, fits", (await tall("#s4-send button, #s4-send input")) && (await fits()));
// a name: looked up at Review; a name nobody holds is said, nothing else
await val("#s4-to", "nobody-here"); await val("#s4-amt", "5");
check("a name typed: 'To nobody-here'", (await text("#s4-to-line")) === "To nobody-here");
await click("#s4-review");
await waitFor("a name nobody holds: said at Review, nothing sent", `/^No one has the name nobody-here\\. Check the spelling\\.$/.test(document.getElementById("s4-send-m").textContent) && document.getElementById("s4-step2").offsetParent === null`, 20000);
await ctl("mode", { mode: "lose_send" });           // the network takes it, its answer is lost on the way back
await val("#s4-to", "Public/Fx1yhUrJ2aZ1jW4b6nqJ3H8tpsHrwrz3yuPEqsfGr1QB"); await val("#s4-amt", "7");
await click("#s4-review"); await waitFor("(review)", `document.getElementById("s4-step2").offsetParent !== null`);
await click("#s4-send-go");
await waitFor("an answer lost after the send went out: 'It may have been sent. Check this account's balance before you try again.'",
  `document.getElementById("s4-send-m").textContent === "It may have been sent. Check this account's balance before you try again." && document.getElementById("s4-send-m").className === "msg bad"`, 20000);
check("…and the same press isn't there to make again: To and Amount are emptied", (await js(`document.getElementById("s4-to").value + "|" + document.getElementById("s4-amt").value`)) === "|" && (await shown("#s4-step1")));
await ctl("mode", { mode: "ok" });
await sleep(1500);
check("…said once, under the button, not again at the top", !(await shown("#s4-unsure")));
await cdp("Page.navigate", { url: BASE + "/" });             // a page that didn't follow that send (reloaded, or locked meanwhile)
await waitFor("unlocked again after a reload", `!document.getElementById("v-open").hidden`);
await waitFor("…it says at the top what may have been sent, the address short", `document.getElementById("s4-unsure").offsetParent !== null && document.getElementById("s4-unsure").textContent
  === "Your send of 7 LEZ to Fx1y…r1QB may have gone through. Check your balance before you try again."`, 40000);
await plainView("after a reload, a send that may have gone through");
await shot("send-unsure-after-reload", "#s4-unsure");

// ---- Receive: the QR code first, the address short, one Copy; the rest under Details ----
await click("#n4-receive");
await waitFor("Receive: its QR code, first", `document.getElementById("s4-recv").offsetParent !== null && document.querySelector("#s4-qr .qr svg")
  && document.getElementById("s4-qr").getBoundingClientRect().top < document.getElementById("s4-short").getBoundingClientRect().top`);
const PK = await js(`document.getElementById("s4-pk").textContent`);
check("the QR code is of the account and its key, as one item", /^[0-9a-f]{64}$/.test(PK) && (await js(`document.querySelector("#s4-qr .qr").dataset.text`)) === "Public/" + MAIN + " " + PK);
check("'Show this to the sender, or copy it.', the address short, one Copy (address and key as one)",
  (await text("#s4-recv-n")) === "Show this to the sender, or copy it." && (await text("#s4-short")) === SHORT(MAIN)
  && (await js(`[...document.querySelectorAll("#s4-recv button")].map(b => b.textContent).join("|")`)) === "Copy");
check("Receive with no public key: no missing-key note after Copy", await js(`(() => { const orig = window.SIGN04.view();
  window.SIGN04.render(Object.assign({}, orig, { public_key: null }));
  const ok = document.getElementById("s4-copy").innerText.trim() === "Copy";
  window.SIGN04.render(orig);
  return ok; })()`));
check("the full address, the key and why both: under a closed Details", (await js(`(() => { const d = document.getElementById("s4-recv-d");
  return !d.open && document.getElementById("s4-acct").textContent === "Public/" + ${JSON.stringify(MAIN)} && !document.getElementById("s4-acct").checkVisibility()
    && /a first payment to a new address needs its public key/i.test(d.textContent); })()`)));
check("the QR code is big: at least 200 px", (await js(`document.querySelector("#s4-qr svg").getBoundingClientRect().width`)) >= 200);
check("Copy, 44 px, fits", (await tall("#s4-recv button")) && (await fits()));
await plainView("Receive");
await shot("receive", "#s4-recv");
await js(`document.getElementById("s4-recv-d").open = true; true`);
await shot("receive-details", "#s4-recv-d");
await js(`document.getElementById("s4-recv-d").open = false; true`);
check("the QR code is drawn again after the panel is closed and opened", await js(`(() => { window.SIGN04.panel("recv"); window.SIGN04.panel("recv"); return true; })()`));
await waitFor("…it is there", `!!document.querySelector("#s4-qr .qr svg") && document.getElementById("s4-recv").offsetParent !== null`);
// a QR code that can't be drawn: one line saying what to do, never a blank
await js(`window.__qrSvg = qrSvg; qrSvg = () => Promise.reject(new Error("no")); document.getElementById("s4-qr").replaceChildren(); window.SIGN04.panel("recv"); window.SIGN04.panel("recv"); true`);
await waitFor("a QR code that can't be drawn: 'Use Copy instead', not a blank", `document.getElementById("s4-qr-m").offsetParent !== null && /Use Copy instead/.test(document.getElementById("s4-qr-m").textContent)`);
await js(`qrSvg = window.__qrSvg; window.SIGN04.panel("recv"); window.SIGN04.panel("recv"); true`);
await waitFor("…and drawn once it can be", `!!document.querySelector("#s4-qr .qr svg") && document.getElementById("s4-qr-m").offsetParent === null`);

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
// (until 2026-12-09 the LEZ Receive button and the NFTs' Receive card shared the id "n4-recv": "Receive an NFT" hid
// the LEZ Receive button, so the Wallet had no Receive and no QR code)
await waitFor("after the NFTs' Receive: the Wallet still has its Receive, and it opens on the QR code", `document.getElementById("n4-receive").offsetParent !== null`);
if (await shown("#s4-recv")) await click("#n4-receive");      // (still open from Receive above: closed first)
await click("#n4-receive");
await waitFor("…the QR code", `!!document.querySelector("#s4-qr .qr svg") && document.getElementById("s4-recv").offsetParent !== null`);
check("with an LNS name: Receive says 'or they can send to phone-name', and the card shows the name by the address",
  (await text("#s4-short")) === `${SHORT(MAIN)} · or they can send to phone-name` && (await js(`document.querySelector('#n4-accts [data-id=${JSON.stringify(MAIN)}] .n4-nm').textContent`)) === "phone-name");
await plainView("Receive, with a name");
await shot("receive-with-name", "#s4-recv");
await click("#n4-receive");
// a name in To: looked up at Review, then sent by name
if (!(await shown("#s4-send"))) await click("#n4-send");
await val("#s4-to", "SlowClaim"); await val("#s4-amt", "5");
check("a name typed: 'To slowclaim'", (await text("#s4-to-line")) === "To slowclaim");
const pn2 = await pressNow("#s4-review");
check("Review on a name: 'Checking…' at once", pn2 === "Checking…|true", pn2);
await waitFor("Review: 'Send 5 LEZ to slowclaim?'", `document.getElementById("s4-q").textContent === "Send 5 LEZ to slowclaim?" && document.getElementById("s4-step2").offsetParent !== null`, 20000);
await click("#s4-send-go");
await waitFor("then: 'Sent 5 LEZ to slowclaim. Confirmed.'", `document.getElementById("s4-send-m").textContent === "Sent 5 LEZ to slowclaim. Confirmed."`, 20000);
check("…the name went to the server as typed (the server pays the name)", bodies.some(b => b.url.endsWith("/lez04/send") && b.body === JSON.stringify({ to: "SlowClaim", amount: "5" })));
await shot("sent-to-name", "#s4-send");
await click("#n4-send");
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
await waitFor("the right PIN: removed, and the set-up card is back (the phrase box only on a tap)", `/^Removed\. This phone has no LEZ wallet now\./.test(document.getElementById("s4-restore-m").textContent)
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
await waitFor("the phone's own wallet is ready; the backup prompt shows", `/^Wallet ready\\. Address /.test(document.getElementById("s4-restore-m").textContent)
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
await waitFor("made: this phone's account, and where it came from", `/^Wallet ready\\. Address /.test(document.getElementById("s4-restore-m").textContent)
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
  `/^Removed\\. This phone has no LEZ wallet now, and none is made by itself\\. "Make it from this wallet's keys"/.test(document.getElementById("s4-restore-m").textContent)`, 15000);
await click("#s4-derive");
await waitFor("…and pressing it brings the same account back", `/^Wallet ready\\. Address /.test(document.getElementById("s4-restore-m").textContent)`, 20000);
check("…the same account", (await get("/api/wallet/lez04", session)).account === dv.account);

// ---- a build without the signer (the server's 404): one plain line; no Send, Receive or set-up card ----
await js(`window.SIGN04.render(null); true`);
check("no signer: 'This version of the app can't hold a LEZ wallet.', and no Send, Receive or Set up", (await text("#n4-nosign")) === "This version of the app can't hold a LEZ wallet."
  && (await shown("#n4-nosign")) && !(await shown("#n4-send")) && !(await shown("#n4-receive")) && !(await shown("#s4-setup")));
await js(`window.SIGN04.load(); true`);
await waitFor("…and back once the signer answers", `document.getElementById("n4-receive").offsetParent !== null && document.getElementById("n4-nosign").offsetParent === null`);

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
