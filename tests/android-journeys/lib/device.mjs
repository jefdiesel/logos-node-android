// The emulator on the Mac mini, driven from the MacBook over ssh: adb (always -s emulator-5554, never the real
// phones, never kill-server), the UI dump of native screens, screenshots, and the tunnel to the WebView's DevTools.
import { spawn } from "node:child_process";
import { mkdirSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import net from "node:net";
import { blackShare } from "./png.mjs";

export const HOST = process.env.JOURNEY_HOST || "minim4";
export const SERIAL = "emulator-5554";                 // fixed on purpose: two real phones share this adb server
export const PKG = "io.github.jefdiesel.logosnode";
export const WALLET_ACT = PKG + "/.WalletActivity";
const ENV = "/Volumes/exos162/logos/dev/emu/env.sh";
const CM_DIR = join(homedir(), ".ssh", "cm");
mkdirSync(CM_DIR, { recursive: true });
const SSH_OPTS = ["-o", "ControlMaster=auto", "-o", `ControlPath=${CM_DIR}/aj-%C`, "-o", "ControlPersist=900",
  "-o", "ServerAliveInterval=15", "-o", "BatchMode=yes"];

export const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms));
/** One layer of POSIX single quotes. */
export const shq = (s) => "'" + String(s).replace(/'/g, "'\\''") + "'";

/** A runner fault (the tunnel, ssh, adb), as opposed to the app failing a check. */
export class RunnerError extends Error {}

/** Runs `adb -s emulator-5554 <args>` on the Mini. Each arg is quoted once for the Mini's shell. Resolves to a Buffer. */
export function adbRaw(args, { timeout = 60000, input } = {}) {
  const remote = `source ${ENV} >/dev/null 2>&1; exec adb -s ${SERIAL} ${args.map(shq).join(" ")}`;
  return new Promise((ok, bad) => {
    const p = spawn("ssh", [...SSH_OPTS, HOST, remote], { stdio: ["pipe", "pipe", "pipe"] });
    const out = [], err = [];
    const t = setTimeout(() => { p.kill("SIGKILL"); bad(new RunnerError(`adb ${args.join(" ").slice(0, 120)}: no answer in ${timeout} ms`)); }, timeout);
    p.stdout.on("data", (d) => out.push(d));
    p.stderr.on("data", (d) => err.push(d));
    p.on("error", (e) => { clearTimeout(t); bad(new RunnerError("ssh: " + e.message)); });
    p.on("close", (code) => {
      clearTimeout(t);
      const so = Buffer.concat(out), se = Buffer.concat(err).toString();
      if (code !== 0) return bad(new RunnerError(`adb ${args.join(" ").slice(0, 120)} exited ${code}: ${se.trim().slice(0, 400)}`));
      ok(so);
    });
    if (input) p.stdin.end(input); else p.stdin.end();
  });
}
export const adb = async (args, o) => (await adbRaw(args, o)).toString();
/** `adb shell <cmd>`: cmd is parsed once, by the device's sh. */
export const sh = (cmd, o) => adb(["shell", cmd], o);
/** Runs a command on the Mini itself (not adb). */
export function mini(cmd, timeout = 30000) {
  return new Promise((ok, bad) => {
    const p = spawn("ssh", [...SSH_OPTS, HOST, cmd], { stdio: ["ignore", "pipe", "pipe"] });
    const out = [];
    const t = setTimeout(() => { p.kill("SIGKILL"); bad(new RunnerError("ssh timed out: " + cmd.slice(0, 80))); }, timeout);
    p.stdout.on("data", (d) => out.push(d));
    p.on("close", (code) => { clearTimeout(t); code === 0 ? ok(Buffer.concat(out).toString()) : bad(new RunnerError(`ssh ${cmd.slice(0, 80)} exited ${code}`)); });
  });
}
export function closeMaster() {
  return new Promise((ok) => { const p = spawn("ssh", [...SSH_OPTS, "-O", "exit", HOST], { stdio: "ignore" }); p.on("close", ok); p.on("error", ok); });
}

/** Polls `fn` until it returns a truthy value; returns it, or throws `what` after `ms`. */
export async function until(fn, ms, what, every = 400) {
  const end = Date.now() + ms;
  let last, lastErr;
  while (Date.now() < end) {
    try { last = await fn(); if (last) return last; } catch (e) { lastErr = e; }
    await sleep(every);
  }
  const e = new Error(`${what} (waited ${Math.round(ms / 1000)} s)` + (lastErr ? ": " + lastErr.message : ""));
  e.timeout = true;
  throw e;
}

// ---- the device ---------------------------------------------------------------------------------------------------
export async function checkDevice() {
  const list = await mini(`source ${ENV} >/dev/null 2>&1; adb devices`);
  if (!new RegExp(`^${SERIAL}\\s+device`, "m").test(list)) throw new RunnerError(`${SERIAL} is not listed by adb on ${HOST}: is the emulator running? (${ENV}, README.md there)`);
  const boot = (await sh("getprop sys.boot_completed")).trim();
  if (boot !== "1") throw new RunnerError(`${SERIAL} has not finished booting`);
}
export async function appInfo() {
  const d = await sh(`dumpsys package ${PKG}`);
  return { versionName: (/versionName=(\S+)/.exec(d) || [])[1] || "?", versionCode: (/versionCode=(\d+)/.exec(d) || [])[1] || "?",
    lastUpdate: (/lastUpdateTime=([^\n]+)/.exec(d) || [])[1] || "?" };
}
export async function deviceTime() { return (await sh("date '+%m-%d %H:%M:%S.000'")).trim(); }
/** Stops the app, wipes its data, grants the runtime permissions (no system dialogs), opens the Wallet. */
export async function freshApp() {
  await sh(`am force-stop ${PKG}`);
  const r = (await sh(`pm clear ${PKG}`)).trim();
  if (!/Success/.test(r)) throw new RunnerError("pm clear: " + r);
  for (const p of ["POST_NOTIFICATIONS", "CAMERA", "NEARBY_WIFI_DEVICES"]) await sh(`pm grant ${PKG} android.permission.${p}`);
  await launch();
}
export async function launch() { await sh(`am start -n ${WALLET_ACT}`); }
export async function stopApp() { await sh(`am force-stop ${PKG}`); }

/** The focused window: { pkg, activity, raw }. */
export async function focus() {
  const d = await sh("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'");
  const m = /mCurrentFocus=Window\{\S+ \S+ ([^}\s]+)\}/.exec(d);
  const raw = m ? m[1] : (d.split("\n")[0] || "").trim();
  const [pkg, act] = raw.includes("/") ? raw.split("/") : [raw, ""];
  return { pkg, activity: act.startsWith(".") ? act.slice(1) : act.replace(PKG + ".", ""), raw };
}
export async function pids() {
  const out = await sh("ps -A -o PID,NAME");
  const r = {};
  for (const line of out.split("\n")) { const m = /^\s*(\d+)\s+(\S+)/.exec(line); if (m && m[2].startsWith(PKG)) r[m[2]] = Number(m[1]); }
  return r;
}
/** Crash and ANR lines for the app since `since` (device time, from deviceTime()). */
export async function crashesSince(since) {
  const out = await sh(`logcat -b crash -d -T ${shq(since)}`).catch(() => "");
  return out.includes(PKG) ? out.split("\n").filter((l) => l.trim()).slice(0, 60).join("\n") : "";
}

