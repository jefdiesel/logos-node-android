// Messages: chats between LNS names, end-to-end encrypted in the names project's format (msg-crypto.js).
// The server includes this module only when a Logos Messaging node can run on this device (WAKU_API, or the
// Android app). It adds the bar to the page (Wallet | Messages, and in the Android app Wallet | Messages | Browser), the
// Wallet's Tokens | NFTs switch (the NFTs screen is /net04/nft.js's, shown with NFT04.show) and a Messages screen; the model is in
// chat-core.js (the tests run it too). It uses the page's own helpers ($, api, token, show, lockedNow,
// openSettings, closeSettings, the names forwarder), so it runs after the page's main script.
//
// The page makes this device's messaging identity; the server keeps it for unlocked pages only and puts it
// in the wallet backup. Sealing, opening and the encryption of what is kept happen here: the server only
// stores sealed or encrypted bytes. Everything locks with the wallet.

import { Chat, convoIdOf, isAddressId, parseAddress, shortFp, shareable, MAX_TEXT, safetyGroups, safetyQr, readSafetyScan } from "./chat-core.js";
import { icon } from "./icon.js";
import { newIdentity } from "./identity.js";
import { remoteUi } from "../remote/remote-ui.js";
import { toHex, fromHex, mlkemKeysFromSeed, pqEntries, PQ_TEXT_KEYS } from "./msg-crypto.js";

const el = (tag, props = {}, ...kids) => { const e = Object.assign(document.createElement(tag), props); e.append(...kids.filter(k => k != null && k !== false)); return e; };
const svg = (path, size = 24, extra = "") => { const s = document.createElement("span"); s.className = "ic";
  s.innerHTML = `<svg viewBox="0 0 24 24" width="${size}" height="${size}" aria-hidden="true" focusable="false" ${extra}>${path}</svg>`; return s; };
const P = {      // icon paths (constants)
  back: '<path d="M15 5l-7 7 7 7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>',
  send: '<path d="M5 12h12M12 6l6 6-6 6" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>',
  chat: '<path d="M4 6.5A2.5 2.5 0 0 1 6.5 4h11A2.5 2.5 0 0 1 20 6.5v8a2.5 2.5 0 0 1-2.5 2.5H10l-4.2 3.2c-.5.4-1.3 0-1.3-.6V17.0A2.5 2.5 0 0 1 4 14.5z" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"/>',
  // the Wallet tab: a wallet in the same line style as the chat bubble
  wallet: '<g fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M4 7.5A2.5 2.5 0 0 1 6.5 5h11A2.5 2.5 0 0 1 20 7.5v9a2.5 2.5 0 0 1-2.5 2.5h-11A2.5 2.5 0 0 1 4 16.5z"/><path d="M20 10h-3.5a2 2 0 0 0 0 4H20"/></g>',
  // the Map tab (Android app): a pin
  map: '<g fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12 21c4.4-4.6 6.6-8.2 6.6-11.2A6.6 6.6 0 0 0 5.4 9.8c0 3 2.2 6.6 6.6 11.2Z"/><circle cx="12" cy="9.8" r="2.3"/></g>',
  // the Browser tab (Android app): a compass/globe in the same line style
  browser: '<g fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="8.5"/><path d="M3.8 12h16.4M12 3.5c2.6 2.3 3.9 5.1 3.9 8.5s-1.3 6.2-3.9 8.5M12 3.5C9.4 5.8 8.1 8.6 8.1 12s1.3 6.2 3.9 8.5"/></g>',
  plus: '<path d="M12 5v14M5 12h14" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/>',
  mute: '<path d="M6 9h3l4-4v14l-4-4H6zM16.5 9.5l4 4M20.5 9.5l-4 4" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/>',
  lock: '<rect x="5" y="10.5" width="14" height="9.5" rx="2.2" fill="none" stroke="currentColor" stroke-width="1.9"/><path d="M8.5 10.5V8a3.5 3.5 0 0 1 7 0v2.5" fill="none" stroke="currentColor" stroke-width="1.9"/>',
  chev: '<path d="M9 5l7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>',
  sync: '<g fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M19.5 12a7.5 7.5 0 0 1-12.9 5.2M4.5 12a7.5 7.5 0 0 1 12.9-5.2"/><path d="M17.6 3.4v3.5h-3.5M6.4 20.6v-3.5h3.5"/></g>',
  ok: '<g fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="8.6"/><path d="M8 12.3l2.8 2.8L16.2 9.6"/></g>',
  stop: '<g fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M12 4l8.5 15h-17z"/><path d="M12 10v4.2M12 17.1v.1"/></g>',
  sliders: '<g fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2.2"/><circle cx="9" cy="17" r="2.2"/></g>',
  close: '<path d="M6.5 6.5l11 11M17.5 6.5l-11 11" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/>',
  clock: '<g fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="12" cy="12" r="8"/><path d="M12 7.5V12l3 2"/></g>',
  tick: '<path d="M5.5 12.5l4.2 4.2L18.5 8" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/>',
  warn: '<g fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 4l8.5 15h-17z"/><path d="M12 10v4M12 17v.1"/></g>',
  gear: '<path fill="currentColor" d="M19.4 13a7.5 7.5 0 0 0 0-2l2-1.6a.5.5 0 0 0 .1-.6l-1.9-3.3a.5.5 0 0 0-.6-.2l-2.4 1a7.3 7.3 0 0 0-1.7-1l-.4-2.6a.5.5 0 0 0-.5-.4h-3.8a.5.5 0 0 0-.5.4l-.4 2.6a7.3 7.3 0 0 0-1.7 1l-2.4-1a.5.5 0 0 0-.6.2L2.5 8.8a.5.5 0 0 0 .1.6l2 1.6a7.5 7.5 0 0 0 0 2l-2 1.6a.5.5 0 0 0-.1.6l1.9 3.3c.1.2.4.3.6.2l2.4-1c.5.4 1.1.7 1.7 1l.4 2.6c0 .2.3.4.5.4h3.8c.2 0 .5-.2.5-.4l.4-2.6c.6-.3 1.2-.6 1.7-1l2.4 1c.2.1.5 0 .6-.2l1.9-3.3a.5.5 0 0 0-.1-.6zM12 15.5a3.5 3.5 0 1 1 0-7 3.5 3.5 0 0 1 0 7z"/>',
};
const bridge = () => typeof window.LogosAndroid === "object" && window.LogosAndroid !== null && typeof window.LogosAndroid.openNode === "function";
const openNode = () => { try { window.LogosAndroid.openNode(); } catch (e) {} };
let names = null;
const namesLib = async () => names || (names = await import("/names/names.js"));
const resolve = async name => (await namesLib()).resolveName(NAMES_RPC, namesProgram, name);
// What the page does on its own (reading and sorting the inbox, the chain reads that follow, the store writes
// they cause) goes with "X-Background: 1", so the server doesn't count it as the user being active: a stranger
// writing every few seconds must not keep the wallet from locking. The user's own taps and keys still count
// (the page reports them). A chain read is marked while any background read runs (resolveName does its own
// fetch); one the user starts at that moment is then marked too, which only means it isn't counted twice.
let quietRpc = 0;
const fetchBg = window.fetch;
window.fetch = (url, opt = {}) => quietRpc > 0 && String(url) === NAMES_RPC
  ? fetchBg(url, { ...opt, headers: { ...(opt.headers || {}), "X-Background": "1" } }) : fetchBg(url, opt);
