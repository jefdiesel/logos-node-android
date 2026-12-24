// Sending on LEZ 0.4 from this phone: the accounts of the desktop's recovery phrase, public only. Loaded after
// /net04/net04.js and before /net04/nft.js in the Android app, when the app carries the LEZ 0.4 signer
// (app/signer04.py, libnames04.so); uses index.html's globals ($, api, lockedNow, copyBtn, qrSvg, balHidden, MASK).
// - Plain words on the Wallet (owner 2026-12-09: "mumbo jumbo", "too much blabber"): addresses short ("72ct…1gp3"),
//   full ones and keys only under a closed Details, no "LEZ 0.4" (that is in Settings and About), at most one short
//   line of help; the server's and the tool's words go through plain() first.
// - Set up: until there is a wallet, one card, "Set up LEZ", leads, and Send and Receive aren't shown (so neither can
//   open onto nothing). Normally it never shows: the server makes this phone's LEZ account by itself from the node
//   wallet's own keys (signer04.derive, KEY-DERIVATION.md; Jef 2026-11-28), and "Setting up your LEZ wallet…" shows
//   meanwhile; if that fails, its reason is one line on the card. The card: "Make it from this wallet's keys" first,
//   then "Create new" (a phrase of its own) and "Restore with a phrase". (No "set up your wallet" wording: the app
//   has a wallet, the Logos coins; Jef 2026-11-28.)
//   - "Create new": the phone's own wallet. The server makes a new 24-word phrase (the OS's randomness, BIP-39
//     as the desktop makes its own, so it restores there too) and keeps nothing. The page shows it once, with the
//     screen secured (no screenshots, recents picture or autofill) and no way to copy it (not selectable, no copy
//     button), asks for two of its words back, then restores from it as from a typed phrase, empties it, and asks for
//     an app backup (which holds this wallet's keys).
//   - "Restore with a phrase": the phrase box (Cancel closes it again, emptied).
// - Restore: the person types the recovery phrase of their desktop Names Wallet once; the server hands it to the
//   signer on standard input and keeps only the keys made from it (the same accounts, names and NFTs as the
//   desktop). The phrase is in this page only while it is typed: the box is emptied when the request goes out, and
//   by a lock (index.html's wipePage).
// - Send, in steps: To ("Name or address", Scan beside it; once filled it says "To 72ct…1gp3 ✓" or "To alice", a
//   scanned or pasted address kept whole here and shown short), Amount ("You have …", Max), Review (a name is looked up
//   first, then the server checks the send without sending: "Send 12 LEZ to alice?" with Confirm and Cancel), then
//   "Sending…" / "Waiting for the network…" and "Sent 12 LEZ to alice. Confirmed.", the full address and the
//   transaction under Details. A scan fills To only with a LEZ account (another phone's LEZ Receive code); a Logos
//   address, a messaging address or anything else gets one plain line instead. Collectibles' NFT Send uses the same
//   scan (SIGN04.scan), with the account only. Only LEZ itself can be sent from here (the signer has no token send),
//   so there is no token picker yet.
// - Receive: the QR code first and big (the account and its public key as one item: a first payment to an account
//   the network hasn't seen needs the key), drawn whenever Receive is open, or one line if it can't be; "Show this to
//   the sender, or copy it.", the address short (and "or they can send to alice"), one Copy; the rest under Details.
// - "Get free test LEZ" (the faucet, once per wallet). Every press says at once what it is doing ("Restoring…",
//   "Checking…", "Sending…", "Scanning…", "Asking the faucet…"), then how it ended. Where this account came from, that
//   sends are public on a test network, "Private: not here yet" and Remove sit under "About this LEZ account", closed.
// - window.SIGN04 lets Collectibles (nft.js) run its jobs the same way: claiming an LNS name's NFT, receiving and
//   sending an NFT. One job at a time, followed until it ends.
// - When a transaction went out and its answer was lost, the job ends "It may have been sent. Check … before you try
//   again." (the server's words), and the press isn't offered again as it was: a send's fields are emptied, so a
//   second send has to be typed again. After the app stopped part way, the same line shows at the top.
// - "Remove the LEZ 0.4 accounts from this phone" (with the PIN): the keys made from the phrase go; also the way out
//   of a restore that stopped after the keys were written.
// - While the phrase box is in use, the Android app keeps the screen out of screenshots and recents and turns
//   autofill off (window.LogosAndroid.secureScreen); a paste into it empties the clipboard (clearClipboard).
// Private sends stay off: a phone can't make the proof ("not on this phone yet").
(() => {
  const view = $("net04"), state = $("n4-state");
  if (!view || !state || !window.NET04) return;
  const style = document.createElement("style");
  style.textContent = `#s4-box textarea{width:100%;font:inherit;color:var(--ink);background:var(--field);border:1.5px solid var(--field-line);border-radius:10px;padding:12px;min-height:96px;resize:vertical}
#s4-box textarea:focus{outline:2px solid var(--accent);outline-offset:1px;border-color:var(--accent)}
#s4-box h3{margin:0 0 6px;font-size:17px}.s4-f{display:flex;flex-wrap:wrap;align-items:center;gap:6px 10px;margin-top:10px}.s4-f .hash{flex:1 1 14em;min-width:0}
.s4-f button{min-height:44px;padding:6px 12px;font-size:14px;font-weight:550}.s4-acts{display:flex;flex-wrap:wrap;gap:10px;margin-top:10px}
.s4-col{flex-direction:column}.s4-col button{width:100%}#s4-setup{padding:14px 16px}#s4-setup h3{margin-bottom:2px}#s4-setup button.primary{margin-top:0}
#s4-words{margin:12px 0 4px;padding:0;list-style:none;display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px;counter-reset:w;
-webkit-user-select:none;user-select:none;-webkit-touch-callout:none}
#s4-words li{counter-increment:w;background:var(--field);border:1px solid var(--field-line);border-radius:8px;padding:6px 6px;font-size:14px;overflow-wrap:anywhere}
#s4-words li::before{content:counter(w) ". ";color:var(--dim);font-size:12px}
#s4-c-check input{width:100%}#s4-box .msg,#s4-send .msg,#s4-recv .msg,#s4-about .msg{overflow-wrap:anywhere}#s4-rm{margin-top:12px}#s4-rm-f{margin-top:10px}
#s4-send,#s4-recv{margin-top:12px}#s4-send h3,#s4-recv h3{margin:0 0 6px;font-size:17px}#s4-send label{display:block;margin-top:12px}#s4-send label:first-of-type{margin-top:4px}
#s4-about{margin-top:18px}#s4-about summary{min-height:44px;display:flex;align-items:center;font-weight:600}
.s4-to-line{margin:8px 0 0;font-size:15px;font-weight:600;overflow-wrap:anywhere}.s4-to-line .dim{color:var(--dim);font-weight:500}
.s4-q{margin:2px 0 0;font-size:20px;font-weight:650;line-height:1.3;overflow-wrap:anywhere}
.s4-acts.s4-two button{flex:1 1 0;min-height:50px;margin-top:0;width:auto}
#s4-qr{display:flex;justify-content:center;margin:8px 0 4px}#s4-qr:empty{display:none}#s4-qr .qr svg{width:min(260px,62vw);height:min(260px,62vw)}
.s4-addr{margin:8px 0 0;font-size:17px;font-weight:600;overflow-wrap:anywhere}.s4-addr .dim{color:var(--dim);font-weight:500;font-size:15px}
#s4-recv-d .hash,#s4-sent-d .hash{margin:2px 0 8px}#s4-recv-d .note,#s4-sent-d .note{margin-top:6px}`;
  document.head.append(style);
  state.insertAdjacentHTML("afterend", `<div id="s4-box" hidden>
    <p class="msg bad" id="s4-unsure" role="status" hidden></p>
    <p class="msg" id="s4-deriving" role="status" hidden>Setting up your LEZ wallet…</p>
    <div class="card" id="s4-setup" hidden>
      <h3 id="h-s4-setup">Set up LEZ</h3>
      <p class="note" id="s4-auto-m" hidden></p>
      <div class="s4-acts s4-col"><button type="button" class="primary" id="s4-derive">Make it from this wallet's keys</button><button type="button" id="s4-new" aria-controls="s4-create">Create new</button><button type="button" id="s4-use" aria-controls="s4-restore">Restore with a phrase</button></div>
    </div>
    <div class="card" id="s4-create" hidden>
      <div id="s4-c-show">
        <h3>Your new recovery phrase</h3>
        <p class="note" style="margin-top:0">Write these 24 words on paper, in order. Anyone with them controls this wallet. They aren't shown again.</p>
        <ol id="s4-words" aria-label="Recovery phrase, 24 words"></ol>
        <div class="s4-acts"><button type="button" id="s4-c-done">I've written it down</button><button type="button" id="s4-c-cancel">Cancel</button></div>
      </div>
      <div id="s4-c-check" hidden>
        <h3>Check your paper</h3>
        <p class="note" style="margin-top:0" id="s4-c-ask"></p>
        <label for="s4-c-w1" id="s4-c-l1"></label>
        <input id="s4-c-w1" type="text" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="12">
        <label for="s4-c-w2" id="s4-c-l2" style="margin-top:10px;display:block"></label>
        <input id="s4-c-w2" type="text" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="12">
        <div class="s4-acts"><button type="button" id="s4-c-go">Create the wallet</button><button type="button" id="s4-c-again">Show the words again</button></div>
      </div>
      <p class="msg" id="s4-c-m" role="status"></p>
    </div>
    <div class="card" id="s4-c-bk" hidden>
      <h3>Back up this wallet</h3>
      <p class="note" style="margin-top:0">An app backup brings this wallet back on a new phone.</p>
      <div class="s4-acts"><button type="button" id="s4-c-bk-go">Back up now</button><button type="button" id="s4-c-bk-later">Later</button></div>
    </div>
    <button type="button" class="notice" id="s4-bk-needed" hidden>Back up needed: this LEZ wallet isn't in a backup yet.</button>
    <div class="card" id="s4-restore" hidden>
      <h3>Restore with a phrase</h3>
      <label for="s4-phrase">Your recovery phrase (12 to 24 words)</label>
      <textarea id="s4-phrase" rows="3" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="400" aria-describedby="s4-phrase-n"></textarea>
      <p class="note" id="s4-phrase-n">The phrase isn't kept: only the keys made from it stay on this phone. Anyone who has the phrase controls the wallet.</p>
      <div class="s4-acts"><button type="button" id="s4-restore-go">Restore</button><button type="button" id="s4-restore-cancel">Cancel</button></div>
    </div>
    <p class="msg" id="s4-restore-m" role="status"></p>
    <div id="s4-fund" hidden>
      <button type="button" class="small" id="s4-faucet">Get free test LEZ</button>
      <p class="note" id="s4-faucet-n" hidden></p>
      <p class="msg" id="s4-faucet-m" role="status"></p>
    </div>
    <div class="card" id="s4-send" hidden>
      <h3>Send LEZ</h3>
      <div id="s4-step1">
        <label for="s4-to">To</label>
        <div class="pwrow"><input id="s4-to" type="text" placeholder="Name or address" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="160"><button type="button" id="s4-scan" hidden>Scan</button></div>
        <p class="s4-to-line" id="s4-to-line" hidden></p>
        <p class="msg" id="s4-scan-m" role="status" hidden></p>
        <label for="s4-amt">Amount</label>
        <div class="pwrow"><input id="s4-amt" type="text" inputmode="numeric" autocomplete="off" maxlength="45" placeholder="0"><button type="button" id="s4-max">Max</button></div>
        <p class="note" id="s4-have"></p>
        <button type="button" class="primary" id="s4-review">Review</button>
      </div>
      <div id="s4-step2" hidden>
        <p class="s4-q" id="s4-q"></p>
        <p class="note" id="s4-q-n"></p>
        <div class="s4-acts s4-two"><button type="button" class="primary" id="s4-send-go">Confirm</button><button type="button" id="s4-cancel">Cancel</button></div>
      </div>
      <p class="msg" id="s4-send-m" role="status"></p>
      <details id="s4-sent-d" hidden><summary>Details</summary>
        <p class="note">To</p><p class="hash" id="s4-sent-to"></p>
        <div id="s4-sent-txw"><p class="note">Transaction</p><p class="hash" id="s4-sent-tx"></p></div>
      </details>
    </div>
    <div class="card" id="s4-recv" hidden>
      <h3>Receive LEZ</h3>
      <div id="s4-qr"></div>
      <p class="msg bad" id="s4-qr-m" hidden></p>
      <p class="note" id="s4-recv-n">Show this to the sender, or copy it.</p>
      <p class="s4-addr" id="s4-short"></p>
      <div class="s4-f" id="s4-copy"></div>
      <details id="s4-recv-d"><summary>Details</summary>
        <p class="note">Full address</p><p class="hash" id="s4-acct"></p>
        <div id="s4-pk-w"><p class="note">Public key</p><p class="hash" id="s4-pk"></p></div>
        <p class="note">A first payment to a new address needs its public key, so the code and Copy carry both.</p>
      </details>
    </div>
    <details id="s4-about" hidden><summary>About this LEZ account</summary>
    <p class="note" id="s4-public">Sends from this phone are public. This is a test network: balances are read from it, and it is reset now and then.</p>
    <p class="note" id="s4-origin" hidden></p>
    <p class="note" id="s4-private">Private sends and balances: not on this phone yet.</p>
    <div id="s4-rm" hidden>
      <button type="button" class="small" id="s4-rm-open" aria-expanded="false" aria-controls="s4-rm-f">Remove the LEZ 0.4 accounts from this phone</button>
      <div class="card" id="s4-rm-f" hidden>
        <p class="msg warn" id="s4-rm-why" style="margin-top:0" hidden></p>
        <p class="note" style="margin-top:0" id="s4-rm-n">This deletes this wallet's keys from this phone. Your accounts, names and NFTs stay on the network, but only the recovery phrase (or an app backup that holds this wallet) brings them back: without either they are lost for good. The rest of this app (the Logos coins, Messages) isn't touched.</p>
        <label for="s4-rm-pin">Your PIN</label>
        <input id="s4-rm-pin" class="pin" type="text" inputmode="numeric" maxlength="12" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false">
        <button type="button" id="s4-rm-go" style="margin-top:10px">Remove from this phone</button>
        <p class="msg" id="s4-rm-m" role="status"></p>
      </div>
    </div>
    </details>
  </div>`);
  // Send and Receive open right under their buttons (net04.js's row); "About this LEZ account" goes last
  { const after = $("n4-na") || view.lastElementChild; after.after($("s4-send"), $("s4-recv"), $("s4-about")); }

  // the Android app's screen protection while the phrase box is in use (absent in a browser: nothing to do)
  let secured = false;
  const secure = on => {
    if (on === secured) return;
    secured = on;
    try { if (window.LogosAndroid && window.LogosAndroid.secureScreen) window.LogosAndroid.secureScreen(on); } catch (e) {}
  };
  const el = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text != null) e.textContent = text; return e; };
  // what Receive gives: the account and its public key as one item ("Public/<id> <key>"; the account alone if the key
  // can't be read), which this app's Send takes as it is (the server checks the key is that account's)
  const receiveItem = v => v.public_key ? "Public/" + v.account + " " + v.public_key : "Public/" + v.account;
  // an address as people read it: the first and last four characters ("72ct…1gp3"); the full one is under Details
  const B58 = "[1-9A-HJ-NP-Za-km-z]";
  const short = a => { a = String(a || "").replace(/^Public\//, ""); return a.length > 12 ? a.slice(0, 4) + "…" + a.slice(-4) : a; };
  const fmt = n => { try { return BigInt(String(n).replace(/[,\s]/g, "")).toLocaleString("en-US"); } catch (e) { return String(n); } };
  const masked = v => (typeof balHidden !== "undefined" && balHidden) ? MASK : v;
  // a server's or the tool's words, said plainly on the Wallet: addresses short, no "LEZ 0.4", what to do
  function plain(t) {
    t = String(t || "");
    let m = new RegExp("Public/" + B58 + "{32,44} holds ([0-9]+); (?:this takes ([0-9]+), and )?about ([0-9]+) (?:more )?is held for the fee").exec(t);
    if (m) {
      const left = BigInt(m[1]) - BigInt(m[3]);
      return "Not enough LEZ for this and the network fee (about " + fmt(m[3]) + " LEZ)." + (left > 0n && !m[2] ? " Send at most " + fmt(left) + " LEZ." : " Add LEZ first.");
    }
    if (/has never been used on this network, so it can only be paid by its public key/.test(t))
      return "That address hasn't been used yet, so a payment needs their key too. Ask for the code on their Receive screen, or use their name.";
    return t.replace(new RegExp("Public/(" + B58 + "{32,44})", "g"), (x, id) => short(id)).replace(/\bLEZ 0\.4 was reset\b/g, "The test network was reset")
      .replace(/\bLEZ 0\.4\.?\d?\b/g, "LEZ")
      .replace(/the LEZ network/g, "the network").replace(/Can't reach LEZ\b/g, "Can't reach the network");
  }
  let gen = 0, last = null, follow = null, saidEnd = null;   // saidEnd: the end of the job a press here already showed
  const on04 = () => window.NET04.net() === "04" && !$("v-open").hidden;
  const box = $("s4-box");
  // the set-up card's two choices: null (the card), "create" (a new phrase, shown once) or "use" (the phrase box)
  let setupMode = null, bkPrompt = false, deriveTimer = null;
  let newWords = null, askAt = null;      // the new phrase while it is shown and checked: in this page only, then gone
  // Send and Receive show only once there is a wallet to send from (net04.js's row of two buttons)
  const actsRow = () => $("n4-send") && $("n4-send").parentElement;
  function setupShow() {
    const ready = !!(last && last.ready);
    if (ready) setupMode = null;
    $("s4-setup").hidden = !last || !last.available || ready || setupMode !== null || !!last.deriving;
    $("s4-restore").hidden = !last || ready || setupMode !== "use";
    $("s4-create").hidden = !last || ready || setupMode !== "create";
    $("s4-c-bk").hidden = !(last && ready && bkPrompt);
    $("s4-bk-needed").hidden = !(last && ready && last.backup_needed && !bkPrompt);
    const row = actsRow(); if (row) row.hidden = !ready;
  }
  function forgetNew() {
    newWords = null; askAt = null;
    $("s4-words").replaceChildren();
    $("s4-c-w1").value = $("s4-c-w2").value = "";
  }
  function setupOpenNow() {               // a tap on "Set up LEZ first": the card
    if (!last || !last.available || last.ready) return false;
    if (setupMode === null) { $("s4-setup").scrollIntoView({ block: "center" }); ($("s4-derive").hidden ? $("s4-new") : $("s4-derive")).focus(); }
    return true;
  }

  // ---- Receive: the QR code first (always drawn while Receive is open), the short address, one Copy ----
  let qrFor = "", qrTry = 0;
  function drawRecv() {
    if (!last || !last.ready || !last.account || $("s4-recv").hidden) return;
    const item = receiveItem(last);
    if (qrFor === item && $("s4-qr").firstElementChild) return;
    qrFor = item; const g = gen, n = ++qrTry;
    qrSvg(item).then(q => {
      if (g !== gen || n !== qrTry || $("s4-recv").hidden) return;
      q.querySelector("svg").setAttribute("aria-label", "QR code of your LEZ address");
      $("s4-qr").replaceChildren(q); $("s4-qr-m").hidden = true;
    }).catch(() => {
      if (g !== gen || n !== qrTry) return;
      qrFor = ""; $("s4-qr").replaceChildren();
      $("s4-qr-m").textContent = "The QR code couldn't be drawn. Use Copy instead."; $("s4-qr-m").hidden = false;
    });
  }
  function fillRecv(v) {
    const full = "Public/" + v.account;
    if ($("s4-acct").textContent === full && $("s4-pk").textContent === (v.public_key || "") && $("s4-short").dataset.name === (v.name || "")) return;
    $("s4-acct").textContent = full; $("s4-pk").textContent = v.public_key || ""; $("s4-pk-w").hidden = !v.public_key;
    $("s4-short").dataset.name = v.name || "";
    $("s4-short").replaceChildren(short(v.account), ...(v.name ? [el("span", "dim", " · or they can send to " + v.name)] : []));
    $("s4-copy").replaceChildren(copyBtn(receiveItem(v), "Copy"));
  }

  function render(v) {
    const becameReady = !!(v && v.ready && last && last.deriving && !last.ready);
    last = v;
    if (typeof nameNudge === "function") nameNudge(v);         // (index.html: "Add a name…" on the Wallet)
    box.hidden = !v || window.NET04.net() !== "04";
    // no signer in this build: one line, and no Send or Receive that would fail
    $("s4-auto-m").hidden = true;
    if ($("n4-nosign")) $("n4-nosign").hidden = !!(v && v.available);
    if (!v || !v.available) $("n4-na").hidden = true;
    setupShow();
    if (!v || !v.available) { $("s4-rm").hidden = true; $("s4-about").hidden = true; $("s4-send").hidden = $("s4-recv").hidden = true; return; }
    // being made from this wallet's keys right now (by itself): said, and read again shortly
    $("s4-deriving").hidden = !(v.deriving && !v.ready);
    clearTimeout(deriveTimer);
    if (v.deriving && !v.ready) deriveTimer = setTimeout(load, 1500);
    // when the node wallet's keys aren't here yet: hide "Make it from this wallet's keys", make "Create new" primary,
    // and don't show that reason in red; only a real failure after a press shows red
    const noKeys = v.node_keys === false || /keys aren't here yet/i.test(v.auto_error || "");
    $("s4-derive").hidden = noKeys;
    $("s4-derive").classList.toggle("primary", !noKeys);
    $("s4-new").classList.toggle("primary", noKeys);
    // it couldn't be made by itself (not simply missing node keys): quiet note, never red
    if (!v.ready && !v.deriving && v.auto_error && !v.auto_off && !noKeys) { $("s4-auto-m").textContent = plain(v.auto_error); $("s4-auto-m").hidden = false; }
    // where this phone's LEZ account came from, and so what brings it back
    $("s4-origin").hidden = !v.ready;
    $("s4-origin").textContent = !v.ready ? "" : v.derived
      ? "Made from this wallet's own keys: an app backup brings it back together with the Logos coins."
      : "Its own recovery phrase, made separately from the Logos coins' keys: that phrase, or an app backup, brings it back.";
    // "About this LEZ account" (closed): public, test network, where it came from, private not here yet, Remove
    $("s4-about").hidden = !(v.ready || v.stored);
    // the keys are here (restored, or a restore that stopped part way): they can be removed, with the PIN; what brings
    // them back depends on where they came from (review: a derived account has no phrase of its own to type)
    $("s4-rm").hidden = !v.stored;
    // (derived_current comes with the Wallet's own read; a reply to a press doesn't carry it: unknown counts as current)
    $("s4-rm-n").textContent = v.derived && v.derived_current === false
      ? "This account was made from wallet keys this phone no longer uses, so it can't be made again here. Remove takes it off as this phone's account but keeps its keys aside, shown as \"Earlier LEZ account\"; nothing is deleted. The rest of this app isn't touched."
      : v.derived
      ? "This deletes this account's keys from this phone, and it isn't made again by itself. Your accounts, names and NFTs stay on the network. They were made from this wallet's own keys, so \"Make it from this wallet's keys\" brings them back while this phone has those keys, and so does an app backup. The rest of this app (the Logos coins, Messages) isn't touched."
      : "This deletes this wallet's keys from this phone. Your accounts, names and NFTs stay on the network, but only the recovery phrase (or an app backup that holds this wallet) brings them back: without either they are lost for good. The rest of this app (the Logos coins, Messages) isn't touched.";
    const stuck = v.stored && !v.ready;
    $("s4-rm-why").hidden = !stuck;
    $("s4-rm-why").textContent = stuck ? "An earlier restore on this phone didn't finish. Remove what it left here, then restore again." : "";
    if (stuck && $("s4-rm-f").hidden) { $("s4-about").open = true; $("s4-rm-f").hidden = false; $("s4-rm-open").setAttribute("aria-expanded", "true"); }
    // a job that may have been sent, and that no press on this page showed (the page was reloaded or locked while it
    // ran, or the app stopped): said at the top, with what it was, until the next job
    const j = v.job || {};
    const unsaid = j.unsure && j.state === "failed" && !active && j.finished !== saidEnd;
    $("s4-unsure").hidden = !unsaid;
    $("s4-unsure").textContent = !unsaid ? "" : j.kind === "send"
      ? "Your send of " + (j.amount ? fmt(j.amount) + " LEZ" : "LEZ") + " to " + (j.to ? plain(j.to).replace(/^public key /, "") : "?") + " may have gone through. Check your balance before you try again."
      : (j.kind === "claim" ? "Claim of " + (j.name || "a name") + "'s NFT" : j.kind === "nft_send" ? "NFT send to " + plain(j.to || "?")
        : j.kind === "register" || j.kind === "entries" ? "Registering " + (j.name || "your name") : "NFT receive") + ": " + plain(j.error);
    // the faucet: offered until used; its last answer stays in view after that
    $("s4-fund").hidden = !v.ready || (v.faucet.used && !$("s4-faucet-m").textContent);
    $("s4-faucet").hidden = v.faucet.used;
    $("s4-private").hidden = !v.ready;
    if ($("n4-private")) $("n4-private").hidden = true;            // (said under About, not on the Wallet)
    if (v.ready) {
      const fi = v.faucet_info || {};
      $("s4-faucet-n").textContent = fi.available === false ? "The faucet is empty right now. Try again later." : "";
      $("s4-faucet-n").hidden = v.faucet.used || !$("s4-faucet-n").textContent;
      $("s4-faucet").disabled = fi.available === false;
      fillRecv(v);
      drawRecv();
      have();
    } else { $("s4-send").hidden = true; $("s4-recv").hidden = true; }
    if (window.NET04.redrawAccts) window.NET04.redrawAccts();      // (the card shows the phone's LNS name)
    if (becameReady && window.NET04.reload) window.NET04.reload();
  }

  async function load() {
    if (!on04()) return null;
    const g = gen, r = await api("/api/wallet/lez04");
    if (g !== gen || r.stale || $("v-open").hidden) return null;
    if (r.status === 401) { lockedNow(); return null; }
    if (r.status === 404) { render(null); return null; }
    if (r.ok) render(r.data);
    return r.ok ? r.data : null;
  }

  // One job: the button says what it is doing at once and can't be pressed twice; the line below follows the job's
  // progress (fixed texts from the server) and ends with how it went. `done(view)` runs after a job that worked.
  // `opt.progress(text)`: what to show for the job's progress instead of its own words; `opt.fail()`: after a job that
  // failed (not "may have been sent").
  let active = false;              // a press is being followed: Collectibles holds its re-reads until it ends
  // A job that ends "it may have been sent" (j.unsure): `unsure()` empties what was typed, so the same press can't
  // simply be made again; without it the button stays off until the panel is drawn again.
  async function run(path, body, btn, msg, busy, doneText, done, unsure, opt = {}) {
    const g = gen, label = btn.textContent;
    btn.disabled = true; btn.textContent = busy; msg.className = "msg"; msg.textContent = opt.progress ? opt.progress("starting") : "";
    active = true;
    const r = await api(path, body);
    if (g !== gen || r.stale || $("v-open").hidden) { active = false; return; }
    if (r.status === 401) { active = false; return lockedNow(); }
    const end = (ok, text) => { active = false; btn.disabled = false; btn.textContent = label; msg.className = ok ? "msg ok" : "msg bad"; msg.textContent = text; };
    if (!r.ok) { end(false, (opt.plain || (x => x))(r.data.error || (r.status >= 400 && r.status < 500 ? "That didn't work. Nothing was sent." : "That didn't work. Check before you try again."))); if (opt.fail) opt.fail(); return; }
    if (!r.data.job || r.data.job.state !== "running") { end(true, doneText(r.data)); if (done) done(r.data); load(); return; }
    clearTimeout(follow);
    const poll = async () => {
      if (g !== gen) { active = false; return; }
      const v = await api("/api/wallet/lez04");
      if (g !== gen || v.stale || $("v-open").hidden) { active = false; return; }
      if (v.status === 401) { active = false; return lockedNow(); }
      const j = v.ok ? v.data.job : null;
      if (j && j.state === "running") {      // the job's own words (fixed texts from the server), as a line under the button
        const t = j.progress || "starting"; msg.className = "msg";
        msg.textContent = opt.progress ? opt.progress(t) : t.charAt(0).toUpperCase() + t.slice(1) + "…";
        follow = setTimeout(poll, 1500); return;
      }
      if (j && j.unsure) saidEnd = j.finished;          // (said under the button: not again at the top)
      if (v.ok) render(v.data);
      if (j && j.state === "done") { end(true, doneText(v.data)); if (done) done(v.data); }
      else if (j && j.unsure) { end(false, j.error); if (unsure) unsure(v.data); else btn.disabled = true; }
      else { end(false, (opt.plain || (x => x))((j && j.error) || "It stopped. Check before trying again.")); if (opt.fail) opt.fail(); }
    };
    follow = setTimeout(poll, 800);
  }

  const ready = (r, text) => {          // a wallet made or restored here: one plain line, the address short
    $("s4-restore-m").className = "msg ok"; $("s4-restore-m").textContent = text || "Wallet ready. Address " + short(r.data.account) + ".";
    setupMode = null;
    render(r.data);
    window.NET04.reload();
  };
  // Make it from this wallet's keys (pressed: after a Remove, or when it couldn't be made by itself)
  $("s4-derive").addEventListener("click", async () => {
    const m = $("s4-restore-m"), b = $("s4-derive"), g = gen;
    b.disabled = true; b.textContent = "Making…"; m.className = "msg"; m.textContent = "Setting up your LEZ wallet. This takes a few seconds.";
    const r = await api("/api/wallet/lez04/derive", {});
    if (g !== gen || r.stale || $("v-open").hidden) return;
    b.disabled = false; b.textContent = "Make it from this wallet's keys";
    if (r.status === 401) return lockedNow();
    if (!r.ok) { m.className = "msg bad"; m.textContent = plain(r.data.error || "It couldn't be made. Nothing was changed."); return; }
    ready(r);
  });

  $("s4-restore-go").addEventListener("click", async () => {
    const t = $("s4-phrase"), m = $("s4-restore-m"), b = $("s4-restore-go");
    const words = t.value.trim().split(/\s+/).filter(Boolean);
    if (words.length < 12 || words.length > 24) { m.className = "msg bad"; m.textContent = "A recovery phrase is 12 to 24 words."; return; }
    const phrase = words.join(" ").toLowerCase();
    t.value = "";                                   // out of the page as the request goes
    secure(false);
    const g = gen;
    b.disabled = true; b.textContent = "Restoring…"; m.className = "msg"; m.textContent = "Restoring. This takes a few seconds.";
    const r = await api("/api/wallet/lez04/restore", { phrase });
    if (g !== gen || r.stale || $("v-open").hidden) return;
    b.disabled = false; b.textContent = "Restore";
    if (r.status === 401) return lockedNow();
    if (!r.ok) { m.className = "msg bad"; m.textContent = plain(r.data.error || "The wallet couldn't be restored. Nothing was kept."); return; }
    ready(r);
  });
  $("s4-use").addEventListener("click", () => {
    $("s4-restore-m").replaceChildren(); setupMode = "use"; setupShow();
    const t = $("s4-phrase"); t.scrollIntoView({ block: "center" }); t.focus();
  });
  $("s4-restore-cancel").addEventListener("click", () => {
    $("s4-phrase").value = ""; secure(false);
    $("s4-restore-m").replaceChildren(); setupMode = null; setupShow();
  });
  // Create new: the phrase from the server (made from the OS's randomness, kept nowhere), shown once
  const showWords = () => {
    $("s4-words").replaceChildren(...newWords.map(w => el("li", "", w)));
    $("s4-c-show").hidden = false; $("s4-c-check").hidden = true;
  };
  $("s4-new").addEventListener("click", async () => {
    const b = $("s4-new"), m = $("s4-restore-m"), g = gen;
    b.disabled = true; b.textContent = "Making a new phrase…"; m.className = "msg"; m.textContent = "";
    const r = await api("/api/wallet/lez04/new-phrase", {});
    b.disabled = false; b.textContent = "Create new";
    if (g !== gen || r.stale || $("v-open").hidden) return;
    if (r.status === 401) return lockedNow();
    if (!r.ok || typeof r.data.phrase !== "string") { m.className = "msg bad"; m.textContent = plain(r.data.error || "A new phrase couldn't be made. Nothing was changed."); return; }
    secure(true);                                   // before the words show: no screenshots, recents picture or autofill
    newWords = r.data.phrase.split(" "); r.data.phrase = "";
    $("s4-c-m").replaceChildren();
    setupMode = "create"; setupShow(); showWords();
    $("s4-create").scrollIntoView({ block: "start" });
  });
  $("s4-c-done").addEventListener("click", () => {
    if (!newWords) return;
    const r = new Uint32Array(2); crypto.getRandomValues(r);
    const a = r[0] % 24; let b = r[1] % 23; if (b >= a) b++;
    askAt = [Math.min(a, b), Math.max(a, b)];
    $("s4-words").replaceChildren();                // the words leave the screen while they are asked for
    $("s4-c-ask").textContent = "Type two of the words from your paper, to be sure it's right.";
    $("s4-c-l1").textContent = "Word " + (askAt[0] + 1); $("s4-c-l2").textContent = "Word " + (askAt[1] + 1);
    $("s4-c-show").hidden = true; $("s4-c-check").hidden = false; $("s4-c-m").replaceChildren();
    $("s4-c-w1").focus();
  });
  $("s4-c-again").addEventListener("click", () => { if (newWords) { $("s4-c-m").replaceChildren(); $("s4-c-w1").value = $("s4-c-w2").value = ""; showWords(); } });
  $("s4-c-cancel").addEventListener("click", () => { forgetNew(); secure(false); $("s4-c-m").replaceChildren(); setupMode = null; setupShow(); });
  $("s4-c-go").addEventListener("click", async () => {
    const m = $("s4-c-m"), b = $("s4-c-go");
    if (!newWords || !askAt) return;
    const typed = [$("s4-c-w1").value, $("s4-c-w2").value].map(w => w.trim().toLowerCase());
    if (typed[0] !== newWords[askAt[0]] || typed[1] !== newWords[askAt[1]]) {
      m.className = "msg bad"; m.textContent = "That doesn't match the phrase. Check words " + (askAt[0] + 1) + " and " + (askAt[1] + 1) + " on your paper, or show the words again.";
      return;
    }
    const phrase = newWords.join(" "), g = gen;
    b.disabled = true; b.textContent = "Creating…"; m.className = "msg"; m.textContent = "Creating. This takes a few seconds.";
    const r = await api("/api/wallet/lez04/restore", { phrase });
    forgetNew(); secure(false);                     // out of the page as soon as the keys are made (or not)
    b.disabled = false; b.textContent = "Create the wallet";
    if (g !== gen || r.stale || $("v-open").hidden) return;
    if (r.status === 401) return lockedNow();
    if (!r.ok) { setupMode = null; setupShow(); $("s4-restore-m").className = "msg bad"; $("s4-restore-m").textContent = plain(r.data.error || "The wallet couldn't be made.") + " Nothing was kept: start again."; return; }
    m.replaceChildren();
    bkPrompt = true;
    ready(r);
  });
  const toBackup = () => { bkPrompt = false; setupShow(); openSettings("s-bk"); };
  $("s4-c-bk-go").addEventListener("click", toBackup);
  $("s4-bk-needed").addEventListener("click", toBackup);
  $("s4-c-bk-later").addEventListener("click", () => { bkPrompt = false; setupShow(); });
  const phraseBox = $("s4-phrase");
  phraseBox.addEventListener("focus", () => secure(true));
  phraseBox.addEventListener("input", () => secure(true));
  phraseBox.addEventListener("blur", () => { if (!phraseBox.value) secure(false); });
  phraseBox.addEventListener("paste", () => setTimeout(() => {
    try { if (window.LogosAndroid && window.LogosAndroid.clearClipboard) window.LogosAndroid.clearClipboard(); } catch (e) {}
  }, 0));
  // Remove: the PIN typed again; then this phone has no LEZ wallet (the set-up card is back)
  $("s4-rm-open").addEventListener("click", () => {
    const f = $("s4-rm-f"); f.hidden = !f.hidden; $("s4-rm-open").setAttribute("aria-expanded", String(!f.hidden));
    if (!f.hidden) $("s4-rm-pin").focus();
  });
  $("s4-rm-go").addEventListener("click", async () => {
    const pin = $("s4-rm-pin"), m = $("s4-rm-m"), b = $("s4-rm-go");
    if (!/^[0-9]{6,12}$/.test(pin.value)) { m.className = "msg bad"; m.textContent = "Enter your PIN: 6 to 12 digits."; return; }
    const g = gen;
    b.disabled = true; b.textContent = "Removing…"; m.className = "msg"; m.textContent = "";
    const wasDerived = !!(last && last.derived && last.derived_current !== false);
    const r = await api("/api/wallet/lez04/remove", { pin: pin.value });
    pin.value = "";
    if (g !== gen || r.stale || $("v-open").hidden) return;
    b.disabled = false; b.textContent = "Remove from this phone";
    if (r.status === 401) return lockedNow();
    if (!r.ok) { m.className = "msg bad"; m.textContent = plain(r.data.error || "They couldn't be removed. Try again."); return; }
    $("s4-rm-f").hidden = true; $("s4-rm-open").setAttribute("aria-expanded", "false");
    $("s4-restore-m").className = "msg ok";
    $("s4-restore-m").textContent = r.data.kept_aside
      ? "Done. It was made from earlier wallet keys, so its keys are kept aside, shown as \"Earlier LEZ account\". Nothing was deleted."
      : wasDerived
      ? "Removed. This phone has no LEZ wallet now, and none is made by itself. \"Make it from this wallet's keys\" (below) brings it back."
      : "Removed. This phone has no LEZ wallet now. Restore with a phrase to bring it back.";
    for (const id of ["s4-acct", "s4-pk", "s4-qr", "s4-send-m", "s4-scan-m", "s4-faucet-m", "s4-copy", "s4-short"]) $(id).replaceChildren();
    qrFor = ""; resetSend(true);
    render(r.data);
    window.NET04.reload();
  });
  $("s4-faucet").addEventListener("click", () => run("/api/wallet/lez04/faucet", {}, $("s4-faucet"), $("s4-faucet-m"), "Asking the faucet…",
    v => (v.amount ? Number(v.amount).toLocaleString("en-US") + " test LEZ" : "Test LEZ") + " sent to you. They show in a moment.",
    () => setTimeout(window.NET04.reload, 2000), null, { plain }));

  // ---- Send: To, Amount, Review, then Confirm ----
  // What To holds: typed text, or (scanned, or a full address pasted and left) the full item kept here while the field
  // shows it short ("72ct…1gp3"): no raw string in view. A key typed after that starts again from what is typed.
  let toRaw = null, toName = null, pend = null;        // pend: what Review showed, sent as it is by Confirm
  const knownNames = new Map();                        // account → an LNS name it was found under in this page
  function kindOf(raw) {
    raw = String(raw || "").trim();
    let m = new RegExp("^(?:Public/)?(" + B58 + "{32,44})(?:\\s+([0-9a-fA-F]{64}|[0-9a-fA-F]{66}))?$").exec(raw);
    if (m) return { kind: "acct", id: m[1], key: m[2] || "" };
    if (/^[0-9a-fA-F]{64}$|^[0-9a-fA-F]{66}$/.test(raw)) return { kind: "key", key: raw.toLowerCase() };
    const n = raw.toLowerCase().replace(/^@/, "");
    if (/^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/.test(n)) return { kind: "name", name: n };
    return null;
  }
  const toValue = () => toRaw || $("s4-to").value.trim();
  function setTo(raw) {
    const k = kindOf(raw);
    toRaw = raw; $("s4-to").value = k && k.kind === "acct" ? short(k.id) : k && k.kind === "key" ? short(k.key) : raw;
    toLine();
  }
  function toLine() {
    const k = kindOf(toValue()), line = $("s4-to-line");
    line.replaceChildren();
    if (k && k.kind === "acct") { const n = knownNames.get(k.id); line.append("To " + (n || short(k.id)) + " ✓", ...(n ? [el("span", "dim", " · " + short(k.id))] : [])); }
    else if (k && k.kind === "key") line.append("To " + short(k.key) + " ✓");
    else if (k && k.kind === "name") line.append("To " + k.name, ...(toName && toName.name === k.name && toName.account ? [" ✓", el("span", "dim", " · " + short(toName.account))] : []));
    line.hidden = !line.firstChild;
  }
  const toInput = $("s4-to");
  toInput.addEventListener("input", () => { toRaw = null; toName = null; $("s4-scan-m").hidden = true; $("s4-scan-m").textContent = ""; toLine(); });
  toInput.addEventListener("focus", () => { if (toRaw) toInput.select(); });
  toInput.addEventListener("blur", () => {           // a full address pasted: shown short from now on
    const v = toInput.value.trim(), k = kindOf(v);
    if (!toRaw && k && (k.kind === "acct" || k.kind === "key") && v.length > 20) setTo(v);
  });
  // what this phone's own account holds, as last read (net04.js): "You have 10,000,000 LEZ"
  const own = () => (window.NET04.own ? window.NET04.own() : null);
  const ownNative = () => { const a = own(); return a && a.status === "ok" ? String(a.native).replace(/[,\s]/g, "") : a && a.status === "nothing" ? "0" : null; };
  function have() {
    const n = ownNative();
    $("s4-have").textContent = n == null ? "" : "You have " + masked(fmt(n)) + " LEZ";
    $("s4-max").disabled = n == null || n === "0";
  }
  $("s4-max").addEventListener("click", () => { const n = ownNative(); if (n != null) { $("s4-amt").value = fmt(n); $("s4-amt").focus(); } });
  function step(n) {
    $("s4-step1").hidden = n !== 1; $("s4-step2").hidden = n !== 2;
    if (n === 1) { pend = null; $("s4-cancel").hidden = false; }
  }
  function resetSend(all) {
    step(1); toRaw = null; toName = null; $("s4-to").value = ""; $("s4-amt").value = ""; toLine();
    if (all) { $("s4-sent-d").hidden = true; $("s4-sent-d").open = false; $("s4-sent-to").textContent = $("s4-sent-tx").textContent = ""; }
  }
  const sayBad = t => { const m = $("s4-send-m"); m.className = "msg bad"; m.textContent = t; };
  $("s4-review").addEventListener("click", async () => {
    const raw = toValue(), k = kindOf(raw), amount = $("s4-amt").value.trim().replace(/[,_\s]/g, ""), b = $("s4-review"), m = $("s4-send-m");
    $("s4-sent-d").hidden = true;
    if (!raw) return sayBad("Who gets it? Type their name or paste their address, or Scan their code.");
    if (!k) return sayBad("That isn't a name or an address. Check it, or Scan their code.");
    if (!/^[0-9]+$/.test(amount) || /^0+$/.test(amount)) return sayBad("Enter an amount above 0, in whole LEZ.");
    const n = ownNative();
    if (n != null && BigInt(amount) > BigInt(n)) return sayBad("You have only " + masked(fmt(n)) + " LEZ.");
    const g = gen;
    b.disabled = true; b.textContent = "Checking…"; m.className = "msg"; m.textContent = "";
    const back = () => { b.disabled = false; b.textContent = "Review"; };
    let who = k.kind === "name" ? k.name : short(k.kind === "acct" ? k.id : k.key), under = "";
    if (k.kind === "name") {                          // looked up first: a name nobody holds is said before anything else
      let rec;
      try { const lib = await import("/names/names.js"); rec = await lib.resolveName(NAMES_RPC, namesProgram, k.name); } catch (e) { rec = undefined; }
      if (g !== gen) return;
      // (only to show the address: whether the name is there at all, the server checks below, as it pays by name)
      if (rec && rec.account) { toName = { name: k.name, account: String(rec.account).replace(/^Public\//, "") }; knownNames.set(toName.account, k.name); under = short(toName.account); toLine(); }
    } else if (k.kind === "acct" && knownNames.get(k.id)) { who = knownNames.get(k.id); under = short(k.id); }
    const r = await api("/api/wallet/lez04/send", { to: raw, amount, check: true });
    if (g !== gen || r.stale || $("v-open").hidden) return;
    back();
    if (r.status === 401) return lockedNow();
    if (!r.ok) return sayBad(plain(r.data.error || "That can't be sent. Nothing was sent."));
    pend = { to: raw, amount, who, full: k.kind === "acct" ? "Public/" + k.id : k.kind === "key" ? "Public key " + k.key : (toName && toName.account ? k.name + " (Public/" + toName.account + ")" : k.name) };
    $("s4-q").textContent = "Send " + fmt(amount) + " LEZ to " + who + "?";
    $("s4-q-n").textContent = (under ? under + ". " : "") + "A small network fee is paid too.";
    m.textContent = ""; step(2); $("s4-send-go").focus();
  });
  $("s4-cancel").addEventListener("click", () => { step(1); $("s4-send-m").textContent = ""; });
  $("s4-send-go").addEventListener("click", () => {
    if (!pend) return;
    const p = pend;
    $("s4-cancel").hidden = true;
    const after = () => { resetSend(); window.NET04.reload(); };
    run("/api/wallet/lez04/send", { to: p.to, amount: p.amount }, $("s4-send-go"), $("s4-send-m"), "Sending…",
      v => {
        const j = (v && v.job) || {};
        $("s4-sent-to").textContent = p.full; $("s4-sent-tx").textContent = j.tx ? j.tx + (j.block ? " (block " + j.block + ")" : "") : j.block ? "In block " + j.block : "";
        $("s4-sent-txw").hidden = !$("s4-sent-tx").textContent; $("s4-sent-d").hidden = false; $("s4-sent-d").open = false;
        return "Sent " + fmt(p.amount) + " LEZ to " + p.who + ". Confirmed.";
      },
      after, after,
      { plain, progress: t => /^sent|^in block/.test(t) ? "Waiting for the network…" : "", fail: () => { step(1); } });
  });

  // Scan for whom to send to (LEZ Send here, NFT Send in nft.js): the Logos Send's scanner (index.html's startScan,
  // parseScan). Only a LEZ account fills To: another phone's LEZ Receive code ("Public/<id> <key>"), or an account
  // alone. `accountOnly` (an NFT goes to an account, never to a key): the account without its key. Anything else
  // gets one plain line, and To stays as it was; a cancel changes nothing. Scanned text is untrusted.
  const canScan = () => typeof SCAN !== "undefined" && SCAN && typeof startScan === "function" && typeof parseScan === "function";
  const shortAcct = a => a.length > 22 ? a.slice(0, 13) + "…" + a.slice(-4) : a;
  function readScan(text, accountOnly) {
    const p = parseScan(text), what = accountOnly ? "an NFT" : "LEZ";
    if (p.kind === "lez") {
      const [acct, key] = p.value.split(" ");
      if (last && last.account && acct === "Public/" + last.account) return { error: "That's this phone's own LEZ account. Scan the code on their LEZ Receive." };
      return accountOnly ? { value: acct, said: "Scanned " + shortAcct(acct) + ". Check it, then send." }
        : { value: p.value, said: "Scanned " + short(acct) + (key ? ", with its key" : "") + "." };
    }
    if (p.kind === "wallet") return { error: "That's a Logos wallet address, for Logos coins: " + what + " can't go to it. Ask for their LEZ account (the code on their LEZ Receive)." };
    if (p.kind === "msg") return { error: "That's a messaging address, for Messages: " + what + " can't go to it. Ask for their LEZ account (the code on their LEZ Receive)." };
    if (p.pair) return { error: p.error };
    return { error: "That code isn't a LEZ account. Ask them for the code on their LEZ Receive." };
  }
  // `get()` gives { btn, input, msg, set } as they are drawn when the answer comes (NFTs may be drawn again meanwhile);
  // `set(value)` (optional) fills To instead of the input's value
  function scan(get, accountOnly, then, onBusy) {
    const g = gen, now = () => get() || {};
    const busy = on => { if (onBusy) onBusy(on); const b = now().btn; if (b) { b.disabled = on; b.textContent = on ? "Scanning…" : "Scan"; } };
    const say = (cls, text) => { const m = now().msg; if (!m) return; m.className = "msg " + cls; m.textContent = text; m.hidden = !text; };
    say("", ""); busy(true);
    const started = startScan({
      purpose: "send",
      end: () => { if (g === gen) busy(false); },
      ok: text => {
        if (g !== gen) return;                      // answered after a lock: it fills nothing
        const r = readScan(text, accountOnly);
        if (r.error) return say("bad", r.error);
        const w = now(); if (!w.input) return;
        if (w.set) { w.set(r.value); say("", ""); }
        else { w.input.value = r.value; w.input.dispatchEvent(new Event("input")); say("ok", r.said); }
        if (then) then();
      },
      fail: msg => { if (g === gen) say("bad", msg); } });
    if (!started) { busy(false); say("bad", "The scanner didn't open. Type or paste their address instead."); }
  }
  $("s4-scan").hidden = !canScan();
  $("s4-scan").addEventListener("click", () => scan(() => ({ btn: $("s4-scan"), input: $("s4-to"), msg: $("s4-scan-m"), set: setTo }), false, () => {
    const m = $("s4-send-m");                       // an earlier send's line is about another To (kept: "may have been sent")
    if (!/^It may have been sent/.test(m.textContent)) { m.className = "msg"; m.textContent = ""; $("s4-sent-d").hidden = true; }
    step(1); $("s4-amt").focus();
  }));

  // Send / Receive on the Wallet (net04.js's buttons): the panels, once there is a wallet
  function panel(which) {
    if (!last || !last.ready) return false;
    const s = which === "send", show = s ? $("s4-send") : $("s4-recv"), other = s ? $("s4-recv") : $("s4-send");
    other.hidden = true; show.hidden = !show.hidden;
    if ($("s4-restore-m").classList.contains("ok")) $("s4-restore-m").replaceChildren();   // (an earlier "Wallet ready." is done)
    if (!s && !show.hidden) { fillRecv(last); drawRecv(); }
    if (s && !show.hidden) have();
    if (!show.hidden) show.scrollIntoView({ block: "nearest" });
    return true;
  }

  // A LEZ account scanned elsewhere (the Logos Send's Scan): LEZ's Send, with it filled in
  function sendTo(text) {
    if (!last || !last.ready) return false;
    $("s4-recv").hidden = true; $("s4-send").hidden = false; step(1); setTo(text); $("s4-scan-m").hidden = true;
    have(); $("s4-send").scrollIntoView({ block: "nearest" }); $("s4-amt").focus();
    return true;
  }

  function lock() {
    gen++; clearTimeout(follow); clearTimeout(deriveTimer); last = null; active = false; setupMode = null; bkPrompt = false; forgetNew();
    qrFor = ""; knownNames.clear(); resetSend(true);
    $("s4-deriving").hidden = $("s4-origin").hidden = true; $("s4-auto-m").hidden = true; $("s4-qr-m").hidden = true;
    for (const id of ["s4-restore-m", "s4-faucet-m", "s4-send-m", "s4-scan-m", "s4-acct", "s4-pk", "s4-qr", "s4-rm-m", "s4-unsure", "s4-copy", "s4-short",
      "s4-q", "s4-q-n", "s4-have", "s4-auto-m", "s4-to-line"]) $(id).replaceChildren();
    $("s4-short").dataset.name = "";
    $("s4-scan-m").hidden = true; $("s4-scan").disabled = false; $("s4-scan").textContent = "Scan"; $("s4-about").hidden = true; $("s4-about").open = false;
    $("s4-recv-d").open = false;
    for (const id of ["s4-phrase", "s4-to", "s4-amt", "s4-rm-pin"]) $(id).value = "";
    $("s4-send").hidden = $("s4-recv").hidden = true; $("s4-rm").hidden = $("s4-rm-f").hidden = $("s4-unsure").hidden = true; box.hidden = true;
    $("s4-setup").hidden = $("s4-restore").hidden = $("s4-create").hidden = $("s4-c-bk").hidden = $("s4-bk-needed").hidden = true;
    $("s4-derive").hidden = false; $("s4-derive").classList.add("primary"); $("s4-new").classList.remove("primary");
    const row = actsRow(); if (row) row.hidden = true;
    if ($("n4-nosign")) $("n4-nosign").hidden = true;
    secure(false);
  }
  window.SIGN04 = { load, run, lock, panel, sendTo, scan, readScan, canScan, setup: setupOpenNow, running: () => active, ready: () => !!(last && last.ready),
    available: () => !!(last && last.available), view: () => last, render, have, plain, short };
})();
