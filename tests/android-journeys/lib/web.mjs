// The wallet's WebView over the DevTools protocol (through the Tunnel): read the DOM, tap what a person could tap,
// type, and keep two guards on for the whole run: chat is never published (POST /api/messages/outbox fails before it
// leaves the page), and LEZ sends go out only while a journey allows them.
import { RunnerError, sleep, until } from "./device.mjs";

const APP_URL = "http://127.0.0.1:18190/";

/** A check the app failed: what was expected, what was there. */
export class Fail extends Error {
  constructor(expected, got, hints = []) { super("expected " + expected + "; got " + got); this.expected = expected; this.got = got; this.hints = hints; }
}

/** A step that couldn't be tested for an outside reason (a faucet's daily limit): neither an app bug nor a runner bug. */
export class Blocked extends Error {
  constructor(why) { super(why); this.why = why; }
}

export class Web {
  constructor(tunnel) {
    this.tunnel = tunnel; this.ws = null; this.seq = 0; this.waiting = new Map();
    this.errors = []; this.blocked = []; this.reqUrl = new Map(); this.allowSend = false; this.targetId = null;
  }
  get base() { return `http://127.0.0.1:${this.tunnel.port}`; }

  /** (Re)connects to the wallet page: after a start of the app, a pm clear, or a lost socket. */
  async connect({ reforward = true } = {}) {
    this.close();
    if (reforward) await this.tunnel.forward();
    const t0 = Date.now();
    const target = await until(async () => {
      const list = await (await fetch(this.base + "/json/list", { signal: AbortSignal.timeout(5000) })).json();
      const pages = list.filter((t) => t.type === "page" && t.url.startsWith(APP_URL));
      const vis = (t) => { try { return JSON.parse(t.description || "{}").visible === true; } catch { return false; } };
      return pages.find(vis) || (pages.length === 1 && Date.now() - t0 > 8000 ? pages[0] : null);   // the page on screen (an old WebView may linger)
    }, 60000, "the wallet page never showed in DevTools");
    this.targetId = target.id;
    this.ws = new WebSocket(target.webSocketDebuggerUrl);
    await new Promise((ok, bad) => { this.ws.addEventListener("open", ok); this.ws.addEventListener("error", () => bad(new RunnerError("DevTools websocket didn't open"))); });
    this.ws.addEventListener("close", () => { this.ws = null; for (const [, w] of this.waiting) w.bad(new RunnerError("DevTools socket closed")); this.waiting.clear(); });
    this.ws.addEventListener("message", (e) => this.onMessage(JSON.parse(e.data)));
    await this.cdp("Runtime.enable");
    await this.cdp("Page.enable");
    await this.cdp("Network.enable");
    // the guards: chat never leaves the page; a LEZ send only while allowed
    await this.cdp("Fetch.enable", { patterns: [{ urlPattern: "*/api/messages/outbox*", requestStage: "Request" },
      { urlPattern: "*/api/wallet/lez04/send*", requestStage: "Request" }, { urlPattern: "*/api/wallet/send*", requestStage: "Request" }] });
    await until(() => this.js(`document.readyState === "complete"`), 60000, "the wallet page didn't finish loading");
  }
  close() { if (this.ws) { try { this.ws.close(); } catch {} this.ws = null; } }
  onMessage(m) {
    if (m.id && this.waiting.has(m.id)) { const w = this.waiting.get(m.id); this.waiting.delete(m.id); m.error ? w.bad(new RunnerError(w.method + ": " + JSON.stringify(m.error))) : w.ok(m.result); return; }
    if (m.method === "Runtime.exceptionThrown") {
      const d = m.params.exceptionDetails;
      this.errors.push({ at: Date.now(), text: (d.exception && d.exception.description || d.text || "").slice(0, 600), url: d.url || "", line: d.lineNumber });
    } else if (m.method === "Runtime.consoleAPICalled" && m.params.type === "error") {
      this.errors.push({ at: Date.now(), text: "console.error: " + m.params.args.map((a) => a.value ?? a.description ?? "").join(" ").slice(0, 600) });
    } else if (m.method === "Network.responseReceived") {
      const r = m.params.response;
      if (r.status >= 400 && /\/api\//.test(r.url)) this.errors.push({ at: Date.now(), text: `HTTP ${r.status} from ${r.url.replace(/^https?:\/\/[^/]+/, "")}` });
    } else if (m.method === "Network.loadingFailed" && /\/api\//.test(this.reqUrl.get(m.params.requestId) || "") && !m.params.canceled) {
      this.errors.push({ at: Date.now(), text: `request failed (${m.params.errorText}): ${(this.reqUrl.get(m.params.requestId) || "").replace(/^https?:\/\/[^/]+/, "")}` });
    } else if (m.method === "Network.requestWillBeSent") {
      this.reqUrl.set(m.params.requestId, m.params.request.url);
      if (this.reqUrl.size > 2000) this.reqUrl.delete(this.reqUrl.keys().next().value);
    } else if (m.method === "Fetch.requestPaused") {
      const url = m.params.request.url, id = m.params.requestId, post = m.params.request.method === "POST";
      const path = url.replace(/^https?:\/\/[^/]+/, "").split("?")[0];
      // a chat leaves the phone only through POST /api/messages/outbox (and its retry); reading the outbox is fine
      const chat = post && /^\/api\/messages\/outbox(\/retry)?$/.test(path);
      const isSend = post && /^\/api\/wallet\/(lez04\/)?send$/.test(path);
      if (chat || (isSend && !this.allowSend)) {
        this.blocked.push({ at: Date.now(), url, why: chat ? "chat is never published by the journeys" : "a send outside faucet-and-send" });
        this.cdp("Fetch.failRequest", { requestId: id, errorReason: "BlockedByClient" }).catch(() => {});
      } else this.cdp("Fetch.continueRequest", { requestId: id }).catch(() => {});
    }
  }
  cdp(method, params = {}, timeout = 20000) {
    if (!this.ws) return Promise.reject(new RunnerError("DevTools not connected (" + method + ")"));
    return new Promise((ok, bad) => {
      const id = ++this.seq;
      const t = setTimeout(() => { this.waiting.delete(id); bad(new RunnerError(method + ": no answer in " + timeout + " ms")); }, timeout);
      this.waiting.set(id, { method, ok: (v) => { clearTimeout(t); ok(v); }, bad: (e) => { clearTimeout(t); bad(e); } });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
  async js(expr, timeout = 20000) {
    const r = await this.cdp("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }, timeout);
    if (r.exceptionDetails) throw new RunnerError("page script failed: " + (r.exceptionDetails.exception?.description || r.exceptionDetails.text).slice(0, 300));
    return r.result.value;
  }
  /** Polls a page expression until truthy. */
  waitFor(expr, ms, what) { return until(() => this.js(expr), ms, what || "page condition " + expr.slice(0, 80), 300); }
  shown(sel) { return this.js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return !!e && e.getClientRects().length > 0 && getComputedStyle(e).visibility !== "hidden"; })()`); }
  text(sel) { return this.js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return e ? e.innerText : ""; })()`); }

  /** Finds what a person would tap: {sel} or {text} (a button, tab, row or summary whose visible text or label is it;
   *  exact first, then starting with it), optionally `within` a selector. Returns its description, or null. */
  async locate(t) {
    return this.js(`(() => {
      const t = ${JSON.stringify(t)};
      const vis = e => e.getClientRects().length > 0 && getComputedStyle(e).visibility !== "hidden";
      const root = t.within ? document.querySelector(t.within) : document;
      if (!root) return null;
      const norm = s => (s || "").replace(/\\s+/g, " ").trim();
      let el = null;
      if (t.sel) el = [...root.querySelectorAll(t.sel)].find(vis) || root.querySelector(t.sel);
      else {
        const all = [...root.querySelectorAll("button, a, [role=button], [role=tab], [role=switch], summary, label, input[type=submit], input[type=radio]")].filter(vis);
        const names = e => [norm(e.innerText), norm(e.getAttribute("aria-label")), norm(e.value && e.type === "submit" ? e.value : "")];
        el = all.find(e => names(e).includes(t.text)) || (t.exact ? null : all.find(e => names(e).some(n => n && n.startsWith(t.text))));
        if (!el && t.exact) el = [...root.querySelectorAll("button, a, [role=button], [role=tab], summary")].find(e => names(e).includes(t.text)) || null;   // (in the page but hidden)
      }
      if (!el) return null;
      document.querySelectorAll("[data-aj-target]").forEach(x => x.removeAttribute("data-aj-target"));
      el.setAttribute("data-aj-target", "1");
      return { visible: vis(el), hidden: el.hidden, id: el.id, tag: el.tagName.toLowerCase(), text: norm(el.innerText).slice(0, 80),
        disabled: !!el.disabled, cls: String(el.className || "") };
    })()`);
  }
  /** Taps an element the way a finger would: scrolled into view, visible, enabled and not covered, then a touch at its
   *  centre (Input.dispatchTouchEvent). Throws Fail when a person couldn't tap it. Never taps a chat Send button. */
  async tap(t, { timeout = 8000 } = {}) {
    const label = t.text ? JSON.stringify(t.text) : t.sel;
    if (await this.js(`document.visibilityState !== "visible"`)) throw new RunnerError("the wallet page is not on screen (the app is in the background or another screen is in front)");
    let info = null;
    try { info = await until(async () => { const i = await this.locate(t); return i && i.visible && !i.disabled ? i : null; }, timeout, "x", 300); }
    catch (e) {
      if (e instanceof RunnerError) throw e;
      info = await this.locate(t);
      if (!info) throw new Fail(`a ${label} to tap`, "nothing like it on the screen", t.sel ? [t.sel.replace(/^#/, 'id="') + '"'] : [t.text]);
      throw new Fail(`${label} visible and enabled`, info.visible ? "it is disabled" : `it is in the page but not shown${info.hidden ? " (hidden attribute set)" : ""} (${info.tag}${info.id ? "#" + info.id : ""})`,
        info.id ? [`id="${info.id}"`] : [info.text]);
    }
    // a field still focused (the keyboard up): it closes first, as it does when a finger lands elsewhere
    if (await this.js(`(() => { const a = document.activeElement, el = document.querySelector("[data-aj-target]"); if (a && a !== el && /^(INPUT|TEXTAREA)$/.test(a.tagName)) { a.blur(); return true; } return false; })()`)) await sleep(700);
    const r = await this.js(`(() => {
      const el = document.querySelector("[data-aj-target]");
      if (el.closest(".cmp") || (el.getAttribute("aria-label") === "Send" && el.closest(".ov"))) return { refuse: true };
      el.scrollIntoView({ block: "center", inline: "nearest" });
      return true;
    })()`);
    if (r && r.refuse) throw new RunnerError("refused to tap a chat Send button: journeys never publish chat");
    // the layout settles (smooth scrolling, a notice drawn in above it): the same place twice, 250 ms apart
    let prev = "";
    for (let i = 0; i < 12; i++) {
      await sleep(250);
      const r = await this.js(`(() => { const b = document.querySelector("[data-aj-target]").getBoundingClientRect(); return [b.left, b.top, b.width, b.height].map(Math.round).join(","); })()`);
      if (r === prev) break;
      prev = r;
    }
    const at = await this.js(`(() => {
      const el = document.querySelector("[data-aj-target]");
      const b = el.getBoundingClientRect();
      const x = Math.min(Math.max(b.left + b.width / 2, 1), innerWidth - 1), y = Math.min(Math.max(b.top + b.height / 2, 1), innerHeight - 1);
      const hit = document.elementFromPoint(x, y);
      const ok = !!hit && (hit === el || el.contains(hit) || (el.tagName === "LABEL" && el.control === hit));
      const d = e => e ? e.tagName.toLowerCase() + (e.id ? "#" + e.id : "") + (e.className && typeof e.className === "string" ? "." + e.className.split(" ")[0] : "") : "nothing";
      return { x, y, ok, hit: d(hit), w: b.width, h: b.height };
    })()`);
    if (!at.ok) throw new Fail(`${label} tappable`, `its centre is covered by ${at.hit}`, info.id ? [`id="${info.id}"`] : [info.text]);
    const p = [{ x: at.x, y: at.y, radiusX: 4, radiusY: 4, force: 1, id: 1 }];
    await this.cdp("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: p });
    await sleep(60);
    // a tap that opens a native screen pauses the WebView before it answers: the touch went in, so no answer is fine
    await this.cdp("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] }, 5000).catch((e) => { if (!/no answer/.test(e.message)) throw e; });
    return info;
  }
  /** Types into a field: focus, empty it, then Input.insertText (input events as a keyboard makes). No Enter. */
  async type(sel, value) {
    const ok = await this.js(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); if (!e) return false; e.scrollIntoView({ block: "center" }); e.focus(); e.select && e.select(); e.value = ""; e.dispatchEvent(new Event("input", { bubbles: true })); return true; })()`);
    if (!ok) throw new Fail(`the field ${sel}`, "no such field on the screen", [sel.replace(/^#/, 'id="') + '"']);
    if (value) await this.cdp("Input.insertText", { text: value });
  }
  /** Sets a field without any key event (the chat composer: nothing that could submit it). */
  async setValue(selOrMark, value) {
    return this.js(`(() => { const e = document.querySelector(${JSON.stringify(selOrMark)}); if (!e) return false; e.value = ${JSON.stringify(value)}; e.dispatchEvent(new Event("input", { bubbles: true })); return true; })()`);
  }

  /** What shows: the page's visible text, and its text blocks (for the audit), with the recovery words left out. */
  async capture() {
    return this.js(`(() => {
      const vis = e => e.getClientRects().length > 0 && getComputedStyle(e).visibility !== "hidden";
      const secret = e => !!e.closest("#s4-words, #s4-phrase, #s4-c-check input, textarea");
      const blockish = d => !/^(inline|contents|none)$/.test(d);
      const out = [];
      const all = [...document.body.querySelectorAll("*")].filter(e => !/^(SCRIPT|STYLE|SVG|svg|path|NOSCRIPT|TEMPLATE)$/.test(e.tagName));
      for (const e of all) {
        if (!vis(e) || secret(e)) continue;
        const t = (e.innerText || "").replace(/\\s+/g, " ").trim();
        if (!t) continue;
        const cs = getComputedStyle(e);
        if (!blockish(cs.display) && e.parentElement && blockish(getComputedStyle(e.parentElement).display) && e.parentElement !== document.body) continue;
        // a leaf block: no block-level child with text of its own
        const kids = [...e.children].some(k => vis(k) && blockish(getComputedStyle(k).display) && (k.innerText || "").trim());
        const own = kids ? [...e.childNodes].filter(n => n.nodeType === 3).map(n => n.textContent).join(" ").replace(/\\s+/g, " ").trim() : t;
        if (!own) continue;
        const idOf = x => { while (x && !x.id) x = x.parentElement; return x ? x.id : ""; };
        out.push({ text: own.slice(0, 2000), tag: e.tagName.toLowerCase(), id: e.id || "", near: idOf(e), cls: String(e.className || "").slice(0, 60),
          px: parseFloat(cs.fontSize) || 0, small: e.matches("small, .tag, .pill, .badge, .runs, .chip") || parseFloat(cs.fontSize) <= 12 });
      }
      const w = document.querySelector("#s4-words");
      const visible = out.map(b => b.text).join("\\n") + (w && vis(w) && w.children.length ? "\\n[the recovery words are left out of this report]" : "");
      const page = ["page-main", "page-msg", "page-settings"].find(id => { const p = document.getElementById(id); return p && !p.hidden && vis(p); }) || "";
      const title = (document.getElementById("h-settings") || {}).innerText || "";
      const seen = {}; for (const e of document.querySelectorAll("[id]")) seen[e.id] = (seen[e.id] || 0) + 1;
      const dupIds = Object.keys(seen).filter(k => seen[k] > 1).map(k => k + " x" + seen[k]);
      return { dupIds, blocks: out, visible: visible.replace(/\\n{3,}/g, "\\n\\n").slice(0, 6000), page, title,
        secureWords: !!(w && vis(w) && w.children.length), url: location.href };
    })()`, 30000);
  }
}
