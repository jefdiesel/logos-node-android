#!/usr/bin/env node
// Android journeys: drives the debug Names Wallet on the emulator on the Mac mini (emulator-5554, never the real
// phones) and writes REPORT.md + report.json for whoever fixes what it finds. Run from the MacBook:
//
//   node tests/android-journeys/run.mjs --journey all --out /Volumes/Bitcoin/logos-build/journeys/round-1
//
// Options: --journey <name|all> (comma-separated works too), --out <dir>, --port <local port for DevTools, 9341>,
// --send-to <Public/… or a name the send goes to>, --apk-info <logos-node-debug.txt from the build>,
// --round <label for the report's title>, --no-clear (start on the app as it is, without pm clear; for trying a
// journey again by hand: the faucet is once per wallet).
// See loop.sh for one whole round (build, install, run, report).
import { mkdirSync, writeFileSync, readFileSync, existsSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { execFileSync } from "node:child_process";
import * as D from "./lib/device.mjs";
import { Web, Fail, Blocked } from "./lib/web.mjs";
import { audit, rawWidgets } from "./lib/audit.mjs";
import { accentIn } from "./lib/png.mjs";
import { writeReport } from "./lib/report.mjs";
import { JOURNEYS } from "./lib/journeys.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const REPO = execFileSync("git", ["-C", here, "rev-parse", "--show-toplevel"], { encoding: "utf8" }).trim();

const args = process.argv.slice(2);
const opt = (k, d) => { const i = args.indexOf("--" + k); return i >= 0 ? args[i + 1] : d; };
const flag = (k) => args.includes("--" + k);
if (flag("help") || flag("h")) { console.log(readFileSync(fileURLToPath(import.meta.url), "utf8").split("\n").slice(1, 12).join("\n")); process.exit(0); }
const asked = (opt("journey", "all") === "all" ? Object.keys(JOURNEYS) : opt("journey").split(",")).map((s) => s.trim());
for (const j of asked) if (!JOURNEYS[j]) { console.error(`no journey "${j}"; there are: ${Object.keys(JOURNEYS).join(", ")}, all`); process.exit(2); }
const OUT = opt("out");
if (!OUT) { console.error("--out <dir> is needed (put it on /Volumes/Bitcoin/logos-build/journeys/…, not the internal disk)"); process.exit(2); }
mkdirSync(join(OUT, "shots"), { recursive: true }); mkdirSync(join(OUT, "logs"), { recursive: true });

const PIN = "246813";                                 // a test PIN for a throwaway emulator wallet
const stamp = () => new Date().toISOString().replace("T", " ").slice(0, 19);
const slug = (s) => s.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "").slice(0, 40);
class Abort extends Error {}

/** One run: the device, the page, the journeys and their steps. Journeys get this object. */
class Run {
  constructor() {
    this.tunnel = new D.Tunnel(Number(opt("port", 9341)));
    this.web = new Web(this.tunnel);
    this.out = OUT; this.repo = REPO; this.PIN = PIN;
    this.sendTo = opt("send-to", "Public/8suGMVuN3Nxxfzgx6xTSXXwwpgvqB8XsdTxg7dfPukgL");
    this.noClear = flag("no-clear");
    this.journeys = []; this.notes = []; this.cur = null; this.shotN = 0; this.errSeen = 0;
    this.D = D; this.Fail = Fail; this.Blocked = Blocked;
  }
  log(...a) { console.log(...a); }