const resolveBg = async name => { quietRpc++; try { return await resolve(name); } finally { quietRpc--; } };
async function bgApi(path, body) {       // as the page's api(): nothing goes out while locking; a late answer is stale
  if (locking) return STALE();
  const opt = { headers: { "X-Background": "1" }, cache: "no-store" }, sent = token;
  if (token) opt.headers["X-Session"] = token;
  if (body !== undefined) { opt.method = "POST"; opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  try {
    const r = await fetch(path, opt);
    let data = null; try { data = await r.json(); } catch (e) {}
    // an answer to a request made under a session that has ended since shows and does nothing (the next sync,
    // after an unlock, reads it again: nothing that came in is skipped, since the read point only moves on success)
    if (locking || (sent && sent !== token)) return STALE();
    return { ok: r.ok, status: r.status, data: data || {} };
  } catch (e) { return locking || (sent && sent !== token) ? STALE() : { ok: false, status: 0, data: { error: "The app on this device isn't answering." } }; }
}

// ---- look ----------------------------------------------------------------------------------------------
document.head.append(el("style", { textContent: `
body.has-nav main{padding-bottom:104px}
body.kb #nav{display:none}body.kb.has-nav main{padding-bottom:24px}
.wsw{display:flex;gap:6px;margin:-4px 0 14px;border-bottom:1px solid var(--line)}
.wsw button{flex:1;margin:0;min-height:46px;border:0;border-radius:0;background:none;font-weight:600;color:var(--dim);box-shadow:inset 0 -3px 0 transparent}
.wsw button[aria-selected="true"]{color:var(--ink);box-shadow:inset 0 -3px 0 var(--accent)}
#v-open.nftv > :not(#wsw):not(#page-nft):not(#go-wallet-set){display:none!important}
.mg-set{margin-top:18px}
#v-open > #page-nft > .card{border:0;border-radius:0;background:none;padding:0;margin:0}
#nav{position:fixed;left:0;right:0;bottom:0;z-index:5;background:var(--card);border-top:1px solid var(--line);padding:6px 12px calc(6px + env(safe-area-inset-bottom))}
#nav .in{display:flex;gap:8px;max-width:520px;margin:0 auto}
#nav button{flex:1;position:relative;border:0;border-radius:12px;min-height:54px;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;font-size:12.5px;font-weight:600;color:var(--dim);padding:4px}
#nav button[aria-current="page"]{color:var(--ink);background:var(--field)}
#nav .badge{position:absolute;top:4px;left:calc(50% + 6px)}
.ic{display:inline-flex}.ic svg{display:block}
.badge{min-width:20px;height:20px;padding:0 6px;border-radius:999px;background:var(--accent);color:var(--accent-ink);font-size:12px;font-weight:700;display:inline-flex;align-items:center;justify-content:center;font-variant-numeric:tabular-nums;line-height:1}
.badge.quiet{background:var(--line);color:var(--dim)}
.av{display:inline-block;border-radius:50%;overflow:hidden;flex:none;background:var(--line)}
.av img,.av svg{display:block;width:100%;height:100%;object-fit:cover}
#page-msg h2.top{margin:0}
.crow{display:flex;gap:12px;align-items:center;width:100%;text-align:left;border:0;border-radius:10px;background:none;padding:0;font-weight:400;min-height:68px;color:var(--ink)}
.crow:active{background:var(--field)}
.crow .cb{flex:1;min-width:0;align-self:stretch;display:flex;flex-direction:column;justify-content:center;gap:2px;border-top:1px solid var(--line);padding:10px 0}
.crow:first-child .cb{border-top:0}
.cl{display:flex;justify-content:space-between;align-items:baseline;gap:10px}
.cn{font-weight:600;font-size:16px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ct{font-size:12.5px;color:var(--dim);flex:none;display:inline-flex;align-items:center;gap:4px}.ct.new{color:var(--accent);font-weight:600}
.cp{font-size:14px;color:var(--dim);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1;min-width:0}.cp.warn{color:var(--warn)}
.empty{text-align:center;padding:22px 8px 8px}
.empty .art{width:84px;height:84px;margin:0 auto;border-radius:50%;background:var(--field);border:1px solid var(--line);display:flex;align-items:center;justify-content:center;color:var(--ink)}
.empty h3{font-size:18px;margin:14px 0 4px;letter-spacing:-.01em}.empty p{color:var(--dim);font-size:14px;margin:0 auto 4px;max-width:300px}
.empty button{width:auto;padding-left:22px;padding-right:22px}
.hero h3{font-size:21px;margin:14px 0 6px;letter-spacing:-.015em}.hero ul{margin:10px 0 0;padding-left:20px;color:var(--dim);font-size:14px}.hero li{margin:4px 0}
.found{display:flex;gap:14px;align-items:center;margin-top:16px;padding-top:14px;border-top:1px solid var(--line)}
.found b{display:block;font-size:18px}.found small{display:block;font-size:13.5px;color:var(--dim)}
.cmd{display:block;font-family:var(--mono);font-size:13px;background:var(--field);border:1px solid var(--line);border-radius:10px;padding:10px;overflow-wrap:anywhere;margin-top:8px}
.ov,#mg-newv{position:fixed;left:0;right:0;top:0;height:var(--vvh,100dvh);z-index:20;background:var(--bg);display:flex;flex-direction:column}
.ov-top{padding-top:calc(6px + env(safe-area-inset-top));flex:none}
.who{flex:1;min-width:0;display:flex;align-items:center;gap:10px;border:0;background:none;padding:4px 6px;text-align:left;font-weight:400;min-height:48px;color:var(--ink)}
.who .t{min-width:0}.who b{display:block;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;font-size:16.5px}
.who small{display:block;font-size:12.5px;color:var(--dim);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}.who small.ok{color:var(--ok)}.who small.warn{color:var(--warn)}
.cv-ban{flex:none;margin:10px 12px 0;padding:12px 14px;border:1px solid var(--warn);border-radius:12px;background:var(--card);font-size:14px}
.cv-ban p{margin:0}.cv-ban .row{margin-top:10px}.cv-ban button{min-height:44px;font-size:14px}
.cv-scroll{flex:1;overflow-y:auto;padding:6px 12px 10px;overscroll-behavior:contain}
.cv-in{max-width:640px;margin:0 auto;display:flex;flex-direction:column;min-height:100%;justify-content:flex-end}
.day{align-self:center;font-size:12px;font-weight:600;color:var(--dim);background:var(--card);border:1px solid var(--line);border-radius:999px;padding:3px 11px;margin:14px 0 6px}
.bub{max-width:82%;padding:8px 12px;border-radius:18px;white-space:pre-wrap;overflow-wrap:anywhere;font-size:15.5px;line-height:1.4;margin-top:3px;text-align:left;font-weight:400;min-height:0;cursor:pointer;user-select:text;-webkit-user-select:text}
.bub.in{align-self:flex-start;background:var(--card);border:1px solid var(--line);color:var(--ink);border-bottom-left-radius:6px}
.bub.out{align-self:flex-end;background:var(--ink);border:1px solid var(--ink);color:var(--bg);border-bottom-right-radius:6px}
.bub.unv{border:1.5px dashed var(--warn)}
.bub.cont.in{border-top-left-radius:6px}.bub.cont.out{border-top-right-radius:6px}
.meta{font-size:11.5px;color:var(--dim);margin:3px 4px 6px;display:flex;align-items:center;gap:6px;flex-wrap:wrap}
.meta.out{align-self:flex-end;justify-content:flex-end}.meta.in{align-self:flex-start}
.meta .bad{color:var(--bad);font-weight:600}.meta .warn{color:var(--warn);font-weight:600}
.meta button{min-height:44px;padding:0 14px;font-size:13px;font-weight:600;color:var(--bad);border-color:var(--bad);border-radius:999px}
.meta .unconf{color:var(--dim)}.meta button.again{color:var(--ink);border-color:var(--line);font-weight:550}
.meta.note-w{font-size:13px;color:var(--warn)}.meta .ic{color:var(--dim)}
.cv-empty{margin:auto;text-align:center;color:var(--dim);font-size:14px;padding:30px 20px;max-width:320px}
.cv-empty .av{margin:0 auto 12px}
.cmp{flex:none;display:flex;align-items:flex-end;gap:8px;padding:8px 10px calc(8px + env(safe-area-inset-bottom));background:var(--card);border-top:1px solid var(--line)}
.cmp .wrap{flex:1;max-width:640px;margin:0 auto;display:flex;align-items:flex-end;gap:8px}
.cmp textarea{flex:1;min-width:0;font:inherit;font-size:16px;color:var(--ink);background:var(--field);border:1.5px solid var(--field-line);border-radius:22px;padding:10px 15px;resize:none;height:46px;max-height:150px;line-height:1.35}
.cmp textarea:focus{outline:2px solid var(--accent);outline-offset:1px;border-color:var(--accent)}
.cmp .go{width:46px;height:46px;min-height:46px;border-radius:50%;padding:0;background:var(--accent);border-color:var(--accent);color:var(--accent-ink);display:inline-flex;align-items:center;justify-content:center;flex:none}
.cmp .go:disabled{background:var(--field);border-color:var(--line);color:var(--dim);opacity:1}
.cmp .count{font-size:11.5px;color:var(--dim);align-self:center}
.cmp-line{flex:none;margin:0;padding:8px 16px;background:var(--card);border-top:1px solid var(--line);font-size:13.5px;color:var(--dim);overflow-wrap:anywhere}.cmp-line.bad{color:var(--bad)}
.cmp-note{flex:none;padding:14px 16px calc(14px + env(safe-area-inset-bottom));background:var(--card);border-top:1px solid var(--line);font-size:14px;color:var(--dim);text-align:center}
.cmp-note button{margin-left:8px;min-height:44px;font-size:13px;padding:4px 14px}
.pv-scroll{flex:1;overflow-y:auto;padding:16px 16px 40px}.pv-in{max-width:520px;margin:0 auto}
.pv-head{text-align:center;padding:6px 0 18px}.pv-head .av{margin:0 auto}
.pv-safety{margin:-6px 0 14px}.pv-safety button{color:var(--ink)}
.pv-head h3{font-size:24px;margin:12px 0 2px;letter-spacing:-.02em;overflow-wrap:anywhere}.pv-head p{margin:2px 0 0;color:var(--dim);font-size:14px}
.pv-head .state{display:inline-block;margin-top:8px;font-size:13px;font-weight:600;padding:3px 10px;border-radius:999px;border:1px solid var(--line)}
.state.ok{color:var(--ok)}.state.warn{color:var(--warn)}.state.bad{color:var(--bad)}
.fp{font-family:var(--mono);font-size:13px;color:var(--dim);overflow-wrap:anywhere}
#page-msg textarea,.ov textarea.note-f{width:100%;font:inherit;color:var(--ink);background:var(--field);border:1.5px solid var(--field-line);border-radius:10px;padding:12px;min-height:110px;resize:vertical}
.ov textarea.note-f:focus{outline:2px solid var(--accent);outline-offset:1px;border-color:var(--accent)}
.tg{cursor:pointer;display:flex;justify-content:space-between;align-items:center;gap:12px;padding:12px 0;border-top:1px solid var(--line)}.tg:first-child{border-top:0;padding-top:0}
.tg span{flex:1}.tg small{display:block;color:var(--dim);font-size:13px}
.sw{width:52px;min-height:32px;height:32px;border-radius:999px;padding:0;border:1.5px solid var(--field-line);background:var(--field);position:relative;flex:none}
.sw::after{content:"";position:absolute;top:3px;left:3px;width:22px;height:22px;border-radius:50%;background:var(--dim);transition:left .15s}
.sw[aria-checked="true"]{background:var(--accent);border-color:var(--accent)}.sw[aria-checked="true"]::after{left:25px;background:var(--accent-ink)}
.danger{color:var(--bad);border-color:var(--bad);width:100%;margin-top:10px}
.saved{font-size:12.5px;color:var(--ok);min-height:18px;margin-top:4px}
.sheet-bg{position:fixed;inset:0;z-index:30;background:rgba(0,0,0,.45);display:flex;align-items:flex-end;justify-content:center}
.sheet{background:var(--card);color:var(--ink);width:100%;max-width:560px;border-radius:18px 18px 0 0;padding:20px 16px calc(18px + env(safe-area-inset-bottom));border:1px solid var(--line);max-height:85vh;overflow:auto}
.sheet h2{color:var(--ink);font-size:18px;text-transform:none;letter-spacing:-.01em;margin:0 0 4px}
.sheet .quote{margin:10px 0 4px;padding:10px 12px;border-left:3px solid var(--line);color:var(--dim);font-size:14px;white-space:pre-wrap;overflow-wrap:anywhere;max-height:7.5em;overflow:hidden}
.sheet dl div{padding:8px 0}.sheet .row button{min-height:44px}
.mtop{display:flex;align-items:center;justify-content:space-between;gap:10px;margin:4px 2px 16px;min-height:44px}
.mtop>div:first-child{flex:1 1 auto;min-width:0;overflow:hidden}
.mtop h1{font-size:24px;margin:0;letter-spacing:-.02em;white-space:nowrap}
.mtop .acts{display:flex;gap:2px;align-items:center;flex:none;margin-right:-6px}
.mtop .ic-b{width:44px;min-height:44px;padding:0;display:inline-flex;align-items:center;justify-content:center;border:0}
.mtop .mnode{margin:2px 0 0;font-size:13px;color:var(--dim)}
.rows{margin:0 -16px;padding:0 16px}
.mnode{display:flex;align-items:center;gap:10px}
.mnode button{min-height:44px;font-size:13px;padding:4px 12px;flex:none}
.hint-card{display:flex;gap:10px;align-items:flex-start;background:var(--card);border:1px solid var(--line);border-radius:14px;padding:12px 8px 12px 14px;margin:0 0 14px;font-size:14px}
.hint-card p{margin:0;flex:1}.hint-card .lnk{border:0;background:none;padding:0;min-height:0;color:var(--accent);font-weight:600;font-size:14px}
.hint-card .x{width:44px;min-height:44px;padding:0;border:0;display:inline-flex;align-items:center;justify-content:center;color:var(--dim);flex:none}
.req-line{display:flex;align-items:center;justify-content:space-between;gap:10px;width:100%;min-height:48px;margin:0 0 12px;padding:8px 14px;border:1px solid var(--line);border-radius:12px;background:var(--card);color:var(--ink);font-weight:600;font-size:14.5px;text-align:left}
.req-line .ic{color:var(--dim)}
.rq-row{display:flex;gap:12px;align-items:center;width:100%;min-height:60px;text-align:left;border:0;border-top:1px solid var(--line);border-radius:0;background:none;padding:8px 0;font-weight:400;color:var(--ink)}
.rq-row:first-child{border-top:0}.rq-row .t{flex:1;min-width:0}.rq-row b{display:block;font-size:15.5px;overflow-wrap:anywhere}
.rq-row small{display:block;font-size:13px;color:var(--dim);overflow-wrap:anywhere}.rq-row small.warn{color:var(--warn)}
.rq-row .un{flex:none;min-height:44px;font-size:13.5px;padding:4px 14px}
.rq-acts{display:flex;flex-wrap:wrap;gap:8px;margin-top:16px}.rq-acts button{flex:1 1 30%;min-height:44px;margin-top:0}
.sfc{display:flex;flex-wrap:wrap;justify-content:center;gap:8px 14px;max-width:15.5em;margin:14px auto;font-family:var(--mono);font-size:19px;letter-spacing:.04em;color:var(--ink)}
.sfc span{white-space:nowrap}
.sf-acts{display:flex;flex-direction:column;gap:8px;margin-top:12px}.sf-acts button{width:100%;min-height:44px;margin-top:0}
@media (prefers-reduced-motion:reduce){.sw::after{transition:none}}
` }));
const vp = document.querySelector('meta[name="viewport"]');               // keep the composer above the keyboard
if (vp && !/interactive-widget/.test(vp.content)) vp.content += ",interactive-widget=resizes-content";
if (window.visualViewport) {
  const fit = () => document.documentElement.style.setProperty("--vvh", Math.round(visualViewport.height) + "px");
  visualViewport.addEventListener("resize", fit); fit();
}
// while a text field has the focus (the keyboard is up on a phone), the Wallet / Messages bar steps aside
const typing = t => !!t && t.matches && t.matches("textarea, input:not([type=checkbox]):not([type=radio]):not([type=file])");
const kbSync = () => document.body.classList.toggle("kb", typing(document.activeElement) && document.activeElement.offsetParent !== null);
document.addEventListener("focusin", kbSync);
document.addEventListener("focusout", () => setTimeout(kbSync, 0));

// ---- the bar: Wallet | Messages (| Browser in the Android app) ------------------------------------------------
// (Jef 2026-12-09: NFTs are in the Wallet now, a "Tokens | NFTs" switch at its top; an old "nft" tab is Wallet > NFTs)
const hasBrowser = typeof window.LogosAndroid === "object" && window.LogosAndroid !== null && typeof window.LogosAndroid.openBrowser === "function";
const badge = el("span", { className: "badge", hidden: true });
const navWallet = el("button", { type: "button", id: "nav-wallet" }, svg(P.wallet), "Wallet");
const nfts = window.NFT04 && typeof window.NFT04.show === "function" ? window.NFT04 : null;   // (the Android app's NFTs screen)
const navMsg = el("button", { type: "button", id: "nav-msg" }, svg(P.chat), "Messages", badge);
const navBrowser = hasBrowser ? el("button", { type: "button", id: "nav-browser", ariaLabel: "LNS Browser" }, svg(P.browser), "Browser") : null;
const navMap = hasBrowser && typeof window.LogosAndroid.openMap === "function" ? el("button", { type: "button", id: "nav-map" }, svg(P.map), "Map") : null;
const nav = el("nav", { id: "nav", ariaLabel: "Screens" }, el("div", { className: "in" }, navWallet, navMsg, navBrowser, navMap));
if (navMap) navMap.addEventListener("click", () => { try { window.LogosAndroid.openMap(); } catch (e) {} });
if (navBrowser) navBrowser.addEventListener("click", () => { try { window.LogosAndroid.openBrowser(""); } catch (e) {} });
document.body.append(nav); document.body.classList.add("has-nav");
const page = el("div", { id: "page-msg", hidden: true });
$("page-main").after(page);
// The Wallet's two views, Tokens and NFTs: a switch at the top of the Wallet (the app's tab style), the NFTs screen
// (/net04/nft.js, NFT04.show/open) moved into the Wallet under it. While NFTs show, the Wallet's own parts step aside
// (a class, so the Wallet's own showing and hiding of them carries on underneath); the Wallet settings row stays.
let wView = "tok";
const wTok = el("button", { type: "button", id: "wv-tok", role: "tab" }, "Tokens");
const wNft = el("button", { type: "button", id: "wv-nft", role: "tab" }, "NFTs");
const wSwitch = el("div", { className: "wsw", id: "wsw", role: "tablist", ariaLabel: "Wallet" }, wTok, wNft);
if (nfts && $("page-nft")) {
  $("v-open").prepend(wSwitch);
  $("v-open").insertBefore($("page-nft"), $("go-wallet-set"));
}
let tab = "wallet";
const pageHeader = document.querySelector("main > header");
function setTab(t) {
  if (t === "nft") { t = "wallet"; if (nfts) wView = "nft"; }      // Wallet > NFTs (and an old saved "nft" tab)
  tab = t;
  $("page-main").hidden = t !== "wallet"; page.hidden = t !== "msg"; $("page-settings").hidden = true;
  const nftOn = !!nfts && t === "wallet" && wView === "nft";
  $("v-open").classList.toggle("nftv", nftOn);
  wTok.setAttribute("aria-selected", String(!nftOn)); wNft.setAttribute("aria-selected", String(nftOn));
  if (nfts && nfts.open() !== nftOn) nfts.show(nftOn);
  pageHeader.hidden = t === "msg";               // Messages has its own top; the node's header is the wallet's
  for (const b of [navWallet, navMsg]) b.removeAttribute("aria-current");
  ({ wallet: navWallet, msg: navMsg })[t].setAttribute("aria-current", "page");
  window.scrollTo(0, 0); kbSync();
  if (t === "msg") { home(); refresh(); }
}
navWallet.addEventListener("click", () => { if (tab === "wallet") wView = "tok"; setTab("wallet"); });   // (again on the Wallet: its Tokens)
wTok.addEventListener("click", () => { wView = "tok"; setTab("wallet"); });
wNft.addEventListener("click", () => setTab("nft"));
// for the page's lock (index.html's lockedNow keeps the tab for the unlock; this is a module, so it says so here):
// "nft" while the Wallet shows its NFTs; and bgApi for the tests
window.MSG = { tab: () => tab === "wallet" && wView === "nft" && nfts ? "nft" : tab, setTab, bgApi };
navMsg.addEventListener("click", () => setTab("msg"));
// this module runs once the page has loaded, which can be after Settings was opened: then it stays open
if ($("page-settings").hidden) setTab("wallet");
else { tab = "wallet"; navWallet.setAttribute("aria-current", "page"); nav.hidden = true; document.body.classList.remove("has-nav"); }
// Settings is its own view; going back returns to the screen it came from
const pageOpenSettings = window.openSettings, pageCloseSettings = window.closeSettings;
window.openSettings = (...a) => {
  msgSettingsUi(true); remote.draw();
  if (a[0] === "s-msg") mgsShow("list");
  pageOpenSettings(...a); if (a[0] === "s-remote") { remote.draw(); refresh(); } page.hidden = true; nav.hidden = true; document.body.classList.remove("has-nav");
  if (nfts && nfts.open()) nfts.show(false);
};
window.closeSettings = () => { pageCloseSettings(); nav.hidden = false; document.body.classList.add("has-nav"); setTab(tab); };

// say where messages go, in the footer and in Settings > About
const ABOUT_MESSAGES = " Messages are sealed on this device.";
for (const id of ["footer-talk", "about-talk"]) if ($(id) && !$(id).textContent.includes(ABOUT_MESSAGES.trim())) $(id).textContent += ABOUT_MESSAGES;

// ---- the screen ----------------------------------------------------------------------------------------
page.innerHTML = `
  <div class="mtop" id="mg-ntop" hidden><div></div><div class="acts"><button type="button" class="ic-b" id="mg-me0" aria-label="Settings" title="Settings"></button></div></div>
  <section class="card hero" id="mg-nokey" hidden>
    <h2>Messages</h2>
    <h3>Private messages, sealed on this phone.</h3>
    <p class="note" style="margin:0">Only the person a message is for can open it. LNS names are names like alice.</p>
    <ul>
      <li>People can reach you by your LNS name or by a messaging address.</li>
      <li>This phone gets its own messaging address. Only this app can use it, and only while it's unlocked.</li>
      <li>Make a new backup after turning this on.</li>
    </ul>
    <button type="button" class="primary" id="mg-on">Turn on messages</button>
    <p class="msg bad" id="mg-on-m" role="alert"></p>
  </section>
  <div id="mg-home" hidden>
    <div class="mtop"><div><h1 id="h-chats">Messages</h1><div class="mnode" id="mg-node" role="status" hidden></div></div><div class="acts"><button type="button" class="ic-b" id="mg-new" aria-label="New chat" title="New chat"></button><button type="button" class="ic-b" id="mg-lock" aria-label="Lock now" title="Lock now"></button><button type="button" class="ic-b" id="mg-me" aria-label="Settings" title="Settings"></button></div></div>
    <p class="note" id="mg-loading" hidden>Loading chats…</p>
    <div class="hint-card" id="mg-hint" hidden></div>
    <button type="button" class="req-line" id="mg-req-line" hidden></button>
    <div class="hint-card" id="mg-lost" hidden></div>
    <button type="button" class="notice" id="mg-bk" hidden>Your last backup doesn't include Messages. Make a new one.</button>
    <section class="card" id="mg-store-warn" hidden>
      <p class="msg warn" id="mg-store-why" style="margin-top:0"></p>
      <p class="note">Restore the backup that has them, or start with empty saved chats. The old ones are kept aside, not deleted.</p>
      <div class="sf-acts"><button type="button" id="mg-store-prev" hidden>Use the last saved copy</button><button type="button" id="mg-store-fresh">Start fresh</button></div>
      <p class="msg bad" id="mg-store-m" role="alert"></p>
    </section>
    <div id="mg-rows" class="rows"></div>
    <div class="card groups mg-set"><button type="button" class="grow" id="go-msg-set"><span class="gi"></span><span class="gt"><b>Messages settings</b><small>Name, address, requests, blocked</small></span><span class="gc"></span></button></div>
  </div>
  <div id="mg-newv" role="dialog" aria-modal="true" aria-labelledby="h-new" hidden>
    <div class="ov-top bar"><button type="button" class="back mg-home" aria-label="Back" title="Back"></button><h2 id="h-new" class="bar-t">New chat</h2></div>
    <div class="pv-scroll"><div class="pv-in">
      <form id="mg-find" autocomplete="off">
        <label for="mg-to" style="margin-top:0">An LNS name or a messaging address</label>
        <div class="pwrow"><input id="mg-to" type="text" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="100" placeholder="alice, or a messaging address" enterkeyhint="search"><button type="submit" id="mg-look">Look up</button><button type="button" id="mg-scan" hidden>Scan</button></div>
      </form>
      <div id="mg-found"></div>
    </div></div>
  </div>
`;

// ---- Messages in the one Settings page: your name and how to link it, your messaging address ----
const msgSettings = el("section", { id: "s-msg", ariaLabelledby: "h-s-msg", hidden: true });
msgSettings.innerHTML = `
  <h2 id="h-s-msg">Messages</h2>
  <div class="card groups" id="mgs-list"></div>
  <div class="card" id="mgs-name" hidden>
  <h3 class="vh">Your name</h3>
  <div id="mg-own" hidden>
    <p class="msg" id="mg-own-m" role="status" style="margin-top:0"></p>
    <button type="button" class="primary" id="mg-own-go" style="width:100%" hidden></button>
  </div>
  <details id="mg-else" open><summary id="mg-else-s">Use a name held elsewhere</summary>
  <p class="msg" id="mg-check-m" role="status" style="margin-top:0"></p>
  <div class="pwrow"><input id="mg-name" type="text" autocapitalize="off" autocorrect="off" spellcheck="false" maxlength="40" placeholder="yourname" aria-label="Your LNS name"><button type="button" id="mg-name-save">Save</button></div>
  <p class="msg" id="mg-name-m" role="status"></p>
  <p class="hint">Without a name you can still write and get messages: people use your messaging address, and see your messages as from it.</p>
  <details id="mg-link"><summary>Link your name to this phone</summary>
    <p class="note">Link your name to this phone's messaging address in the Names app where you registered it. Then tap I've linked it.</p>
    <button type="button" id="mg-check" style="width:100%;margin-top:12px">I've linked it</button>
    <details id="mg-cmd-d"><summary>Show command for the terminal</summary>
      <code class="cmd" id="mg-cmd"></code>
      <button type="button" id="mg-copy" style="width:100%;margin-top:10px">Copy command</button>
    </details>
  </details>
  </details>
  </div>
  <div class="card" id="mgs-addr" hidden>
  <h3 class="vh">Your messaging address</h3>
  <p class="note" style="margin-top:0">Anyone can write to this phone at this address, with or without an LNS name. This address is for messages. Coins go to your wallet address (Wallet → Receive). Your LNS name can take both: coins once it has a wallet address set, messages once it's linked to this phone.</p>
  <code class="cmd" id="mg-addr" hidden></code>
  <div class="qr-wrap" id="mg-addr-qr" hidden></div>
  <div class="row"><button type="button" id="mg-addr-show" aria-controls="mg-addr" aria-expanded="false">Show</button><button type="button" id="mg-addr-copy">Copy</button></div>
  <p class="msg" id="mg-addr-m" role="status"></p>
  </div>
  <div class="card" id="mgs-req" hidden>
  <h3 class="vh">Requests</h3>
  <p class="note" style="margin-top:0">Messages from people not in your chats wait here. They never notify you.</p>
  <div class="tg" id="mg-only-row"><span>Only people I've written to<small>Messages from anyone else are deleted unread.</small></span><button type="button" class="sw" role="switch" id="mg-only" aria-label="Only people I've written to" aria-checked="false"></button></div>
  <p class="hint" id="mg-req-dropped" hidden></p>
  <div id="mg-req-rows"></div>
  </div>
  <div class="card" id="mgs-blocked" hidden>
  <h3 class="vh">Blocked</h3>
  <p class="note" style="margin-top:0">Messages from these are deleted unread or hidden.</p>
  <div id="mg-blk-rows"></div>
  </div>`;
$("s-slot").append(msgSettings);
// Messages settings (the row at the end of Messages' chats) is this page (Settings' Messages group): a short list,
// each row opening its own page inside it, and "All settings" at its end. Each page is a history step, so Back (on screen or the phone's)
// goes from a page to the list, and from the list to where Settings > Messages was opened from.
// To add a group: one line here, and a <div class="card" id="mgs-ID" hidden> with its controls above.
const MSG_GROUPS = [
  { id: "name", label: "Name", icon: '<circle cx="12" cy="8.5" r="3.6"/><path d="M5 19.5c.9-3.4 3.7-5.3 7-5.3s6.1 1.9 7 5.3"/>', state: nameState1 },
  { id: "addr", label: "Address", icon: '<rect x="4" y="4" width="6.5" height="6.5" rx="1"/><rect x="13.5" y="4" width="6.5" height="6.5" rx="1"/><rect x="4" y="13.5" width="6.5" height="6.5" rx="1"/><path d="M13.5 13.5h2.5v2.5M20 13.5v.1M16 20h4v-3.5"/>',
    state: () => "Show it, copy it, or let them scan it" },
  { id: "req", label: "Requests", icon: '<path d="M4 7.5A2.5 2.5 0 0 1 6.5 5h11A2.5 2.5 0 0 1 20 7.5v7a2.5 2.5 0 0 1-2.5 2.5H10l-4 3v-3.2A2.5 2.5 0 0 1 4 14.5z"/><path d="M12 8.5v3.2M12 14v.1"/>', state: reqState },
  { id: "blocked", label: "Blocked", icon: '<circle cx="12" cy="12" r="8"/><path d="M6.4 6.4l11.2 11.2"/>', state: blockedState },
];
function reqState() {
  if (!chat || !chat.ready) return "";
  if (chat.onlyKnown()) return "Only people you've written to";
  const n = chat.requests().length;
  return n ? n + (n === 1 ? " waiting" : " waiting") : "None";
}
function blockedState() {
  if (!chat || !chat.ready) return "";
  const n = chat.blockedList().length;
  return n ? n + " blocked" : "Nobody";
}
function nameState1() {         // "linked" only once the name service said so
  if (!me) return "";
  if (!me.name) return "None yet";
  const c = chat && chat.chainOf(me.name);
  if (!c) return me.name;
  if (c.key === me.public) return me.name + " · linked to this phone";
  return [me.name + (c.registered ? " · not linked yet" : " · not registered"), "warn"];
}
let mgsSub = "list", mgsIgnore = 0;
function msgRows() {
  for (const g of MSG_GROUPS) {
    if (!g.row) {
      const b = el("button", { type: "button", className: "grow", id: "mgs-go-" + g.id });
      b.innerHTML = '<span class="gi"></span><span class="gt"><b></b><small></small></span><span class="gc"><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true" focusable="false"><path d="M9 5l7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg></span>';
      b.querySelector(".gi").innerHTML = GI(g.icon); b.querySelector("b").textContent = g.label;
      b.addEventListener("click", () => mgsOpen(g.id));
      $("mgs-list").append(b); g.row = b;
    }
    let st = ""; try { st = me ? g.state() : ""; } catch (e) {}     // locked: nothing kept
    const [text, cls] = Array.isArray(st) ? st : [st, ""], sm = g.row.querySelector("small");
    if (sm.textContent !== text) sm.textContent = text;
    sm.className = cls || ""; g.row.setAttribute("aria-label", g.label + (text ? ". " + text : ""));
  }
}
/** Shows the list ("list") or one page of Settings > Messages, with its title in the bar. */
function mgsShow(sub) {
  const g = MSG_GROUPS.find(x => x.id === sub) || null;
  mgsSub = g ? g.id : "list";
  $("mgs-list").hidden = !!g;
  for (const x of MSG_GROUPS) $("mgs-" + x.id).hidden = x !== g;
  if (!$("page-settings").hidden && $("st-msg") && !$("st-msg").hidden) $("h-settings").textContent = g ? g.label : "Messages settings";
  if ($("st-all-msg")) $("st-all-msg").hidden = !!g;          // "All settings": at the end of Messages settings' list
  msgRows();
  if (mgsSub === "req") renderReqs(true);
  if (mgsSub === "blocked") renderBlocked();
}
function mgsOpen(sub) { history.pushState({ st: "msg", sub }, ""); mgsShow(sub); window.scrollTo(0, 0); }
const mgsHere = () => !$("page-settings").hidden && !!$("st-msg") && !$("st-msg").hidden;
window.stSubBack = () => {      // the bar's Back on a page of Settings > Messages: up to the list
  if (!mgsHere() || mgsSub === "list") return false;
  if (history.state && history.state.sub) { mgsIgnore++; history.back(); }
  mgsShow("list"); window.scrollTo(0, 0); return true;
};
addEventListener("popstate", e => {    // the phone's Back
  if (mgsIgnore) { mgsIgnore--; return; }
  if (!mgsHere()) return;
  const sub = (e.state && e.state.st === "msg" && e.state.sub) || "list";
  if (sub !== mgsSub) { mgsShow(sub); window.scrollTo(0, 0); }
});
setInterval(() => { if (mgsHere() && mgsSub === "list") msgRows(); }, 1000);
const openMsgSettings = () => { openSettings("s-msg"); };      // Messages settings (its own row)
/** Shows the Messages section while messages are on and loaded; fills it again when asked (`fresh`) or when
 *  the messaging identity changed, so a refresh never clears what is being typed. */
let meShown = null;
function msgSettingsUi(fresh = false) {
  const on = !!(chat && me);
  msgSettings.hidden = !on;
  if (!on) meShown = null;
  else if (fresh || meShown !== me) { meShown = me; openMe(); }
  msgRows(); stRows();                              // Settings' Messages row follows (and forgets the name on a lock)
}
/** Settings' Messages row: one line on your LNS name; "linked" only once the name service said so. */
window.msgSettingsState = () => {
  if (!chat || !me) return "";
  if (own && own.name && me.name !== own.name) return ["On · " + own.name + " isn't used for messages yet", "warn"];
  if (!me.name) return "On · no LNS name yet";
  const c = chat.chainOf(me.name);
  if (!c) return "On · " + me.name;
  if (c.key === me.public) return "On · linked to " + me.name;
  return [c.registered ? "On · " + me.name + " isn't linked yet" : "On · " + me.name + " isn't registered", "warn"];
};
for (const b of page.querySelectorAll(".mg-home")) { b.append(svg(P.back)); b.addEventListener("click", () => popOv()); }
$("mg-new").append(svg(P.plus, 24));
$("mg-me").append(svg(P.gear, 22));
$("mg-me0").append(svg(P.gear, 22));
$("go-msg-set").querySelector(".gi").innerHTML = GI('<path d="M4 7h9M17 7h3M4 17h3M11 17h9"/><circle cx="15" cy="7" r="2.2"/><circle cx="9" cy="17" r="2.2"/>');
$("go-msg-set").querySelector(".gc").append(svg(P.chev, 20));
$("mg-lock").append(svg(P.lock, 22));
$("mg-lock").addEventListener("click", () => lockNowTap());
{ const fit = () => fitTitleOf($("h-chats")); if (window.ResizeObserver) new ResizeObserver(fit).observe($("h-chats").parentElement.parentElement); }
// room for "New group" next to New chat once groups exist; nothing is shown for it until then

let chat = null, me = null, status = null, view = "home", loading = null;
// Settings > Your computer (a paired Basecamp, ../remote/): its frames come on the messaging inbox, its state is kept
// in the saved chats
const remote = remoteUi({ $, el, api, bgApi, unlocked: () => unlocked(), session: () => ({ chat, me, status }), turnOn: () => turnOn(), lookup: resolve,
  startScan, parseScan, SCAN, lockedNow: () => lockedNow(), confirmSheet, hidden: () => balHidden, canOpenNode: () => bridge(), openNode });
$("s-slot").append(remote.box); remote.wire();
window.remoteState = () => remote.state();
const forget = () => {        // nothing of the chats stays in the page while it is locked
  chat = null; me = null; loading = null; closeAll(); loadFails = 0; loadNext = 0;
  for (const id of ["mg-rows", "mg-found", "mg-hint", "mg-addr-qr", "mg-req-rows", "mg-blk-rows", "mg-req-line", "mg-lost"]) $(id).replaceChildren();
  $("mg-lost").hidden = true; delete $("mg-lost").dataset.text;
  $("mg-req-line").hidden = true; $("mg-req-dropped").textContent = ""; $("mg-req-dropped").hidden = true; $("mg-only").setAttribute("aria-checked", "false");
  for (const id of ["mg-to", "mg-name"]) $(id).value = "";
  for (const id of ["mg-cmd", "mg-addr", "mg-check-m", "mg-name-m", "mg-addr-m", "mg-own-m"]) $(id).textContent = "";
  own = null; remote.forget();
  badge.hidden = true; msgSettingsUi();
};
function home() { if (view === "new" && stack.length && stack[stack.length - 1].name === "new") popOv(); view = "home"; $("mg-newv").hidden = true; render(); }

// everything goes when the wallet locks
const pageShow = window.show;
// A lock reloads the page (index.html's lockedNow), so nothing of the chats outlives it; after the unlock the page
// comes back to the same tab (and Settings page), not into a chat. forget() empties all of it on any other view.
window.show = v => {
  pageShow(v); setTimeout(kbSync, 0);
  if (v !== "v-open") forget();
  else refresh();                                    // opened (after an unlock, a fresh page): the chats load now
};

const unlocked = () => !$("v-open").hidden && token;
function locked401(r) { if (r && r.status === 401) { lockedNow(); return true; } return false; }

let loadFails = 0, loadNext = 0, loadBad = false, loadPrev = false;
/** Loads status, the key and the chats; quick when they're loaded already. */
async function refresh() {
  if (!unlocked()) return render();
  const r = await api("/api/messages/status");
  if (locked401(r) || !r.ok) return render();
  status = r.data;
  if (chat && chat.stale) { chat = null; me = null; }   // its saved chats were changed elsewhere: build it again
  // the chats load once per unlock; when that fails, nothing is shown or sorted, and it is tried again later
  // (2 s, 4 s, ... up to a minute): never "ready" on an empty store, which would make every contact a stranger
  if (status.key && (!me || me.public !== status.key) && Date.now() >= loadNext) {
    const k = await api("/api/messages/key");
    if (locked401(k) || !k.ok) return;
    me = { seed: k.data.seed ? fromHex(k.data.seed) : null, secret: fromHex(k.data.secret), public: k.data.public, name: k.data.name || "", groups: k.data.groups };
    chat = new Chat({ me, api, resolve, bgApi, bgResolve: resolveBg });
    const c = chat;
    loading = chat.loadStore().then(() => chat.sync()).then(() => { c.ready = true; loadFails = 0; })
      .catch(e => {
        if (e.status === 401) return lockedNow();
        loadFails++; loadNext = Date.now() + Math.min(60000, 1000 * 2 ** loadFails); loadBad = Boolean(e.unreadable); loadPrev = Boolean(e.prev);
        if (chat === c) { chat = null; me = null; }
      });
  }
  if (!status.key) { me = null; chat = null; }
  if (loading) { await loading; loading = null; }
  else if (chat) { try { if (await chat.sync()) changed(); } catch (e) { if (e.status === 401) return lockedNow(); } }
  await remote.sync();
  render(); msgSettingsUi();
}
function changed() { if (cv.id) renderConvo(); }       // a profile isn't redrawn under someone typing a note

// ---- home: the chat list -------------------------------------------------------------------------------
const nodeText = () => {
  if (!status) return "";
  const n = status.node;
  if (n.starting && n.reachable !== false) return "Connecting…";
  if (n.reachable === false) return "Offline";
  return "";
};
function render() {
  const open = unlocked();
  $("mg-nokey").hidden = !open || !status || !!status.key;
  $("mg-ntop").hidden = $("mg-nokey").hidden;          // the turn-on screen's gear, top right as on every screen
  const ready = open && !!chat && !!chat.ready;
  $("mg-home").hidden = !ready || view !== "home";
  if (open && status && status.key && !ready) {
    $("mg-home").hidden = false; $("mg-loading").hidden = false; $("mg-rows").replaceChildren(); $("mg-req-line").hidden = true;
    $("mg-loading").textContent = loadBad ? "" : loadFails ? "Couldn't load your chats. Trying again…" : "Loading chats…";
    $("mg-loading").hidden = loadBad;
    renderStoreState();
    return;
  }
  $("mg-loading").hidden = true;
  $("mg-newv").hidden = !ready || view !== "new";
  updateBadge();
  if (!ready) return;
  const t = nodeText(), nl = $("mg-node");
  nl.hidden = !t;
  if (t) {                    // only when the messaging node isn't fine; on the phone, a way to look at it
    const fix = bridge() ? el("button", { type: "button", textContent: "Open node" }) : null;
    if (fix) fix.addEventListener("click", openNode);
    nl.replaceChildren(el("span", { textContent: t }), fix);
  }
  renderStoreState();
  // a backup made before Messages was turned on has no messaging address or chats in it
  const bk = status.backup || {};
  $("mg-bk").hidden = !(bk.last && (bk.messaging === false || (bk.messaging == null && bk.key_created && bk.last < bk.key_created)));
  renderBackupCopy();
  if (chat.storeUnreadable) { $("mg-rows").replaceChildren(); $("mg-hint").hidden = true; $("mg-req-line").hidden = true; $("mg-lost").hidden = true; return; }
  renderHint(); renderReqLine(); renderLost(); if (view === "home") renderList();
  if (mgsHere() && mgsSub === "req") renderReqs(false);
  if (mgsHere() && mgsSub === "blocked") renderBlocked();
}
$("mg-bk").addEventListener("click", () => openSettings("s-bk", "bk-pw1"));
// with Messages on, the backup and restore texts say what else is in the file
const rsMsg = el("p", { className: "msg warn", id: "rs-msg", hidden: true, textContent:
  "Restoring also replaces this phone's messaging address, profiles and notes with the ones in the file. If your LNS name points at this phone's messaging address now, messages to it stop arriving here." });
if ($("rs-warn")) $("rs-warn").after(rsMsg);
const BK_WHAT = $("bk-what") ? $("bk-what").textContent : "", BK_WHO = $("bk-who") ? $("bk-who").textContent : "";
function renderBackupCopy() {
  const on = !!(status && status.key);
  if ($("bk-what")) $("bk-what").textContent = on ? "Saves this wallet, your messaging address and your chats as an encrypted file. The file is locked with a backup password you choose here, not your PIN. Use a long one you won't forget." : BK_WHAT;
  if ($("bk-who")) $("bk-who").textContent = on ? "Anyone with the file and its password controls this wallet, can read your chats and can send messages as you." : BK_WHO;
  rsMsg.hidden = !on;
}
/** Once, while no LNS name is linked: a small hint that can be closed for good. */
function renderHint() {
  const h = $("mg-hint"), ui = chat.store.ui || {};
  h.hidden = !!me.name || !!ui.nameHint || view !== "home";
  if (h.hidden) return;
  const go = el("button", { type: "button", className: "lnk", textContent: "Messages settings" });
  go.addEventListener("click", () => { openMsgSettings(); mgsOpen("name"); });
  const x = el("button", { type: "button", className: "x", ariaLabel: "Close the hint" }, svg(P.close, 18));
  x.addEventListener("click", async () => { h.hidden = true; try { await chat.mutate(st => { st.ui = Object.assign({}, st.ui, { nameHint: true }); }); } catch (e) {} });
  h.replaceChildren(el("p", {}, "People can write to you at your messaging address. To be found by your LNS name, link it in ", go, "."), x);
}
function updateBadge() {
  const n = chat && chat.ready && unlocked() ? chat.unreadTotal() : 0;     // nothing before the inbox is sorted
  badge.hidden = !n; badge.textContent = n > 99 ? "99+" : String(n);
  navMsg.setAttribute("aria-label", n ? `Messages, ${n} unread` : "Messages");
}
$("mg-me").addEventListener("click", () => openSettings());      // the app's main Settings, as the gear everywhere
$("mg-me0").addEventListener("click", () => openSettings());     // (the same, on the turn-on screen)
$("go-msg-set").addEventListener("click", openMsgSettings);
const cardOf = pid => { const c = chat && !isAddressId(pid) && chat.chainOf(pid); return c ? { avatar: c.avatar, color: c.color } : {}; };
/** A conversation's icon; a grey "?" for messages that didn't come from the name they claim. */
const convoIcon = (c, size) => c.unverified ? icon("", { key: "", size, letters: "?", color: "#6d6960" })
  : c.kind === "direct" ? iconOf(chat.peer(c), size) : icon(c.title, { key: c.id, size });
/** A person's icon: generated from the name (or address) and the pinned key, or the name's own picture. */
const iconOf = (pid, size, key) => isAddressId(pid)
  ? icon("", { key: pid.slice(2), size, letters: ((chat.profile(pid) || {}).nickname || "#").slice(0, 1).toUpperCase() })
  : icon(pid, { key: key ?? (chat.pinned(pid) || ""), size, ...cardOf(pid) });

const dayKey = t => { const d = new Date(t); return d.getFullYear() + "-" + d.getMonth() + "-" + d.getDate(); };
function shortWhen(t) {
  const d = new Date(t), now = new Date();
  if (dayKey(t) === dayKey(now)) return d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  const y = new Date(now); y.setDate(now.getDate() - 1);
  if (dayKey(t) === dayKey(y)) return "Yesterday";
  if (now - d < 6 * 864e5) return d.toLocaleDateString([], { weekday: "short" });
  return d.toLocaleDateString([], { day: "numeric", month: "short", ...(d.getFullYear() !== now.getFullYear() ? { year: "numeric" } : {}) });
}
function preview(c) {
  const m = c.last;
  if (!m) return { text: "No messages yet", warn: false };
  const t = m.text.replace(/\s+/g, " ");
  if (m.dir === "out") {
    const st = sendState(m);
    return { text: (st.bad ? "Not sent: " : "You: ") + t, warn: st.bad };
  }
  const trust = chat.trust(m);
  if (c.convo.unverified) return { text: t, warn: true };         // the title already says it
  if (trust === "unverified") return { text: "Not verified: " + t, warn: true };
  if (c.convo.kind !== "direct") return { text: chat.label(m.sender) + ": " + t, warn: false };
  return { text: t, warn: false };
}
function renderList() {
  const list = chat.conversations();
  const box = $("mg-rows");
  if (!list.length) {
    const go = el("button", { type: "button", className: "primary", textContent: "Start a chat" });
    go.addEventListener("click", openNew);
    box.replaceChildren(el("div", { className: "empty" }, el("div", { className: "art" }, svg(P.chat, 36)),
      el("h3", { textContent: "No chats yet" }),
      el("p", { textContent: "Write to anyone by LNS name or messaging address. When someone writes to " + (me.name || "you") + ", the chat shows up here." }), go));
    return;
  }
  box.replaceChildren(...list.map(c => {
    const pv = preview(c), id = c.convo.id;
    const time = el("span", { className: "ct" + (c.unread && !c.muted ? " new" : "") }, c.muted ? svg(P.mute, 14) : null, c.last ? shortWhen(c.last.ts) : "");
    const count = c.unread ? el("span", { className: "badge" + (c.muted ? " quiet" : ""), textContent: c.unread > 99 ? "99+" : String(c.unread) }) : null;
    const row = el("button", { type: "button", className: "crow" },
      convoIcon(c.convo, 48),
      el("span", { className: "cb" },
        el("span", { className: "cl" }, el("span", { className: "cn", textContent: c.title }), time),
        el("span", { className: "cl" }, el("span", { className: "cp" + (pv.warn ? " warn" : ""), textContent: c.blocked ? "Blocked" : pv.text }), count)));
    row.setAttribute("aria-label", `${c.title}${c.unread ? `, ${c.unread} unread` : ""}`);
    row.addEventListener("click", () => openConvo(id));
    return row;
  }));
  // chats whose names haven't been read from the chain yet: read them, for pictures and key checks
  const again = () => { if (view === "home" && !cv.id) render(); };
  for (const c of list) for (const m of c.convo.members) if (m.name && !chat.chainOf(m.name)) chat.lookup(m.name, false, true).then(again).catch(() => {});
  // a "Not verified" row may only be one the name service couldn't be asked about yet
  for (const c of list) if (c.convo.unverified && !isAddressId(c.convo.claimed) && !chat.chainOf(c.convo.claimed)) chat.lookup(c.convo.claimed, false, true).then(() => chat.sync()).then(again).catch(() => {});
}

// ---- new chat ------------------------------------------------------------------------------------------
function openNew() {
  view = "new"; render(); $("mg-found").replaceChildren(); $("mg-to").value = ""; $("mg-to").focus();
  pushOv("new", () => { view = "home"; $("mg-newv").hidden = true; render(); });
}
$("mg-new").addEventListener("click", openNew);
// Scan (inside the Android app): a messaging address fills the box and is looked up, as if typed; never sends.
// A wallet address, or anything else, only gets a message.
const findNow = text => { $("mg-to").value = text; $("mg-find").requestSubmit(); };
const scanSay = text => { findSeq++; $("mg-found").replaceChildren(el("p", { className: "msg bad", textContent: text })); };   // a lookup still running doesn't overwrite it
$("mg-scan").hidden = !SCAN;
$("mg-scan").addEventListener("click", () => {
  const started = startScan({
    purpose: "messaging",
    ok: text => {
      const p = parseScan(text);
      if (p.error) return scanSay(p.error);
      if (p.kind === "wallet") return scanSay("That's a wallet address, for coins, not a messaging address. To pay them, use Send in the wallet. To write to them, ask for their messaging address or LNS name.");
      if (p.kind !== "msg") return scanSay("That's a LEZ account, not a messaging address. To send LEZ to it, use the Wallet.");
      findNow("msg:" + p.value);
    },
    fail: scanSay });
  if (!started) scanSay("The scanner didn't open. Type or paste the address instead.");
});
window.logosOpenNewChat = async text => { setTab("msg"); await refresh(); if (chat && chat.ready) { openNew(); findNow(text); } };
let findSeq = 0;                      // only the latest lookup may fill the result
$("mg-find").addEventListener("submit", async e => {
  e.preventDefault();
  const seq = ++findSeq;
  const lib = await namesLib(), real = $("mg-found");
  const box = { replaceChildren: (...k) => { if (seq === findSeq) real.replaceChildren(...k); }, append: (...k) => { if (seq === findSeq) real.append(...k); } };
  const say = (cls, text) => box.replaceChildren(el("p", { className: "msg " + cls, textContent: text }));
  const typed = $("mg-to").value;
  // a messaging address (not a wallet address)
  const walletKeys = (typeof accts !== "undefined" ? accts : []).map(x => x.key);
  const addr = parseAddress(typed, walletKeys);
  if (addr && addr.wallet) return say("bad", "That looks like a wallet address, not a messaging address. Ask them for their messaging address or LNS name.");
  if (addr && addr.bad) return say("bad", "That isn't a valid messaging address. Ask them to copy it again from their Messages settings.");
  if (addr) {
    if (addr.address === me.public) return say("bad", "That's your own messaging address.");
    const named = chat.nameForKey(addr.address);     // a contact's saved address: their chat, never a second one
    if (named) {
      const go = el("button", { type: "button", className: "primary", textContent: "Open chat with " + chat.label(named) });
      go.addEventListener("click", async () => {
        go.disabled = true; go.textContent = "Opening…";
        try { openConvo(await chat.startAddress(addr.address), true); }
        catch (err) { go.disabled = false; go.textContent = "Open chat with " + chat.label(named); box.append(el("p", { className: "msg bad", textContent: err.message })); }
      });
      return box.replaceChildren(el("div", { className: "found" }, iconOf(named, 64, addr.address),
        el("div", {}, el("b", { textContent: chat.label(named) }), el("small", { textContent: named }))),
        el("p", { className: "msg ok", textContent: "That's the messaging address saved for " + named + ". Your chat with them is the same chat." }), go);
    }
    const pid = "k:" + addr.address, open = chat.convo(chat.thread(pid));
    const lines = [el("div", { className: "found" }, iconOf(pid, 64),
      el("div", {}, el("b", { textContent: (chat.profile(pid) || {}).nickname || "Unnamed contact" }), el("small", { textContent: "No LNS name" })))];
    if (!addr.sure) lines.push(el("p", { className: "msg warn", textContent: "Check this is their messaging address, not a wallet address: both are 64 characters. A messaging address copied from Messages starts with msg:." }));
    const nick = el("input", { type: "text", id: "mg-nick", maxLength: 40, placeholder: "Unnamed contact", value: (chat.profile(pid) || {}).nickname || "" });
    if (!open) lines.push(el("label", { htmlFor: "mg-nick", textContent: "What should we call them?" }), nick);
    const go = el("button", { type: "button", className: "primary", textContent: open ? "Open chat" : "Start chat" });
    go.addEventListener("click", async () => {
      go.disabled = true;
      try {
        const id = await chat.startAddress(addr.address);
        if (!open && nick.value.trim()) await chat.setProfile(pid, { nickname: nick.value.trim() });
        openConvo(id, true);
      }
      catch (err) { go.disabled = false; box.append(el("p", { className: "msg bad", textContent: err.message })); }
    });
    lines.push(go);
    return box.replaceChildren(...lines);
  }
  // an LNS name
  const name = lib.normalizeName(typed);
  if (!name) return say("bad", "Type an LNS name, like alice, or paste a messaging address.");
  if (!lib.isValidName(name)) return say("bad", name + " isn't an LNS name (1 to 32 letters a-z, digits and inner hyphens) or a messaging address.");
  $("mg-look").disabled = true; say("", "Looking up " + name + "… this takes a few seconds.");
  let c;
  try { c = await chat.lookup(name, true); }
  catch (err) { return say("bad", "Couldn't reach the name service. Try again."); }
  finally { $("mg-look").disabled = false; }
  if (!c.registered) return say("bad", name + " isn't a registered name.");
  const lines = [];
  let state;
  if (!c.key) state = name + " hasn't turned on messages.";
  else if (name === me.name) state = "This is you: a chat with yourself, for notes.";
  else state = c.display ? c.display + " · messages on" : "Messages on";
  lines.push(el("div", { className: "found" }, iconOf(name, 64, c.key || ""), el("div", {}, el("b", { textContent: name }), el("small", { textContent: state }))));
  if (c.lapsed) lines.push(el("p", { className: "msg warn", textContent: name + "'s registration has lapsed; it may change hands." }));
  if (chat.keyState(name).changed) lines.push(el("p", { className: "msg warn", textContent: name + "'s messaging address changed since you last talked. The chat will ask you to accept it." }));
  if (!c.key) lines.push(el("p", { className: "note", textContent: name + " can't get messages by name yet. Ask " + name + " for their messaging address." }));
  const merge = c.key && chat.addressChatFor(c.key);
  if (merge) {
    const mg = el("button", { type: "button", className: "primary", textContent: "Merge into " + name });
    mg.addEventListener("click", async () => {
      mg.disabled = true;
      try { openConvo(await chat.mergeAddress(c.key, name), true); }
      catch (err) { mg.disabled = false; box.append(el("p", { className: "msg bad", textContent: err.message })); }
    });
    lines.push(el("p", { className: "msg ok", textContent: "You already chat with " + chat.label(merge) + ", and that is " + name + "'s messaging address. Merge that chat into " + name + "?" }), mg);
  } else if (c.key) {
    const go = el("button", { type: "button", className: "primary", textContent: chat.convo(convoIdOf(name)) ? "Open chat" : "Start chat" });
    go.addEventListener("click", async () => {
      go.disabled = true;
      try { openConvo(await chat.startDirect(name), true); }
      catch (err) { go.disabled = false; box.append(el("p", { className: "msg bad", textContent: err.message })); }
    });
    lines.push(go);
  }
  box.replaceChildren(...lines);
});

// ---- your messaging: name and setup ---------------------------------------------------------------------
// ---- the name this phone holds itself (Settings > Your name, /lns/lns.js), when there: no typing, no command ----
// The one action is Your name's own "Point it at my messages" (window.LNS.pointMsg); whether it is pointed here is
// read from the name service, as for any name. Once it is, it becomes the name messages are sent under. A name
// held elsewhere keeps the manual way, folded.
let own = null;            // { name, running } of the phone's own name; null without Your name
async function ownCheck(fresh) {
  const box = $("mg-own"), m = $("mg-own-m"), go = $("mg-own-go");
  const ln = window.LNS && window.LNS.own ? await window.LNS.own() : null;
  $("mg-else").firstElementChild.hidden = !ln;                    // a fold only beside the phone's own name
  if (!ln) { own = null; box.hidden = true; $("mg-else").open = true; return; }
  if (own === null) $("mg-else").open = false;    // folded when first shown beside the phone's own name
  own = { name: ln.name || "", running: ln.running }; box.hidden = false; m.className = "msg"; go.hidden = true;
  if (!me || !chat) return;
  if (!own.name) { m.textContent = "No LNS name yet."; go.textContent = "Get a name"; go.hidden = false; go.onclick = () => openSettings("s-lns", "lns-in"); return; }
  if (own.running) { m.textContent = "Pointing " + own.name + " at this phone…"; return; }
  let c = null;
  try { c = await chat.lookup(own.name, fresh); } catch (e) {}
  if (!c) { m.className = "msg bad"; m.textContent = "Couldn't reach the name service."; return; }
  if (c.key === me.public) {
    m.className = "msg ok"; m.textContent = own.name + " · messages come to this phone";
    if (me.name !== own.name) {                   // the name service says so: messages go out under it
      const r = await api("/api/messages/name", { name: own.name });
      if (!locked401(r) && r.ok) { me.name = own.name; $("mg-name").value = own.name; msgRows(); }
    }
    return;
  }
  m.textContent = own.name + " isn't used for messages yet.";
  go.textContent = "Use " + own.name + " for messages"; go.hidden = false;
  go.onclick = async () => { go.disabled = true; const ok = await window.LNS.pointMsg(); go.disabled = false; if (ok) ownFollow(); };
}
async function ownFollow() {          // until the change has finished, then the name service again
  await ownCheck(false);
  if (own && own.running) setTimeout(ownFollow, 4000); else ownCheck(true);
}
/** Whether `name` points its msg entry at this phone, per the name service (Your name shows the same). */
/** Whether `name` points its msg entry at this phone, per the name service (Your name shows the same). Since 0.9.47 also
 *  that it publishes this phone's post-quantum key (msg.pq.1..4): "no-pq" when it points here without it, so Your
 *  name offers the point again, which adds the key in the same one change. */
window.msgPointsHere = async name => {
  if (!chat || !me || !name) return null;
  try {
    const c = await chat.lookup(name, false);
    if (c.key !== me.public) return false;
    if (!chat.pq) return true;
    const mine = chat.pq.ek, theirs = c.pqEk;
    return !!theirs && theirs.length === mine.length && theirs.every((b, i) => b === mine[i]) ? true : "no-pq";
  } catch (e) { return null; }
};
/** The four `msg.pq.1`..`msg.pq.4` text entries for this phone's messaging seed, or null when not available. */
window.msgPqEntries = async () => {
  if (chat && chat.pq) return pqEntries(chat.pq.ek);
  if (!unlocked()) return null;
  try {
    const st = status && status.key ? { ok: true, data: status } : await api("/api/messages/status");
    if (!st.ok || !st.data || !st.data.key) return null;
    const k = await api("/api/messages/key");
    if (!k.ok || !k.data || !k.data.seed) return null;
    return pqEntries(mlkemKeysFromSeed(fromHex(k.data.seed)).ek);
  } catch (e) { return null; }
};
function openMe() {
  $("mg-name").value = me.name; $("mg-name-m").textContent = ""; $("mg-addr-m").textContent = "";
  const nm = me.name || "<yourname>";
  const pq = chat && chat.pq ? pqEntries(chat.pq.ek) : null;
  $("mg-cmd").textContent = pq
    ? `names profile ${nm} --set msg=${me.public} ` + PQ_TEXT_KEYS.map(k => `--set ${k}=${pq[k]}`).join(" ")
    : `names set-text ${nm} msg ${me.public}`;
  $("mg-addr").textContent = shareable(me.public); $("mg-addr").hidden = true; $("mg-addr-qr").hidden = true; $("mg-addr-qr").replaceChildren();
  $("mg-addr-show").textContent = "Show"; $("mg-addr-show").setAttribute("aria-expanded", "false");
  checkMine(false); ownCheck(false);
}
async function checkMine(fresh) {
  const m = $("mg-check-m"); m.className = "msg"; m.textContent = "";
  if (!me.name) { m.textContent = "No name yet."; $("mg-link").open = false; return; }
  m.textContent = "Checking " + me.name + "…";
  let c;
  try { c = await chat.lookup(me.name, fresh); } catch (e) { return void (m.className = "msg bad", m.textContent = "Couldn't reach the name service."); }
  if (!c.registered) return void (m.className = "msg bad", m.textContent = me.name + " isn't a registered name.");
  if (c.key === me.public) { m.className = "msg ok"; m.textContent = me.name + ", linked to this phone."; $("mg-link").open = false; return; }
  m.className = "msg warn";
  m.textContent = c.key ? me.name + " is linked to another phone or app. Until you link it here, people see your messages as from your messaging address."
                        : me.name + " isn't linked yet. Until it is, people see your messages as from your messaging address.";
}
$("mg-addr-show").addEventListener("click", () => {
  const show = $("mg-addr").hidden, qr = $("mg-addr-qr");
  $("mg-addr").hidden = !show; qr.hidden = !show;
  $("mg-addr-show").textContent = show ? "Hide" : "Show"; $("mg-addr-show").setAttribute("aria-expanded", String(show));
  qr.replaceChildren();
  if (show && me) { const text = shareable(me.public); qrSvg(text).then(q => { if (!qr.hidden && me && shareable(me.public) === text) qr.replaceChildren(q); }).catch(() => {}); }
});
$("mg-addr-copy").addEventListener("click", async () => {
  const m = $("mg-addr-m");
  try { await navigator.clipboard.writeText(shareable(me.public)); m.className = "msg ok"; m.textContent = "Copied. Send it to whoever should be able to write to you."; }
  catch (e) { $("mg-addr").hidden = false; m.className = "msg"; m.textContent = "Couldn't copy: select it above."; }
});
$("mg-name-save").addEventListener("click", async () => {
  const lib = await namesLib(), m = $("mg-name-m");
  const name = lib.normalizeName($("mg-name").value);
  m.className = "msg"; m.textContent = "";
  if (name && !lib.isValidName(name)) return void (m.className = "msg bad", m.textContent = "That isn't an LNS name.");
  const r = await api("/api/messages/name", { name });
  if (locked401(r)) return;
  if (!r.ok) return void (m.className = "msg bad", m.textContent = r.data.error || "Couldn't save it.");
  me.name = name; openMe();
  m.className = "msg"; m.textContent = "";
  checkMine(true);
});
$("mg-copy").addEventListener("click", async () => {
  try { await navigator.clipboard.writeText($("mg-cmd").textContent); $("mg-copy").textContent = "Copied"; }
  catch (e) { $("mg-copy").textContent = "Select it above"; }
  setTimeout(() => { $("mg-copy").textContent = "Copy command"; }, 2000);
});
$("mg-check").addEventListener("click", () => checkMine(true));
/** Makes this phone's messaging address. Gives "" when messages are on, else what went wrong. */
async function turnOn() {
  const id = newIdentity();
  const r = await api("/api/messages/key", { seed: toHex(id.seed), secret: toHex(id.secretKey), public: toHex(id.publicKey) });
  if (locked401(r)) return "";
  if (!r.ok) return r.data.error || "Couldn't turn messages on.";
  await refresh(); return "";
}
$("mg-on").addEventListener("click", async () => {
  const bad = await turnOn();
  if (bad) return void ($("mg-on-m").textContent = bad);
  if (status && status.key) home();
});

// ---- overlays: a conversation, a profile, a sheet; the phone's back button closes them --------------------
const stack = [];
function pushOv(name, close) { stack.push({ name, close }); history.pushState({ mg: name }, ""); }
/** Replaces the top overlay (New chat) with another (the chat it started), in the same history step. */
function swapOv(name, close) { const top = stack.pop(); if (top) top.close(); stack.push({ name, close }); history.replaceState({ mg: name }, ""); }
function popOv(fromHistory = false) {
  const top = stack.pop(); if (!top) return;
  top.close();
  if (!fromHistory) { ignorePop++; history.back(); }
}
let ignorePop = 0;
addEventListener("popstate", () => { if (ignorePop) { ignorePop--; return; } if (stack.length) popOv(true); });
function closeAll() { while (stack.length) popOv(); }
/** Closes the top `n` overlays in one history step (two back()s in a row may be taken as one). */
function popOvs(n) { let k = 0; while (k < n && stack.length) { stack.pop().close(); k++; } if (k) { ignorePop++; history.go(-k); } }

// ---- a conversation --------------------------------------------------------------------------------------
const cv = { id: null, node: null };
function openConvo(id, fromNew = false) {
  if (cv.id) popOv();
  cv.id = id;
  const back = el("button", { type: "button", className: "back", ariaLabel: "Back", title: "Back" }, svg(P.back));
  back.addEventListener("click", () => popOv());
  const who = el("button", { type: "button", className: "who" });
  who.addEventListener("click", () => { const c = chat.convo(cv.id); if (c && c.kind === "direct" && !c.unverified) openProfile(chat.peer(c)); });
  const ban = el("div", { className: "cv-ban", hidden: true });
  const inner = el("div", { className: "cv-in" });
  const scroll = el("div", { className: "cv-scroll" }, inner);
  const ta = el("textarea", { rows: 1, maxLength: MAX_TEXT, placeholder: "Message", ariaLabel: "Message" });
  ta.setAttribute("enterkeyhint", "send");
  const go = el("button", { type: "button", className: "go", ariaLabel: "Send", disabled: true }, svg(P.send, 22));
  const count = el("span", { className: "count", hidden: true });
  const cmp = el("form", { className: "cmp" }, el("div", { className: "wrap" }, ta, count, go));
  const note = el("div", { className: "cmp-note", hidden: true });
  // what the last press of Send came to, when there is something to say (sending slowly, sent to a saved address
  // because the name service couldn't be reached, not sent and why): one plain line right on the composer
  const line = el("p", { className: "cmp-line", role: "status", hidden: true });
  const box = el("div", { className: "ov", role: "dialog", ariaModal: "true" }, el("div", { className: "ov-top bar" }, back, who), ban, scroll, line, cmp, note);
  cv.node = { box, who, ban, inner, scroll, ta, go, cmp, note, line, count, blocker: null };
  const grow = () => { ta.style.height = "auto"; ta.style.height = Math.min(ta.scrollHeight + 3, 150) + "px";
    go.disabled = !ta.value.trim() || !!cv.node.blocker; const left = MAX_TEXT - ta.value.length;
    count.hidden = left > 200; count.textContent = String(left); };
  ta.addEventListener("input", grow);
  cmp.addEventListener("submit", e => { e.preventDefault(); sendNow(); });
  go.addEventListener("click", sendNow);
  ta.addEventListener("keydown", e => { if (e.key === "Enter" && !e.shiftKey && !matchMedia("(pointer:coarse)").matches) { e.preventDefault(); sendNow(); } });
  document.body.append(box);
  const closeCv = () => { box.remove(); cv.id = null; cv.node = null; if (tab === "msg") render(); };
  if (fromNew && stack.length && stack[stack.length - 1].name === "new") swapOv("cv", closeCv); else pushOv("cv", closeCv);
  renderConvo(true); checkSend(true);
  if (!matchMedia("(pointer:coarse)").matches) ta.focus();
}
/** The composer's one line: `cls` "" (plain) or "bad"; no text hides it. */
function cmpLine(n, text, cls = "") { if (!n || !n.line) return; n.line.className = "cmp-line" + (cls ? " " + cls : ""); n.line.textContent = text || ""; n.line.hidden = !text; }
const namesSaid = list => list.length < 2 ? list.join("") : list.slice(0, -1).join(", ") + " and " + list[list.length - 1];
async function sendNow() {
  const n = cv.node; if (!n) return;
  const text = n.ta.value;
  if (!text.trim() || n.blocker) return;
  n.go.disabled = true;
  cmpLine(n, "Sending…");                             // at once: reading names first can take a moment (5 s with no internet)
  try {
    const info = {};
    await chat.send(cv.id, text, info);
    n.ta.value = ""; n.ta.style.height = ""; n.count.hidden = true;
    const saved = (info.saved || []).map(x => chat.label(x)), classic = (info.classic || []).map(x => chat.label(x));
    cmpLine(n, !saved.length ? "" : "Couldn't reach the name service. Sent to " + namesSaid(saved) + "'s saved address"
      + (classic.length ? ", without the post-quantum layer this time." : "."));
    renderConvo(true);
  } catch (e) {
    if (e.status === 401) return lockedNow();
    cmpLine(n, "Not sent: " + (e.message || "the message wasn't sent."), "bad");
    if (e.code) checkSend(false);
  } finally { if (cv.node) cv.node.go.disabled = !cv.node.ta.value.trim() || !!cv.node.blocker; }
}
/** Whether this chat can send now: a banner or a note instead of the composer when it can't. */
async function checkSend(fresh, bg = false) {
  const id = cv.id; if (!id) return;
  const why = await chat.sendBlocker(id, fresh, bg).catch(() => ({ code: "offline", text: "Couldn't reach the name service." }));
  if (cv.id !== id || !cv.node) return;
  const n = cv.node; n.blocker = why && why.code !== "offline" ? why : null;
  n.ban.hidden = true; n.note.hidden = true; n.cmp.hidden = false;
  if (why && why.code === "changed") {
    const accept = el("button", { type: "button", textContent: "Accept the change" });
    const look = el("button", { type: "button", textContent: "View profile" });
    accept.addEventListener("click", async () => { accept.disabled = true; try { await chat.acceptKey(why.name); } catch (e) {} checkSend(true); renderConvo(); });
    look.addEventListener("click", () => openProfile(why.name));
    n.ban.replaceChildren(el("p", {}, el("b", { textContent: why.name + "'s messaging address changed." }),
      " That happens when they set up a new phone, or when someone else took over the name. Check with " + why.name + " another way if you can. Until you accept it, nothing is sent to the new address, and messages from it are marked."),
      el("div", { className: "row" }, look, accept));
    n.ban.hidden = false; n.cmp.hidden = true;
  } else if (why && why.code === "changed-checked") {
    // checked in person before: nothing goes to the new address until the codes are compared again, or the
    // user accepts it on purpose (and the contact is no longer checked)
    const cmpB = el("button", { type: "button", className: "primary", textContent: "Compare codes" });
    const anyway = el("button", { type: "button", textContent: "Accept without checking" });
    cmpB.addEventListener("click", () => openSafety(why.name));
    anyway.addEventListener("click", () => confirmSheet("Accept without checking?", why.name + " won't show as checked any more.", "Accept", true,
      async () => { try { await chat.acceptKey(why.name, { unchecked: true }); } catch (e) { if (e.status === 401) return lockedNow(); } checkSend(true); renderConvo(); }));
    n.ban.replaceChildren(el("p", {}, el("b", { textContent: why.name + "'s messaging address changed since you checked it." }), " Nothing is sent until you compare codes again."),
      el("div", { className: "row" }, cmpB, anyway));
    n.ban.hidden = false; n.cmp.hidden = true;
  } else if (why && why.code === "blocked-key") {     // block wins over a chat: say so, with the way back
    const un = el("button", { type: "button", textContent: "Unblock" });
    un.addEventListener("click", async () => { un.disabled = true; try { await chat.unblock({ kind: "key", key: why.key }); } catch (e) { if (e.status === 401) return lockedNow(); } checkSend(false); renderConvo(); });
    n.note.replaceChildren("You blocked this messaging address, so nothing is sent or shown.", un); n.note.hidden = false; n.cmp.hidden = true;
  } else if (why && why.code === "blocked") {
    const un = el("button", { type: "button", textContent: "Unblock" });
    un.addEventListener("click", async () => { await chat.setProfile(why.name, { blocked: false }); checkSend(false); renderConvo(); });
    n.note.replaceChildren(why.text, un); n.note.hidden = false; n.cmp.hidden = true;
  } else if (why && why.code !== "offline") {
    n.note.replaceChildren(why.code === "unverified" ? why.text : why.text + " Messages can't be sent to them now."); n.note.hidden = false; n.cmp.hidden = true;
  }
  n.go.disabled = !n.ta.value.trim() || !!n.blocker;
  renderWho();
}
function renderWho() {
  const c = chat.convo(cv.id), n = cv.node; if (!c || !n) return;
  const pid = c.kind === "direct" ? chat.peer(c) : null;
  const p = pid && chat.profile(pid), st = pid && chat.keyState(pid);
  let sub = c.members.length + " people", cls = "";
  if (c.unverified) { sub = "Not verified"; cls = "warn"; }
  else if (pid && isAddressId(pid)) sub = "No LNS name";
  else if (pid) {
    if (st.changed) { sub = chat.isChecked(pid) ? "Address changed since you checked it" : "Address changed"; cls = "warn"; }
    else if (st.chain === null) { sub = "Messages off"; cls = "warn"; }
    else sub = p && p.nickname ? pid : "";
  }
  n.who.replaceChildren(convoIcon(c, 40),
    el("span", { className: "t" }, el("b", { textContent: chat.title(c) }), el("small", { className: cls, textContent: sub })));
}
const STATES = { queued: "Waiting to send", sending: "Sending", propagated: "Sent", sent: "Sent", failed: "Not sent", cancelled: "Not sent: cancelled", unconfirmed: "Sent? Not confirmed" };
// "unconfirmed": the messaging node never answered for it (it restarted, as on a local mesh at each network change);
// it most likely went. Quiet (grey, "Send again"), never red: only a real error from the network is "Not sent".
// A later message from them in the chat counts as the answer (chat.sendStates).
function sendState(m) {
  const s = chat.sendStates(m);
  if (s.includes("cancelled")) return { text: "Not sent: cancelled", bad: true, cancelled: true };
  if (s.includes("failed")) return { text: "Not sent", bad: true };
  if (s.every(x => x === "sent" || x === "propagated")) return { done: true, label: "Sent", bad: false };
  if (s.every(x => x === "sent" || x === "propagated" || x === "unconfirmed")) return { unconfirmed: true, text: "Sent? Not confirmed", label: "Sent? Not confirmed", bad: false };
  return { wait: true, label: status && status.node.reachable === false ? "Sends when you're back online" : "Sending", bad: false };
}
function renderConvo(toBottom = false) {
  const n = cv.node; if (!n || !chat) return;
  const c = chat.convo(cv.id);
  if (!c) return popOv();
  renderWho();
  const near = toBottom || n.scroll.scrollHeight - n.scroll.scrollTop - n.scroll.clientHeight < 80;
  const list = chat.messages(cv.id);
  const kids = [];
  if (!list.length) {
    // (no safety-code prompt here: it is a quiet button in their profile, Jef 2026-12-09)
    const pid = c.kind === "direct" ? chat.peer(c) : null;
    kids.push(el("div", { className: "cv-empty" }, el("p", { style: "margin:0", textContent: "Say hello. Only " + (pid ? chat.label(pid) : "the people in this chat") + " can read this." })));
  }
  let lastDay = null, prev = null;
  list.forEach((m, i) => {
    const d = dayKey(m.ts);
    if (d !== lastDay) { kids.push(el("div", { className: "day", textContent: dayLabel(m.ts) })); lastDay = d; prev = null; }
    const next = list[i + 1];
    const cont = prev && prev.dir === m.dir && prev.sender === m.sender && m.ts - prev.ts < 300000;
    const endRun = !next || next.dir !== m.dir || next.sender !== m.sender || next.ts - m.ts >= 300000 || dayKey(next.ts) !== d;
    const trust = chat.trust(m);
    const bub = el("button", { type: "button", className: `bub ${m.dir}${cont ? " cont" : ""}${trust === "unverified" ? " unv" : ""}`, textContent: m.text });
    bub.addEventListener("click", () => details(m));
    kids.push(bub);
    if (m.dir === "in" && trust !== "ok" && trust !== "address") {
      const who = chat.label(m.sender);
      kids.push(el("div", { className: "meta in note-w" }, svg(P.warn, 16), el("span", { textContent:
        trust === "unverified" ? "Not verified: this didn't come from " + who + "'s messaging address" :
        trust === "old" ? "From " + who + "'s earlier messaging address" : "From " + who + "'s new messaging address, not accepted yet" })));
    }
    const st = m.dir === "out" ? sendState(m) : null;
    if (endRun || (st && !st.done)) {
      const meta = el("div", { className: "meta " + m.dir }, el("span", { textContent: new Date(m.ts).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }) }));
      if (st) {
        if (st.bad) meta.append(el("span", { className: "bad", textContent: st.text }));
        else if (st.unconfirmed) meta.append(el("span", { className: "unconf", textContent: st.text }));
        else { const ic = svg(st.done ? P.tick : P.clock, 15); ic.setAttribute("role", "img"); ic.setAttribute("aria-label", st.label); ic.title = st.label; meta.append(ic); }
        if (st.bad && !st.cancelled && m.sends.some(x => x.state === "failed" && x.resend)) {
          const r = el("button", { type: "button", textContent: "Retry" });
          r.addEventListener("click", async () => {
            r.disabled = true;
            try { await chat.retry(m.n); } catch (e) { if (e.status === 401) return lockedNow(); if (e.code) checkSend(true); sheetNote("Not sent", e.message || "The message wasn't sent."); }
            renderConvo();
          });
          meta.append(r);
        }
        else if (st.unconfirmed && m.sends.some(x => x.state === "unconfirmed" && x.resend)) {
          // the same sealed message again (the receiver keeps it once); "Sending…" at once, then its state
          const r = el("button", { type: "button", className: "again", textContent: "Send again" });
          r.addEventListener("click", async () => {
            r.disabled = true; r.textContent = "Sending…";
            try { await chat.retry(m.n); } catch (e) { if (e.status === 401) return lockedNow(); if (e.code) checkSend(true); cmpLine(cv.node, "Not sent: " + (e.message || "the message wasn't sent."), "bad"); }
            renderConvo();
          });
          meta.append(r);
        }
        else if (st.cancelled) meta.append(el("span", { textContent: "You blocked them, or their address changed since you checked it." }));
        else if (st.bad) meta.append(el("span", { textContent: "Restored from a backup; it can't be sent again." }));
      }
      kids.push(meta);
    }
    prev = m;
  });
  n.inner.replaceChildren(...kids);
  if (near) n.scroll.scrollTop = n.scroll.scrollHeight;
  const unread = list.some(m => m.dir === "in" && chat.unread.has(m.n));
  if (unread && document.visibilityState === "visible") chat.markRead(cv.id).then(updateBadge);
}
function dayLabel(t) {
  const now = new Date(), y = new Date(now); y.setDate(now.getDate() - 1);
  if (dayKey(t) === dayKey(now)) return "Today";
  if (dayKey(t) === dayKey(y)) return "Yesterday";
  const d = new Date(t);
  return d.toLocaleDateString([], { weekday: "long", day: "numeric", month: "long", ...(d.getFullYear() !== now.getFullYear() ? { year: "numeric" } : {}) });
}
const fullWhen = t => new Date(t).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });

