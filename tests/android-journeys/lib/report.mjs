// REPORT.md and report.json: a summary, then each failure (expected, got, screenshot, where in the code), then the
// audit findings, deduplicated. Code locations are greps of the repository for the visible text: a hit is where that
// text is written, not proof that the bug is there.
import { execFileSync } from "node:child_process";
import { writeFileSync } from "node:fs";
import { join, relative } from "node:path";
import { RULES } from "./audit.mjs";

const SEARCH = ["app", "android/app/src/main"];
const SKIP = /^app\/(bip39|noble-curves|qr|names\/noble|messages\/noble)|\.min\.js$/;

function gitGrep(repo, frag, paths = SEARCH) {
  try {
    const out = execFileSync("git", ["-C", repo, "grep", "-n", "-I", "-F", "-e", frag, "--", ...paths], { encoding: "utf8", maxBuffer: 8 << 20 });
    return out.split("\n").filter(Boolean).map((l) => { const m = /^([^:]+):(\d+):/.exec(l); return m ? m[1] + ":" + m[2] : null; }).filter((x) => x && !SKIP.test(x));
  } catch { return []; }
}
/** The static pieces of a visible text, longest first: split at numbers, ids, addresses and amounts. */
function fragments(text) {
  const parts = String(text).split(/(?:Public|Private)\/\S+|[1-9A-HJ-NP-Za-km-z]{20,}|[0-9a-fA-F]{16,}|\S*\d\S*|[“”"…]|\n/);
  const clean = (p) => p.trim().replace(/^[\s.,:;·()-]+|[\s,:;·(-]+$/g, "");
  const whole = parts.map(clean).filter((p) => p.length >= 12).sort((a, b) => b.length - a.length);
  // source strings are often split over lines or joined from pieces: sentences and clauses too, at most 50 characters
  const pieces = whole.flatMap((p) => p.split(/(?<=[.:;!?])\s+|,\s+|\s+\(|\)\s*/)).map(clean).filter((p) => p.length >= 14)
    .map((p) => p.length > 50 ? p.slice(0, 50).replace(/\s+\S*$/, "") : p);
  return [...new Set([...whole.slice(0, 3), ...pieces.sort((a, b) => b.length - a.length)])];
}
/** Where a text is in the code: [{ frag, hits: ["file:line"] }] for the first fragment that matches 1 to 6 places. */
/** Web screens are written in app/, native ones in android/: grep only where the screen comes from. */
export const pathsFor = (screen = "") => /^web:|WalletActivity/.test(screen) ? ["app"] : screen ? ["android/app/src/main"] : SEARCH;
export function locate(repo, hints = [], text = "", near = "", paths = SEARCH) {
  const tried = [];
  for (const frag of [...hints.filter(Boolean), ...fragments(text).slice(0, 10)]) {
    for (const v of [...new Set([frag, frag.replace(/'/g, "\\'"), frag.replace(/'/g, "’"), frag.replace(/'/g, "&#39;")])]) {
      const hits = gitGrep(repo, v, paths);
      if (hits.length >= 1 && hits.length <= 6) return { frag: v, hits };
      if (hits.length) tried.push(`"${v.slice(0, 60)}" in ${hits.length} places`);
    }
  }
  if (near) for (const v of [`id="${near}"`, `"${near}"`]) {           // the element's id: where it is made, at least
    const hits = gitGrep(repo, v, paths);
    if (hits.length >= 1 && hits.length <= 6) return { frag: v, hits, byId: true };
  }
  return { frag: null, hits: [], tried };
}
const loc = (l) => l.hits.length ? l.hits.map((h) => "`" + h + "`").join(", ") + (l.frag ? ` (grep: "${l.frag.slice(0, 70)}"${l.byId ? "; the element, not the text" : ""})` : "")
  : "not found by grep" + (l.tried && l.tried.length ? " (" + l.tried.slice(0, 2).join("; ") + ")" : "");
const md = (s) => String(s ?? "").replace(/\|/g, "\\|").replace(/\n/g, " / ");
const quote = (s, n = 600) => "> " + String(s ?? "").slice(0, n).replace(/\n/g, "\n> ");

export function writeReport(run) {
  const { out, repo } = run;
  const rel = (p) => p ? relative(out, p) : "";
  // failures, with code locations
  const failures = [];
  for (const j of run.journeys) for (const s of j.steps) if (s.status === "fail" || s.status === "error") {
    failures.push({ journey: j.name, step: s.n + ". " + s.name, status: s.status, expected: s.expected, got: s.got, error: s.error,
      shot: rel(s.shot), screen: s.screen, location: s.status === "fail" ? locate(repo, s.hints, s.got, "", pathsFor(s.screen)) : null, note: s.note, forced: s.forced });
  }
  const blocked = [];
  for (const j of run.journeys) for (const s of j.steps) if (s.status === "blocked")
    blocked.push({ journey: j.name, step: s.n + ". " + s.name, got: s.got, note: s.note, shot: rel(s.shot), stoppedAt: j.stoppedAt });
  // audit findings, deduplicated by rule and text
  const byKey = new Map();
  for (const j of run.journeys) for (const s of j.steps) for (const f of s.findings || []) {
    const k = f.rule + "\u0000" + f.text.replace(/\d/g, "#");      // (a clock or a count in it: still one finding)
    if (!byKey.has(k)) byKey.set(k, { ...f, screens: [], shot: rel(s.shot), first: `${j.name} #${s.n}` });
    const e = byKey.get(k); if (!e.screens.includes(s.screen)) e.screens.push(s.screen);
  }
  const findings = [...byKey.values()];
  for (const f of findings) {
    if (f.rule === "raw-widget") {          // a default dialog: where the screen builds its AlertDialogs
      const kt = (f.screens[0] || "").replace(/^.*\./, "");
      const hits = gitGrep(repo, "AlertDialog", [`android/app/src/main/java/io/github/jefdiesel/logosnode/${kt}.kt`]);
      f.location = hits.length ? { frag: `AlertDialog in ${kt}.kt`, hits: hits.slice(0, 6) } : locate(repo, [], f.text, "");
    } else f.location = locate(repo, [], f.text, f.near, pathsFor(f.screens[0]));
  }
  findings.sort((a, b) => Object.keys(RULES).indexOf(a.rule) - Object.keys(RULES).indexOf(b.rule));

  const json = { ...run.meta, journeys: run.journeys.map((j) => ({ name: j.name, status: j.status, stoppedAt: j.stoppedAt || null,
    steps: j.steps.map((s) => ({ ...s, shot: rel(s.shot) })) })), failures, findings, notTested: blocked, guardBlocked: run.blocked, notes: run.notes };
  writeFileSync(join(out, "report.json"), JSON.stringify(json, null, 2));

  const L = [];
  const m = run.meta;
  L.push(`# Android journeys: ${m.round || "report"}`, "");
  L.push(`- Run: ${m.started} to ${m.finished} (MacBook time), device \`${m.serial}\` on \`${m.host}\``);
  L.push(`- App: ${m.app.versionName} (versionCode ${m.app.versionCode}, installed ${m.app.lastUpdate}); web app ${m.webVersion || "?"}; APK commit ${m.apkCommit || "not given (--apk-info)"}`);
  L.push(`- Journeys asked: ${m.asked.join(", ")}; screenshots in \`shots/\`; app logs in \`logs/\`; all data in \`report.json\``);
  L.push("- Statuses: **pass**; **fail** = the app didn't do what the step expects; **error** = the runner itself broke (tunnel, adb), not an app bug; **blocked** = not tested for an outside reason (the faucet's daily limit), neither. A journey stops at a failed step unless the step is soft (marked in its row); the steps after a stop are not run.", "");
  L.push("## Summary", "", "| Journey | Passed | Failed | Runner errors | Blocked | Result |", "|---|---|---|---|---|---|");
  for (const j of run.journeys) {
    const c = (st) => j.steps.filter((s) => s.status === st).length;
    L.push(`| ${j.name} | ${c("pass")} | ${c("fail")} | ${c("error")} | ${c("blocked")} | ${j.status}${j.stoppedAt ? " (stopped at step " + j.stoppedAt + ")" : ""} |`);
  }
  L.push("", `Plain-words audit: ${findings.length} distinct findings (${Object.keys(RULES).map((r) => r + " " + findings.filter((f) => f.rule === r).length).filter((x) => !/ 0$/.test(x)).join(", ") || "none"}).`);
  if (run.blocked.length) L.push("", `**Guards:** ${run.blocked.length} request(s) were blocked before leaving the page: ` + run.blocked.map((b) => `${b.url} (${b.why})`).join("; "));
  L.push("");
  if (blocked.length) {
    L.push("## Not tested (blocked)", "", "Not app bugs: steps an outside limit kept from running. Nothing to fix in the app for these.", "");
    for (const b of blocked) L.push(`- **${b.journey}: ${b.step}**: ${md(b.got)}${b.note ? " (note: " + md(b.note) + ")" : ""}; screenshot \`${b.shot}\`${b.stoppedAt ? "; the journey stopped here" : ""}`);
    L.push("");
  }
  L.push("## Failures", "");
  if (!failures.length) L.push("None.", "");
  for (const f of failures) {
    L.push(`### ${f.journey}: ${f.step}${f.status === "error" ? " (runner error)" : ""}${f.forced ? " (forced)" : ""}`, "");
    if (f.status === "error") L.push(`- Runner error: ${md(f.error)}`);
    else { L.push(`- Expected: ${md(f.expected)}`, `- Got: ${md(f.got)}`); }
    if (f.note) L.push(`- Note: ${md(f.note)}`);
    L.push(`- Screen: ${f.screen}; screenshot: \`${f.shot}\``);
    if (f.location) L.push(`- Likely code location: ${loc(f.location)}`);
    L.push("");
  }
  L.push("## Plain-words audit", "", "Each distinct text once, with every screen it showed on. Rules: " + Object.entries(RULES).map(([k, v]) => `\`${k}\` = ${v}`).join("; ") + ".", "");
  for (const r of Object.keys(RULES)) {
    const fs = findings.filter((f) => f.rule === r);
    if (!fs.length) continue;
    L.push(`### ${r}: ${RULES[r]} (${fs.length})`, "");
    for (const f of fs) {
      L.push(`- **${md(f.match)}** on ${f.screens.join(", ")} (first: ${f.first}, \`${f.shot}\`)${f.near ? ", near `#" + f.near + "`" : ""}`);
      L.push("  " + quote(f.text, 500).replace(/\n/g, "\n  "));
      L.push(`  - Code: ${loc(f.location)}`);
    }
    L.push("");
  }
  const jsErr = [];
  for (const j of run.journeys) for (const s of j.steps) for (const e of s.jsErrors || []) jsErr.push(`- ${j.name} #${s.n} (${s.name}): ${md(e.text)}${e.url ? " at " + e.url + ":" + e.line : ""}`);
  const dups = new Map();
  for (const j of run.journeys) for (const s of j.steps) for (const d of s.dupIds || []) if (!dups.has(d.replace(/ x\d+$/, ""))) dups.set(d.replace(/ x\d+$/, ""), `${d} (first: ${j.name} #${s.n})`);
  if (dups.size) {
    L.push("## Element ids used more than once in the page", "", "`$(id)` (getElementById) finds only the first, so code meant for one may change the other.", "");
    for (const [id, line] of dups) { const l = locate(repo, [`id="${id}"`]); L.push(`- \`${line}\`: ${loc(l)}`); }
    L.push("");
  }
  L.push("## Page script errors and failed /api/ requests", "", "Blocked requests (the guards) show here too as failed.", "", ...(jsErr.length ? [...new Set(jsErr)] : ["None seen."]), "");
  if (run.notes.length) L.push("## Notes", "", ...run.notes.map((n) => "- " + n), "");
  L.push("## Steps", "");
  for (const j of run.journeys) {
    L.push(`### ${j.name}`, "", "| # | Step | Status | Got | Screen | Screenshot |", "|---|---|---|---|---|---|");
    for (const s of j.steps) L.push(`| ${s.n} | ${md(s.name)}${s.forced ? " (forced)" : ""} | ${s.status}${s.soft ? " (soft)" : ""} | ${md((s.status === "error" ? s.error : s.got) || "").slice(0, 220)}${s.note ? " (note: " + md(s.note).slice(0, 160) + ")" : ""}${s.captureError ? " [screen capture failed: " + md(s.captureError).slice(0, 100) + "]" : ""} | ${s.screen || ""} | \`${rel(s.shot)}\` |`);
    L.push("");
  }
  writeFileSync(join(out, "REPORT.md"), L.join("\n"));
  return { failures, findings };
}