  // ---- steps ----
  async journey(name, fn) {
    const j = { name, steps: [], status: "pass" };
    this.journeys.push(j); this.cur = j;
    this.log(`\n== ${name}`);
    this.since = await D.deviceTime().catch(() => null);
    try { await fn(this); }
    catch (e) {
      if (!(e instanceof Abort)) {
        // a throw outside a step: recorded as a runner error step
        const s = { n: j.steps.length + 1, name: "(outside a step)", status: "error", error: String(e && e.stack || e).slice(0, 800) };
        j.steps.push(s); this.log(`   ERROR ${s.error.split("\n")[0]}`);
        await this.capture(s).catch(() => {});
      }
    }
    const st = j.steps.map((s) => s.status);
    j.status = st.includes("fail") ? "fail" : st.includes("error") ? "error" : st.includes("blocked") ? "blocked" : "pass";
    await this.saveLogs(name).catch((e) => this.notes.push(`${name}: the app logs couldn't be saved (${e.message})`));
  }
  /** One step. fn(s) sets s.got (and s.expected, s.hints, s.note, s.forced) and throws Fail when the app is wrong.
   *  opts: { soft: keep going after a failure, shot: false to skip the screenshot }. */
  async step(name, fn, opts = {}) {
    const j = this.cur, s = { n: j.steps.length + 1, name, status: "pass", expected: opts.expect || "", got: "", hints: [], soft: !!opts.soft };
    j.steps.push(s);
    const t0 = Date.now();
    try { const r = await fn(s); if (r !== undefined && s.got === "") s.got = String(r); }
    catch (e) {
      if (e instanceof Blocked) { s.status = "blocked"; s.got = (s.got ? s.got + "; " : "") + "not tested: " + e.why; }
      else if (e instanceof Fail) { s.status = "fail"; s.expected = e.expected || s.expected; s.got = e.got; s.hints.push(...(e.hints || [])); }
      else if (e instanceof D.RunnerError) { s.status = "error"; s.error = e.message; }
      else if (e && e.timeout) { s.status = "fail"; s.got = (s.got ? s.got + "; " : "") + e.message; }
      else { s.status = "error"; s.error = String(e && e.stack || e).slice(0, 800); }
    }
    s.ms = Date.now() - t0;
    // the screen after the step (a step that captured its own screen part-way passes shot: false)
    if (opts.shot !== false || !s.shot) await this.capture(s).catch((e) => { s.captureError = e.message; });
    this.log(`   ${s.status === "pass" ? "ok  " : s.status.toUpperCase().padEnd(4)} ${s.n}. ${name}${s.got ? " :: " + String(s.got).slice(0, 160).replace(/\n/g, " / ") : ""}${s.error ? " :: " + s.error.split("\n")[0] : ""}${s.captureError ? " [capture failed: " + s.captureError.slice(0, 120) + "]" : ""}`);
    if (s.status !== "pass" && !opts.soft) { j.stoppedAt = s.n; throw new Abort(); }
    return s;
  }

