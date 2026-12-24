// Settings > Your computer: the screen of Names Remote on this phone. What it does is in remote-core.js; this draws
// it, gives it the saved chats to keep its state in (encrypted by the page) and the app's server to send through, and
// shows no key, no secret and no scanned text. messages.js starts it: its frames come on the messaging inbox.
import { Remote, readTo, readAmount, sendWords, cleanText, isFinal } from "./remote-core.js";

const HTML = `
  <h2 id="h-s-remote">Your computer</h2>
  <p class="msg bad" id="rm-node" role="status" style="margin:0 0 12px" hidden></p>
  <button type="button" id="rm-fix" style="width:100%;margin:0 0 14px" hidden>Open node</button>
  <div class="card" id="rm-off" hidden>
    <p style="margin:0">See your balances from Names on your computer, and ask it to send. You approve each payment on the computer.</p>
    <p class="note">The phone and the computer talk through Messages, which is off on this phone.</p>
    <button type="button" class="primary" id="rm-on">Turn on messages</button>
    <p class="msg" id="rm-on-m" role="status"></p>
  </div>
  <div class="card" id="rm-idle" hidden>
    <p class="msg warn" id="rm-note" role="status" style="margin:0 0 12px" hidden></p>
    <p class="msg warn" id="rm-left" style="margin:0 0 12px;overflow-wrap:anywhere" hidden></p>
    <p style="margin:0">See your balances from Names on your computer, and ask it to send. You approve each payment on the computer.</p>
    <p class="note">On the computer, open Names and choose to connect a phone. It shows a code. Scan it here.</p>
    <button type="button" class="primary" id="rm-scan">Connect</button>
    <p class="msg" id="rm-idle-m" role="status"></p>
  </div>
  <div class="card" id="rm-code" hidden>
    <h3 id="rm-code-h" style="margin-top:0">Connect to this computer?</h3>
    <p class="big" id="rm-digits" style="margin:12px 0 4px" hidden></p>
    <p class="note" style="margin-top:0" id="rm-code-n" role="status"></p>
    <div id="rm-confirm">
      <label for="rm-name">What your computer calls this phone</label>
      <input id="rm-name" type="text" maxlength="40" autocomplete="off" autocorrect="off" spellcheck="false">
      <p class="hint">Computer's key: <span class="hash" id="rm-key"></span></p>
      <div class="row"><button type="button" id="rm-no">Cancel</button><button type="button" class="primary" id="rm-yes">Connect</button></div>
    </div>
    <div id="rm-wait"><button type="button" class="primary" id="rm-same" hidden>It's the same code</button><button type="button" id="rm-stop" style="width:100%;margin-top:14px">Cancel</button></div>
    <p class="msg" id="rm-code-m" role="status"></p>
  </div>
  <div id="rm-linked" hidden>
    <div class="card">
      <h3 style="margin-top:0;overflow-wrap:anywhere" id="rm-pc"></h3>
      <p class="note" style="margin-top:4px" id="rm-perms"></p>
      <p class="msg warn" id="rm-left2" style="overflow-wrap:anywhere" hidden></p>
    </div>
    <div class="card" id="rm-sent" hidden>
      <h3 style="margin-top:0">Your request</h3>
      <div role="status"><p class="msg" id="rm-st" style="margin-top:0;font-weight:600"></p><p class="note" id="rm-st-n" style="overflow-wrap:anywhere"></p></div>
      <details id="rm-tx-d" hidden><summary>Transaction</summary><p class="hash" id="rm-tx"></p></details>
      <button type="button" id="rm-ok" style="width:100%;margin-top:14px">OK</button>
    </div>
    <div class="card" id="rm-bal" hidden>
      <h3 style="margin-top:0">Balances</h3>
      <div id="rm-rows"></div>
      <p class="note" id="rm-bal-n"></p>
      <button type="button" id="rm-refresh" style="width:100%;margin-top:14px">Refresh</button>
      <p class="msg" id="rm-bal-m" role="status"></p>
    </div>
    <div class="card" id="rm-ask" hidden>
      <h3 style="margin-top:0">Ask to send</h3>
      <div id="rm-step1">
        <label for="rm-to">To</label>
        <div class="pwrow"><input id="rm-to" type="text" placeholder="LNS name or account" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="160"><button type="button" id="rm-to-scan" hidden>Scan</button></div>
        <label for="rm-amt">Amount (LEZ)</label>
        <input id="rm-amt" type="text" inputmode="numeric" autocomplete="off" maxlength="60" placeholder="0">
        <button type="button" class="primary" id="rm-review">Review</button>
      </div>
      <div id="rm-step2" hidden>
        <p style="margin:0;font-weight:600;overflow-wrap:anywhere" id="rm-q"></p>
        <p class="hash" id="rm-q-to" style="margin:6px 0 0"></p>
        <p class="note">You approve it on your computer. Nothing is sent before that.</p>
        <p class="msg warn" id="rm-q-w" role="status"></p>
        <div class="row"><button type="button" id="rm-back">Back</button><button type="button" class="primary" id="rm-go">Ask to send</button></div>
      </div>
      <p class="msg" id="rm-ask-m" role="status"></p>
    </div>
    <button type="button" id="rm-unpair" style="width:100%">Disconnect</button>
    <p class="msg" id="rm-pc-m" role="status"></p>
  </div>`;
