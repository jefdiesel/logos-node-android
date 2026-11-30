// The Wallet's LEZ 0.4 part (the network of the shipped profile, app/lez04.json, or another entered in Settings), below the
// Logos coins. Loaded by index.html in the Android app; uses its globals ($, api, lockedNow, openSettings, balHidden,
// MASK).
// - The phone's own LEZ 0.4 account (once it has one: /net04/sign04.js) and the watched addresses
//   (view-only), read by the server (app/lez04.py) at most every 30 s and only while the Wallet itself is on screen
//   (once more after an unlock or a change of what is watched). Send and Receive open the signer's panels.
// - Settings > Network (#s-net): which LEZ network profile is in use (the shipped one, or one entered by RPC URL and
//   chain id, with Advanced: its LEZ version, zone id, program ids and faucet; the server switches only if that RPC
//   reports that chain id, and that zone id for a version with zones), what it sees, and the addresses watched there.
// - A lock reloads the page (index.html's lockedNow); NET04.lock() empties all of it first, the NFTs screen too
//   (NFT04.lock, /net04/nft.js).
(() => {
  const view = $("net04"), sec = $("s-net");
  if (!view || !sec) return;
  let timer = null, busy = false;
  let gen = 0;                   // moves on every lock: an answer to a request made before it renders nothing
  let host = "";                  // the profile's RPC host, from the server (never built in here)

  sec.insertAdjacentHTML("beforeend", `
    <p class="note" id="nw-asks">The wallet asks <span id="nw-host">the LEZ network</span> about this phone's LEZ 0.4 account, the addresses you watch, their NFTs and the LNS names it looks up; it sees them and your IP address.</p>
    <div id="n4-net-box">
      <p class="note" id="n4-net-now"></p>
      <button type="button" class="small" id="n4-net-ours" hidden>Back to our LEZ 0.4</button>
      <details id="n4-net-other"><summary style="min-height:44px;display:flex;align-items:center">Another LEZ 0.4 network</summary>
        <p class="note">For a new or reset LEZ 0.4: its RPC URL and its chain id. The wallet switches only if that RPC reports this chain id.</p>
        <label for="n4-net-url">RPC URL</label>
        <input id="n4-net-url" type="url" placeholder="https://…" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="200">
        <label for="n4-net-id">Chain id</label>
        <input id="n4-net-id" class="mono" type="text" placeholder="64 hexadecimal characters" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="70">
        <details id="n4-net-adv"><summary style="min-height:44px;display:flex;align-items:center">Advanced</summary>
          <p class="note">Left empty, a setting keeps the app's own. A new LEZ version or a new chain is set here, not in an app update.</p>
          <label for="n4-net-preset">Fill in from</label>
          <select id="n4-net-preset"><option value="">—</option></select>
          <p class="note" id="n4-net-preset-note"></p>
          <label for="n4-net-ver">LEZ version</label>
          <select id="n4-net-ver"></select>
          <label for="n4-net-zone">Zone id (LEZ 0.4.1 on; empty: read from the network)</label>
          <input id="n4-net-zone" class="mono" type="text" placeholder="64 hexadecimal characters" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="70">
          <label for="n4-net-reg">LNS registry program</label>
          <input id="n4-net-reg" class="mono" type="text" placeholder="account ID (base58)" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="60">
          <label for="n4-net-nft">Name NFT program</label>
          <input id="n4-net-nft" class="mono" type="text" placeholder="account ID (base58)" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="60">
          <label for="n4-net-faucet">Faucet RPC URL (empty: the RPC URL above)</label>
          <input id="n4-net-faucet" type="url" placeholder="https://…" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="200">
        </details>
        <button type="button" id="n4-net-set" style="margin-top:10px">Check and switch</button>
      </details>
      <p class="msg" id="n4-net-m" role="status"></p>
    </div>
    <div id="n4-watch-box">
      <label for="n4-watch">Watch an address (view-only)</label>
      <div class="pwrow"><input id="n4-watch" type="text" placeholder="a public account id" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="80"><button type="button" id="n4-add">Watch</button></div>
      <p class="note">Shows on the Wallet what an account holds on LEZ 0.4, such as your Basecamp account's bridged coins. Watching can't move anything. There is no checksum: compare the id shown back with yours.</p>
      <p class="msg" id="n4-watch-m" role="status"></p>
      <div id="n4-watched"></div>
    </div>`);
  sec.hidden = false;
  view.innerHTML = `
    <div class="tok-head n4-head"><span>LEZ 0.4</span></div>
    <p class="note" id="n4-about">LEZ 0.4. Balances are read from the network, which is reset now and then.</p>
    <p class="msg warn" id="n4-state" role="status" hidden></p>
    <div id="n4-accts"></div>
    <p class="note" id="n4-private"></p>
    <div class="row" style="margin-top:10px"><button type="button" id="n4-send">Send</button><button type="button" id="n4-recv">Receive</button></div>
    <button type="button" class="notice" id="n4-na" role="status" hidden>Add a LEZ 0.4 account first (above).</button>`;
  // its row under Tokens, next to the Logos coins; #net04 shows while it is picked (index.html's walletToken)
  // (the row: icon, name, balance; LEZ 0.4 and what it is are said in its part below, not on the row: Jef 2026-11-28)
  const row = walletToken({ id: "lez04", name: "LEZ", initials: "LEZ", panels: { top: "net04" } });
  row.setAttribute("aria-label", "LEZ, balance not known yet");
  const rowAmt = row.querySelector(".tok-amt");
  // this phone's own LEZ balance as last read (a number, "0" when the account holds nothing or the network hasn't seen
  // it yet), or what stands in for it: "…" (loading) only while it is being read; "Can't reach the network"; "No LEZ
  // account yet". Never a bare "—" as a final value (Jef 2026-11-28).
  // (drawn by index.html's tokRowShow, the same as the Logos row: the last balance read stands in until a fresh one)
  let rowNative = null, rowSays = "loading", rowOwn = false;
  const drawRow = () => {
    const cached = rowOwn && typeof lastBal !== "undefined" && lastBal ? lastBal.lez04 : null;
    if (rowNative != null) { tokRowShow(row, "LEZ", { value: rowNative, when: "" }); saveLastBal("lez04", rowNative); }
    else if (rowSays === "loading") tokRowShow(row, "LEZ", lastRowState(cached, null));
    else if (rowSays === "Can't reach the network") tokRowShow(row, "LEZ", lastRowState(cached, rowSays));
    else tokRowShow(row, "LEZ", { value: null, words: rowSays, when: "" });
  };
  drawRow();
  $("b-eye").addEventListener("click", drawRow);          // (index.html flips balHidden first: its listener came first)

  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
  const hhmm = t => {            // the time, and the date too when it isn't today
    try {
      const d = new Date(t * 1000), tm = d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
      return d.toDateString() === new Date().toDateString() ? tm : d.toLocaleDateString([], { day: "numeric", month: "short" }) + " " + tm;
    } catch (e) { return ""; }
  };
  const amt = v => (typeof balHidden !== "undefined" && balHidden) ? MASK : v;

  function render(d) {
    const st = $("n4-state");
    const says = [d.reset, d.unreachable && (d.unreachable + (d.read_at ? " Last read " + hhmm(d.read_at) + "." : "")), d.tokens_error].filter(Boolean);
    st.hidden = !says.length; st.textContent = says.join(" ");
    $("n4-private").textContent = d.private || "";
    // the row under Tokens: this phone's own LEZ account's balance; "—" until there is one (or it can't be read)
    const own = d.accounts.find(a => a.own), sv = window.SIGN04 && window.SIGN04.view ? window.SIGN04.view() : null;
    rowNative = own && own.status === "ok" ? own.native : own && own.status === "nothing" ? "0" : null;
    rowOwn = !!own;
    rowSays = rowNative != null ? "" : d.mismatch ? "Wrong network: see Settings" : own && (own.status === "unreadable" || d.unreachable) ? "Can't reach the network"
      : own ? "loading" : sv && sv.deriving ? "loading" : sv && !sv.ready ? "No LEZ account yet" : d.unreachable ? "Can't reach the network" : "loading";
    drawRow();
    const box = $("n4-accts"); box.replaceChildren();
    if (!d.accounts.length) box.append(el("p", "note", window.SIGN04 && window.SIGN04.available()
      ? "No LEZ 0.4 account on this phone yet. Add one (above), or watch an address in Settings → Network."
      : "No LEZ 0.4 account to show yet. Watch an address in Settings → Network."));
    for (const a of d.accounts) {
      const c = el("div", "card n4-acct");
      c.append(el("p", "n4-who", a.own ? "This phone's LEZ account"
        : a.earlier ? "Earlier LEZ account (made before your backup was restored)" : "Watched, view-only"));
      const id = el("p", "hash", a.id); id.title = a.id; c.append(id);
      if (a.status === "ok") {
        c.append(el("p", "n4-amt", "LEZ: " + amt(a.native)));
        for (const t of a.tokens || []) c.append(el("p", "n4-amt", t.symbol + ": " + amt(t.amount) + (t.name ? "  (" + t.name + ")" : "")));
        if (a.other_tokens) c.append(el("p", "note", a.other_tokens + " other token(s), not bridged tokens: not shown."));
      } else if (a.status === "nothing") c.append(el("p", "n4-amt", "Nothing on this network"));
      else if (a.status === "unreadable") c.append(el("p", "msg bad", "Can't read this account."));
      else c.append(el("p", "note", "Not read yet."));
      if (a.at) c.append(el("p", "note", "As of " + hhmm(a.at) + ", LEZ 0.4"));
      box.append(c);
    }
    watchedList(d.accounts.filter(a => !a.own).map(a => a.id));
  }

  // Settings > Network: which LEZ 0.4 network is in use
  const hostOf = u => { try { return new URL(u).host; } catch (e) { return u; } };
  let presets = [];
  function network(nw) {
    if (!nw) return;
    host = hostOf(nw.rpc_url) || "";
    $("nw-host").textContent = host || "the LEZ network";
    const ver = (nw.versions || []).find(v => v.tag === nw.lez_version);
    const vname = ver ? ver.label : (nw.lez_version || "");
    $("n4-net-now").textContent = (nw.problem ? nw.problem + " " : "") + (nw.custom
      ? "In use: " + host + ", chain id " + nw.chain_id.slice(0, 8) + "…" + nw.chain_id.slice(-4) + (vname ? ", " + vname : "") + "."
      : "In use: our LEZ network (" + host + (vname ? ", " + vname : "") + ").")
      + (ver && !ver.signer ? " This app can read there but has no signer for " + vname + " yet." : "");
    const sel = $("n4-net-ver"); sel.replaceChildren();
    for (const v of nw.versions || []) {
      const o = document.createElement("option"); o.value = v.tag; o.textContent = v.label + (v.signer ? "" : " (read only)");
      o.selected = v.tag === nw.lez_version; sel.append(o);
    }
    presets = nw.presets || [];
    const ps = $("n4-net-preset"); ps.replaceChildren(new Option("—", ""));
    for (const p of presets) ps.append(new Option(p.network || p.id, p.id));
    $("n4-net-ours").hidden = !nw.custom;
    if (typeof stRows === "function") stRows();
  }
  let netRead = false;             // the network in use has been read since this page was unlocked
  async function readNetwork() {
    if (netRead || $("v-open").hidden) return;
    const g = gen, r = await api("/api/wallet/net04/network");
    if (g !== gen || r.stale || $("v-open").hidden) return;
    if (r.status === 401) return lockedNow();
    if (!r.ok) return;
    netRead = true;
    network(r.data.network);
  }
  async function setNetwork(body, btn) {
    const m = $("n4-net-m"), g = gen, label = btn.textContent;
    btn.disabled = true; btn.textContent = "Checking…"; m.className = "msg"; m.textContent = "";
    const r = await api("/api/wallet/net04/network", body);
    if (g !== gen || r.stale || $("v-open").hidden) return;
    btn.disabled = false; btn.textContent = label;
    if (r.status === 401) return lockedNow();
    if (!r.ok) { m.className = "msg bad"; m.textContent = r.data.error || "That didn't work. Nothing was changed."; return; }
    network(r.data);
    m.className = "msg ok"; m.textContent = r.data.custom ? "Switched. LEZ 0.4 is read from " + hostOf(r.data.rpc_url) + " now." : "Back on our LEZ 0.4.";
    for (const id of ["n4-net-url", "n4-net-id", "n4-net-zone", "n4-net-reg", "n4-net-nft", "n4-net-faucet"]) $(id).value = "";
    $("n4-net-other").open = false; $("n4-net-preset-note").textContent = "";
    $("n4-accts").replaceChildren();
    load(true);
  }

  // Settings > Network: the watched addresses, each with Stop watching
  function watchedList(ids) {
    const box = $("n4-watched"); box.replaceChildren();
    if (ids.length) box.append(el("p", "note", "Watched on LEZ 0.4:"));
    for (const i of ids) {
      const r = el("div", "n4-watched"), id = el("span", "hash", i); id.title = i;
      const rm = el("button", null, "Stop watching"); rm.type = "button";
      rm.addEventListener("click", async () => {
        rm.disabled = true;
        const g = gen; const res = await api("/api/wallet/net04/watch", { remove: i });
        if (g !== gen || res.stale) return;
        if (res.status === 401) return lockedNow();
        if (res.ok) watchedList(res.data.watched || []);
        load(true);
      });
      r.append(id, rm); box.append(r);
    }
  }

  // the Wallet itself is on screen (not locked, not Settings, not another screen of the bar)
  const onScreen = () => !$("v-open").hidden && !$("page-main").hidden;

  // `once`: a read the person asked for (an unlock, a change of what is watched), from Settings too
  async function load(once = false) {
    if (busy || $("v-open").hidden || (!once && !onScreen())) return;
    busy = true;
    const g = gen;
    try {
      const r = await api("/api/wallet/net04");
      if (g !== gen || r.stale || $("v-open").hidden) return;     // locked or left meanwhile: nothing
      if (r.status === 401) return lockedNow();
      if (r.ok) render(r.data);
      else $("n4-state").hidden = false, $("n4-state").textContent = r.data.error || "Can't read LEZ 0.4 now.";
      if (window.SIGN04) await window.SIGN04.load();
    } finally { busy = false; }
  }

  // after an unlock: the network in use, then the view, then every 30 s while the Wallet is on screen
  let started = false;
  function start() {
    if (started || $("v-open").hidden) return;
    started = true;
    readNetwork();
    load(true);
    // the first look starts a read in the background; its answer comes a moment later: read it then, if the Wallet or
    // Settings > Network is still on screen
    setTimeout(() => { if (onScreen() || (!$("page-settings").hidden && sec.offsetParent !== null)) load(true); }, 3000);
    clearInterval(timer); timer = setInterval(tick, 30000);
  }
  function tick() {             // only while the Wallet shows and the page is visible
    if (!started) return void start();
    if (onScreen() && document.visibilityState === "visible") load();
  }

  // a lock: nothing of the 0.4 view stays in the page, and an answer still on its way writes nothing
  function lock() {
    gen++;
    if (window.NFT04) window.NFT04.lock();
    if (window.SIGN04) window.SIGN04.lock();
    for (const id of ["n4-accts", "n4-watch-m", "n4-state", "n4-private", "n4-watched", "n4-net-m", "n4-net-now"]) $(id).replaceChildren();
    $("n4-watch-m").className = "msg"; $("n4-net-m").className = "msg"; $("n4-state").hidden = true; $("n4-na").hidden = true;
    for (const id of ["n4-watch", "n4-net-url", "n4-net-id", "n4-net-zone", "n4-net-reg", "n4-net-nft", "n4-net-faucet"]) $(id).value = "";
    clearInterval(timer); timer = null; started = false; netRead = false;
    rowNative = null; rowSays = "loading"; rowOwn = false; drawRow();
  }

  $("n4-net-ours").addEventListener("click", () => setNetwork({ ours: true }, $("n4-net-ours")));
  // a preset (lez04.json "presets") fills in only what it knows; what its makers haven't published stays empty
  $("n4-net-preset").addEventListener("change", () => {
    const p = presets.find(x => x.id === $("n4-net-preset").value);
    $("n4-net-preset-note").textContent = p && p.note ? p.note : "";
    if (!p) return;
    const fill = [["rpc_url", "n4-net-url"], ["chain_id", "n4-net-id"], ["zone_id", "n4-net-zone"], ["lns_registry", "n4-net-reg"], ["deed_nft_program", "n4-net-nft"], ["faucet_rpc_url", "n4-net-faucet"]];
    for (const [k, id] of fill) $(id).value = typeof p[k] === "string" ? p[k] : "";
    if (typeof p.lez_version === "string") $("n4-net-ver").value = p.lez_version;
  });
  $("n4-net-set").addEventListener("click", () => {
    const u = $("n4-net-url").value.trim(), c = $("n4-net-id").value.trim(), m = $("n4-net-m");
    if (!u || !c) { m.className = "msg bad"; m.textContent = "Enter both the RPC URL and the chain id."; return; }
    const body = { rpc_url: u, chain_id: c, lez_version: $("n4-net-ver").value };
    for (const [k, id] of [["zone_id", "n4-net-zone"], ["lns_registry", "n4-net-reg"], ["deed_nft_program", "n4-net-nft"], ["faucet_rpc_url", "n4-net-faucet"]]) {
      const x = $(id).value.trim(); if (x) body[k] = x;
    }
    setNetwork(body, $("n4-net-set"));
  });
  // Send / Receive: the signer's panels once the wallet is set up; until then, what stands in the way
  const na = which => {
    if (window.SIGN04 && window.SIGN04.panel(which)) { $("n4-na").hidden = true; return; }
    $("n4-na").textContent = window.SIGN04 && window.SIGN04.available() ? "Add a LEZ 0.4 account first (above)."
      : "This build of the app can't send on LEZ 0.4.";
    $("n4-na").hidden = false;
  };
  $("n4-send").addEventListener("click", () => na("send"));
  $("n4-recv").addEventListener("click", () => na("recv"));
  $("n4-na").addEventListener("click", () => { if (window.SIGN04 && window.SIGN04.setup) window.SIGN04.setup(); });
  $("n4-add").addEventListener("click", async () => {
    const m = $("n4-watch-m"), v = $("n4-watch").value.trim();
    if (!v) return;
    const g = gen;
    const r = await api("/api/wallet/net04/watch", { add: v });
    if (g !== gen || r.stale || $("v-open").hidden) return;      // answered after a lock: it writes nothing
    if (r.status === 401) return lockedNow();
    if (!r.ok) { m.className = "msg bad"; m.textContent = r.data.error || "That isn't a public account id."; return; }
    m.className = "msg"; m.replaceChildren("Watching " + r.data.short + " (view-only). Check it is the id you meant: ", el("span", "hash", r.data.id));
    $("n4-watch").value = "";
    watchedList(r.data.watched || []);
    load(true);
  });
  // back on the Wallet (after an unlock, from Settings or another screen, or the app shown again): read now, and once more
  // a moment later, when the background read the first one started has its answer
  const back = () => { tick(); setTimeout(() => { if (started && onScreen() && document.visibilityState === "visible") load(); }, 3000); };
  document.addEventListener("visibilitychange", back);
  const seen = new MutationObserver(back);
  seen.observe($("v-open"), { attributes: true, attributeFilter: ["hidden"] });
  seen.observe($("page-main"), { attributes: true, attributeFilter: ["hidden"] });
  // net() stays for the files that ask it (LEZ 0.4 is the only network now)
  window.NET04 = { render, redrawRow: () => drawRow(), lock, state: () => "LEZ 0.4 · " + host, net: () => "04", reload: () => load(true) };
  start();
})();
