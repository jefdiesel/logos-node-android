// The journeys. Each is a list of steps on the Run (run.mjs): a step records pass/fail, a screenshot and the visible
// text, and the plain-words audit runs on every screen. A journey that needs a wallet makes one if the app has none,
// so each runs alone too (--journey receive). Real testnet sends happen only in faucet-and-send; chat is never sent.
import { Fail, Blocked } from "./web.mjs";
import * as D from "./device.mjs";
import { generateKeyPairSync } from "node:crypto";

const short = (s, n = 300) => String(s || "").replace(/\s+/g, " ").trim().slice(0, n);
const has = (blob, want) => want instanceof RegExp ? want.test(blob) : blob.includes(want);

// ---- native screens (uiautomator) -----------------------------------------------------------------------------------------
const textOf = (nodes) => nodes.map((n) => n.text || n.desc).filter(Boolean).join("\n");
async function nativeWait(want, ms, what) {
  let nodes = [];
  try { return await D.until(async () => { nodes = await D.uiDump(); return D.findNode(nodes, want) ? nodes : null; }, ms, what, 700); }
  catch (e) { if (e.timeout) throw new Fail(what, "not on screen; the screen shows: " + short(textOf(nodes), 400), [String(want)]); throw e; }
}
async function nativeTap(want, what) {
  const nodes = await nativeWait(want, 15000, what || `"${want}" on screen`);
  await D.tapNode(nodes, D.findNode(nodes, want));
}
async function waitActivity(name, ms = 20000) {
  let f;
  try { return await D.until(async () => { f = await D.focus(); return f.pkg === D.PKG && f.activity === name ? f : null; }, ms, name, 500); }
  catch (e) { if (e.timeout) throw new Fail(`the ${name} screen in front`, `the screen in front is ${f ? f.raw : "unknown"}`, [name]); throw e; }
}
/** Back from a native screen to the wallet page. */
async function backToWallet(R, s) {
  for (let i = 0; i < 3; i++) {
    const f = await D.focus();
    if (f.pkg === D.PKG && f.activity === "WalletActivity") break;
    await D.back(); await D.sleep(900);
  }
  const f = await D.focus();
  if (!(f.pkg === D.PKG && f.activity === "WalletActivity")) throw new Fail("Back returns to the wallet", "the screen in front is " + f.raw);
  await R.ensurePage();
  s.got = "back on " + (await R.web.capture()).page;
}

/** Follows a job's line under its button until it ends (class "ok" or "bad"): { final, seen: the lines on the way }. */
async function watchJob(R, msgSel, ms, what) {
  const seen = [];
  const final = await D.until(async () => {
    const v = await R.web.js(`(() => { const m = document.querySelector(${JSON.stringify(msgSel)}); return m ? { t: m.innerText.trim(), end: m.classList.contains("ok") || m.classList.contains("bad"), ok: m.classList.contains("ok") } : null; })()`);
    if (v && v.t && !v.end && !seen.includes(v.t)) seen.push(v.t);
    return v && v.end && v.t ? v : null;
  }, ms, what, 1000);
  return { final, seen };
}

// ---- the LEZ wallet ---------------------------------------------------------------------------------------------------------
async function openLez(R) {
  await R.toWallet();
  const picked = `document.getElementById("tok-lez04").getAttribute("aria-checked") === "true" && document.getElementById("net04").getClientRects().length > 0`;
  for (let i = 0; i < 3; i++) {
    if (await R.web.js(picked)) return;
    await R.web.tap({ sel: "#tok-lez04" });
    try { await R.web.waitFor(picked, 4000, "x"); if (i) R.notes.push(`${R.cur.name}: the LEZ row took ${i + 1} taps to be picked (a tap during a layout change?).`); return; } catch {}
  }
  throw new Fail("the LEZ row picked and its part shown after a tap", "after 3 taps the LEZ row is not picked; the token list says: " + short(await R.web.text("#tokens"), 160), ['id="tok-lez04"']);
}
/** Creates a new LEZ wallet the way a person does: Create a new account, the words, two of them back. Steps go on R.
 *  `full`: the extra checks of first-run (a wrong word refused). */