const NOTES = {
  refused: "Your computer said no, so this phone isn't connected.",
  timeout: "Your computer didn't answer, so this phone isn't connected. Open Names on it and make a new code.",
  ended: "Your computer disconnected this phone.",
  ended_send: "Your computer disconnected this phone. A payment you asked for may still have gone out. Check on your computer.",
};
const READ_WORDS = {
  late: "Your computer didn't answer. Is Names open on it?",
  expired: "It reached your computer too late. Try again.",
  clock: "The clocks on this phone and your computer don't match. Check the date and time on both.",
  not_allowed: "Your computer doesn't allow this now.",
  too_many: "Too many requests. Wait a while, then try again.",
};
const PAGE = 40;                          // frames read in one go
const TICK = 60000;                       // time does its part at least this often, however many frames wait

/** The app's encrypted saved chats as remote-core.js's storage: one part of them, `remote`, always replaced whole. */
export function chatStorage(chat) {
  const read = () => (chat.store && chat.store.remote ? structuredClone(chat.store.remote) : null);
  return {
    get: read,
    async update(fn, bg) {
      if (fn(read() || {}) === false) return false;      // nothing to change: nothing is saved
      let before, mine, go = true;
      try {
        await chat.mutate(st => { const next = structuredClone(st.remote || {}); before = st.remote; go = fn(next) !== false; if (go) st.remote = next; mine = st.remote; }, bg);
      } catch (e) {
        if (go && mine && chat.store.remote === mine) { if (before) chat.store.remote = before; else delete chat.store.remote; }
        throw e;
      }
      return go;
    },
  };
}
const unb64 = s => Uint8Array.from(atob(s), c => c.charCodeAt(0));
const b64 = u => btoa(Array.from(u, c => String.fromCharCode(c)).join(""));

/**
 * deps, all of the page: $, el, api, bgApi, unlocked(), session() -> { chat, me, status } as they are now,
 * turnOn() -> an error's words or "", lookup(name), startScan, parseScan, SCAN, lockedNow(), confirmSheet, hidden() ->
 * whether balances are hidden, refresh(), canOpenNode() -> whether the app has a Node screen, openNode() opens it.
 */