// ---- a sheet from the bottom: message details, confirmations ------------------------------------------
function sheet(build) {
  const card = el("div", { className: "sheet", role: "dialog", ariaModal: "true" });
  const bg = el("div", { className: "sheet-bg" }, card);
  bg.addEventListener("click", e => { if (e.target === bg) popOv(); });
  build(card, () => popOv());
  document.body.append(bg);
  pushOv("sheet", () => bg.remove());
  const f = card.querySelector("button"); f && f.focus();
}
function sheetNote(title, text) {
  sheet((card, close) => { const ok = el("button", { type: "button", className: "primary", textContent: "OK" }); ok.addEventListener("click", close);
    card.append(el("h2", { textContent: title }), el("p", { className: "note", textContent: text }), ok); });
}
function confirmSheet(title, text, yes, danger, act) {
  sheet((card, close) => {
    const no = el("button", { type: "button", textContent: "Cancel" }), go = el("button", { type: "button", className: danger ? "danger" : "primary", textContent: yes });
    go.style.marginTop = "0"; no.addEventListener("click", close);
    go.addEventListener("click", async () => { go.disabled = true; close(); await act(); });
    card.append(el("h2", { textContent: title }), el("p", { className: "note", textContent: text }), el("div", { className: "row" }, no, go));
  });
}
function details(m) {
  sheet((card, close) => {
    const rows = [];
    const row = (k, v, cls) => rows.push(el("div", {}, el("dt", { textContent: k }), el("dd", { className: cls || "", textContent: v })));
    if (m.dir === "out") {
      row("Written", fullWhen(m.ts));
      m.to.forEach((t, i) => {
        const x = m.sends[i] || {};
        row("To " + chat.label(t.name || "k:" + t.key), (STATES[x.state] || x.state) + (x.error ? ": " + x.error : ""));
      });
    } else {
      const trust = chat.trust(m), who = chat.label(m.sender);
      row("From", who);
      row("Written", fullWhen(m.ts));
      row("Arrived", fullWhen(m.received) + (m.source === "history" ? " (caught up later)" : ""));
      if (trust !== "ok" && trust !== "address") row("Checked", trust === "old" ? "From " + who + "'s earlier address" : trust === "new-key" ? "From " + who + "'s new address, not accepted" : "Not verified");
    }
    const copy = el("button", { type: "button", textContent: "Copy text" });
    copy.addEventListener("click", async () => { try { await navigator.clipboard.writeText(m.text); copy.textContent = "Copied"; } catch (e) { copy.textContent = "Can't copy"; } });
    const del = el("button", { type: "button", className: "danger", textContent: "Delete" });
    del.style.marginTop = "0";
    del.addEventListener("click", async () => { close(); await chat.deleteMessage(m); renderConvo(); });
    let help = "Deleting removes it from this phone only.";
    if (m.dir === "out") {        // what the app knows, and nothing more: never that it was delivered or read
      const one = m.to.length === 1, who = one ? chat.label(m.to[0].name || "k:" + m.to[0].key) : "they", st = sendState(m);
      const reads = " This app can't tell when " + who + (one ? " reads" : " read") + " it.";
      help = (st.bad ? "Not sent."
        : st.unconfirmed ? "Sent, most likely, but the messaging network never confirmed it (its node restarted, or didn't answer). Send again if you're not sure: " + who + (one ? " gets" : " get") + " it once, not twice." + reads
        : st.done && m.sends.every(x => x.state === "sent") ? "Sent. The network holds it so " + who + (one ? " gets" : " get") + " it next time they're online." + reads
        : st.done ? "Sent: it reached the network." + reads
        : status && status.node.reachable === false ? "Not sent yet. It goes when you're back online." : "Sending.") + " " + help;
    }
    card.append(el("h2", { textContent: m.dir === "out" ? "Your message" : "Message from " + chat.label(m.sender) }),
      el("div", { className: "quote", textContent: m.text }), el("dl", {}, ...rows), el("p", { className: "note", textContent: help }),
      el("div", { className: "row" }, copy, del));
  });
}