async function createLez(R, full) {
  await R.step("LEZ: the add-an-account card", async (s) => {
    await openLez(R);
    s.expected = 'a card "Add a LEZ 0.4 account" with "Create a new account"';
    await R.web.waitFor(`(() => { const a = document.getElementById("s4-setup"), d = document.getElementById("s4-deriving"); return (a && !a.hidden) || (d && !d.hidden) || /^Public\\//.test(document.getElementById("s4-acct").textContent); })()`, 30000, "no add-an-account card");
    if (await R.hasLez()) throw new Fail(s.expected, "this phone already has a LEZ account (made by itself): " + short(await R.web.text("#s4-box"), 200), ["s4-deriving"]);
    if (!(await R.web.shown("#s4-setup"))) throw new Fail(s.expected, short(await R.web.text("#net04"), 300));
    s.got = short(await R.web.text("#s4-setup"), 200);
  });
  let words = null;
  await R.step("Create a new account: the 24 words", async (s) => {
    s.expected = "24 words shown, the screen secured (a screenshot comes back black)";
    await R.web.tap({ text: "Create a new account", within: "#s4-setup" });
    await R.web.waitFor(`document.querySelectorAll("#s4-words li").length === 24 && !document.getElementById("s4-c-show").hidden`, 30000, "the words didn't show");
    words = await R.web.js(`[...document.querySelectorAll("#s4-words li")].map(l => l.textContent.trim())`);
    // the app secures the screen as the words show (secureScreen, applied by the app a moment later): screenshots are
    // taken until one is black, for at most 3 s; none of them is saved
    const t0 = Date.now(); let tries = 0, black = false;
    while (!black && Date.now() - t0 < 3000) { tries++; black = D.looksBlack(await D.screencap()); }
    const ms = Date.now() - t0;
    s.got = `${words.length} words shown; ` + (black ? (tries === 1 ? "the first screenshot was black (screen secured)" : `screenshots ${tries - 1} time(s) showed the screen before it went black, after about ${ms} ms`) : `screenshots still showed the screen after ${ms} ms: not secured`);
    if (black && tries > 1) s.note = "The words were on screen, unsecured, for a moment before the screen was secured (screenshots not saved).";
    if (!black) throw new Fail(s.expected, s.got, ["secureScreen"]);
  });
  await R.step("I've written it down: the check", async (s) => {
    s.expected = "two \"Word N\" fields, the words gone from the screen";
    await R.web.tap({ text: "I've written it down" });
    await R.web.waitFor(`!document.getElementById("s4-c-check").hidden`, 10000, "the check didn't show");
    const l = await R.web.js(`[document.getElementById("s4-c-l1").textContent, document.getElementById("s4-c-l2").textContent, document.querySelectorAll("#s4-words li").length]`);
    s.got = `${l[0]}, ${l[1]}; words left on screen: ${l[2]}`;
    if (!/^Word \d+$/.test(l[0]) || !/^Word \d+$/.test(l[1]) || l[2]) throw new Fail(s.expected, s.got);
  });
  const ask = await R.web.js(`[document.getElementById("s4-c-l1").textContent, document.getElementById("s4-c-l2").textContent].map(t => Number(t.replace(/\\D/g, "")) - 1)`).catch(() => [0, 1]);
  if (full) await R.step("A wrong word is refused", async (s) => {
    s.expected = "a plain line that the words don't match; no wallet made";
    const wrong = ["zoo", "abandon", "zebra"].find((w) => !words.includes(w));
    await R.web.type("#s4-c-w1", wrong); await R.web.type("#s4-c-w2", wrong);
    await R.web.tap({ sel: "#s4-c-go" });
    await R.web.waitFor(`/match/.test(document.getElementById("s4-c-m").textContent)`, 5000, "no message for the wrong words");
    s.got = short(await R.web.text("#s4-c-m"));
  }, { soft: true });
  await R.step("The right words make the wallet", async (s) => {
    s.expected = "\"Your LEZ 0.4 wallet is ready\" and a back-up prompt";
    await R.web.type("#s4-c-w1", words[ask[0]]); await R.web.type("#s4-c-w2", words[ask[1]]);
    words = null;                                           // out of memory as soon as it's used
    await R.web.tap({ sel: "#s4-c-go" });
    const said = await R.web.js(`document.getElementById("s4-c-go").textContent`);
    await R.web.waitFor(`/ready|couldn't|Nothing was kept/.test(document.getElementById("s4-restore-m").textContent)`, 90000, "no answer to Create the wallet");
    s.got = `pressed: "${said}"; then: ` + short(await R.web.text("#s4-restore-m"));
    if (!/ready/.test(s.got)) throw new Fail(s.expected, s.got);
  });
  await R.step("Back up prompt: Later", async (s) => {
    s.expected = "the back-up card closes";
    if (await R.web.shown("#s4-c-bk")) { s.got = short(await R.web.text("#s4-c-bk"), 160); await R.web.tap({ text: "Later", within: "#s4-c-bk" }); }
    else s.got = "no back-up card showed";
    await R.web.waitFor(`document.getElementById("s4-c-bk").hidden`, 5000, "the back-up card stayed");
  }, { soft: true });
}
/** A journey that needs a LEZ wallet: the app unlocked, with one (made here when missing). */
async function ensureWallet(R) {
  await R.step("(setup) the app open and unlocked", async (s) => {
    await R.ensurePage().catch(async () => { await R.fresh(); });
    await R.resetPage();
    await openLez(R);
    await R.web.waitFor(`(() => { const a = document.getElementById("s4-setup"); return /^Public\\//.test(document.getElementById("s4-acct").textContent) || (a && !a.hidden); })()`, 30000, "the LEZ part never settled");
    s.got = (await R.hasLez()) ? "a LEZ account is here" : "no LEZ account yet";
  });
  if (!(await R.hasLez())) await createLez(R, false);
}

