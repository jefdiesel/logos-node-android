// "Get LEZ from your Logos node": a deposit from this phone's own Logos node wallet (the Logos coins) into this
// wallet's LEZ account, made by the server as `names bridge` makes it (app/bridge04.py). Loaded after sign04.js in the
// Android app when the app carries the LEZ signer; uses index.html's globals ($, api, fmt, lockedNow (on a 401), balHidden, MASK).
// - Amount, and which of the node's keys pays; "Show the plan" asks the server what would happen (how many whole notes,
//   what moves in all, the fee cap, the account credited) and sends nothing. "Deposit" sends exactly that plan; if the
//   node's notes changed since, the new plan is shown instead and nothing is sent.
// - Every press says at once what it is doing ("Planning…", "Depositing…") and then how it ended.
// - Its deposits stay listed (Activity) until LEZ shows them: on the way, then arrived; a deposit the node didn't answer
//   for says it may still arrive, so it isn't sent twice.
(() => {
  const box = $("s4-box");
  if (!box || !window.NET04) return;
  const style = document.createElement("style");
  style.textContent = `#b4-card select,#b4-card input{width:100%}#b4-card .b4-plan{margin-top:10px;padding:10px 12px;border:1px solid var(--field-line);border-radius:10px;background:var(--field)}
#b4-card .b4-plan p{margin:2px 0}#b4-acts{display:flex;flex-wrap:wrap;gap:10px;margin-top:10px}#b4-acts button{min-height:44px}
#b4-list{list-style:none;margin:8px 0 0;padding:0}#b4-list li{padding:8px 0;border-top:1px solid var(--field-line)}#b4-list .msg{margin:2px 0 0}`;
  document.head.append(style);
  const anchor = $("s4-fund") || $("s4-send");
  const card = document.createElement("div");
  card.className = "card"; card.id = "b4-card"; card.hidden = true;
  card.innerHTML = `<h3 id="h-b4">Get LEZ from your Logos node</h3>
    <p class="note" style="margin-top:0">Moves Logos coins from this phone's node wallet into your LEZ account (<span class="hash" id="b4-to"></span>). The node spends whole notes, so a little more than the amount may move. LEZ adds it once the Logos block is final: minutes, sometimes hours. It can't be undone.</p>
    <label for="b4-amt">Amount</label>
    <input id="b4-amt" type="text" inputmode="numeric" placeholder="1000000" autocomplete="off" maxlength="45">
    <label for="b4-from" style="margin-top:10px;display:block">From</label>
    <select id="b4-from"></select>
    <div id="b4-acts"><button type="button" id="b4-plan-go">Show the plan</button></div>
    <div class="b4-plan" id="b4-plan" hidden role="region" aria-labelledby="h-b4"></div>
    <div id="b4-confirm" hidden style="margin-top:10px"><button type="button" id="b4-go">Deposit</button> <button type="button" id="b4-cancel">Cancel</button></div>
    <p class="msg" id="b4-m" role="status"></p>
    <ul id="b4-list" aria-label="Deposits from your Logos node"></ul>`;
  if (anchor) anchor.insertAdjacentElement("afterend", card); else box.append(card);

  const n = v => { try { return fmt(v); } catch (e) { return String(v); } };
  const short = k => k ? k.slice(0, 6) + "…" + k.slice(-4) : "";
  let last = null, plan = null, busy = false, loadedAt = 0;
  const say = (text, cls) => { const m = $("b4-m"); m.textContent = text || ""; m.className = "msg" + (cls ? " " + cls : ""); };
  const STATES = {
    sending: ["Sending to your node…", ""],
    sent: ["On its way: LEZ adds it once the Logos block is final.", ""],
    unsure: ["Your node didn't answer, so it isn't known whether this went out. It may still arrive: wait before you try again.", "warn"],
    overdue: ["Not arrived yet, after a long while. It may still arrive.", "warn"],
    credited: ["Arrived in your LEZ account.", "good"],
    failed: ["Not sent.", "bad"],
  };

  // It needs this phone's Logos node: while that is starting or catching up, "Show the plan" says when it opens, and a
  // press says it again (never a silent press). (nodeState: index.html's, from /api/status.)
  const NODE_WAIT = "Opens when the node has caught up";
  const nodeReady = () => typeof nodeState === "undefined" || nodeState === "Online";
  function gate() {
    const b = $("b4-plan-go"), wait = !nodeReady();
    b.classList.toggle("wait", wait); b.setAttribute("aria-disabled", String(wait));
    if (!busy) b.textContent = wait ? NODE_WAIT : "Show the plan";
  }
  const sayWait = () => say("Getting LEZ from your Logos node opens when the node on this phone has caught up. Nothing was sent.");

  function clearPlan() {
    plan = null;
    $("b4-plan").hidden = $("b4-confirm").hidden = true;
    $("b4-plan").replaceChildren();
  }
  function showPlan(p) {
    plan = p;
    const rows = [
      `Deposits ${n(p.total)} (${p.notes} note${p.notes === 1 ? "" : "s"}) for the ${n(p.amount)} asked.`,
      `From key ${short(p.from)}; the fee, at most ${n(p.fee_max)}, is paid from this key's other coins (${n(p.rest)} left after the deposit).`,
      `Credited to your LEZ account Public/${short(p.to)}${p.lez_label ? " on " + p.lez_label : ""}.`,
    ];
    const box = $("b4-plan");
    box.replaceChildren(...rows.map(t => { const e = document.createElement("p"); e.textContent = t; return e; }));
    if (!p.fee_room) {
      const w = document.createElement("p"); w.className = "msg warn";
      w.textContent = "This key may not have enough left for the fee: the node may refuse. Nothing moves then.";
      box.append(w);
    }
    box.hidden = false;
    $("b4-confirm").hidden = false;
  }
  function renderList(items) {
    const ul = $("b4-list");
    ul.replaceChildren(...(items || []).slice(0, 8).map(i => {
      const li = document.createElement("li");
      const top = document.createElement("div");
      const when = new Date((i.sent_at || i.at) * 1000);
      top.textContent = (balHidden ? MASK : n(i.total)) + " from your Logos node · " + when.toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" });
      const st = STATES[i.state] || [i.state, ""];
      const m = document.createElement("p"); m.className = "msg" + (st[1] ? " " + st[1] : "");
      m.textContent = i.state === "failed" && i.error ? i.error : st[0];
      li.append(top, m);
      return li;
    }));
  }
  function render(v) {
    last = v;
    const show = !!(v && v.available && v.account) && !box.hidden;
    card.hidden = !show;
    if (!show) return;
    $("b4-to").textContent = "Public/" + short(v.account);
    const sel = $("b4-from"), was = sel.value;
    const keys = v.keys || [];
    sel.replaceChildren(...keys.map(k => {
      const o = document.createElement("option");
      o.value = k.key;
      o.textContent = (k.label || "Key") + " " + short(k.key) + (k.balance != null ? " · " + (balHidden ? MASK : n(k.balance)) : "");
      return o;
    }));
    if (keys.some(k => k.key === was)) sel.value = was;
    else if (keys.length) {      // the key holding the most first
      const best = keys.reduce((a, b) => (BigInt(b.balance || 0) > BigInt(a.balance || 0) ? b : a));
      sel.value = best.key;
    }
    $("b4-plan-go").disabled = busy || !keys.length;
    gate();
    renderList(v.items);
  }
  async function load(force) {
    if (busy || $("v-open").hidden) return;
    if (box.hidden) { card.hidden = true; return; }
    const now = Date.now();
    const every = last && last.on_way ? 8000 : 30000;
    if (!force && now - loadedAt < every) return;
    loadedAt = now;
    const r = await api("/api/wallet/bridge04");
    if (r.stale || $("v-open").hidden) return;
    if (r.status === 401) { lockedNow(); return; }
    if (r.ok) render(r.data); else if (r.status === 404) card.hidden = true;
  }

  $("b4-plan-go").onclick = async () => {
    if (busy) return;
    clearPlan();
    if (!nodeReady()) { sayWait(); return; }
    const amount = $("b4-amt").value.trim(), from = $("b4-from").value;
    if (!/^[0-9][0-9,]*$/.test(amount) || !/[1-9]/.test(amount)) { say("Enter an amount above 0, in whole units (like 1000000).", "bad"); $("b4-amt").focus(); return; }
    if (!from) { say("Choose which of this node's keys pays.", "bad"); return; }
    busy = true; $("b4-plan-go").disabled = true; say("Planning… (asking your node and LEZ)");
    const r = await api("/api/wallet/bridge04/plan", { amount, from });
    busy = false; $("b4-plan-go").disabled = false;
    if (r.stale) return;
    if (r.ok) { say(""); showPlan(r.data); $("b4-go").focus(); }
    else say(r.data.error || "The plan couldn't be made. Nothing was sent.", "bad");
  };
  $("b4-cancel").onclick = () => { clearPlan(); say("Cancelled. Nothing was sent."); };
  $("b4-amt").oninput = $("b4-from").onchange = () => { if (plan) { clearPlan(); say(""); } };
  $("b4-go").onclick = async () => {
    if (busy || !plan) return;
    if (!nodeReady()) { clearPlan(); sayWait(); return; }
    busy = true; $("b4-go").disabled = $("b4-cancel").disabled = $("b4-plan-go").disabled = true;
    say("Depositing… (your node is sending it)");
    const r = await api("/api/wallet/bridge04/deposit", { amount: plan.amount, from: plan.from, plan: plan.plan });
    busy = false; $("b4-go").disabled = $("b4-cancel").disabled = $("b4-plan-go").disabled = false;
    if (r.stale) return;
    if (r.ok) {
      const i = r.data || {};
      clearPlan(); $("b4-amt").value = "";
      if (i.state === "failed") say(i.error || "Not sent.", "bad");
      else if (i.state === "unsure") say(STATES.unsure[0], "warn");
      else say("Sent to your node. It shows below until LEZ adds it.", "good");
    } else if (r.data && r.data.plan_now) { showPlan(r.data.plan_now); say(r.data.error, "warn"); }
    else say((r.data && r.data.error) || "Not sent.", "bad");
    load(true);
  };

  setInterval(() => { gate(); load(false); }, 4000);
  // the signer's own card shows or hides the box: follow it at once
  new MutationObserver(() => { if (box.hidden) card.hidden = true; else load(true); }).observe(box, { attributes: true, attributeFilter: ["hidden"] });
  load(true);
})();