// ---- a profile -----------------------------------------------------------------------------------------
const pv = { name: null, node: null };
function openProfile(name) {
  if (pv.name) popOv();
  pv.name = name;
  const back = el("button", { type: "button", className: "back", ariaLabel: "Back", title: "Back" }, svg(P.back));
  back.addEventListener("click", () => popOv());
  const inner = el("div", { className: "pv-in" });
  const box = el("div", { className: "ov", role: "dialog", ariaModal: "true", ariaLabel: "Profile" },
    el("div", { className: "ov-top bar" }, back, el("h2", { className: "bar-t", textContent: "Profile" })), el("div", { className: "pv-scroll" }, inner));
  pv.node = { box, inner };
  document.body.append(box);
  pushOv("pv", () => { box.remove(); pv.name = null; pv.node = null; });
  renderProfile();
  if (!isAddressId(name)) chat.lookup(name, true).then(() => { if (pv.name === name) renderProfile(); if (cv.id) { renderWho(); } }).catch(() => {});
}
function renderProfile() {
  const pid = pv.name, n = pv.node; if (!pid || !n) return;
  const addr = isAddressId(pid), label = chat.label(pid);
  const p = chat.profile(pid) || chat.newProfile(pid, null), c = chat.chainOf(pid), st = chat.keyState(pid);
  let state = ["", ""];
  if (addr) state = ["", "No LNS name"];
  else if (c) {
    if (!c.registered) state = ["bad", "Not a registered name"];
    else if (st.changed) state = ["warn", "Address changed"];
    else if (!c.key) state = ["warn", "Messages off"];
  }                               // all fine: nothing is said (problems only)
  const head = el("div", { className: "pv-head" }, iconOf(pid, 96),
    el("h3", { textContent: label }),
    !addr && p.nickname ? el("p", { textContent: pid }) : null,
    addr ? el("p", { className: "fp", textContent: shortFp(pid.slice(2)) }) : null,
    c && c.display && c.display !== pid ? el("p", { textContent: c.display }) : null,
    state[1] ? el("span", { className: "state " + state[0], textContent: state[1] }) : null);
  const parts = [head];
  if (st.changed && chat.isChecked(pid)) {
    const cmpB = el("button", { type: "button", className: "primary", textContent: "Compare codes", style: "width:100%;margin-top:14px" });
    cmpB.addEventListener("click", () => openSafety(pid));
    const anyway = el("button", { type: "button", textContent: "Accept without checking", style: "width:100%;margin-top:8px" });
    anyway.addEventListener("click", () => confirmSheet("Accept without checking?", pid + " won't show as checked any more.", "Accept", true,
      async () => { await chat.acceptKey(pid, { unchecked: true }).catch(() => {}); renderProfile(); if (cv.id) checkSend(true); }));
    parts.push(el("section", { className: "card" }, el("p", { className: "msg warn", style: "margin:0", textContent: pid + "'s messaging address changed since you checked it. Nothing is sent until you compare codes again." }), cmpB, anyway));
  } else if (st.changed) {
    const acc = el("button", { type: "button", textContent: "Accept the change", style: "width:100%;margin-top:14px" });
    acc.addEventListener("click", async () => { acc.disabled = true; await chat.acceptKey(pid).catch(() => {}); renderProfile(); if (cv.id) checkSend(true); });
    parts.push(el("section", { className: "card" }, el("p", { className: "msg warn", style: "margin:0", textContent: pid + "'s messaging address changed. That happens with a new phone, or when someone else took over the name. Check with them another way if you can." }), acc));
  }
  // the safety code: a small quiet button, always in view (not in the closed Details); it opens the code at once
  if (st.pinned) {
    const safetyB = el("button", { type: "button", className: "small", id: "pv-safety", textContent: "Compare safety code" });
    safetyB.addEventListener("click", () => openSafety(pid));
    parts.push(el("div", { className: "pv-safety" }, safetyB));
  }
  // nickname and note: on this phone only; made once per profile view, so a redraw never touches typing
  if (!n.mine) n.mine = profileNotes(pid, p);
  parts.push(n.mine);
  // mute, block
  const sw = (on, text, sub, act) => {
    const b = el("button", { type: "button", className: "sw", role: "switch", ariaLabel: text });
    b.setAttribute("aria-checked", String(on));
    b.addEventListener("click", act);
    const row = el("div", { className: "tg" }, el("span", {}, text, el("small", { textContent: sub })), b);
    row.addEventListener("click", e => { if (e.target !== b) b.click(); });            // the whole row toggles
    return row;
  };
  parts.push(el("section", { className: "card" },
    sw(p.muted, "Mute", "No unread count.", async () => { await chat.setProfile(pid, { muted: !p.muted }); renderProfile(); }),
    sw(p.blocked, "Block", "Their messages are hidden and you can't write to them.", () => {
      if (p.blocked) return chat.setProfile(pid, { blocked: false }).then(() => { renderProfile(); if (cv.id) { checkSend(false); renderConvo(); } });
      confirmSheet("Block " + label + "?", "Messages from " + label + " are hidden from now on, and you can't write to them until you unblock.", "Block", true,
        async () => { await chat.setProfile(pid, { blocked: true }); renderProfile(); if (cv.id) { checkSend(false); renderConvo(); } });
    })));
  // details: the messaging address, short unless asked for
  const full = el("code", { className: "cmd", hidden: true, textContent: shareable(st.pinned || "") });
  const reveal = el("button", { type: "button", className: "small", textContent: "Show full address" });
  reveal.addEventListener("click", () => { full.hidden = !full.hidden; reveal.textContent = full.hidden ? "Show full address" : "Hide"; });
  const pqOn = chat.isPostQuantum(convoIdOf(pid));
  const det = el("details", { className: "card", style: "padding:14px 16px" }, el("summary", { textContent: "Details" }),
    el("dl", { style: "margin-top:8px" },
      el("div", {}, el("dt", { textContent: "Messaging address" }), el("dd", { className: "fp", textContent: st.pinned ? shortFp(st.pinned) : "none yet" })),
      st.changed && st.chain !== st.pinned ? el("div", {}, el("dt", { textContent: "New messaging address" }), el("dd", { className: "fp", textContent: shortFp(st.chain) })) : null,
      st.changed && st.chain === st.pinned ? el("div", {}, el("dt", { textContent: "Post-quantum key" }), el("dd", { className: "fp", textContent: st.chainPq ? shortFp(st.chainPq) : "removed" })) : null,
      st.pinned ? el("div", {}, el("dt", { textContent: "Safety code" }), el("dd", { id: "pv-checked", textContent: chat.isChecked(pid) ? "Checked in person" : "Not checked" })) : null,
      pqOn ? el("div", {}, el("dt", { textContent: "Post-quantum" }), el("dd", { id: "pv-pq", textContent: "on" })) : null),
    st.pinned ? reveal : null, full,
    el("p", { className: "note", textContent: addr
      ? "Messages from this address prove they hold it; there's no name to check it against. Compare the short code with them if it matters."
      : "Kept from your first contact. If " + pid + "'s messaging address ever changes, the chat asks you to accept the change before anything is sent to it." }));
  parts.push(det);
  const delChat = el("button", { type: "button", className: "danger", textContent: "Delete chat" });
  delChat.addEventListener("click", () => confirmSheet("Delete the chat with " + label + "?", "Its messages are removed from this phone. The profile and note stay.", "Delete chat", true,
    async () => { await chat.deleteConversation(convoIdOf(pid), false); closeAll(); render(); }));
  const delAll = el("button", { type: "button", className: "danger", textContent: "Delete chat and profile" });
  delAll.addEventListener("click", () => confirmSheet("Delete " + label + "?", "The chat, the nickname and your note are removed from this phone.", "Delete", true,
    async () => { await chat.deleteConversation(convoIdOf(pid), true); closeAll(); render(); }));
  if (!chat.convo(convoIdOf(pid))) delChat.hidden = true;
  parts.push(delChat, delAll);
  n.inner.replaceChildren(...parts);
}
function profileNotes(name, p) {
  const nick = el("input", { type: "text", maxLength: 40, value: p.nickname || "", placeholder: isAddressId(name) ? "A name for this address" : name, id: "pv-nick" });
  nick.setAttribute("autocapitalize", "words");
  const note = el("textarea", { className: "note-f", maxLength: 4000, value: p.note || "", placeholder: "Anything you want to remember about " + chat.label(name) + ".", id: "pv-note" });
  const saved = el("p", { className: "saved", role: "status" });
  let timer = null;
  const save = async () => {
    clearTimeout(timer);
    const cur = chat.profile(name) || {};
    if (nick.value.trim() === (cur.nickname || "") && note.value === (cur.note || "")) return;
    try { await chat.setProfile(name, { nickname: nick.value.trim(), note: note.value }); saved.textContent = "Saved"; }
    catch (e) { saved.textContent = ""; if (e.status === 401) lockedNow(); }
    if (cv.id) renderWho();
  };
  nick.addEventListener("change", save); note.addEventListener("blur", save);
  note.addEventListener("input", () => { saved.textContent = ""; clearTimeout(timer); timer = setTimeout(save, 1200); });
  const mine = el("section", { className: "card" }, el("h2", { textContent: "Nickname and note" }),
    el("label", { htmlFor: "pv-nick", textContent: "Nickname", style: "margin-top:0" }), nick,
    el("label", { htmlFor: "pv-note", textContent: "Private note" }), note, saved,
    el("p", { className: "hint", textContent: "Only you see this. Never sent." }));
  return mine;
}