// ---- input ----------------------------------------------------------------------------------------------------------
export const key = (k) => sh(`input keyevent ${k}`);
export const back = () => key("KEYCODE_BACK");
export const tap = (x, y) => sh(`input tap ${Math.round(x)} ${Math.round(y)}`);
/** `input text`: spaces as %s; only plain characters (the journeys type names, numbers and short words). */
export async function typeText(t) {
  if (!/^[A-Za-z0-9 .,@:/_-]*$/.test(t)) throw new RunnerError("typeText: unsupported characters in " + JSON.stringify(t));
  await sh(`input text ${shq(t.replace(/ /g, "%s"))}`);
}

// ---- screenshots ------------------------------------------------------------------------------------------------------
/** The whole screen as a PNG buffer. A secured screen (FLAG_SECURE) comes back black. */
export const screencap = () => adbRaw(["exec-out", "screencap", "-p"], { timeout: 30000 });
/** A black capture: the app's part of the screen (not the status and navigation bars) near-black, as a secured
 *  window (FLAG_SECURE) captures. */
export const looksBlack = (png) => { try { return blackShare(png) >= 0.95; } catch { return png.length < 15000; } };

// ---- native screens: uiautomator -----------------------------------------------------------------------------------------
const attr = (s, k) => { const m = new RegExp(`\\s${k}="([^"]*)"`).exec(s); return m ? m[1] : ""; };
const unxml = (s) => s.replace(/&#10;/g, "\n").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&#39;/g, "'").replace(/&amp;/g, "&");
export function parseDump(xml) {
  const nodes = [];
  for (const m of xml.matchAll(/<node\s([^>]*?)\/?>/g)) {
    const a = m[1], b = /\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(attr(a, "bounds"));
    nodes.push({ text: unxml(attr(a, "text")), desc: unxml(attr(a, "content-desc")), cls: attr(a, "class"), rid: attr(a, "resource-id"),
      pkg: attr(a, "package"), clickable: attr(a, "clickable") === "true", enabled: attr(a, "enabled") !== "false",
      checked: attr(a, "checked") === "true", bounds: b ? b.slice(1).map(Number) : [0, 0, 0, 0] });
  }
  return nodes;
}
/** The UI dump of the screen. Retries "could not get idle state" (a screen that never stops drawing); `idleFail`
 *  says how many tries hit it. */
export async function uiDump({ tries = 4 } = {}) {
  let idleFail = 0, last = "";
  for (let i = 0; i < tries; i++) {
    last = await sh("uiautomator dump /sdcard/aj-ui.xml >/dev/null 2>&1; cat /sdcard/aj-ui.xml; rm -f /sdcard/aj-ui.xml", { timeout: 45000 }).catch((e) => "ERR " + e.message);
    if (last.includes("<hierarchy")) { const nodes = parseDump(last); nodes.idleFail = idleFail; return nodes; }
    if (/idle/i.test(last) || !last.trim()) idleFail++;
    await sleep(800);
  }
  const e = new RunnerError("uiautomator dump failed " + tries + " times: " + last.slice(0, 200));
  e.idleFail = idleFail;
  throw e;
}
const norm = (s) => (s || "").replace(/\s+/g, " ").trim();
/** Finds a node by visible text or content-desc: a string (exact, then starts-with) or a RegExp. */
export function findNode(nodes, want, { clickable } = {}) {
  const pool = nodes.filter((n) => !clickable || n.clickable);
  const t = (n) => [norm(n.text), norm(n.desc)];
  if (want instanceof RegExp) return pool.find((n) => t(n).some((x) => want.test(x)));
  return pool.find((n) => t(n).some((x) => x === want)) || pool.find((n) => t(n).some((x) => x && x.startsWith(want)));
}
export const centre = (n) => [(n.bounds[0] + n.bounds[2]) / 2, (n.bounds[1] + n.bounds[3]) / 2];
/** Taps a native node: the clickable node itself, or the nearest clickable one that contains it. */
export async function tapNode(nodes, n) {
  let t = n;
  if (!n.clickable) {
    const [cx, cy] = centre(n);
    const inside = nodes.filter((p) => p.clickable && p.bounds[0] <= cx && cx <= p.bounds[2] && p.bounds[1] <= cy && cy <= p.bounds[3]);
    inside.sort((a, b) => (a.bounds[2] - a.bounds[0]) * (a.bounds[3] - a.bounds[1]) - (b.bounds[2] - b.bounds[0]) * (b.bounds[3] - b.bounds[1]));
    if (inside[0]) t = inside[0];
  }
  const [x, y] = centre(t);
  await tap(x, y);
}

// ---- the WebView's DevTools: an adb forward on the Mini, an ssh tunnel to it ---------------------------------------------------
const portFree = (port) => new Promise((ok) => { const s = net.createServer(); s.once("error", () => ok(false)); s.listen(port, "127.0.0.1", () => s.close(() => ok(true))); });
export class Tunnel {
  constructor(port) { this.port = port; this.proc = null; this.forwarded = false; }
  async open() {
    if (!(await portFree(this.port))) throw new RunnerError(`local port ${this.port} is in use; pass --port <n>`);
    this.proc = spawn("ssh", ["-N", "-o", "ExitOnForwardFailure=yes", "-o", "ServerAliveInterval=15", "-o", "BatchMode=yes",
      "-L", `${this.port}:127.0.0.1:${this.port}`, HOST], { stdio: "ignore" });
    this.proc.on("exit", () => { this.proc = null; });
    await until(async () => !(await portFree(this.port)), 20000, "the ssh tunnel didn't open");
  }
  /** Points the Mini's port at the wallet process's DevTools socket (after every start of the app). */
  async forward() {
    const pid = await until(async () => (await pids())[PKG + ":wallet"], 60000, "the wallet process didn't start");
    await until(async () => (await sh("cat /proc/net/unix")).includes("@webview_devtools_remote_" + pid), 60000, "the wallet's WebView DevTools socket didn't appear");
    await adb(["forward", `tcp:${this.port}`, `localabstract:webview_devtools_remote_${pid}`]);
    this.forwarded = true;
    return pid;
  }
  async close() {
    if (this.forwarded) { await adb(["forward", "--remove", `tcp:${this.port}`]).catch(() => {}); this.forwarded = false; }
    if (this.proc) { this.proc.kill(); this.proc = null; }
  }
}