  // ---- what is on the screen ----
  async capture(s) {
    const f = await D.focus();
    const inApp = f.pkg === D.PKG;
    s.screen = inApp ? f.activity : (f.raw || "?");
    const png = await D.screencap();
    const file = join(OUT, "shots", `${String(++this.shotN).padStart(3, "0")}-${slug(this.cur.name)}-${s.n}-${slug(s.name)}.png`);
    if (D.looksBlack(png)) { s.secured = true; writeFileSync(file, png); }
    else if (await this.web.js(`(() => { const w = document.getElementById("s4-words"); return !!w && w.children.length > 0 && w.getClientRects().length > 0; })()`).catch(() => false)) {
      s.note = (s.note ? s.note + " " : "") + "Screenshot not saved: the recovery words were on screen and capturable.";   // never on disk
      s.shot = null; return this.captureText(s, f, inApp, null);
    }
    else { writeFileSync(file, png); try { execFileSync("sips", ["--resampleWidth", "540", file], { stdio: "ignore" }); } catch {} }
    s.shot = file;
    return this.captureText(s, f, inApp, png);
  }
  async captureText(s, f, inApp, png) {
    let blocks = [], findings = [];
    if (inApp && f.activity === "WalletActivity" && this.web.ws) {
      const c = await this.web.capture();
      s.screen = "web:" + (c.page === "page-settings" ? "Settings" + (c.title && c.title !== "Settings" ? " > " + c.title : "") : c.page === "page-msg" ? "Messages" : c.page === "page-main" ? "Wallet" : c.page || "?");
      s.visible = c.visible; blocks = c.blocks; if (c.dupIds.length) s.dupIds = c.dupIds;
      if (c.secureWords) s.note = (s.note ? s.note + " " : "") + "The recovery words are left out of this report.";
    } else {
      const nodes = await D.uiDump().catch((e) => { s.dumpError = e.message; return []; });
      blocks = nodes.filter((n) => n.text && n.text.trim()).map((n) => ({ text: n.text, rid: n.rid, small: false }));
      s.visible = blocks.map((b) => b.text).join("\n").slice(0, 6000);
      findings.push(...rawWidgets(nodes, png ? (b) => accentIn(png, b) : null));
      if (!inApp) s.note = (s.note ? s.note + " " : "") + `The screen in front is not the app: ${f.raw}.`;
    }
    findings.push(...audit(blocks));
    s.findings = findings.map((x) => ({ ...x, screen: s.screen }));
    // page script errors since the last step; crashes and ANRs since the journey began
    s.jsErrors = this.web.errors.slice(this.errSeen); this.errSeen = this.web.errors.length;
    if (this.since) { const c = await D.crashesSince(this.since); if (c && c !== this.lastCrash) { s.crash = c; this.lastCrash = c; if (s.status === "pass") { s.status = "fail"; s.expected = "no crash"; s.got = "the crash log has: " + c.split("\n").slice(0, 4).join(" / "); } } }
    if (/Application Not Responding|isn't responding/i.test(f.raw)) { s.status = "fail"; s.expected = "no ANR"; s.got = "ANR dialog: " + f.raw; }
  }
  async saveLogs(name) {
    for (const [f, n] of [["files/wallet/wallet-app.log", 80], ["files/wallet/wallet-events.log", 60]]) {
      const t = await D.sh(`run-as ${D.PKG} tail -n ${n} ${f}`).catch(() => "");
      if (t.trim()) writeFileSync(join(OUT, "logs", `${slug(name)}-${f.split("/").pop()}`), t);
    }
    const lc = await D.sh(`logcat -d -t 400 --pid=$(pidof ${D.PKG}:wallet 2>/dev/null || echo 1)`).catch(() => "");
    if (lc.trim()) writeFileSync(join(OUT, "logs", `${slug(name)}-logcat-wallet.txt`), lc);
  }

  // ---- shared moves ----
  /** A fresh app (pm clear, permissions granted) and the page connected. With --no-clear, the app as it is. */
  async fresh() {
    if (this.noClear) { await D.launch(); }
    else await D.freshApp();
    await this.web.connect();
    this.errSeen = this.web.errors.length;
  }
  /** Connected to the page, the app in front. */
  async ensurePage() {
    const f = await D.focus();
    if (f.pkg !== D.PKG || f.activity !== "WalletActivity") { await D.launch(); await D.until(async () => (await D.focus()).activity === "WalletActivity", 20000, "the Wallet screen didn't come to the front"); }
    // connected to the page on screen: after Back closed the Wallet screen and it was opened again, the old page
    // may still answer while a new WebView shows
    let ok = false;
    if (this.web.ws) { try { ok = (await this.web.js(`document.visibilityState`, 5000)) === "visible"; } catch {} }
    if (!ok) { await D.sleep(1000); await this.web.connect(); }
  }
  /** A clean page for a journey that doesn't start fresh: the page loaded again (no panel left open by the last one). */
  async resetPage() {
    await this.ensurePage();
    await this.web.cdp("Page.reload", { ignoreCache: false });
    await D.sleep(500);
    await this.web.waitFor(`document.readyState === "complete" && !!document.getElementById("v-open")`, 30000, "the page didn't load again");
    await this.ensureUnlocked();
  }
  /** The page's state: "setup" (no PIN yet), "locked", "open" or "loading". */
  async view() {
    return this.web.js(`["v-setup","v-locked","v-open","v-loading"].map(id => [id, document.getElementById(id)]).filter(([, e]) => e && !e.hidden).map(([id]) => id.slice(2))[0] || "loading"`);
  }
  /** Unlocked (entering the PIN on the keypad, as a person would), or the PIN set first on a fresh app. */
  async ensureUnlocked() {
    await this.ensurePage();
    const v = await D.until(async () => { const x = await this.view(); return x === "loading" ? null : x; }, 60000, "the wallet page stayed on Loading");
    if (v === "open") return;
    if (v === "setup") {
      await this.web.type("#pin1", PIN); await this.web.type("#pin2", PIN);
      await this.web.tap({ text: "Set PIN", within: "#v-setup" });
    } else if (v === "locked") {
      if (await this.web.shown("#b-enter-pin")) await this.web.tap({ sel: "#b-enter-pin" });
      for (const d of PIN) await this.web.tap({ text: d, within: "#keypad" });
      if (await this.web.js(`!document.getElementById("v-locked").hidden && !document.getElementById("b-pin").disabled`)) await this.web.tap({ sel: "#b-pin" });
    }
    await this.web.waitFor(`!document.getElementById("v-open").hidden`, 30000, "the wallet didn't open after the PIN");
  }
  /** The bottom bar's Wallet, the token list on screen. */
  async toWallet() {
    await this.ensureUnlocked();
    for (let i = 0; i < 5 && await this.web.shown("#page-settings"); i++) { await this.web.tap({ sel: "#b-settings-back" }).catch(() => {}); await D.sleep(400); }
    for (let i = 0; i < 3 && await this.web.js(`!!document.querySelector(".ov:not([hidden]), #mg-newv:not([hidden])")`); i++) { await D.back(); await D.sleep(600); }
    if (!(await this.web.shown("#page-main")) && await this.web.shown("#nav-wallet")) await this.web.tap({ sel: "#nav-wallet" });
    await this.web.waitFor(`!!document.getElementById("page-main") && !document.getElementById("page-main").hidden`, 10000, "the Wallet page didn't show");
  }
  /** Main Settings (the gear). */
  async toSettings() {
    await this.ensureUnlocked();
    for (let i = 0; i < 4 && await this.web.shown("#page-settings"); i++) { await this.web.tap({ sel: "#b-settings-back" }).catch(() => {}); await D.sleep(400); }
    await this.web.tap({ sel: "#b-gear" });
    await this.web.waitFor(`!document.getElementById("page-settings").hidden && !document.getElementById("s-home").hidden`, 10000, "Settings didn't open");
  }
  /** The LEZ balance in the LEZ row as a number, or null while it isn't a number. */
  async lezBalance() {
    const t = await this.web.text("#tok-lez04");
    const m = /([\d,]+(?:\.\d+)?)\s*$/.exec(t.replace(/\n/g, " ").trim());
    return m ? Number(m[1].replace(/,/g, "")) : null;
  }
  /** Does this phone have a LEZ 0.4 account? */
  async hasLez() { return this.web.js(`/^Public\\//.test((document.getElementById("s4-acct") || {}).textContent || "")`); }
}

// ---- main ------------------------------------------------------------------------------------------------------------------
const run = new Run();
const meta = { round: opt("round", ""), started: stamp(), host: D.HOST, serial: D.SERIAL, asked };
let code = 0;
const cleanup = async () => { run.web.close(); await run.tunnel.close().catch(() => {}); await D.closeMaster(); };
process.on("SIGINT", async () => { await cleanup(); process.exit(130); });
try {
  await D.checkDevice();
  meta.app = await D.appInfo();
  const info = opt("apk-info");
  if (info && existsSync(info)) meta.apkCommit = (/commit (\S+)/.exec(readFileSync(info, "utf8")) || [])[1];
  console.log(`app ${meta.app.versionName} on ${D.SERIAL}; out ${OUT}`);
  await run.tunnel.open();
  for (const name of asked) {
    await JOURNEYS[name](run);
    // the emulator gone (offline, not listed): the rest would only repeat the same runner error
    const gone = run.journeys.at(-1).steps.find((s) => s.status === "error" && /device .*not found|device offline|no devices|error: closed/.test(s.error || ""));
    if (gone) { const left = asked.slice(asked.indexOf(name) + 1); if (left.length) run.notes.push(`The emulator went away during ${name} (${gone.error.slice(0, 120)}); not run: ${left.join(", ")}.`); break; }
  }
  meta.webVersion = await run.web.js(`typeof PAGE_VERSION !== "undefined" ? PAGE_VERSION : ""`).catch(() => "");
} catch (e) {
  console.error("runner stopped:", e.message);
  run.notes.push("The runner stopped: " + e.message);
  code = 3;
}
meta.finished = stamp();
await cleanup();
const { failures, findings } = writeReport({ out: OUT, repo: REPO, journeys: run.journeys, meta, blocked: run.web.blocked, notes: run.notes });
console.log(`\n${run.journeys.map((j) => `${j.name}: ${j.status}`).join(", ")}\n${failures.length} failing steps, ${findings.length} audit findings\nreport: ${join(OUT, "REPORT.md")}`);
process.exit(code || (failures.length ? 1 : 0));