// ---- requests: people not in your chats -------------------------------------------------------------------
// Nothing from a request shows outside Requests: not in the list, not in the unread count. The home screen gets
// one neutral line (how many wait), and Requests shows who each is from, plainly: an LNS name only when the
// chain gives it this sender's address, otherwise "Unnamed contact" with what it says. A request's text shows
// only on its own page, as plain text.
const REQ_ICON = '<path d="M9 5l7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>';
/** A request's title and one line about it: [title, line, warn]. Never shows a claimed name as the name. */
function reqWho(g) {
  if (g.proof === "name") return g.lookalike ? [g.name, "LNS name · not " + g.lookalike + " from your chats", true] : [g.name, "LNS name", false];
  if (g.proof === "address") return ["Unnamed contact", "No LNS name · " + shortFp(g.key), false];
  if (g.proof === "claim") return ["Unnamed contact", "Says it's " + g.claimed + (g.chainRead ? ". Not proven." : ". Not checked yet."), true];
  return ["Unknown sender", "Can't tell who sent this.", true];
}
const reqIcon = (g, size) => g.proof === "name" ? icon(g.name, { key: g.key, size }) : icon("", { key: g.authentic ? g.key : "", size, letters: "?", color: "#6d6960" });
/** Messages the app couldn't keep (a flood filled the room for unsorted messages while the page was away). */
/** Shown once for a burst, dismissible, and not raised again sooner than a day after it was last shown. */
/**
 * Saved chats this page can't use: a store this messaging address can't open (the page is ready but writes
 * nothing), or a store file that can't be read at all (the page isn't ready). One plain card: what happened, and
 * the ways out (the last good copy when there is one, or start fresh with the old one kept aside).
 */
