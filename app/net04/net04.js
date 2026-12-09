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
    <p class="note" id="nw-asks">The wallet asks <span id="nw-host">the LEZ network</span> about your LEZ account, watched addresses, NFTs and looked-up names. It sees those and your IP address.</p>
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
      <p class="note">Shows what a LEZ account holds on the Wallet. Watching can't move coins. No checksum: compare the id shown back with yours.</p>
      <p class="msg" id="n4-watch-m" role="status"></p>
      <div id="n4-watched"></div>
    </div>`);
  sec.hidden = false;
  // (no heading and no paragraph about the network here: one quiet "Test" tag on the card; what the network is, and that
  // sends are public, is under "About this LEZ account": Jef 2026-12-09, "too much blabber")
  view.insertAdjacentHTML("beforebegin", `<style>
.n4-acct{margin:10px 0}.n4-top{display:flex;align-items:flex-start;justify-content:space-between;gap:10px}
.n4-who{margin:0 0 2px;font-size:13.5px;color:var(--dim);font-weight:600}
.n4-big{margin:0;font-size:30px;font-weight:700;line-height:1.15;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}.n4-big small{font-size:17px;font-weight:600;color:var(--dim);margin-left:6px}
.n4-tag{flex:none;font-size:12px;font-weight:600;color:var(--dim);border:1px solid var(--line);border-radius:999px;padding:2px 9px;white-space:nowrap}
.n4-tok{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:9px 0 0;margin-top:10px;border-top:1px solid var(--line);font-size:15px}
.n4-tok + .n4-tok{margin-top:9px}.n4-tok .n4-tn{flex:1 1 auto;min-width:0;overflow-wrap:anywhere}.n4-tok .n4-tn .n4-tag{margin-left:6px;vertical-align:1px}
.n4-tok .n4-ta{flex:none;font-variant-numeric:tabular-nums;font-weight:600;text-align:right}
.n4-tok .n4-tag{font-size:11px;padding:1px 7px}
.n4-when{margin:10px 0 0;font-size:13px;color:var(--dim)}
.n4-addr{display:flex;align-items:center;flex-wrap:wrap;gap:6px 10px;margin-top:10px;padding-top:10px;border-top:1px solid var(--line)}
.n4-addr .n4-nm{font-weight:650}.n4-addr .n4-sh{font-family:var(--mono);font-size:14px;color:var(--dim)}.n4-addr button{margin-left:auto;min-height:44px;padding:6px 14px;font-size:14px;font-weight:550}
</style>`);
  view.innerHTML = `
    <p class="msg warn" id="n4-state" role="status" hidden></p>
    <p class="msg" id="n4-wait" role="status">Reading your LEZ wallet…</p>
    <div id="n4-accts"></div>
    <p class="note" id="n4-private" hidden></p>
    <div class="row" style="margin-top:10px" hidden><button type="button" id="n4-send">Send</button><button type="button" id="n4-receive">Receive</button></div>
    <button type="button" class="notice" id="n4-na" role="status" hidden>Set up LEZ first (above).</button>
    <p class="note" id="n4-nosign" hidden>This version of the app can't hold a LEZ wallet.</p>`;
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
  $("b-eye").addEventListener("click", () => { drawRow(); if (lastD) render(lastD); if (window.SIGN04 && window.SIGN04.have) window.SIGN04.have(); });   // (index.html flips balHidden first: its listener came first)

  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
  const hhmm = t => {            // the time ("1:29 PM"), and the date too when it isn't today
    try {
      const d = new Date(t * 1000), tm = d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
      return d.toDateString() === new Date().toDateString() ? tm : d.toLocaleDateString([], { day: "numeric", month: "short" }) + " " + tm;
    } catch (e) { return ""; }
  };
  const amt = v => (typeof balHidden !== "undefined" && balHidden) ? MASK : v;

  // the last read, drawn again when the phone's LNS name or the eye changes
  let lastD = null;
  const shortId = i => { i = String(i || ""); return i.length > 12 ? i.slice(0, 4) + "…" + i.slice(-4) : i; };
  const plainSays = t => window.SIGN04 && window.SIGN04.plain ? window.SIGN04.plain(t)
    : String(t || "").replace(/\bLEZ 0\.4 was reset\b/g, "The test network was reset").replace(/Can't reach LEZ 0\.4/g, "Can't reach the network").replace(/\bLEZ 0\.4\b/g, "LEZ");
  function render(d) {
    lastD = d;
    const st = $("n4-state");
    const says = [d.reset, d.unreachable && (d.unreachable + (d.read_at ? " Last read " + hhmm(d.read_at) + "." : "")), d.tokens_error].filter(Boolean).map(plainSays);
    st.hidden = !says.length; st.textContent = says.join(" ");
    $("n4-private").textContent = d.private || "";
    $("n4-wait").hidden = true;
    // the row under Tokens: this phone's own LEZ account's balance; "—" until there is one (or it can't be read)
    const own = d.accounts.find(a => a.own), sv = window.SIGN04 && window.SIGN04.view ? window.SIGN04.view() : null;
    rowNative = own && own.status === "ok" ? own.native : own && own.status === "nothing" ? "0" : null;
    rowOwn = !!own;
    rowSays = rowNative != null ? "" : d.mismatch ? "Wrong network: see Settings" : own && (own.status === "unreadable" || d.unreachable) ? "Can't reach the network"
      : own ? "loading" : sv && sv.deriving ? "loading" : sv && !sv.ready ? "No LEZ account yet" : d.unreachable ? "Can't reach the network" : "loading";
    drawRow();
    const box = $("n4-accts"); box.replaceChildren();
    // (no wallet yet and nothing watched: the set-up card above says what to do; nothing more here)
    for (const a of d.accounts) {
      const c = el("div", "card n4-acct"); c.dataset.id = a.id;
      const top = el("div", "n4-top"), left = el("div");
      if (!a.own) left.append(el("p", "n4-who", a.earlier ? "Earlier account (from before your backup was restored)" : "Watched, view-only"));
      // the balance, big: LEZ first
      if (a.status === "ok" || a.status === "nothing") {
        const big = el("p", "n4-big", amt(a.status === "ok" ? a.native : "0")); big.append(el("small", null, "LEZ")); left.append(big);
      } else if (a.status === "unreadable") left.append(el("p", "msg bad", "Can't read the balance right now."));
      else left.append(el("p", "note", "Reading the balance…"));
      top.append(left);
      if (a === d.accounts[0]) top.append(el("span", "n4-tag", "Test"));     // (one quiet tag, on the first card only)
      c.append(top);
      // the other tokens, one row each: name, amount, a small "test" tag on a demo token
      if (a.status === "ok") {
        for (const t of a.tokens || []) {
          const demo = /\(demo\)|\bdemo\b|\btest\b/i.test(t.name || ""), nm = String(t.name || t.symbol || "").replace(/\s*\(demo\)\s*/i, "").trim() || t.symbol;
          const r = el("div", "n4-tok"), n = el("span", "n4-tn", nm);
          if (demo) n.append(el("span", "n4-tag", "test"));
          r.title = t.name || t.symbol || "";
          r.append(n, el("span", "n4-ta", amt(t.amount) + " " + t.symbol));
          c.append(r);
        }
        if (a.other_tokens) c.append(el("p", "note", a.other_tokens + " other token(s) not shown."));
      }
      if (a.at) c.append(el("p", "n4-when", "Updated " + hhmm(a.at)));
      // the address, short, with Copy (the phone's own: its address and key as one, as Receive gives them), and the
      // phone's LNS name if it has one
      const ad = el("div", "n4-addr");
      const name = a.own && sv && sv.ready && sv.account === a.id ? sv.name : "";
      if (name) ad.append(el("span", "n4-nm", name));
      ad.append(el("span", "n4-sh", shortId(a.id)));
      const item = a.own && sv && sv.ready && sv.account === a.id && sv.public_key ? "Public/" + a.id + " " + sv.public_key : "Public/" + a.id;
      const cb = copyBtn(item, "Copy"); cb.setAttribute("aria-label", "Copy the address " + shortId(a.id)); ad.append(cb);
      c.append(ad);
      box.append(c);
    }
    // a build without the LEZ signer (sign04.js not loaded): one line, never an empty part
    if (!window.SIGN04) $("n4-nosign").hidden = false;
    if (window.SIGN04 && window.SIGN04.have) window.SIGN04.have();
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

  // while this phone's own account hasn't been read yet or a read is under way on the server, ask again every 3 s
  // instead of waiting for the 30 s tick, for at most 90 s (then back to 30 s)
  let fast = null, fastSince = 0, wantReload = false;
  const stopFast = () => { clearTimeout(fast); fast = null; fastSince = 0; };
  function followRead(d) {
    const own = d && d.accounts ? d.accounts.find(a => a.own) : null;
    const waiting = !!(d && (d.reading || (own && own.status === "not read yet")));
    clearTimeout(fast); fast = null;
    if (!waiting) { fastSince = 0; return; }
    const now = Date.now();
    if (!fastSince) fastSince = now;
    if (now - fastSince >= 90000) return;
    fast = setTimeout(() => {
      fast = null;
      if (started && onScreen() && document.visibilityState === "visible") load();
    }, 3000);
  }

  // `once`: a read the person asked for (an unlock, a change of what is watched), from Settings too
  async function load(once = false) {
    if ($("v-open").hidden || (!once && !onScreen())) return;
    if (busy) { if (once) wantReload = true; return; }
    busy = true;
    const g = gen;
    try {
      // (the wallet's own state is read alongside, not after: a slow balance read never holds up Set up or Receive)
      const s4 = window.SIGN04 ? window.SIGN04.load() : null;
      const r = await api("/api/wallet/net04");
      if (g !== gen || r.stale || $("v-open").hidden) return;     // locked or left meanwhile: nothing
      if (r.status === 401) return lockedNow();
      if (r.ok) { render(r.data); followRead(r.data); }
      else $("n4-wait").hidden = true, $("n4-state").hidden = false, $("n4-state").textContent = plainSays(r.data.error || "Can't read the network now.");
      if (s4) await s4;
    } finally {
      busy = false;
      if (wantReload && g === gen && !$("v-open").hidden) { wantReload = false; load(true); }
    }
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
    setTimeout(() => {
      if (!started) return;
      if (!$("page-settings").hidden && sec.offsetParent !== null) load(true);
      else if (onScreen() && !fast) load();
    }, 3000);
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
    lastD = null; $("n4-wait").hidden = false;
    for (const id of ["n4-accts", "n4-watch-m", "n4-state", "n4-private", "n4-watched", "n4-net-m", "n4-net-now"]) $(id).replaceChildren();
    $("n4-watch-m").className = "msg"; $("n4-net-m").className = "msg"; $("n4-state").hidden = true; $("n4-na").hidden = true;
    for (const id of ["n4-watch", "n4-net-url", "n4-net-id", "n4-net-zone", "n4-net-reg", "n4-net-nft", "n4-net-faucet"]) $(id).value = "";
    clearInterval(timer); timer = null; stopFast(); wantReload = false; started = false; netRead = false;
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
    $("n4-na").textContent = window.SIGN04 && window.SIGN04.available() ? "Set up LEZ first (above)."
      : "This version of the app can't hold a LEZ wallet.";
    $("n4-na").hidden = false;
  };
  $("n4-send").addEventListener("click", () => na("send"));
  $("n4-receive").addEventListener("click", () => na("recv"));   // (not "n4-recv": that is the NFTs' Receive card, nft.js)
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
  const back = () => { tick(); setTimeout(() => { if (started && !fast && onScreen() && document.visibilityState === "visible") load(); }, 3000); };
  document.addEventListener("visibilitychange", back);
  const seen = new MutationObserver(back);
  seen.observe($("v-open"), { attributes: true, attributeFilter: ["hidden"] });
  seen.observe($("page-main"), { attributes: true, attributeFilter: ["hidden"] });
  // net() stays for the files that ask it (LEZ 0.4 is the only network now)
  window.NET04 = { render, redrawRow: () => drawRow(), redrawAccts: () => { if (lastD) render(lastD); },
    own: () => (lastD && lastD.accounts.find(a => a.own)) || null, lock, state: () => "LEZ 0.4 · " + host, net: () => "04",
    reload: () => { stopFast(); return load(true); } };
  start();
})();
