// NFTs on LEZ 0.4 (the bar's NFTs screen) and the LNS name card. Loaded after /net04/net04.js in the Android app; the
// bar (Wallet | NFTs | Messages, /messages/messages.js) shows the screen with NFT04.show(true).
// - The NFTs the wallet's LEZ 0.4 accounts hold (this phone's LEZ account and the watched addresses) under the NFT
//   programs listed for the network, read by the server (app/lez04.py, getAccountView per account per program) at most
//   every 30 s and only while the NFTs screen is on screen. Words and states follow the desktop wallet's Collectibles page
//   (basecamp/qml/nft.mjs of the names project). No collection image is ever fetched. With the LEZ 0.4 signer
//   (/net04/sign04.js) and the accounts restored from the recovery phrase: Receive (make an account ready for a
//   collection), Send (an NFT one of the wallet's accounts holds), and "Claim NFT (free)" on each LNS name the wallet
//   holds in the normal tier with no NFT yet; all public, each press followed until it ends. Print and Burn: not here.
//   Without the signer it is view-only, as before.
// - An LNS name's NFT sits in an account only the LNS registry controls, so it is read from the name's record
//   via the v8 resolver (/names/names.js through /api/names/rpc, with lez04.read_deed on the server as fallback),
//   never found by a holdings scan. Its card is drawn here, on the phone, with the holder's own
//   name (design: LNS name card, approved 2026-11-19): forest green, Gloock for the name, λ top right, a yellow rule,
//   the η mark and nameswallet.app bottom right. The fonts are bundled (net04/fonts, OFL); nothing loads from the web.
// - A lock empties all of it, the drawn cards too (NFT04.lock, called by net04.js).
// The pure parts (CORE) are checked by tests/nft04_test.mjs without a browser.
(() => {
  const CORE = {};
  const ID = /^[1-9A-HJ-NP-Za-km-z]{32,44}$/;

  /// An ID shortened in the middle for a row; the full one is copied.
  CORE.idShown = id => { const t = String(id || ""); return t.length > 14 ? t.slice(0, 6) + "…" + t.slice(-4) : t; };
  /// An account as a row shows it: "Public CCVd76…pKnk".
  CORE.accountShown = id => "Public " + CORE.idShown(id);
  /// The token, as the program has it: there is no serial number, only the master or a copy.
  CORE.tokenLine = row => {
    if (!row) return "";
    if (row.state === "master") {
      let rights = 0; try { rights = Number(BigInt(row.print_balance || "0")); } catch (e) {}
      const prints = Math.max(0, rights - 1);
      return "Master · " + (prints === 0 ? "no prints left" : prints === 1 ? "can print 1 more copy" : "can print " + prints + " more copies");
    }
    return row.state === "copy" ? "Copy" : "";
  };
  /// A collection's title, never empty: its name, or that it can't be read, with its ID.
  CORE.collectionTitle = (collection, definition) =>
    collection && typeof collection.name === "string" && collection.name.trim() !== "" ? collection.name : "Unreadable collection " + CORE.idShown(definition);
  /// Every field the program stores for a collection, as rows; a missing one says so.
  CORE.metadataRows = collection => {
    if (!collection) return [{ label: "Metadata", value: "Can't be read: the wallet shows this NFT by its IDs only." }];
    const field = v => (v === null || v === undefined || v === "" ? "none given" : String(v));
    return [{ label: "Supply", value: field(collection.printable_supply) }, { label: "Standard", value: field(collection.standard) },
      { label: "URI", value: field(collection.uri) }, { label: "Creators", value: field(collection.creators) }];
  };
  /// A tile's stand-in picture: the first two letters or digits of the name, in capitals.
  CORE.initials = name => (String(name || "").match(/[\p{L}\p{N}]/gu) || ["?"]).slice(0, 2).join("").toUpperCase();
  CORE.linkOf = (program, definition) => "nft:" + program + "/" + definition;
  CORE.programOk = text => ID.test(String(text || "").trim().replace(/^Public\//, ""));
  /// "X · held by 2 of your accounts"
  CORE.collectionLine = c => c.title + " · held by " + (c.count === 1 ? "1 of your accounts" : c.count + " of your accounts");

  // ---- the LNS name card -----------------------------------------------------------------------------------------
  // Everything in the card's own 480 px units (card.html); drawn at any width by scaling.
  CORE.CARD = { REF: 480, PAD: 40, RADIUS: 28, BG: "#152521", EDGE: "#2c4039", INK: "#f5f5ef", DIM: "rgba(245,245,239,0.7)",
    YELLOW: "#ffd328", NAME_TOP: 132, LAMBDA_PX: 30, LAMBDA_BOX: 36, RULE_BOTTOM: 96, RULE_H: 2, FOOT_PX: 14, FOOT_BASE: 434,
    LOGO: 18, LOGO_GAP: 8, LOGO_TOP: 421, SHORT_MAX: 12, SHORT_PX: 60, LONG_PX: 36, SHORT_LH: 1.05, LONG_LH: 1.15,
    NAME_FONT: "Gloock", FOOT_FONT: "NW Fira Code" };
  /// The name's size on a card `width` px wide: 12 characters or fewer at 60 px, 13-32 at 36 px, at the 480 px
  /// reference size, scaled. {px, line (line height), scale, long}.
  CORE.cardSize = (length, width) => {
    const K = CORE.CARD, long = length > K.SHORT_MAX, s = width / K.REF, base = long ? K.LONG_PX : K.SHORT_PX;
    return { px: base * s, line: base * (long ? K.LONG_LH : K.SHORT_LH) * s, scale: s, long };
  };
  /// The name in lines no wider than `max`, broken between any two characters (card.html: word-break: break-all).
  CORE.wrapName = (name, max, measure) => {
    const lines = []; let cur = "";
    for (const ch of Array.from(String(name))) {
      if (cur && measure(cur + ch) > max) { lines.push(cur); cur = ch; } else cur += ch;
    }
    if (cur) lines.push(cur);
    return lines;
  };
  // The η mark (nameswallet.app): a rounded square with the η cut out, in 256 units.
  CORE.ETA = "M107.68 89.94V152.55H78.65V44.35H106.03L106.42 66.71Q110.97 55.39 119.29 49.19Q127.61 43.00 140.10 43.00Q156.94 43.00 167.15 53.84Q177.35 64.68 177.35 83.74V193.00H148.23V88.77Q148.23 78.71 143.05 73.00Q137.87 67.29 128.68 67.29Q119.39 67.29 113.53 73.24Q107.68 79.19 107.68 89.94Z";
  const rounded = (ctx, x, y, w, h, r) => { ctx.beginPath(); ctx.moveTo(x + r, y); ctx.arcTo(x + w, y, x + w, y + h, r); ctx.arcTo(x + w, y + h, x, y + h, r); ctx.arcTo(x, y + h, x, y, r); ctx.arcTo(x, y, x + w, y, r); ctx.closePath(); };
  // where a line of text sits in a CSS line box of height `box` starting at `top`: its alphabetic baseline
  const baseline = (ctx, text, top, box) => {
    const m = ctx.measureText(text), a = m.fontBoundingBoxAscent, d = m.fontBoundingBoxDescent;
    return a === undefined ? top + box * 0.8 : top + (box - (a + d)) / 2 + a;
  };
  /// Draws the card for `name` on `ctx`, `width` px wide (and as tall), as card.html lays it out.
  CORE.drawCard = (ctx, name, width) => {
    const K = CORE.CARD, s = width / K.REF, sz = CORE.cardSize(Array.from(name).length, width);
    ctx.save();
    ctx.clearRect(0, 0, width, width);
    rounded(ctx, 0, 0, width, width, K.RADIUS * s); ctx.fillStyle = K.BG; ctx.fill();
    rounded(ctx, 0.5 * s, 0.5 * s, width - s, width - s, K.RADIUS * s); ctx.lineWidth = s; ctx.strokeStyle = K.EDGE; ctx.stroke();
    // λ, top right (Gloock has no λ: the serif the phone has stands in, as in the approved render)
    ctx.font = `${K.LAMBDA_PX * s}px "${K.NAME_FONT}", serif`; ctx.fillStyle = K.YELLOW; ctx.textAlign = "right"; ctx.textBaseline = "alphabetic";
    ctx.fillText("λ", width - K.PAD * s, baseline(ctx, "λ", K.PAD * s, K.LAMBDA_BOX * s));
    // the name, top left
    ctx.font = `${sz.px}px "${K.NAME_FONT}", serif`; ctx.fillStyle = K.INK; ctx.textAlign = "left";
    const lines = CORE.wrapName(name, width - 2 * K.PAD * s, t => ctx.measureText(t).width);
    lines.forEach((l, i) => ctx.fillText(l, K.PAD * s, baseline(ctx, l, K.NAME_TOP * s + i * sz.line, sz.line)));
    // the yellow rule
    ctx.fillStyle = K.YELLOW; ctx.fillRect(K.PAD * s, width - (K.RULE_BOTTOM + K.RULE_H) * s, width - 2 * K.PAD * s, K.RULE_H * s);
    // bottom right: the η mark, then nameswallet.app
    ctx.font = `${K.FOOT_PX * s}px "${K.FOOT_FONT}", ui-monospace, monospace`; ctx.fillStyle = K.DIM; ctx.textAlign = "right";
    const right = width - K.PAD * s, tw = ctx.measureText("nameswallet.app").width;
    ctx.fillText("nameswallet.app", right, K.FOOT_BASE * s);
    const lx = right - tw - (K.LOGO_GAP + K.LOGO) * s, ly = K.LOGO_TOP * s, ls = K.LOGO * s;
    rounded(ctx, lx, ly, ls, ls, 58 / 256 * ls); ctx.fillStyle = K.INK; ctx.fill();
    if (typeof Path2D !== "undefined") {
      ctx.translate(lx, ly); ctx.scale(ls / 256, ls / 256); ctx.translate(0, 10);
      ctx.fillStyle = K.BG; ctx.fill(new Path2D(CORE.ETA));
    }
    ctx.restore();
    return { lines, size: sz };
  };

  // ---- LNS v8 name card reader (uses the v8 helpers in /names/names.js directly; no second decoder) ----------------
  CORE.DEED_TEXT = {
    unregistered: "Not registered on this network.",
    lapsed: "Its registration has run out on this network.",
    not_yours: "Watching only: another account holds it, not this phone. Watch that account in Settings → Network to see its card.",
    no_nft: "No NFT claimed for this name yet.",
    no_nft_v8: "No NFT for this name.",
    unreadable: "This name's NFT can't be read, so no card is shown.",
    unreachable: "Can't reach the name service right now.",
  };

  /// Reads one top-level LNS v8 name record and its tied lez_nft v3 token metadata using `N` (/names/names.js).
  /// `opts`: `{ nowMs, deriveCache (Map<name, Uint8Array>), settingsCache (Map<registry, string|null>) }`.
  CORE.readNameCard = async (N, rpcUrl, registry, nftProgram, name, accounts, opts = {}) => {
    const clean = N.normalizeName(name || "");
    if (!N.isValidLabel(clean)) return { name: clean || String(name || ""), status: "unreadable", text: CORE.DEED_TEXT.unreadable };
    if (!registry) return { name: clean, status: "unreachable", text: CORE.DEED_TEXT.unreachable };
    const nowMs = opts.nowMs === undefined ? Date.now() : opts.nowMs;
    let baseId = opts.deriveCache && opts.deriveCache.get(clean);
    if (!baseId) {
      const d = await N.deriveName(clean);
      baseId = d.id;
      if (opts.deriveCache) opts.deriveCache.set(clean, baseId);
    }
    const slotId = await N.tieredId(baseId, N.priceTierForLen(clean.length));
    const addr = await N.recordAddress(registry, slotId);
    let bytes;
    try { bytes = await N.readActorState(rpcUrl, registry, addr); }
    catch (e) { return { name: clean, status: "unreachable", text: CORE.DEED_TEXT.unreachable }; }
    if (!bytes.length) return { name: clean, status: "unregistered", text: CORE.DEED_TEXT.unregistered };
    let record;
    try { record = N.decodeNameRecord(bytes); }
    catch (e) { return { name: clean, status: "unreadable", why: String(e && e.message || e).slice(0, 80), text: CORE.DEED_TEXT.unreadable }; }
    if (record.version < 3) return { name: clean, status: "unreadable", text: CORE.DEED_TEXT.unreadable };
    const permanent = record.expires >= Number.MAX_SAFE_INTEGER;
    if (!permanent && record.expires <= nowMs) return { name: clean, status: "lapsed", text: CORE.DEED_TEXT.lapsed };
    let holder = null;
    for (const acct of accounts || []) {
      if (!acct) continue;
      try { if ((await N.ownerTag(slotId, acct)) === record.ownerTag) { holder = acct; break; } } catch (e) {}
    }
    if (!holder) return { name: clean, status: "not_yours", text: CORE.DEED_TEXT.not_yours };
    if (record.version >= 8) {
      const tokenId = typeof record.nftTokenId === "string" ? record.nftTokenId : "";
      if (!/^[0-9a-f]{64}$/.test(tokenId) || /^0+$/.test(tokenId)) {
        return { name: clean, status: "no_nft", holder, version: record.version, text: CORE.DEED_TEXT.no_nft_v8 };
      }
      let boundProg = null;
      if (opts.settingsCache && opts.settingsCache.has(registry)) {
        boundProg = opts.settingsCache.get(registry);
      } else {
        try {
          const sbytes = await N.readActorState(rpcUrl, registry, await N.settingsAddress(registry));
          if (sbytes.length) {
            const s = N.decodeSettings(sbytes);
            if (s && typeof s.nftProgram === "string" && s.nftProgram) boundProg = s.nftProgram;
          }
          if (opts.settingsCache) opts.settingsCache.set(registry, boundProg);
        } catch (e) {}
      }
      return {
        name: clean, status: "ok", holder, definition: tokenId, token_id: tokenId,
        program: boundProg || nftProgram || "", shielded: Boolean(record.nftShielded), version: record.version,
      };
    }
    return { name: clean, status: "no_nft", holder, version: record.version, text: CORE.DEED_TEXT.no_nft };
  };

  /// Combines a server-side name row with a browser-read LNS v8 row (preserving legacy pre-v7 server results).
  CORE.mergeNameRow = (serverRow, v8Row) => {
    if (!v8Row) return serverRow;
    const own = Boolean(serverRow && serverRow.own);
    const st = serverRow && serverRow.status;
    if (v8Row.status === "unregistered" && (st === "ok" || st === "no_nft" || st === "lapsed" || st === "not_yours")) return serverRow;
    if (v8Row.status === "unreachable" && st && st !== "not_read" && st !== "no_id") return serverRow;
    return Object.assign({}, v8Row, { own });
  };

  globalThis.NFT04CORE = CORE;
  if (typeof document === "undefined" || !window.NET04) return;

  // ---- the page ----------------------------------------------------------------------------------------------------
  if (!$("page-main")) return;
  const view = document.createElement("div"); view.id = "page-nft"; view.hidden = true;
  $("page-main").after(view);
  const fonts = document.createElement("style");
  fonts.textContent = `@font-face{font-family:"Gloock";src:url("/net04/fonts/Gloock-Regular.ttf") format("truetype");font-display:block}
@font-face{font-family:"NW Fira Code";src:url("/net04/fonts/FiraCode-VF.ttf") format("truetype");font-weight:300 700;font-display:block}
#n4-col h3{margin-top:18px}.n4-nft{margin:10px 0}.n4-nft .t{margin:0;font-weight:620;overflow-wrap:anywhere}.n4-nft .k{margin:2px 0 6px;font-size:14px;color:var(--dim)}
.n4-nft .k.bad{color:var(--warn)}.n4-f{display:flex;flex-wrap:wrap;align-items:center;gap:0 10px;padding:4px 0;border-top:1px solid var(--line);font-size:14px}
.n4-f span:first-child{flex:0 0 6.5em;color:var(--dim)}.n4-f span.v{flex:1 1 0;min-width:4em;overflow-wrap:anywhere}.n4-f button{min-height:44px;padding:4px 12px;font-size:14px;font-weight:550}
.n4-grp{margin:14px 0 4px;font-size:14px;font-weight:620;color:var(--dim)}.n4-card{display:block;width:100%;max-width:480px;aspect-ratio:1;margin:8px 0 6px;border-radius:5.8%}
.n4-prog{display:flex;flex-wrap:wrap;align-items:center;gap:2px 10px;padding:8px 0;border-top:1px solid var(--line)}.n4-prog .t{flex:1 1 12em;min-width:0;overflow-wrap:anywhere}
.n4-prog small{display:block;color:var(--dim);font-size:13px}.n4-prog button{min-height:44px;padding:4px 12px;font-size:14px;font-weight:550}
.n4-add{display:flex;flex-wrap:wrap;gap:8px;margin-top:10px}.n4-add input{flex:1 1 12em;min-width:0}.n4-add button{flex:none;min-width:72px}
.n4-ch{display:flex;align-items:baseline;justify-content:space-between;gap:8px;margin:18px 0 8px}.n4-ch h3{margin:0;font-size:17px}.n4-ch span{color:var(--dim);font-size:14px}
.n4-tiles{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}
.n4-tile{display:flex;flex-direction:column;align-items:stretch;gap:6px;min-height:44px;margin:0;padding:8px;border:1px solid var(--line);border-radius:14px;background:var(--field);color:var(--ink);text-align:left;font-weight:400}
.n4-tile .img{display:block;width:100%;aspect-ratio:1;border-radius:9px;overflow:hidden;background:var(--card);border:1px solid var(--line);display:flex;align-items:center;justify-content:center}
.n4-tile .img canvas{width:100%;height:100%;margin:0;border-radius:9px}
.n4-tile .ph{font-size:30px;font-weight:700;letter-spacing:.02em;color:var(--dim)}
.n4-tile .nm{font-size:15px;font-weight:620;line-height:1.25;overflow-wrap:anywhere}.n4-tile .sub{font-size:13px;color:var(--dim);line-height:1.25}
#n4-back{margin:4px 0 6px}#n4-more{margin-top:22px}#n4-more summary{min-height:44px;display:flex;align-items:center;font-weight:600}`;
  document.head.append(fonts);
  // The screen (Jef 2026-11-28, "a display by collection, not this wall of text"): the NFTs as tiles, by collection
  // (its name and how many), each tile the NFT's picture when it has one drawn here (an LNS name's card), else a plain
  // tile with its name; a tap opens its details (#n4-detail, the text and the actions). Receiving, the accounts ready
  // for a collection and the NFT programs are under "More" below. Your LNS names (show one, claim its NFT) moved to
  // Settings > Names (when the signer is here; else they stay under More). No picture is ever fetched from outside.
  view.insertAdjacentHTML("beforeend", `<section class="card" id="n4-col" aria-labelledby="h-col">
    <h2 id="h-col" style="margin:0">NFTs</h2>
    <p class="msg warn" id="n4-col-state" role="status" hidden></p>
    <p class="msg" id="n4-send-m" role="status"></p>
    <div id="n4-grid"></div>
    <div id="n4-detail" hidden>
      <button type="button" class="small" id="n4-back">‹ All NFTs</button>
      <div id="n4-groups"></div>
    </div>
    <details id="n4-more"><summary>More: receiving, collections, NFT programs</summary>
    <p class="runs" id="n4-col-runs">On <b>LEZ 0.4</b></p>
    <p class="note">NFTs of the NFT programs listed below. Under each program an account holds one NFT, and takes NFTs of one collection only; a second NFT needs another account.</p>
    <p class="note" id="n4-col-mode">View-only on this phone: receiving, sending, printing and burning NFTs aren't here yet. Images are never loaded.</p>
    <div id="n4-names-box">
    <h3 id="h-n4-names">Your LNS names</h3>
    <div id="n4-names"></div>
    <div class="n4-add"><input id="n4-name" type="text" placeholder="an LNS name you hold, like alice" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="40" aria-label="An LNS name you hold"><button type="button" id="n4-name-add">Show</button></div>
    <p class="msg" id="n4-name-m" role="status"></p>
    </div>
    <h3>Collections</h3>
    <div id="n4-colls"></div>
    <div id="n4-ready"></div>
    <div id="n4-recv-box" hidden>
      <button type="button" class="small" id="n4-recv-open" style="margin-top:12px">Receive an NFT</button>
      <div class="card" id="n4-recv" hidden style="margin-top:10px">
        <p class="note" style="margin-top:0">Make one of your accounts ready for a collection, then give the sender that account. Under each NFT program an account takes NFTs of one collection only: if your first account is taken, a new one is made.</p>
        <label for="n4-recv-prog">NFT program</label>
        <select id="n4-recv-prog"></select>
        <label for="n4-recv-def" style="margin-top:10px;display:block">Collection ID</label>
        <input id="n4-recv-def" class="mono" type="text" placeholder="the collection's account ID" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="80">
        <button type="button" id="n4-recv-go" style="margin-top:10px">Make my account ready</button>
        <p class="msg" id="n4-recv-m" role="status"></p>
      </div>
    </div>
    <h3>NFT programs on this network</h3>
    <div id="n4-progs"></div>
    <div class="n4-add"><input id="n4-prog" class="mono" type="text" placeholder="NFT program ID" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="80" aria-label="NFT program ID"><input id="n4-prog-label" type="text" placeholder="Your name for it" maxlength="40" aria-label="Your name for it" style="flex:1 1 8em"><button type="button" id="n4-prog-add">Add</button></div>
    <p class="msg" id="n4-prog-m" role="status"></p>
    </details>
  </section>`);
  // Your LNS names live in Settings > Names when that section is here (the signer; /net04/name04.js, loaded first)
  const namesHome = document.getElementById("s-lns");
  if (namesHome) { namesHome.append($("n4-names-box")); $("h-n4-names").textContent = "Names"; }

  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
  const fact = (label, value, full) => { const r = el("div", "n4-f"); r.append(el("span", null, label), el("span", "v", value)); if (full) r.append(copyBtn(full, "Copy")); return r; };
  let gen = 0, busy = false, timer = null, last = null, v8Seq = 0, namesMod = null;
  const deriveCache = new Map(), settingsCache = new Map(), v8Cache = new Map();
  const namesLib = async () => namesMod || (namesMod = await import("/names/names.js"));
  const registryOf = d => (d && d.registry) || (typeof namesProgram === "string" && namesProgram) || "";
  const applyV8Cache = d => {
    const reg = registryOf(d);
    if (!reg || !d || !Array.isArray(d.names)) return d;
    return Object.assign({}, d, { names: d.names.map(row => CORE.mergeNameRow(row, v8Cache.get(reg + ":" + row.name))) });
  };
  async function refreshNamesV8(d, g) {
    const reg = registryOf(d);
    if (!reg || !d || !Array.isArray(d.names) || !d.names.length) return;
    const seq = ++v8Seq;
    let N;
    try { N = await namesLib(); } catch (e) { return; }
    if (g !== gen || seq !== v8Seq || $("v-open").hidden) return;
    const accounts = Array.isArray(d.accounts) ? d.accounts : [], deedProg = d.deed_program || "";
    const out = [];
    for (const row of d.names) {
      const res = await CORE.readNameCard(N, NAMES_RPC, reg, deedProg, row.name, accounts, { deriveCache, settingsCache });
      if (g !== gen || seq !== v8Seq || $("v-open").hidden) return;
      v8Cache.set(reg + ":" + row.name, res);
      out.push(CORE.mergeNameRow(row, res));
    }
    const updated = Object.assign({}, d, { names: out });
    if (window.SIGN04 && window.SIGN04.running()) last = updated;
    else if (open() || namesShown()) render(updated);
  }
  const open = () => !view.hidden;
  const onScreen = () => open() && !$("v-open").hidden;
  // Settings > Names shows "Names you hold" (moved there when the signer is here): read for it too
  const namesShown = () => !!document.getElementById("s-lns") && $("n4-names-box").parentElement === $("s-lns")
    && !$("page-settings").hidden && !$("s-lns").hidden && !$("s-lns").closest("[hidden]");

  // a card, drawn once the bundled fonts are in (never with a stand-in font)
  async function card(name) {
    const c = el("canvas", "n4-card"); c.setAttribute("role", "img"); c.setAttribute("aria-label", "LNS name card: " + name);
    const g = gen;
    const draw = async () => {
      const fonts = [`60px "${CORE.CARD.NAME_FONT}"`, `14px "${CORE.CARD.FOOT_FONT}"`];
      try { await Promise.all(fonts.map(f => document.fonts.load(f))); } catch (e) {}
      if (g !== gen || !c.isConnected || (typeof locking !== "undefined" && locking)) return;     // (a lock is under way)
      if (!fonts.every(f => document.fonts.check(f))) { c.replaceWith(el("p", "k bad", "The card's fonts didn't load, so it isn't drawn.")); return; }
      const w = Math.round(c.getBoundingClientRect().width) || 328, dpr = window.devicePixelRatio || 1;
      c.width = Math.round(w * dpr); c.height = c.width;
      const ctx = c.getContext("2d"); ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      CORE.drawCard(ctx, name, w);
      c.dataset.drawn = String(w);
    };
    requestAnimationFrame(draw);
    return c;
  }

  const signs = () => !!(window.SIGN04 && window.SIGN04.ready());
  // Send, under an NFT one of the wallet's accounts holds: To (typed, pasted or scanned: SIGN04.scan, the account
  // only), then "Sending…" until it is in a block. The list is drawn again on every read (every 30 s, and when the app
  // comes back from the scanner), so an open sheet, what is typed in it and its scan line are kept in `sheet` and
  // drawn again with it; a scan's answer goes to the sheet as drawn then.
  let sheet = null;                 // { key, value, said: [class, text] } of the open sheet, or null
  function sendSheet(from, t) {
    const key = from + ":" + t.program + ":" + (t.definition || "");
    const wrap = el("div"); wrap.dataset.sheet = key;
    const open = el("button", "small", "Send"); open.type = "button"; open.style.marginTop = "8px";
    const f = el("div"); f.hidden = true;
    const row = el("div", "pwrow"); row.style.marginTop = "8px";
    const i = el("input"); i.type = "text"; i.placeholder = "Public/… or an LNS name"; i.setAttribute("aria-label", "Send this NFT to");
    i.autocomplete = "off"; i.setAttribute("autocapitalize", "off"); i.spellcheck = false; i.maxLength = 90;
    const sc = el("button", null, "Scan"); sc.type = "button"; sc.hidden = !(window.SIGN04 && window.SIGN04.canScan());
    const said = el("p", "msg"); said.setAttribute("role", "status"); said.hidden = true;
    const go = el("button", "primary", "Send NFT"); go.type = "button"; go.style.marginTop = "10px";
    const m = $("n4-send-m");          // (above the list: the list is drawn again once the NFT has moved)
    row.append(i, sc);
    f.append(el("p", "note", "Public. Their account must be ready for this collection."), row, said, go);
    if (sheet && sheet.key === key) {                 // drawn again while open: as it was
      f.hidden = false; i.value = sheet.value || "";
      if (sheet.said) { said.className = "msg " + sheet.said[0]; said.textContent = sheet.said[1]; said.hidden = !sheet.said[1]; }
    }
    const keep = () => { if (sheet && sheet.key === key) { sheet.value = i.value; sheet.said = said.hidden ? null : [said.className.replace(/^msg ?/, ""), said.textContent]; } };
    open.addEventListener("click", () => { f.hidden = !f.hidden; sheet = f.hidden ? null : { key, value: i.value, said: null }; if (!f.hidden) i.focus(); });
    i.addEventListener("input", e => { if (e.isTrusted) said.hidden = true; keep(); });
    const now = () => { const w = [...document.querySelectorAll("#n4-groups [data-sheet]")].find(x => x.dataset.sheet === key);
      return w ? { btn: w.querySelector(".pwrow button"), input: w.querySelector(".pwrow input"), msg: w.querySelector("p.msg") } : null; };
    if (sheet && sheet.key === key && sheet.scanning) { sc.disabled = true; sc.textContent = "Scanning…"; }
    sc.addEventListener("click", () => window.SIGN04.scan(now, true, null, on => { if (sheet && sheet.key === key) sheet.scanning = on; }));
    new MutationObserver(keep).observe(said, { childList: true, characterData: true, subtree: true, attributes: true });
    go.addEventListener("click", () => {
      const to = i.value.trim();
      if (!to) { m.className = "msg bad"; m.textContent = "Who gets it? Paste or scan their account, or type their LNS name."; return; }
      window.SIGN04.run("/api/wallet/lez04/nft/send", { program: t.program, from, to }, go, m, "Sending…",
        () => "Sent to " + to + ". It is in a block.", () => { sheet = null; i.value = ""; f.hidden = true; load(true); setTimeout(() => load(true), 4000); },
        () => { sheet = null; i.value = ""; load(true); });       // (it may have been sent: To is typed again, if at all)
    });
    wrap.append(open, f);
    return wrap;
  }

  // one LNS name: its card (when `withCard` and it has its NFT) or what stands in its way, Claim, Stop showing
  function nameBox(n, withCard) {
    const box = el("div", "n4-nft"); box.dataset.name = n.name;
    box.append(el("p", "t", n.name));
    if (n.status === "ok") {
      card(n.name).then(c => { if (box.isConnected) box.insertBefore(c, box.children[1] || null); });
      box.append(el("p", "k", n.shielded ? "Its NFT is shielded in a private deed. It moves with the name." : "Its NFT, held for it by the LNS registry. It moves with the name."));
      box.append(fact("Holder", CORE.accountShown(n.holder), n.holder), fact("NFT ID", CORE.idShown(n.definition), n.definition));
      if (n.program) box.append(fact("Program", CORE.idShown(n.program), n.program));
    } else {
      box.append(el("p", n.status === "unreadable" ? "k bad" : "k", n.text || "Not read yet."));
      if (n.claim && signs()) {
        box.append(el("p", "k", "Held by your account " + CORE.accountShown(n.holder) + ", which pays the network fee. The NFT itself is free."));
        const b = el("button", null, "Claim NFT (free)"); b.type = "button"; b.dataset.claim = n.name;
        const m = el("p", "msg"); m.setAttribute("role", "status");
        b.addEventListener("click", () => window.SIGN04.run("/api/wallet/lez04/claim", { name: n.name }, b, m, "Claiming…",
          () => "Claimed. " + n.name + "'s card shows here in a moment.", () => { load(true); setTimeout(() => load(true), 4000); setTimeout(() => load(true), 31000); }));
        box.append(b, m);
      }
    }
    if (withCard && !n.own) { const rm = el("button", "small", "Stop showing"); rm.type = "button"; rm.addEventListener("click", () => change({ remove_name: n.name }, rm, $("n4-name-m"))); box.append(rm); }
    // 0.9.48: a name this phone holds whose messages don't come here yet (a second name, one handed over): one button
    // points it here, with the messaging and post-quantum keys, in one change
    if (n.own && n.status === "ok" && signs() && typeof window.msgPointsHere === "function") {
      window.msgPointsHere(n.name).then(here => {
        if (here === true || !box.isConnected) return;
        const b = el("button", null, "Use " + n.name + " for messages on this phone"); b.type = "button";
        const m = el("p", "msg"); m.setAttribute("role", "status");
        b.addEventListener("click", async () => {
          const pq = typeof window.msgPqEntries === "function" ? await window.msgPqEntries() : null;
          window.SIGN04.run("/api/wallet/lez04/point", pq ? { name: n.name, pq } : { name: n.name }, b, m, "Pointing " + n.name + " at this phone…",
            () => n.name + " now brings messages to this phone.", () => { load(true); setTimeout(() => load(true), 4000); });
        });
        box.append(b, m);
      }).catch(() => {});
    }
    return box;
  }
  // one NFT an account holds: what it is, its collection's fields, its IDs, Send (from one of the wallet's accounts)
  function nftBox(g, t) {
    const c = el("div", "card n4-nft");
    c.append(el("p", "n4-grp", CORE.accountShown(g.account) + (g.own ? " · this phone" : g.mine ? " · your account" : " · watched, view-only")));
    c.append(el("p", "t", CORE.collectionTitle(t.collection, t.definition)));
    c.append(el("p", t.state === "unreadable" ? "k bad" : "k", t.state === "unreadable" ? "Its state can't be read (" + (t.unreadable || "unknown") + ")" : CORE.tokenLine(t)));
    if (t.definition) c.append(fact("Collection ID", CORE.idShown(t.definition), t.definition));
    if (t.state !== "unreadable") for (const r of CORE.metadataRows(t.collection)) c.append(fact(r.label, r.value));
    c.append(fact("Program", t.programLabel || CORE.idShown(t.program), t.program));
    if (t.definition) c.append(copyBtn(CORE.linkOf(t.program, t.definition), "Copy the collection's link"));
    if (g.mine && signs() && (t.state === "master" || t.state === "copy")) c.append(sendSheet(g.account, t));
    return c;
  }
  // a tile's details in place of the tiles; "‹ All NFTs" goes back
  let detailKey = null, detailItems = new Map();
  function openDetail(key, again) {
    const make = detailItems.get(key); if (!make) return;
    detailKey = key;
    $("n4-grid").hidden = true; $("n4-detail").hidden = false;
    $("n4-groups").replaceChildren(make());
    if (!again) { window.scrollTo(0, 0); $("n4-back").focus(); }
  }
  function closeDetail() {
    detailKey = null; sheet = null; $("n4-groups").replaceChildren(); $("n4-detail").hidden = true; $("n4-grid").hidden = false;
  }
  $("n4-back").addEventListener("click", () => { const k = detailKey; closeDetail(); const t = k && $("n4-grid").querySelector('[data-key="' + CSS.escape(k) + '"]'); if (t) t.focus(); });

  let namesKnown = null;           // the names Settings > Names lists (d.names), once read: the "Add a name" card's source
  function render(d) {
    last = d;
    namesKnown = Array.isArray(d.names) ? d.names.map(n => n.name) : null;
    if (typeof nameNudge === "function" && window.SIGN04) nameNudge(window.SIGN04.view());
    const st = $("n4-col-state");
    const says = [d.unreachable, d.note].filter(Boolean);
    st.hidden = !says.length; st.textContent = says.join(" ");
    // the names, each with its card or what stands in its way (Settings > Names, "Names you hold")
    const nb = $("n4-names"); nb.replaceChildren();
    if (!d.names.length) nb.append(el("p", "note", "No LNS name to look for yet. Add one you hold, or get a name above."));
    for (const n of d.names) nb.append(nameBox(n, true));
    // the collections (under More)
    const cb = $("n4-colls"); cb.replaceChildren();
    if (!d.programs.length) cb.append(el("p", "note", "Your accounts hold no NFT under the listed programs."));
    else if (d.read_at && !d.collections.length) cb.append(el("p", "note", "Your accounts hold no NFT under the listed programs."));
    for (const c of d.collections) cb.append(el("p", null, CORE.collectionLine(c)));
    // the tiles: LNS names (their cards), then each collection's NFTs; a tap opens one's details
    const grid = $("n4-grid"); grid.replaceChildren();
    const items = new Map();
    const section = (title, n) => {
      const h = el("div", "n4-ch"); h.append(el("h3", null, title), el("span", null, n === 1 ? "1 NFT" : n + " NFTs")); grid.append(h);
      const t = el("div", "n4-tiles"); grid.append(t); return t;
    };
    const tile = (key, name, sub, label) => {
      const b = el("button", "n4-tile"); b.type = "button"; b.dataset.key = key;
      const pic = el("span", "img"); pic.append(el("span", "ph", CORE.initials(name)));
      b.append(pic, el("span", "nm", name)); if (sub) b.append(el("span", "sub", sub));
      b.setAttribute("aria-label", label + ". Show details");
      b.addEventListener("click", () => openDetail(key));
      return b;
    };
    const named = d.names.filter(n => n.status === "ok");
    if (named.length) {
      const t = section("LNS names", named.length);
      for (const n of named) {
        const key = "name:" + n.name; items.set(key, () => nameBox(n, false));
        const b = tile(key, n.name, "LNS name", n.name + ", LNS name card");
        card(n.name).then(c => { const pic = b.querySelector(".img"); if (pic && b.isConnected) pic.replaceChildren(c); });
        t.append(b);
      }
    }
    const byCol = new Map();
    for (const g of d.groups) for (const t of g.nfts) { const k = t.definition || "?" + t.program; if (!byCol.has(k)) byCol.set(k, []); byCol.get(k).push({ g, t }); }
    for (const list of byCol.values()) {
      const title = CORE.collectionTitle(list[0].t.collection, list[0].t.definition), tl = section(title, list.length);
      for (const { g, t } of list) {
        const key = "nft:" + g.account + ":" + t.program + ":" + (t.definition || "");
        items.set(key, () => nftBox(g, t));
        const kind = t.state === "unreadable" ? "Can't be read" : t.state === "master" ? "Master" : t.state === "copy" ? "Copy" : "";
        const whose = g.own ? "this phone" : g.mine ? "your account" : "watched";
        tl.append(tile(key, title, [kind, whose].filter(Boolean).join(" · "), title + ", " + [kind, whose].filter(Boolean).join(", ")));
      }
    }
    if (!named.length && !byCol.size) grid.append(el("p", "note", d.programs.length || d.names.length ? "No NFTs to show yet." : "No NFTs yet. Add the NFT program your collections live under (More, below)."));
    detailItems = items;
    if (detailKey) { if (items.has(detailKey)) openDetail(detailKey, true); else closeDetail(); }
    const rb = $("n4-ready"); rb.replaceChildren();
    if (d.ready.length) rb.append(el("h3", null, "Ready to receive"));
    for (const r of d.ready) { const p = el("div", "n4-f"); p.append(el("span", "v", CORE.accountShown(r.account) + " takes " + CORE.collectionTitle(r.collection, r.definition)), copyBtn(r.account, "Copy the account")); rb.append(p); }
    // Receive: with the signer, for the listed programs
    const can = signs();
    $("n4-col-mode").textContent = can ? "Receiving and sending NFTs here are public: the network shows the accounts. Printing and burning aren't on this phone yet. Images are never loaded."
      : "View-only on this phone: receiving, sending, printing and burning NFTs aren't here yet. Images are never loaded.";
    $("n4-recv-box").hidden = !can || !d.programs.length;
    const sel = $("n4-recv-prog"), keep = sel.value;
    sel.replaceChildren(...d.programs.map(p => { const o = el("option", null, (p.label || "NFT program") + " · " + CORE.idShown(p.program)); o.value = p.program; return o; }));
    if (keep && d.programs.some(p => p.program === keep)) sel.value = keep;
    // the programs
    const pb = $("n4-progs"); pb.replaceChildren();
    if (!d.programs.length) pb.append(el("p", "note", "None yet. Every deployment of the NFT program is a different program: add the one your collections live under, by its program ID."));
    for (const p of d.programs) {
      const r = el("div", "n4-prog"), t = el("div", "t");
      t.append(el("span", null, (p.label || "NFT program") + " · " + CORE.idShown(p.program)), el("small", null, p.error || "Its source isn't checked on this phone."));
      const rm = el("button", null, "Remove"); rm.type = "button"; rm.addEventListener("click", () => change({ remove_program: p.program }, rm, $("n4-prog-m")));
      r.append(t, copyBtn(p.program, "Copy"), rm); pb.append(r);
    }
  }

  async function load(once = false, quiet = false) {
    if (busy || (!once && !(onScreen() || namesShown()))) return;
    busy = true;
    const g = gen;
    try {
      if (window.SIGN04 && !window.SIGN04.view()) await window.SIGN04.load();     // (whether this phone can sign here)
      const r = await api("/api/wallet/net04/nft");
      if (g !== gen || r.stale || !(quiet || open() || namesShown()) || $("v-open").hidden) return;
      if (r.status === 401) return lockedNow();
      if (r.ok && window.SIGN04 && window.SIGN04.running()) last = applyV8Cache(r.data);      // (a press is followed: drawn when it ends)
      else if (r.ok && quiet && !(open() || namesShown())) {      // (the Wallet's card asked: the list only, nothing drawn)
        namesKnown = Array.isArray(r.data.names) ? r.data.names.map(n => n.name) : null;
        if (typeof nameNudge === "function" && window.SIGN04) nameNudge(window.SIGN04.view());
      }
      else if (r.ok) { render(applyV8Cache(r.data)); refreshNamesV8(r.data, g); }
      else { $("n4-col-state").hidden = false; $("n4-col-state").textContent = r.data.error || "Can't read LEZ 0.4 now."; }
    } finally { busy = false; }
  }

  // Add / Remove / Show / Stop showing: the button says "Checking…" at once, then the line below says how it went
  async function change(body, btn, msg) {
    const g = gen, label = btn.textContent;
    btn.disabled = true; btn.textContent = "Checking…"; msg.className = "msg"; msg.textContent = "";
    const r = await api("/api/wallet/net04/nft", body);
    if (g !== gen || r.stale || $("v-open").hidden) return;
    btn.disabled = false; btn.textContent = label;
    if (r.status === 401) return lockedNow();
    if (!r.ok) { msg.className = "msg bad"; msg.textContent = r.data.error || "That didn't work. Try again."; return; }
    msg.className = "msg ok"; msg.textContent = r.data.said || "Done.";
    if (body && body.remove_name) {
      const rm = String(body.remove_name).trim().toLowerCase();
      deriveCache.delete(rm);
      for (const k of Array.from(v8Cache.keys())) if (k.endsWith(":" + rm)) v8Cache.delete(k);
    }
    if (r.data.view) render(applyV8Cache(r.data.view));
    load(true);
    setTimeout(() => { if (g === gen) load(true); }, 3000);
  }

  function show(on) {
    view.hidden = !on;
    clearInterval(timer); timer = null;
    if (on) { load(true); setTimeout(() => { if (onScreen()) load(true); }, 3000); every(); }
    window.scrollTo(0, 0);
  }

  // a lock: nothing stays, the drawn cards neither
  function lock() {
    gen++; v8Seq++; last = null; namesKnown = null;
    deriveCache.clear(); settingsCache.clear(); v8Cache.clear();
    for (const c of view.querySelectorAll("canvas")) { try { c.width = 0; c.height = 0; } catch (e) {} c.remove(); }
    for (const c of document.querySelectorAll("#n4-names canvas")) { try { c.width = 0; c.height = 0; } catch (e) {} c.remove(); }
    for (const id of ["n4-names", "n4-colls", "n4-groups", "n4-grid", "n4-ready", "n4-progs", "n4-name-m", "n4-prog-m", "n4-col-state", "n4-send-m"]) $(id).replaceChildren();
    closeDetail(); detailItems = new Map();
    $("n4-send-m").className = "msg";
    for (const id of ["n4-name", "n4-prog", "n4-prog-label", "n4-recv-def"]) $(id).value = "";
    $("n4-recv-prog").replaceChildren(); $("n4-recv-m").replaceChildren(); $("n4-recv").hidden = true; $("n4-recv-box").hidden = true;
    $("n4-col-state").hidden = true;
    show(false);
  }

  $("n4-recv-open").addEventListener("click", () => { $("n4-recv").hidden = !$("n4-recv").hidden; });
  $("n4-recv-go").addEventListener("click", () => {
    const program = $("n4-recv-prog").value, definition = $("n4-recv-def").value.trim(), m = $("n4-recv-m");
    if (!CORE.programOk(definition)) { m.className = "msg bad"; m.textContent = "Paste the collection's ID (its account ID, base58)."; return; }
    window.SIGN04.run("/api/wallet/lez04/nft/init", { program, definition }, $("n4-recv-go"), m, "Getting ready…",
      v => "Ready. Give the sender " + ((v.job && v.job.account) ? "Public/" + v.job.account : "your account") + ": it takes this collection now.",
      () => { $("n4-recv-def").value = ""; load(true); },
      () => { $("n4-recv-def").value = ""; load(true); });
  });
  $("n4-prog-add").addEventListener("click", () => {
    const v = $("n4-prog").value.trim(), m = $("n4-prog-m");
    if (!v) { m.className = "msg bad"; m.textContent = "Paste the NFT program's ID first."; return; }
    change({ add_program: v, label: $("n4-prog-label").value }, $("n4-prog-add"), m).then(() => { if (m.className === "msg ok") { $("n4-prog").value = ""; $("n4-prog-label").value = ""; } });
  });
  $("n4-name-add").addEventListener("click", () => {
    const v = $("n4-name").value.trim(), m = $("n4-name-m");
    if (!v) { m.className = "msg bad"; m.textContent = "Type an LNS name first, like alice."; return; }
    change({ add_name: v }, $("n4-name-add"), m).then(() => { if (m.className === "msg ok") $("n4-name").value = ""; });
  });
  document.addEventListener("visibilitychange", () => { if (onScreen() && document.visibilityState === "visible") load(); });
  // read again every 30 s while the NFTs screen or Settings > Names shows
  function every() { clearInterval(timer); timer = setInterval(() => { if ((onScreen() || namesShown()) && document.visibilityState === "visible") load(); }, 30000); }
  window.NFT04 = { lock, show, open, net: () => window.NET04.net(), last: () => last,
    // (read at once, then again after 3 s and 10 s: the server reads newly added names in the background)
    names: () => { if (!namesShown()) return; load(true); for (const ms of [3000, 10000]) setTimeout(() => { if (namesShown()) load(true); }, ms); if (!timer) every(); },
    // the names Settings > Names lists, or null until read; peekNames() reads them once (for the Wallet's card)
    namesKnown: () => namesKnown, peekNames: () => { if (namesKnown === null) load(true, true); } };
})();