function renderStoreState() {
  const card = $("mg-store-warn"), other = !!(chat && chat.ready && chat.storeUnreadable), bad = !(chat && chat.ready) && loadBad;
  card.hidden = !other && !bad;
  $("mg-new").hidden = other || bad;
  if (card.hidden) return;
  const why = other ? "Your saved chats can't be opened with this phone's messaging address, so new messages can't be shown or saved."
    : "Your saved chats file can't be read, so Messages can't show anything.";
  if ($("mg-store-why").textContent !== why) $("mg-store-why").textContent = why;
  $("mg-store-prev").hidden = !bad || !loadPrev;
}
const storeRetry = () => { loadFails = 0; loadNext = 0; loadBad = false; loadPrev = false; };
$("mg-store-fresh").addEventListener("click", () => confirmSheet("Start fresh?", "Your saved chats are kept aside, not deleted. Restoring a backup can still bring them back.", "Start fresh", true, async () => {
  $("mg-store-m").textContent = "";
  try {
    if (chat && chat.ready) await chat.startFresh();
    else { const r = await api("/api/messages/store/fresh", { rev: null }); if (locked401(r)) return; if (!r.ok) throw new Error(r.data.error || "Couldn't start fresh."); storeRetry(); }
  } catch (e) { if (e.status === 401) return lockedNow(); $("mg-store-m").textContent = e.message; }
  await refresh();
}));
$("mg-store-prev").addEventListener("click", async () => {
  $("mg-store-m").textContent = "";
  const r = await api("/api/messages/store/use-prev", {});
  if (locked401(r)) return;
  if (!r.ok) { $("mg-store-m").textContent = r.data.error || "Couldn't put the last copy back."; return; }
  storeRetry(); await refresh();
});
function renderLost() {
  const box = $("mg-lost"), lost = status && status.lost, ui = chat.store.ui || {}, seen = ui.lostSeen || 0;
  const n = lost && lost.count > seen ? lost.count - seen : 0;
  const fresh = box.dataset.text || !ui.lostShownAt || Date.now() - ui.lostShownAt > 864e5;
  box.hidden = !n || view !== "home" || !fresh || !chat.storeOk;
  if (box.hidden) { box.replaceChildren(); delete box.dataset.text; return; }
  const when = lost.first && lost.last && shortWhen(Date.parse(lost.first)) !== shortWhen(Date.parse(lost.last))
    ? " (" + shortWhen(Date.parse(lost.first)) + " to " + shortWhen(Date.parse(lost.last)) + ")" : lost.last ? " (" + shortWhen(Date.parse(lost.last)) + ")" : "";
  const text = "Up to " + n + (n === 1 ? " message" : " messages") + " may have been lost while too many came in at once, most likely a stranger's" + when + ".";
  if (!box.dataset.text) chat.mutate(st => { st.ui = Object.assign({}, st.ui, { lostShownAt: Date.now() }); }, true).catch(() => {});
  if (box.dataset.text === text) return;
  box.dataset.text = text;
  const x = el("button", { type: "button", className: "x", ariaLabel: "Close" }, svg(P.close, 18));
  x.addEventListener("click", async () => { box.hidden = true; const c = lost.count; try { await chat.mutate(st => { st.ui = Object.assign({}, st.ui, { lostSeen: c }); }); } catch (e) {} });
  box.replaceChildren(el("p", { textContent: text }), x);
}
function renderReqLine() {
  const line = $("mg-req-line"), n = chat && chat.ready && view === "home" ? chat.requests().length : 0;
  line.hidden = !n;
  if (!n) { line.replaceChildren(); return; }
  const text = n === 1 ? "1 message request" : n + " message requests";
  if (line.textContent !== text) line.replaceChildren(el("span", { textContent: text }), svg(REQ_ICON, 18));
}
$("mg-req-line").addEventListener("click", () => { openMsgSettings(); mgsOpen("req"); });
$("mg-only-row").addEventListener("click", e => { if (e.target !== $("mg-only")) $("mg-only").click(); });
$("mg-only").addEventListener("click", () => {
  if (!chat) return;
  const on = !chat.onlyKnown(), n = chat.requests().length;
  const go = async () => { try { await chat.setOnlyKnown(on); } catch (e) { if (e.status === 401) return lockedNow(); } renderReqs(false); msgRows(); render(); };
  if (on && n) confirmSheet("Delete the " + (n === 1 ? "request" : n + " requests") + " waiting?", "From now on, messages from people you haven't written to are deleted unread.", "Turn on", true, go);
  else go();
});
let reqLook = 0;
/** Settings > Messages > Requests: the switch, what was deleted, and the list. `look`: read claimed names on chain. */
function renderReqs(look) {
  if (!chat || !chat.ready) return;
  $("mg-only").setAttribute("aria-checked", String(chat.onlyKnown()));
  const d = chat.dropped(), gone = d.blocked + d.only + d.caps + d.age;
  $("mg-req-dropped").hidden = !gone; $("mg-req-dropped").textContent = gone ? "Deleted unread so far: " + gone + "." : "";
  const list = chat.requests(), box = $("mg-req-rows");
  if (!list.length) box.replaceChildren(el("p", { className: "note", style: "margin:12px 0 0", textContent: chat.onlyKnown() ? "No requests: they're deleted unread." : "No requests." }));
  else box.replaceChildren(...list.map(g => {
    const [title, line, warn] = reqWho(g), n = g.list.length;
    const row = el("button", { type: "button", className: "rq-row" }, reqIcon(g, 40),
      el("span", { className: "t" }, el("b", { textContent: title }), el("small", { className: warn ? "warn" : "", textContent: line }),
        el("small", { textContent: (n === 1 ? "1 message · " : n + " messages · ") + shortWhen(g.at) })));
    row.setAttribute("aria-label", title + ". " + line);
    row.addEventListener("click", () => openRequest(g.id));
    return row;
  }));
  msgRows();
  // names they claim: read on the chain only now that Requests is open (a stranger can't make the phone work)
  if (look && list.some(g => g.proof === "claim" && !g.chainRead) && Date.now() - reqLook > 5000) {
    reqLook = Date.now();
    chat.checkRequests(10, () => mgsHere() && mgsSub === "req").then(any => { if (any && mgsHere() && mgsSub === "req") renderReqs(false); }).catch(() => {});
  }
}
/** One request: who it says it's from, its messages as plain text, and Accept, Delete, Block. */
function openRequest(id) {
  const g = chat && chat.requests().find(x => x.id === id);
  if (!g) return;
  chat.markOpened(id).catch(() => {});
  // a claimed name the chain gave another address for: read it again now (it may be theirs since)
  if (g.proof === "claim" && g.chainRead) chat.recheck(id).then(changedIt => { if (changedIt) { popOv(); renderReqs(false); } }).catch(() => {});
  const back = el("button", { type: "button", className: "back", ariaLabel: "Back", title: "Back" }, svg(P.back));
  back.addEventListener("click", () => popOv());
  const [title, line, warn] = reqWho(g);
  const head = el("div", { className: "pv-head" }, reqIcon(g, 72), el("h3", { textContent: title }), el("p", { className: warn ? "warn" : "", style: warn ? "color:var(--warn)" : "", textContent: line }));
  const msgs = el("div", { className: "cv-in", style: "min-height:0" }, ...g.list.flatMap(m => [
    el("div", { className: "bub in", style: "cursor:default", textContent: m.text }),
    el("div", { className: "meta in" }, el("span", { textContent: fullWhen(m.received) }))]));
  const say = el("p", { className: "msg bad", role: "alert" });
  const acts = el("div", { className: "rq-acts" });
  const done = () => { popOv(); renderReqs(false); render(); };
  const act = async (b, fn) => { b.disabled = true; say.textContent = ""; try { await fn(); } catch (e) { b.disabled = false; if (e.status === 401) return lockedNow(); say.textContent = e.message || "That didn't work."; } };
  if (g.proof === "name" || g.proof === "address") {
    const acc = el("button", { type: "button", className: "primary", textContent: "Accept" });
    acc.addEventListener("click", () => act(acc, async () => { const cid = await chat.acceptRequest(g.id); done(); say.textContent = ""; acceptedNote(cid); }));
    acts.append(acc);
  }
  const del = el("button", { type: "button", textContent: "Delete" });
  del.addEventListener("click", () => act(del, async () => { await chat.deleteRequest(g.id); done(); }));
  acts.append(del);
  if (g.authentic) {
    const blk = el("button", { type: "button", className: "danger", textContent: "Block" });
    blk.addEventListener("click", () => sheet((card, close) => {      // Block closes this sheet and the request together
      const no = el("button", { type: "button", textContent: "Cancel" }), yes = el("button", { type: "button", className: "danger", textContent: "Block" });
      yes.style.marginTop = "0"; no.addEventListener("click", close);
      yes.addEventListener("click", async () => {
        yes.disabled = true; popOvs(2);
        try { await chat.blockRequest(g.id); } catch (e) { if (e.status === 401) return lockedNow(); sheetNote("Not blocked", e.message || "That didn't work."); }
        renderReqs(false); render();
      });
      card.append(el("h2", { textContent: "Block " + (g.proof === "name" ? g.name : "this sender") + "?" }),
        el("p", { className: "note", textContent: "Their messages are deleted unread from now on. Unblock in Messages settings." }), el("div", { className: "row" }, no, yes));
    }));
    acts.append(blk);
  }
  const why = g.proof === "name" && g.lookalike ? "Not " + g.lookalike + " from your chats: another LNS name that looks like it." : g.proof === "claim" ? (g.chainRead ? g.claimed + "'s messaging address is a different one. Don't trust what it says." : "The name service hasn't answered yet, so this isn't checked.")
    : g.proof === "none" ? "This message doesn't prove where it came from."
    : "Accept to chat.";
  const inner = el("div", { className: "pv-in" }, head, el("p", { className: "note", textContent: why }), msgs, acts, say);
  const box = el("div", { className: "ov", role: "dialog", ariaModal: "true", ariaLabel: "Request" },
    el("div", { className: "ov-top bar" }, back, el("h2", { className: "bar-t", textContent: "Request" })), el("div", { className: "pv-scroll" }, inner));
  document.body.append(box);
  pushOv("rq", () => box.remove());
}
/** After Accept: one line on Requests saying where the chat is. */
function acceptedNote(cid) {
  const c = chat && chat.convo(cid);
  if (!c) return;
  const m = el("p", { className: "msg ok", role: "status", textContent: chat.title(c) + " is in your chats now." });
  $("mg-req-rows").prepend(m);
}
/** Settings > Messages > Blocked: everyone blocked, each with Unblock. */
function renderBlocked() {
  if (!chat || !chat.ready) return;
  const list = chat.blockedList(), box = $("mg-blk-rows");
  if (!list.length) return box.replaceChildren(el("p", { className: "note", style: "margin:12px 0 0", textContent: "Nobody is blocked." }));
  box.replaceChildren(...list.map(e => {
    const title = e.kind === "profile" ? chat.label(e.pid) : e.name || "Unnamed contact";
    const line = e.kind === "profile" ? (isAddressId(e.pid) ? "In your chats · no LNS name" : "In your chats")
      : e.claimed ? "Said it was " + e.claimed + " · " + shortFp(e.key) : (e.name ? "LNS name · " : "No LNS name · ") + shortFp(e.key);
    const un = el("button", { type: "button", className: "un", textContent: "Unblock" });
    un.setAttribute("aria-label", "Unblock " + title);
    un.addEventListener("click", async () => { un.disabled = true; try { await chat.unblock(e); } catch (err) { if (err.status === 401) return lockedNow(); } renderBlocked(); msgRows(); render(); });
    return el("div", { className: "rq-row" }, e.kind === "profile" ? iconOf(e.pid, 40) : icon(e.name || "", { key: e.key, size: 40, letters: e.name ? undefined : "?" }),
      el("span", { className: "t" }, el("b", { textContent: title }), el("small", { textContent: line })), un);
  }));
}