// ---- the journeys -------------------------------------------------------------------------------------------------------------
export const JOURNEYS = {
  async "first-run"(R) {
    await R.journey("first-run", async () => {
      await R.step("Fresh install: what shows first", async (s) => {
        s.expected = "the PIN setup screen";
        await R.fresh();
        const v = await D.until(async () => { const x = await R.view(); return x === "loading" ? null : x; }, 60000, "the page stayed on Loading");
        s.got = `view "${v}": ` + short(await R.web.text(v === "setup" ? "#v-setup" : "body"), 240);
        if (v !== "setup" && !R.noClear) throw new Fail(s.expected, s.got);
      });
      await R.step("Choose a PIN", async (s) => {
        s.expected = "the wallet opens";
        if ((await R.view()) !== "setup") { s.got = "PIN already set (--no-clear)"; return R.ensureUnlocked(); }
        await R.web.type("#pin1", R.PIN); await R.web.type("#pin2", R.PIN);
        await R.web.tap({ text: "Set PIN", within: "#v-setup" });
        await R.web.waitFor(`!document.getElementById("v-open").hidden`, 30000, "the wallet didn't open");
        s.got = "wallet open";
      });
      await R.step("The wallet home", async (s) => {
        s.expected = "a token list with Logos and LEZ";
        await R.web.waitFor(`!!document.getElementById("tok-lez04")`, 20000, "no LEZ row");
        s.got = short(await R.web.text("#tokens"), 200);
        if (!/Logos/.test(s.got) || !/LEZ/.test(s.got)) throw new Fail(s.expected, s.got);
      });
      if (R.noClear && (await R.hasLez().catch(() => false))) { R.notes.push("first-run: --no-clear on a phone that already has a LEZ account; the create steps were not run."); return; }
      await createLez(R, true);
      await R.step("The wallet card", async (s) => {
        s.expected = "the LEZ row shows a balance (a number) and this phone's account card";
        await openLez(R);
        try { await D.until(async () => (await R.lezBalance()) !== null, 60000, "x"); }
        catch {
          const stuck = "after 60 s the LEZ row still says: " + short(await R.web.text("#tok-lez04"));
          // slow or stuck: watch 2 minutes more and say which
          const t0 = Date.now();
          const later = await D.until(async () => (await R.lezBalance()) !== null, 120000, "x").then(() => true, () => false);
          throw new Fail(s.expected, stuck + (later ? `; it showed a balance ${Math.round(60 + (Date.now() - t0) / 1000)} s after opening` : "; still no balance after 3 minutes"), ["Updating…"]);
        }
        s.got = "LEZ row: " + short(await R.web.text("#tok-lez04")) + "; " + short(await R.web.js(`(document.querySelector("#net04 .n4-who") || {}).parentElement ? document.querySelector("#net04 .n4-who").parentElement.innerText : ""`), 160);
      });
    });
  },

  async receive(R) {
    await R.journey("receive", async () => {
      await ensureWallet(R);
      let forced = false;
      await R.step("Tap Receive under LEZ", async (s) => {
        s.expected = "a Receive button under LEZ that opens \"Receive LEZ\"";
        await openLez(R);
        try { await R.web.tap({ text: "Receive", within: "#net04", exact: true }, { timeout: 5000 }); }
        catch (e) {
          if (!(e instanceof Fail)) throw e;
          const ids = await R.web.js(`document.querySelectorAll('[id="n4-recv"]').length`);
          e.got += ids > 1 ? `; there are ${ids} elements with id "n4-recv" in the page, so code that hides one may hide the other` : "";
          e.hints = ['id="n4-recv"', '$("n4-recv").hidden'];
          throw e;
        }
        await R.web.waitFor(`!document.getElementById("s4-recv").hidden`, 8000, "Receive LEZ didn't open");
        s.got = "Receive LEZ opened";
      }, { soft: true });
      if (!(await R.web.shown("#s4-recv"))) {
        forced = true;
        await R.step("Open Receive LEZ another way (forced, to check the rest)", async (s) => {
          s.forced = true;
          s.note = "Opened with window.SIGN04.panel(\"recv\"), which a person can't do: only so the checks below run.";
          await R.web.js(`window.SIGN04.panel("recv"), document.getElementById("s4-recv").scrollIntoView({ block: "start" }), true`);
          await R.web.waitFor(`!document.getElementById("s4-recv").hidden`, 5000, "Receive LEZ didn't open");
          s.got = "opened";
        });
      }
      const panel = "#s4-recv";
      await R.step("A QR code with real size", async (s) => {
        s.forced = forced;
        s.expected = "an svg, canvas or img in Receive LEZ at least 120 px square";
        const q = await R.web.js(`(() => { const p = document.querySelector("${panel}"); const q = [...p.querySelectorAll("svg, canvas, img")].map(e => { const b = e.getBoundingClientRect(); return { tag: e.tagName.toLowerCase(), w: Math.round(b.width), h: Math.round(b.height) }; }).sort((a, b) => b.w * b.h - a.w * a.h)[0]; if (q) document.querySelector("${panel} #s4-qr").scrollIntoView({ block: "center" }); return q || null; })()`);
        s.got = q ? `${q.tag} ${q.w}x${q.h}` : "no QR element";
        if (!q || q.w < 120 || q.h < 120) throw new Fail(s.expected, s.got, ['id="s4-qr"']);
      }, { soft: true });
      await R.step("A short address", async (s) => {
        s.forced = forced;
        s.expected = "the account shortened (like 8suGMV…ukgL), not the full Public/… id";
        const t = await R.web.text(panel);
        const full = /Public\/[1-9A-HJ-NP-Za-km-z]{32,44}/.exec(t), shortOne = /[1-9A-HJ-NP-Za-km-z]{4,8}…[1-9A-HJ-NP-Za-km-z]{3,8}/.exec(t);
        s.got = (shortOne ? "short form shown: " + shortOne[0] : "no short form") + (full ? "; full id shown: " + full[0] : "");
        if (!shortOne || full) throw new Fail(s.expected, s.got, ['$("s4-acct").textContent = "Public/"']);
      }, { soft: true });
      await R.step("Copy", async (s) => {
        s.forced = forced;
        s.expected = "a Copy button in Receive LEZ that says it copied";
        const c = await R.web.locate({ text: "Copy", within: panel });
        if (!c || !c.visible) throw new Fail(s.expected, "no Copy button; the panel says: " + short(await R.web.text("#s4-copy"), 200), ["The public key can't be read right now"]);
        await R.web.tap({ text: "Copy", within: panel });
        await D.sleep(800);
        s.got = "after the tap: " + short(await R.web.text("#s4-copy"), 120);
      }, { soft: true });
    });
  },

  async "faucet-and-send"(R) {
    await R.journey("faucet-and-send", async () => {
      await ensureWallet(R);
      let before = null, refused = null;
      await R.step("Get free test LEZ", async (s) => {
        s.expected = "\"Asking the faucet…\" at once, then a plain line that test LEZ were sent";
        await openLez(R);
        if (!(await R.web.shown("#s4-faucet"))) { s.got = "no faucet button (already used on this wallet): " + short(await R.web.text("#s4-fund"), 160); return; }
        await R.web.tap({ sel: "#s4-faucet" });
        const now = await R.web.text("#s4-faucet"), t0 = Date.now();
        const { final, seen } = await watchJob(R, "#s4-faucet-m", 170000, "the faucet press never ended");
        s.got = `pressed: "${now}"; ${seen.length ? "on the way: " + seen.join(" | ") + "; " : ""}after ${Math.round((Date.now() - t0) / 1000)} s: ` + short(final.t);
        if (!/Asking/.test(now)) throw new Fail(s.expected, s.got);
        if (/today|tomorrow|too many|already got/i.test(final.t)) {
          // the faucet's own limit (every run's fresh wallet asks from the same emulator): not an app bug
          refused = short(final.t);
          s.note = "The faucet refused for one of its own limits (its words are quoted). Several runs in one day reach it; the app showed the refusal in plain words, which is right.";
          throw new Blocked("the faucet's daily limit");
        }
        if (!final.ok || !/sent to this phone/i.test(final.t)) throw new Fail(s.expected, s.got);
      }, { soft: true });
      await R.step("The test LEZ arrive", async (s) => {
        s.expected = "the LEZ balance above 0 within 3 minutes";
        let b = null;
        try { await D.until(async () => { b = await R.lezBalance(); return b > 0; }, refused ? 20000 : 180000, "x", 3000); }
        catch {
          s.got = "the LEZ row says: " + short(await R.web.text("#tok-lez04"));
          if (refused) throw new Blocked(`no test LEZ to send: the faucet said "${refused}"; Send and the balance check are not run`);
          throw new Fail(s.expected, s.got);
        }
        before = b; s.got = "balance " + b.toLocaleString("en-US");
      });
      await R.step("Send 1 LEZ", async (s) => {
        s.expected = `"Sending…" at once, then a plain line that it was sent (to ${R.sendTo})`;
        s.note = `Sent to ${R.sendTo} (--send-to). A never-used account can't be paid by address alone (the app says so), so the default is an account the network has seen.`;
        await R.web.tap({ text: "Send", within: "#net04", exact: true });
        await R.web.waitFor(`!document.getElementById("s4-send").hidden`, 8000, "Send LEZ didn't open");
        await R.web.type("#s4-to", R.sendTo);
        await R.web.type("#s4-amt", "1");
        R.web.allowSend = true;
        try {
          await R.web.tap({ sel: "#s4-send-go" });
          const started = `/Sending/.test(document.getElementById("s4-send-go").textContent) || !!document.getElementById("s4-send-m").textContent.trim()`;
          if (!(await R.web.waitFor(started, 3000, "x").catch(() => false))) {
            s.note = "The first tap on Send changed nothing within 3 s; tapped once more.";
            await R.web.tap({ sel: "#s4-send-go" });
            if (!(await R.web.waitFor(started, 3000, "x").catch(() => false))) throw new Fail(s.expected, "two taps on Send changed nothing: no \"Sending…\", no line under it", ['id="s4-send-go"']);
          }
          const now = await R.web.text("#s4-send-go"), t0 = Date.now();
          s.got = `pressed: "${now}"`;
          const { final, seen } = await watchJob(R, "#s4-send-m", 300000, "the send never ended");
          s.got = `pressed: "${now}"; ${seen.length ? "on the way: " + seen.join(" | ") + "; " : ""}after ${Math.round((Date.now() - t0) / 1000)} s: ` + short(final.t, 400);
          if (!/Sending/.test(now)) throw new Fail(s.expected, s.got);
          if (!final.ok || !/\bsent\b|confirmed|in a block/i.test(final.t)) throw new Fail(s.expected, s.got);
        } finally { R.web.allowSend = false; }
      });
      await R.step("The balance goes down", async (s) => {
        s.expected = `below ${before}`;
        let b = null;
        try { await D.until(async () => { b = await R.lezBalance(); return b !== null && b < before; }, 120000, "x", 3000); }
        catch { throw new Fail(s.expected, "still " + b); }
        s.got = "balance " + b.toLocaleString("en-US");
      }, { soft: true });
    });
  },

  async menus(R) {
    await R.journey("menus", async () => {
      await R.step("(setup) the app open and unlocked", async (s) => { await R.resetPage(); s.got = "open"; });
      await R.step("Bottom bar: Messages", async (s) => {
        s.expected = "the Messages page";
        await R.toWallet();
        await R.web.tap({ sel: "#nav-msg" });
        await R.web.waitFor(`!document.getElementById("page-msg").hidden`, 8000, "Messages didn't show");
        s.got = short(await R.web.text("#page-msg"), 160);
      }, { soft: true });
      await R.step("Bottom bar: Browser", async (s) => {
        s.expected = "the Browser opens";
        await R.web.tap({ sel: "#nav-browser" });
        await D.sleep(2500);
        const f = await D.focus();
        s.got = f.pkg === D.PKG && f.activity !== "WalletActivity" ? "native screen " + f.activity : f.activity === "WalletActivity" ? "still the wallet page: " + short((await R.web.capture()).page) : f.raw;
        if (f.pkg !== D.PKG) throw new Fail(s.expected, "the screen in front is " + f.raw);
      }, { soft: true });
      await R.step("Back from the Browser", async (s) => {
        s.expected = "the wallet page again";
        const f = await D.focus();
        if (f.activity === "BrowserActivity") { await D.back(); await D.sleep(1200); }
        if ((await D.focus()).activity === "BrowserActivity") { await D.back(); await D.sleep(1200); }
        await backToWallet(R, s);
      }, { soft: true });
      await R.step("Bottom bar: Wallet", async (s) => {
        s.expected = "the Wallet page";
        await R.ensureUnlocked();
        await R.web.tap({ sel: "#nav-wallet" });
        await R.web.waitFor(`!document.getElementById("page-main").hidden`, 8000, "Wallet didn't show");
        s.got = "Wallet shown";
      }, { soft: true });
      await R.step("Settings (the gear)", async (s) => {
        s.expected = "the Settings list";
        await R.toSettings();
        s.got = short(await R.web.text("#s-groups"), 400);
      });
      const rows = await R.web.js(`[...document.querySelectorAll("#s-groups .grow")].filter(b => !b.hidden && b.getClientRects().length).map(b => ({ id: b.id, label: b.querySelector("b").textContent }))`);
      for (const r of rows) {
        if (r.id === "go-conn" || r.id === "go-node") continue;     // native screens: their own journeys
        await R.step(`Settings > ${r.label}, and back`, async (s) => {
          s.expected = `the ${r.label} page, then Back to the Settings list`;
          if (!(await R.web.shown("#s-home"))) await R.toSettings();
          await R.web.tap({ sel: "#" + r.id });
          await R.web.waitFor(`document.getElementById("h-settings").textContent === ${JSON.stringify(r.label)}`, 8000, `the ${r.label} page didn't open`);
          const got = short(await R.web.js(`(document.getElementById("st-" + ${JSON.stringify(r.id.slice(3))}) || {}).innerText || ""`), 200);
          await R.capture(s);                                        // the page itself (shot and audit)
          await R.web.tap({ sel: "#b-settings-back" });
          await R.web.waitFor(`!document.getElementById("s-home").hidden && document.getElementById("h-settings").textContent === "Settings"`, 8000, "Back didn't return to the Settings list");
          s.got = got;
        }, { soft: true, shot: false });
      }
      await R.step("The phone's Back from a settings page", async (s) => {
        s.expected = "Back goes up to the Settings list";
        const r = rows.find((x) => x.id === "go-about") || rows.find((x) => !["go-conn", "go-node"].includes(x.id));
        await R.web.tap({ sel: "#" + r.id });
        await R.web.waitFor(`document.getElementById("h-settings").textContent === ${JSON.stringify(r.label)}`, 8000, "the page didn't open");
        await D.back();
        await R.web.waitFor(`!document.getElementById("page-settings").hidden && !document.getElementById("s-home").hidden`, 8000, "Back didn't go up to the list");
        s.got = "Settings list";
      }, { soft: true });
      await R.step("Wallet settings", async (s) => {
        s.expected = "the Wallet settings list (Names, Hide balances, All settings)";
        await R.toWallet();
        await R.web.tap({ sel: "#go-wallet-set" });
        await R.web.waitFor(`!document.getElementById("s-whome").hidden`, 8000, "Wallet settings didn't open");
        s.got = short(await R.web.text("#s-whome"), 300);
      }, { soft: true });
      const wrows = await R.web.js(`[...document.querySelectorAll("#s-wgroups .grow")].filter(b => !b.hidden && b.getClientRects().length && b.getAttribute("role") !== "switch").map(b => ({ id: b.id, label: b.querySelector("b").textContent }))`).catch(() => []);
      for (const r of wrows) {
        await R.step(`Wallet settings > ${r.label}, and back`, async (s) => {
          s.expected = `the ${r.label} page, then Back to Wallet settings`;
          await R.web.tap({ sel: "#" + r.id });
          await R.web.waitFor(`document.getElementById("h-settings").textContent === ${JSON.stringify(r.label)}`, 8000, `the ${r.label} page didn't open`);
          s.got = short(await R.web.js(`(document.getElementById("st-" + ${JSON.stringify(r.id.slice(3))}) || {}).innerText || ""`), 200);
          await R.capture(s);
          await R.web.tap({ sel: "#b-settings-back" });
          await R.web.waitFor(`!document.getElementById("s-whome").hidden`, 8000, "Back didn't return to Wallet settings");
        }, { soft: true, shot: false });
      }
      await R.step("Wallet settings > All settings", async (s) => {
        s.expected = "main Settings";
        await R.web.tap({ sel: "#go-all-wallet" });
        await R.web.waitFor(`!document.getElementById("s-home").hidden`, 8000, "All settings didn't open main Settings");
        s.got = "main Settings";
      }, { soft: true });
      await R.step("Messages settings", async (s) => {
        s.expected = "Messages' own settings page opens from Messages and comes back";
        await R.toWallet();
        await R.web.tap({ sel: "#nav-msg" });
        await R.web.waitFor(`!document.getElementById("page-msg").hidden`, 8000, "Messages didn't show");
        const me = (await R.web.locate({ sel: "#mg-me" })) || {};
        const me0 = (await R.web.locate({ sel: "#mg-me0" })) || {};
        const which = me.visible ? "#mg-me" : me0.visible ? "#mg-me0" : null;
        if (!which) throw new Fail("a Settings button on Messages", "none visible", ['id="mg-me"']);
        await R.web.tap({ sel: which });
        await R.web.waitFor(`!document.getElementById("page-settings").hidden || !!document.querySelector("#s-msg:not([hidden])")`, 8000, "Messages settings didn't open");
        s.got = short(await R.web.text("#page-settings"), 240);
        await R.capture(s);
        await D.back(); await D.sleep(800);
        await R.web.waitFor(`!document.getElementById("page-msg").hidden && document.getElementById("page-settings").hidden`, 8000, "Back didn't return to Messages");
      }, { soft: true, shot: false });
      await R.step("(end) back to the Wallet", async (s) => { await R.toWallet(); s.got = "Wallet"; }, { soft: true });
    });
  },

  async messages(R) {
    await R.journey("messages", async () => {
      await R.step("(setup) the app open and unlocked", async (s) => { await R.resetPage(); s.got = "open"; });
      await R.step("Open Messages", async (s) => {
        s.expected = "the Messages page";
        await R.toWallet();
        await R.web.tap({ sel: "#nav-msg" });
        await R.web.waitFor(`!document.getElementById("page-msg").hidden`, 8000, "Messages didn't show");
        s.got = short(await R.web.text("#page-msg"), 300);
      });
      if (await R.web.shown("#mg-on")) await R.step("Turn on messages", async (s) => {
        s.expected = "the chats list with New chat";
        s.note = "Turning on makes this phone's messaging key (kept on the phone); no message is sent.";
        await R.web.tap({ sel: "#mg-on" });
        // the chats list, or an error that stays: up to 45 s for the messaging part to settle
        await D.until(() => R.web.js(`(() => { const n = document.getElementById("mg-new"); return (n && n.getClientRects().length > 0 && !n.hidden && !/Couldn't load/.test(document.getElementById("page-msg").innerText)) || !!document.getElementById("mg-on-m").textContent.trim(); })()`), 45000, "x", 1000).catch(() => {});
        const err = await R.web.text("#mg-on-m");
        s.got = short(await R.web.text("#page-msg"), 300);
        if (err.trim()) throw new Fail(s.expected, err);
        if (/Couldn't load/.test(s.got)) throw new Fail(s.expected + ", loaded", "after 45 s the page still says: " + s.got, ["Couldn't load your chats"]);
        if (!(await R.web.shown("#mg-new"))) throw new Fail(s.expected, "no New chat button after 45 s; the page says: " + s.got, ["Couldn't load your chats"]);
      }, { soft: true });
      await R.step("New chat", async (s) => {
        s.expected = "the New chat screen with a name field";
        await R.web.tap({ sel: "#mg-new" });
        try { await R.web.waitFor(`!document.getElementById("mg-newv").hidden`, 8000, "x"); }
        catch { throw new Fail(s.expected, "the New chat button was tapped and nothing opened; the page says: " + short(await R.web.text("#page-msg"), 200), ['$("mg-newv").hidden = !ready']); }
        s.got = short(await R.web.text("#mg-newv"), 200);
      });
      await R.step("Look up jef", async (s) => {
        s.expected = "a result for jef: a card with Start chat, or a plain line why not";
        await R.web.type("#mg-to", "jef");
        await R.web.tap({ sel: "#mg-look" });
        await R.web.waitFor(`(() => { const t = document.getElementById("mg-found").innerText; return t && !/Looking up/.test(t); })()`, 45000, "the lookup never ended");
        s.got = short(await R.web.text("#mg-found"), 300);
        const can = (await R.web.locate({ text: "Start chat", within: "#mg-found" })) || (await R.web.locate({ text: "Open chat", within: "#mg-found" }));
        if (!can && /couldn't|can't reach|try again|isn't a registered/i.test(s.got)) throw new Fail(s.expected, s.got);
        if (!can) s.note = "No Start chat for jef; the app says why (quoted). The chat is started by messaging address next.";
      }, { soft: true });
      if (!(await R.web.locate({ text: "Start chat", within: "#mg-found" })) && !(await R.web.locate({ text: "Open chat", within: "#mg-found" }))) await R.step("Start a chat by messaging address instead", async (s) => {
        s.expected = "a contact card with Start chat";
        s.note = "jef has no messaging address, so the chat is started with a messaging address made for this run (a fresh X25519 key; its private half is thrown away). Nothing is sent to it.";
        const { publicKey } = generateKeyPairSync("x25519");
        const hex = Buffer.from(publicKey.export({ format: "jwk" }).x, "base64url").toString("hex");
        await R.web.type("#mg-to", "msg:" + hex);
        await R.web.tap({ sel: "#mg-look" });
        await R.web.waitFor(`!!document.getElementById("mg-found").innerText.trim()`, 15000, "no answer for the address");
        s.got = short(await R.web.text("#mg-found"), 300);
        if (!(await R.web.locate({ text: "Start chat", within: "#mg-found" })) && !(await R.web.locate({ text: "Open chat", within: "#mg-found" }))) throw new Fail(s.expected, s.got);
      });
      await R.step("Open the chat", async (s) => {
        s.expected = "the chat with an empty composer and a disabled Send";
        const t = (await R.web.locate({ text: "Start chat", within: "#mg-found" })) ? "Start chat" : "Open chat";
        await R.web.tap({ text: t, within: "#mg-found" });
        await R.web.waitFor(`!!document.querySelector(".ov .cmp textarea")`, 15000, "the chat didn't open");
        const st = await R.web.js(`(() => { const ta = document.querySelector(".ov .cmp textarea"), go = document.querySelector(".ov .cmp .go"); return { v: ta.value, dis: go.disabled, ph: ta.placeholder }; })()`);
        s.got = `composer "${st.v}" (placeholder "${st.ph}"), Send ${st.dis ? "disabled" : "ENABLED"}`;
        if (st.v || !st.dis) throw new Fail(s.expected, s.got);
      });
      await R.step("Type a message (never sent)", async (s) => {
        s.expected = "Send turns on once there is text; nothing is sent (Send is not pressed)";
        await R.web.setValue(".ov .cmp textarea", "journey test, not sent");
        await D.sleep(400);
        const st = await R.web.js(`(() => { const go = document.querySelector(".ov .cmp .go"); return { dis: go.disabled, line: (document.querySelector(".ov .cmp-line") || {}).innerText || "" }; })()`);
        s.got = `Send ${st.dis ? "disabled" : "enabled"}${st.line ? "; line: " + st.line : ""}; chat requests blocked so far: ${R.web.blocked.filter((b) => b.url.includes("/messages/")).length}`;
        if (st.dis) throw new Fail(s.expected, s.got);
      });
      await R.step("Leave the chat without sending", async (s) => {
        s.expected = "Back closes the chat; nothing was sent";
        await R.web.setValue(".ov .cmp textarea", "");
        await D.back(); await D.sleep(800);
        if (await R.web.js(`!!document.querySelector(".ov .cmp textarea")`)) { await D.back(); await D.sleep(800); }
        const open = await R.web.js(`!!document.querySelector(".ov .cmp textarea")`);
        const sent = R.web.blocked.filter((b) => b.url.includes("/messages/")).length;
        s.got = `chat ${open ? "still open" : "closed"}; chat requests blocked: ${sent}; list: ` + short(await R.web.text("#page-msg"), 200);
        if (open || sent) throw new Fail(s.expected, s.got);
      }, { soft: true });
      await R.step("(end) back to the Wallet", async (s) => { await R.toWallet(); s.got = "Wallet"; }, { soft: true });
    });
  },

  async connections(R) {
    await R.journey("connections", async () => {
      await R.step("(setup) the app open and unlocked", async (s) => { await R.resetPage(); s.got = "open"; });
      await R.step("Settings > Connections", async (s) => {
        s.expected = "the native Connections screen";
        await R.toSettings();
        await R.web.tap({ sel: "#go-conn" });
        await waitActivity("ConnectionsActivity");
        s.got = "ConnectionsActivity";
      });
      await R.step("Mode cards, this phone's name, Connect to a phone", async (s) => {
        const want = ["Online", "Mesh only", "Bridge", "This phone's name", "Connect to a phone"];
        s.expected = want.map((w) => `"${w}"`).join(", ");
        const nodes = await nativeWait("Connect to a phone", 15000, "the Connections texts");
        const blob = textOf(nodes);
        const missing = want.filter((w) => !has(blob, w));
        s.got = missing.length ? "missing: " + missing.join(", ") : short(blob.replace(/\n/g, " · "), 400);
        if (missing.length) throw new Fail(s.expected, s.got, missing);
      }, { soft: true });
      await R.step("The screen stays still (no constant redraw)", async (s) => {
        s.expected = "two UI dumps 4 s apart the same, and few frames drawn while idle";
        await D.sh(`dumpsys gfxinfo ${D.PKG} reset`).catch(() => "");
        const a = await D.uiDump();
        await D.sleep(4000);
        const b = await D.uiDump();
        const gfx = await D.sh(`dumpsys gfxinfo ${D.PKG}`).catch(() => "");
        const frames = Number((/Total frames rendered:\s*(\d+)/.exec(gfx) || [])[1] ?? NaN);
        const sig = (n) => n.map((x) => `${x.cls}|${x.text}|${x.desc}|${x.bounds.join(",")}`);
        const sa = sig(a), sb = sig(b);
        const diff = sa.filter((x) => !sb.includes(x)).concat(sb.filter((x) => !sa.includes(x)));
        s.got = `${diff.length ? diff.length + " views differ (" + diff.slice(0, 4).join(" ; ") + ")" : "the dumps match"}; frames drawn in about 6 s: ${isNaN(frames) ? "unknown" : frames}; dumps that waited for idle: ${(a.idleFail || 0) + (b.idleFail || 0)}`;
        if (diff.length || frames > 60 || (a.idleFail || 0) + (b.idleFail || 0) > 0) throw new Fail(s.expected, s.got, ["refresh", "postDelayed"]);
      }, { soft: true });
      await R.step("Change name", async (s) => {
        s.expected = "a way to type the name opens, and Back closes it";
        await nativeTap("Change name");
        await D.sleep(1200);
        const nodes = await D.uiDump();
        s.got = short(textOf(nodes).replace(/\n/g, " · "), 300);
        await R.capture(s);
        await D.back(); await D.sleep(800);
        if ((await D.focus()).activity !== "ConnectionsActivity") { await D.back(); await D.sleep(800); }
      }, { soft: true, shot: false });
      let pairNodes = null;
      await R.step("Connect to a phone: the pair screen", async (s) => {
        s.expected = "the pair screen with a QR code";
        if ((await D.focus()).activity !== "ConnectionsActivity") await waitActivity("ConnectionsActivity", 8000);
        await nativeTap("Connect to a phone");
        const f = await D.until(async () => { const x = await D.focus(); return x.activity && x.activity !== "ConnectionsActivity" ? x : null; }, 15000, "the pair screen didn't open").catch(async () => D.focus());
        await D.sleep(2500);
        const nodes = await D.uiDump();
        s.got = `${f.activity}: ` + short(textOf(nodes).replace(/\n/g, " · "), 300);
        pairNodes = nodes;
        if (f.pkg !== D.PKG || f.activity === "ConnectionsActivity") throw new Fail("the pair screen", s.got, ["MeshPairActivity"]);
      }, { soft: true });
      await R.step("The pair screen's QR code", async (s) => {
        s.expected = "a square QR view of 300 px or more, or a line saying why it isn't there (the emulator has no hotspot)";
        const nodes = pairNodes || await D.uiDump();
        const imgs = nodes.filter((n) => /Image|View$/.test(n.cls) && (n.bounds[2] - n.bounds[0]) >= 300 && (n.bounds[3] - n.bounds[1]) >= 300 && Math.abs((n.bounds[2] - n.bounds[0]) - (n.bounds[3] - n.bounds[1])) < 80);
        const qr = imgs.find((n) => /qr|code/i.test(n.desc + n.text + n.rid)) || imgs[0];
        const why = nodes.map((n) => n.text).find((t) => /code shows once|shows here once/i.test(t || ""));
        s.got = qr ? "square view " + (qr.bounds[2] - qr.bounds[0]) + "x" + (qr.bounds[3] - qr.bounds[1]) + (qr.desc ? ' "' + qr.desc + '"' : "") : "no QR; the screen says: " + (why || "nothing about it");
        if (!qr && why) s.note = "No QR on the emulator; the pair screen says why (quoted). Not counted as a failure.";
        if (!qr && !why) throw new Fail(s.expected, s.got, ["MeshPairActivity"]);
      }, { soft: true, shot: false });
      await R.step("Back to Connections", async (s) => {
        s.expected = "Connections again";
        if ((await D.focus()).activity !== "ConnectionsActivity") { await D.back(); }
        await waitActivity("ConnectionsActivity", 8000);
        s.got = "ConnectionsActivity";
      }, { soft: true });
      await R.step("Back to the wallet", async (s) => { s.expected = "the wallet page"; await backToWallet(R, s); }, { soft: true });
    });
  },

  async node(R) {
    await R.journey("node", async () => {
      await R.step("(setup) the app open and unlocked", async (s) => { await R.resetPage(); s.got = "open"; });
      await R.step("Settings > Node", async (s) => {
        s.expected = "the native Node screen";
        await R.toSettings();
        await R.web.tap({ sel: "#go-node" });
        await waitActivity("NodeActivity");
        s.got = "NodeActivity";
      });
      let startLabel = null;
      await R.step("Height card, State, Start/Stop", async (s) => {
        s.expected = "a height line (block / Last known), a State line, and a Start or Stop button";
        const nodes = await nativeWait(/^State/, 15000, "the State line");
        const blob = textOf(nodes);
        const start = D.findNode(nodes, /^(Start|Stop)( the node)?$/);
        startLabel = start && (start.text || start.desc);
        const height = /block|Last known|height/i.test(blob);
        s.got = `height line: ${height ? "yes" : "no"}; button: ${startLabel || "none"}; ` + short(blob.replace(/\n/g, " · "), 360);
        if (!height || !startLabel) throw new Fail(s.expected, s.got, ["Last known"]);
      }, { soft: true });
      if (startLabel && /^Start/.test(startLabel)) {
        await R.step("Start the node", async (s) => {
          s.expected = "the button turns to Stop (or Starting…) and the state changes";
          await nativeTap(/^Start( the node)?$/);
          const nodes = await nativeWait(/^(Stop|Stopping…|Starting…)( the node)?$/, 30000, "Stop after Start");
          s.got = short(textOf(nodes).replace(/\n/g, " · "), 300);
        }, { soft: true });
        await R.step("Stop the node", async (s) => {
          s.expected = "the button back to Start";
          await nativeTap(/^Stop( the node)?$/, "a Stop button");
          const nodes = await nativeWait(/^Start( the node)?$/, 45000, "Start after Stop");
          s.got = short(textOf(nodes).replace(/\n/g, " · "), 300);
        }, { soft: true });
      } else if (startLabel) R.notes.push("node: the node was already running; it was left as it was.");
      await R.step("Back to the wallet", async (s) => { s.expected = "the wallet page"; await backToWallet(R, s); }, { soft: true });
    });
  },
};