export function remoteUi(deps) {
  const { $, el, api, bgApi, unlocked, session, startScan, parseScan, SCAN, lockedNow, confirmSheet } = deps;
  const box = el("section", { id: "s-remote", hidden: true });
  box.setAttribute("aria-labelledby", "h-s-remote"); box.innerHTML = HTML;
  let core = null, forChat = null, looking = null, ticked = 0, pend = null, doing = "";
  const ready = () => { const { chat } = session(); return !!(unlocked() && chat && chat.ready && chat.storeOk); };
  /** The model of the chats loaded now; null while they aren't. */
  function model() {
    const { chat, me } = session();
    if (!ready()) return null;
    if (forChat !== chat) {
      forChat = chat; ticked = Date.now();
      core = new Remote({ me: { secret: me.secret }, storage: chatStorage(chat), transport: async (topic, frame, bg) => {
        const r = await (bg ? bgApi : api)("/api/messages/remote/send", { topic, payload: b64(frame) });
        if (r.ok) return { sent: true };
        // the server says whether it may have gone out; refused before it got that far (locked): surely not
        return { sent: r.data.sent === false || r.status === 401 || r.status === 403 ? false : null, error: r.data.error };
      } });
    }
    return core;
  }
  const here = () => !$("page-settings").hidden && !!$("st-remote") && !$("st-remote").hidden;
  const say = (id, text, cls = "") => { const m = $(id); m.className = "msg" + (cls ? " " + cls : ""); if (m.textContent !== text) m.textContent = text; };
  const set = (id, text) => { if ($(id).textContent !== text) $(id).textContent = text; };
  /** "3:41 PM", with the day when it isn't today. */
  const when = t => { const d = new Date(t), time = { hour: "numeric", minute: "2-digit" }; return d.toDateString() === new Date().toDateString() ? d.toLocaleTimeString([], time) : d.toLocaleString([], { month: "short", day: "numeric", ...time }); };
  const lez = n => BigInt(n).toLocaleString("en-US") + " LEZ";

  function draw() {
    const { chat, status } = session(), open = !!unlocked(), c = model(), v = c && c.view();
    box.hidden = !open || !(SCAN || (v && v.link));       // the code is scanned: without a scanner there is nothing to do here
    if (!here()) return;
    const off = open && !!status && !status.key;
    $("rm-off").hidden = !off;
    $("rm-idle").hidden = !v || !!(v.offer || v.waiting || v.link);
    $("rm-code").hidden = !v || !(v.offer || v.waiting) || !!v.link;
    $("rm-linked").hidden = !v || !v.link;
    const n = status && status.node, line = $("rm-node");
    const bad = !open || off ? "" : chat && chat.ready && !chat.storeOk ? "Your saved chats can't be opened on this phone, so it can't connect. Open Messages to see what to do."
      : n && n.reachable === false ? "Messages are offline, so your computer can't be reached now." : n && n.starting ? "Messages are connecting…" : !v ? "Loading…" : "";
    line.hidden = !bad; if (line.textContent !== bad) line.textContent = bad;
    line.className = "msg " + (bad && !/…$/.test(bad) ? "bad" : "");
    $("rm-fix").hidden = !(open && !off && n && n.reachable === false && deps.canOpenNode());      // the messaging node is switched on there
    if (!v) return;
    $("rm-note").hidden = !NOTES[v.note]; set("rm-note", NOTES[v.note] || "");
    const e = v.note === "ended_send" ? null : v.elsewhere;                    // (that note says it already)
    for (const id of ["rm-left", "rm-left2"]) { $(id).hidden = !e; set(id, e ? "You asked " + e.name + " to send " + lez(e.amount) + " to " + e.who + ". This phone doesn't know how it ended. Check on that computer, or connect to it again." : ""); }
    if (v.offer || v.waiting) {
      const w = !!v.waiting, code = w ? v.waiting.code : "", same = w && v.waiting.same;
      $("rm-digits").hidden = !code; set("rm-digits", code ? code.slice(0, 3) + " " + code.slice(3) : "");
      if (code) $("rm-digits").setAttribute("aria-label", [...code].join(" ")); else $("rm-digits").removeAttribute("aria-label");
      set("rm-code-h", !w ? "Connect to this computer?" : code && !same ? "Is it the same code?" : "Waiting for your computer…");
      set("rm-code-n", !w ? "Tap Connect. Then both screens show a code to compare."
        : !code ? "This can take a minute or more. Keep Names open on the computer. A code shows here next."
        : same ? "Now allow this phone on the computer. This can take a minute or more after that."
        : "Check that your computer shows the same code. If it is different, tap Cancel.");
      $("rm-same").hidden = !code || same;
      $("rm-confirm").hidden = w; $("rm-wait").hidden = !w;
      if (v.offer) set("rm-key", v.offer.key);
    }
    if (!v.link) return;
    const l = v.link;
    set("rm-pc", "Connected to " + l.name);
    set("rm-perms", l.paused ? "Paused on the computer. Nothing works here until it is resumed there."
      : l.read && l.ask ? "It lets this phone see balances and ask to send." : l.read ? "It lets this phone see balances." : l.ask ? "It lets this phone ask to send."
      : "It allows nothing yet. Choose on the computer what this phone may do.");
    $("rm-bal").hidden = !l.read || l.paused;
    const b = v.balances, rows = $("rm-rows"), hide = deps.hidden(), key = JSON.stringify([b && b.list, hide]);
    if (rows.dataset.key !== key) {
      rows.dataset.key = key;
      rows.replaceChildren(...(b ? b.list : []).map(a => el("div", { className: "acct" },
        el("div", { className: "top" }, el("span", { className: "name", textContent: a.label || "Account" }),
          el("span", { className: "bal", textContent: a.balance === null ? "Not read yet" : hide ? "••••" : lez(a.balance) })),
        el("div", { className: "addr" }, el("code", { textContent: a.account })))));
    }
    const waiting = v.reading && Date.now() - v.reading < 90000;
    set("rm-bal-n", !b ? (waiting ? "Asking your computer… This can take a minute or more." : "") : !b.list.length ? "No accounts are shared with this phone. Choose them on the computer."
      : (b.list.some(a => a.balance === null) ? "Some aren't read yet: refresh in a minute. " : "") + "Asked your computer at " + when(b.at) + "." + (b.network ? " Network: " + b.network + "." : ""));
    $("rm-refresh").disabled = !!waiting || doing === "read" || !!v.readWait;
    set("rm-refresh", waiting || doing === "read" ? "Asking…" : v.readWait === "read_hour" ? "Wait a while to refresh again" : v.readWait ? "Wait a minute to refresh again" : "Refresh");
    if (!waiting && doing !== "read" && (v.readError || !$("rm-bal-m").dataset.own)) { say("rm-bal-m", v.readError ? READ_WORDS[v.readError] || "Your computer couldn't read them. Try again." : "", v.readError ? "bad" : ""); delete $("rm-bal-m").dataset.own; }
    const s = v.send;
    $("rm-sent").hidden = !s;
    $("rm-ask").hidden = !!s || !l.ask || l.paused;
    if (s) {
      const w = sendWords(s);
      say("rm-st", w.title, w.cls); set("rm-st-n", w.text);
      $("rm-tx-d").hidden = !s.tx; set("rm-tx", s.tx);
      $("rm-ok").hidden = !(isFinal(s.state) || s.state === "unknown");
    }
  }
  function step(n) { $("rm-step1").hidden = n !== 1; $("rm-step2").hidden = n !== 2; if (n === 1) pend = null; }
  /** Runs a button's work: it says so at once, and every end is a plain line in `msg`. */
  async function press(id, text, msg, f) {
    const b = $(id), was = b.textContent; if (b.disabled) return;
    b.disabled = true; b.textContent = text; say(msg, "");
    try { await f(); } catch (e) { if (e.status === 401) return lockedNow(); say(msg, e.message || "That didn't work. Try again.", "bad"); }
    finally { b.disabled = false; b.textContent = was; draw(); }
  }
  const need = () => { const c = model(); if (!c) throw new Error("Messages are still loading. Try again in a moment."); return c; };

  function wire() {
    $("rm-fix").addEventListener("click", () => deps.openNode());
    $("rm-to-scan").hidden = !SCAN;
    $("rm-on").addEventListener("click", () => press("rm-on", "Turning on…", "rm-on-m", async () => { const bad = await deps.turnOn(); if (bad) throw new Error(bad); }));
    $("rm-scan").addEventListener("click", () => {
      const b = $("rm-scan"); b.disabled = true; b.textContent = "Scanning…"; say("rm-idle-m", "");
      const started = startScan({ purpose: "computer", end: () => { b.disabled = false; b.textContent = "Connect"; },
        ok: text => {
          try { const c = need(); c.scan(text); $("rm-name").value = phoneName(); say("rm-code-m", ""); c.clearNote().catch(() => {}); }
          catch (e) { say("rm-idle-m", e.message, "bad"); }
          draw(); window.scrollTo(0, 0);
        },
        fail: m => say("rm-idle-m", m, "bad") });
      if (!started) { b.disabled = false; b.textContent = "Connect"; say("rm-idle-m", "The scanner didn't open. Try again.", "bad"); }
    });
    $("rm-no").addEventListener("click", () => { const c = model(); if (c) c.dropOffer(); draw(); });
    $("rm-yes").addEventListener("click", () => press("rm-yes", "Connecting…", "rm-code-m", () => need().connect($("rm-name").value).catch(e => {
      if (e.code === "offer_expired") { say("rm-idle-m", e.message, "bad"); return; }      // (back at the start: said there)
      throw e;
    })));
    $("rm-stop").addEventListener("click", () => press("rm-stop", "Stopping…", "rm-code-m", () => need().cancel()));
    $("rm-same").addEventListener("click", () => press("rm-same", "Connecting…", "rm-code-m", () => need().confirm()));
    $("rm-unpair").addEventListener("click", () => {
      const c = model(), v = c && c.view(); if (!v || !v.link) return;
      const waiting = v.send && !isFinal(v.send.state) ? " A payment you asked for can still go out if it was approved: check on the computer." : "";
      confirmSheet("Disconnect from " + v.link.name + "?", "This phone stops seeing balances and can't ask to send. To connect again, scan a new code." + waiting, "Disconnect", true,
        () => press("rm-unpair", "Disconnecting…", "rm-pc-m", async () => { await need().unpair(); step(1); $("rm-to").value = $("rm-amt").value = ""; }));
    });
    $("rm-refresh").addEventListener("click", () => read(false));
    $("rm-to-scan").addEventListener("click", () => {
      const b = $("rm-to-scan"); b.disabled = true; b.textContent = "Scanning…"; say("rm-ask-m", "");
      const started = startScan({ purpose: "send", end: () => { b.disabled = false; b.textContent = "Scan"; },
        ok: text => { const p = parseScan(text);
          if (p.kind === "lez") { $("rm-to").value = p.value; return; }
          say("rm-ask-m", p.kind === "msg" ? "That's a messaging address. LEZ can't go to it." : p.kind === "wallet" ? "That's a Logos wallet address. LEZ goes to an LNS name or a LEZ account."
            : p.pair ? p.error : "That code isn't a LEZ account. Ask them for the code on their LEZ Receive.", "bad"); },
        fail: m => say("rm-ask-m", m, "bad") });
      if (!started) { b.disabled = false; b.textContent = "Scan"; say("rm-ask-m", "The scanner didn't open. Type the LNS name instead.", "bad"); }
    });
    $("rm-review").addEventListener("click", () => press("rm-review", "Checking…", "rm-ask-m", async () => {
      const who = readTo($("rm-to").value), amount = readAmount($("rm-amt").value);
      // looked up here only to say a likely typing mistake early; the computer looks it up itself before it pays
      let none = false;
      if (who.name) none = await Promise.race([deps.lookup(who.name).then(r => r === null, () => false), new Promise(ok => setTimeout(ok, 6000, false))]);
      if (!ready()) return;
      pend = { to: $("rm-to").value, amount };
      set("rm-q", "Ask your computer to send " + lez(amount) + " to " + who.who + "?"); set("rm-q-to", who.name ? "" : who.to);
      say("rm-q-w", none ? "This phone can't find the LNS name " + who.name + ". Check how it's written." : "", "warn");
      $("rm-step1").hidden = true; $("rm-step2").hidden = false; $("rm-ask").scrollIntoView({ block: "nearest" });
    }));
    $("rm-back").addEventListener("click", () => { step(1); say("rm-ask-m", ""); });
    $("rm-go").addEventListener("click", () => press("rm-go", "Asking…", "rm-ask-m", async () => {
      const p = pend; if (!p) return;
      await catchUp();
      await need().send(p.to, p.amount);
      step(1); $("rm-to").value = $("rm-amt").value = ""; window.scrollTo(0, 0);      // (the request shows at the top)
    }));
    $("rm-ok").addEventListener("click", () => press("rm-ok", "OK", "rm-ask-m", async () => { const c = need(), s = c.view().send; if (s) await c.dismiss(s.id); }));
  }
  async function read(bg) {
    if (doing) return;
    doing = "read"; delete $("rm-bal-m").dataset.own; say("rm-bal-m", ""); draw();
    try { if (!bg) { need(); await catchUp(); } await need().accounts(bg); }
    catch (e) { if (e.status === 401) return lockedNow(); if (!bg) { say("rm-bal-m", e.message, "bad"); $("rm-bal-m").dataset.own = "1"; } }
    finally { doing = ""; draw(); }
  }
  /** "Pixel 8" from the browser's own words about the phone, else "My phone"; the person can change it. */
  function phoneName() {
    const m = /Android[^;)]*;\s*([^;)]+?)(?:\s+Build\/[^)]*)?(?:;\s*wv)?\)/.exec(navigator.userAgent || "");
    const n = m ? cleanText(m[1], 40) : "";
    return n.length > 1 && !/^(?:wv|mobile)$/i.test(n) ? n : "My phone";
  }

  let auto = 0;
  /** Reads the frames that came in, then lets time do its part. Part of the page's own refresh; never the user. True when more wait. */
  function sync() { return looking || (looking = look().finally(() => { looking = null; draw(); })); }
  /**
   * Before a request the person makes: what waits already is read first, so it goes by what the computer allows now, not by
   * what it allowed when this page was last open. Not without end: somebody may be filling the inbox.
   */
  async function catchUp() { await looking; for (let i = 0; i < 10 && await sync(); i++); }
  async function look() {
    const c = model(); let more = false;
    if (!c) return more;
    try {
      const r = await bgApi("/api/messages/remote/inbox"), got = r.ok && Array.isArray(r.data.frames) ? r.data.frames : null;
      const ids = [];
      try { for (const f of (got || []).slice(0, PAGE)) { if (model() !== c) return false; await c.receive(unb64(f.payload)); ids.push(f.n); } }
      finally { if (ids.length && model() === c) await bgApi("/api/messages/remote/done", { ids }); }
      if (!got || model() !== c) return more;
      more = got.length > PAGE;
      if (!more || Date.now() - ticked >= TICK) { ticked = Date.now(); await c.tick(); }
      // the first balances come by themselves, once the screen shows
      const v = c.view();
      if (here() && v.link && v.link.read && !v.link.paused && !v.balances && !v.reading && !v.readError && Date.now() - auto > 60000) { auto = Date.now(); await read(true); }
    } catch (e) { if (e.status === 401) lockedNow(); }     // (a frame that couldn't be saved stays, for the next time)
    return more;
  }
  /** The wallet locked: nothing of it stays in the page. */
  function forget() {
    core = null; forChat = null; pend = null; doing = "";
    if (!$("rm-rows")) return;
    step(1); box.hidden = true;
    for (const id of ["rm-off", "rm-idle", "rm-code", "rm-linked"]) $(id).hidden = true;
    for (const id of ["rm-to", "rm-amt", "rm-name"]) $(id).value = "";
    for (const id of ["rm-digits", "rm-key", "rm-pc", "rm-perms", "rm-rows", "rm-bal-n", "rm-q", "rm-q-to", "rm-q-w", "rm-st", "rm-st-n", "rm-tx", "rm-note", "rm-left", "rm-left2", "rm-idle-m", "rm-code-m", "rm-pc-m", "rm-bal-m", "rm-ask-m"]) $(id).textContent = "";
    $("rm-digits").removeAttribute("aria-label"); delete $("rm-rows").dataset.key; delete $("rm-bal-m").dataset.own;
  }
  return {
    box, wire, draw, sync, forget,
    /** Whether the page should look often: the screen shows, or an answer is awaited. */
    wants() { if (here()) return true; const c = model(); return !!c && c.view().active; },
    /** The row in Settings. */
    state() {
      const { status } = session(), c = model(), v = c && c.view();
      if (status && !status.key) return "Not connected";
      if (!v) return "";
      return v.link ? (v.link.paused ? ["Paused by " + v.link.name, "warn"] : "Connected to " + v.link.name) : v.waiting ? "Waiting for your computer" : "Not connected";
    },
  };
}