// ---- safety code: compare it, or scan theirs ------------------------------------------------------------
// "Checked in person" (in the profile's Details) only after the user compared the code or scanned their QR.
// Never a "verified" badge: this is the user's own check, nothing the app can know.
function openSafety(pid) {
  const back = el("button", { type: "button", className: "back", ariaLabel: "Back", title: "Back" }, svg(P.back));
  back.addEventListener("click", () => popOv());
  const inner = el("div", { className: "pv-in" });
  const box = el("div", { className: "ov", role: "dialog", ariaModal: "true", ariaLabel: "Safety code" },
    el("div", { className: "ov-top bar" }, back, el("h2", { className: "bar-t", textContent: "Safety code" })), el("div", { className: "pv-scroll" }, inner));
  document.body.append(box);
  pushOv("sf", () => box.remove());
  let qrOn = false;
  const draw = (sayText = "", sayCls = "") => {
    const sf = chat && chat.safetyFor(pid);
    if (!sf) return inner.replaceChildren(el("p", { className: "note", textContent: "There's no messaging address to compare yet." }));
    const who = chat.label(pid), checked = chat.isChecked(pid) && !sf.changed;
    const parts = [el("p", { className: "note", style: "margin-top:0", textContent: "Compare it with the code on " + who + "'s phone." })];
    if (sf.changed) parts.push(el("p", { className: "msg warn", textContent: who + "'s messaging address changed. This code is for the new one." }));
    parts.push(el("div", { className: "sfc", id: "sf-code", ariaLabel: "Safety code" }, ...safetyGroups(sf.code).map(x => el("span", { textContent: x }))));
    parts.push(el("p", { className: checked ? "msg ok" : "note", id: "sf-state", textContent: checked ? "Checked in person" : "Not checked" }));
    const acts = el("div", { className: "sf-acts" });
    if (!checked) {
      const match = el("button", { type: "button", className: "primary", id: "sf-match", textContent: "The codes match" });
      match.addEventListener("click", async () => { match.disabled = true; try { await chat.markChecked(pid, sf.key, "code"); draw("Checked.", "ok"); afterCheck(); } catch (e) { if (e.status === 401) return lockedNow(); draw(e.message, "bad"); } });
      acts.append(match);
    }
    if (typeof SCAN !== "undefined" && SCAN) {
      const scan = el("button", { type: "button", id: "sf-scan", textContent: "Scan their code" });
      scan.addEventListener("click", () => {
        const started = startScan({ purpose: "safety", ok: async text => {
          const got = readSafetyScan(text), cur = chat && chat.safetyFor(pid);
          if (!got || !cur) return draw("That isn't a safety code or a messaging address.", "bad");
          if ((got.code && got.code !== cur.code) || (got.key && got.key !== cur.key)) return draw(got.code ? "The codes don't match. Don't mark them as checked." : "That's not " + chat.label(pid) + "'s messaging address.", "bad");
          // their address QR checks one way only (theirs to you): it isn't a check of both, so it marks nothing
          if (got.key) return draw("That's their messaging address, and it matches. To check both ways, scan their safety code.", "ok");
          try { await chat.markChecked(pid, cur.key, "scan"); draw("They match. Checked.", "ok"); afterCheck(); } catch (e) { if (e.status === 401) return lockedNow(); draw(e.message, "bad"); }
        }, fail: m => draw(m, "bad") });
        if (!started) draw("The scanner didn't open.", "bad");
      });
      acts.append(scan);
    }
    const show = el("button", { type: "button", id: "sf-show", textContent: qrOn ? "Hide my code" : "Show my code" });
    show.setAttribute("aria-expanded", String(qrOn));
    show.addEventListener("click", () => { qrOn = !qrOn; draw(); });
    acts.append(show);
    if (checked) {
      const clear = el("button", { type: "button", id: "sf-clear", textContent: "Mark as not checked" });
      clear.addEventListener("click", async () => { clear.disabled = true; try { await chat.clearChecked(pid); } catch (e) { if (e.status === 401) return lockedNow(); } draw(); afterCheck(); });
      acts.append(clear);
    }
    parts.push(acts);
    const qr = el("div", { className: "qr-wrap", id: "sf-qr", hidden: !qrOn });
    parts.push(qr);
    if (qrOn) { const text = safetyQr(sf.code); qrSvg(text).then(q => { if (box.isConnected && !qr.hidden) { q.querySelector("svg").setAttribute("aria-label", "QR code of the safety code"); qr.replaceChildren(q); } }).catch(() => {}); }
    if (sayText) parts.push(el("p", { className: "msg " + sayCls, role: "status", textContent: sayText }));
    inner.replaceChildren(...parts);
  };
  const afterCheck = () => { if (pv.name) renderProfile(); if (cv.id) { checkSend(true); renderConvo(); } };
  draw();
}

// ---- the backup: message history goes along unless unticked --------------------------------------------
const hist = el("label", { style: "display:flex;gap:10px;align-items:flex-start;color:var(--ink);font-size:14px;margin-top:14px" },
  el("input", { type: "checkbox", id: "bk-hist", checked: true, style: "width:auto;min-height:0;margin-top:3px" }),
  el("span", {}, "Include message history ", el("span", { className: "hint", style: "display:block;margin:2px 0 0", textContent: "Up to 1 MB, newest first. Profiles and notes always go in. A large backup can't be restored by app versions before 0.9." })));
if ($("bk-pin")) $("bk-pin").previousElementSibling.before(hist);
const pageFetch2 = window.fetch;
window.fetch = (url, opt = {}) => {
  if (String(url) === "/api/wallet/backup" && opt.body && !$("bk-hist").checked) {
    try { opt = { ...opt, body: JSON.stringify({ ...JSON.parse(opt.body), history: false }) }; } catch (e) {}
  }
  const p = pageFetch2(url, opt);
  // a backup made while the saved chats file can't be read carries no chats: say so, never leave them out silently
  if (String(url) === "/api/wallet/backup" && opt.body) p.then(r => r.clone().json()).then(d => {
    if (d && d.chats_missing) sheetNote("This backup has no chats", "Your saved chats file can't be read, so this backup holds your wallet and messaging address but no chats.");
  }).catch(() => {});
  return p;
};

// ---- keep it current --------------------------------------------------------------------------------------
let tick = 0;
setInterval(() => {                 // every 4 s on the Messages screen, every 16 s on the wallet (for the badge)
  if (!unlocked() || document.visibilityState !== "visible") return;
  if (tab === "msg" || cv.id || remote.wants() || ++tick % 4 === 0) refresh().then(() => { if (cv.id && cv.node) checkSendLater(); });
}, 4000);
let lastCheck = 0;
function checkSendLater() { if (Date.now() - lastCheck > 60000) { lastCheck = Date.now(); checkSend(false, true); } }
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState !== "visible") return;
  if (cv.id) renderConvo();
  if (remote.wants()) refresh();                          // what the computer sent meanwhile, at once
});
refresh();
