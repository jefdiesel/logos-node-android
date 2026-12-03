// Collectibles' pure parts (app/net04/nft.js, NFT04CORE) without a browser: the LNS name card's size rule and line
// breaking, what it draws where (on a recording stand-in for the canvas), and the desktop wallet's words for NFTs.
//
//   node tests/nft04_test.mjs
import { readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const here = dirname(fileURLToPath(import.meta.url));
const ctx = { console };
ctx.globalThis = ctx;
vm.runInNewContext(readFileSync(join(here, "..", "app", "net04", "nft.js"), "utf8"), ctx);
const C = ctx.NFT04CORE;
let fails = 0;
const check = (name, ok, detail) => { console.log((ok ? "ok   " : "FAIL ") + name + (!ok && detail !== undefined ? " - " + JSON.stringify(detail).slice(0, 300) : "")); if (!ok) fails++; };

// ---- the size rule: 12 characters or fewer at 60 px, 13-32 at 36 px, at the 480 px reference size, scaled ----
const at = (n, w) => C.cardSize(n, w);
check("12 characters at 480 px: 60 px, line 63", at(12, 480).px === 60 && Math.abs(at(12, 480).line - 63) < 1e-9 && !at(12, 480).long);
check("1 character: 60 px too", at(1, 480).px === 60);
check("13 characters at 480 px: 36 px, line 41.4", at(13, 480).px === 36 && Math.abs(at(13, 480).line - 41.4) < 1e-9 && at(13, 480).long);
check("32 characters (the LNS maximum) at 480 px: 36 px", at(32, 480).px === 36);
check("scaled: 12 characters on a 328 px card (a 360 px phone) is 41 px", Math.abs(at(12, 328).px - 41) < 1e-9 && Math.abs(at(12, 328).scale - 328 / 480) < 1e-12);
check("scaled: 13 characters on a 328 px card is 24.6 px", Math.abs(at(13, 328).px - 24.6) < 1e-9);
check("scaled: 32 characters at 240 px is 18 px", at(32, 240).px === 18);
check("the break between the sizes is at 12/13 at every width", [200, 328, 358, 480, 960].every(w => Math.abs(at(12, w).px / at(13, w).px - 60 / 36) < 1e-12));

// ---- breaking: anywhere between two characters (word-break: break-all), never wider than the room ----
const mono = t => Array.from(t).length * 10;
check("a short name stays on one line", JSON.stringify(C.wrapName("alice", 400, mono)) === '["alice"]');
check("32 characters of 10 px in 160 px: two lines of 16", JSON.stringify(C.wrapName("averyveryverylongname-thirtytwo1", 160, mono)) === JSON.stringify(["averyveryverylon", "gname-thirtytwo1"]));
check("a line never goes past the room, and nothing is dropped", (() => { const n = "jefdiesel-studio"; const l = C.wrapName(n, 55, mono); return l.join("") === n && l.every(x => mono(x) <= 55); })());
check("a hyphen breaks like any other character", C.wrapName("ab-cd", 30, mono).join("|") === "ab-|cd");

// ---- what the card draws, on a stand-in canvas that records every call ----
function recorder(width) {
  const calls = [];
  const font = { px: 0, family: "" };
  const c = {
    calls, set font(v) { const m = /^([\d.]+)px "?([^",]+)"?/.exec(v); font.px = Number(m[1]); font.family = m[2]; calls.push(["font", v]); }, get font() { return ""; },
    fillStyle: "", strokeStyle: "", lineWidth: 1, textAlign: "", textBaseline: "",
    save() {}, restore() {}, clearRect() {}, beginPath() {}, moveTo() {}, arcTo() {}, closePath() {}, stroke() {}, translate() {}, scale() {},
    fill() { calls.push(["fill", this.fillStyle]); }, fillRect(x, y, w, h) { calls.push(["rect", this.fillStyle, x, y, w, h]); },
    fillText(t, x, y) { calls.push(["text", t, x, y, font.px, font.family, this.fillStyle, this.textAlign]); },
    measureText(t) { return { width: Array.from(t).length * font.px * 0.5, fontBoundingBoxAscent: font.px * 0.9, fontBoundingBoxDescent: font.px * 0.25 }; },
  };
  return c;
}
for (const [name, w] of [["jefdiesel", 480], ["jefdiesel", 328], ["averyveryverylongname-thirtytwo1", 328]]) {
  const r = recorder(w), out = C.drawCard(r, name, w), s = w / 480;
  const texts = r.calls.filter(c => c[0] === "text");
  const nameRows = texts.filter(t => t[5] === "Gloock" && t[1] !== "λ");
  const lam = texts.find(t => t[1] === "λ"), foot = texts.find(t => t[1] === "nameswallet.app");
  const rule = r.calls.find(c => c[0] === "rect" && c[1] === "#ffd328");
  const px = Array.from(name).length > 12 ? 36 : 60;
  check(`${name} at ${w} px: the name in Gloock at ${px * s} px, off-white, from the left margin`, nameRows.length >= 1 && nameRows.every(t => Math.abs(t[4] - px * s) < 1e-9 && t[6] === "#f5f5ef" && Math.abs(t[2] - 40 * s) < 1e-9), nameRows);
  check(`${name} at ${w} px: every character drawn once, in order`, nameRows.map(t => t[1]).join("") === name);
  check(`${name} at ${w} px: λ top right in yellow, 30 px scaled`, !!lam && lam[6] === "#ffd328" && Math.abs(lam[2] - (w - 40 * s)) < 1e-9 && lam[7] === "right" && Math.abs(lam[4] - 30 * s) < 1e-9 && lam[3] < 100 * s, lam);
  check(`${name} at ${w} px: the yellow rule, 2 px, 96 px from the bottom, margin to margin`, !!rule && Math.abs(rule[2] - 40 * s) < 1e-9 && Math.abs(rule[3] - (w - 98 * s)) < 1e-9 && Math.abs(rule[4] - 400 * s) < 1e-9 && Math.abs(rule[5] - 2 * s) < 1e-9, rule);
  check(`${name} at ${w} px: nameswallet.app bottom right in Fira Code 14 px, dimmed`, !!foot && foot[5] === "NW Fira Code" && Math.abs(foot[4] - 14 * s) < 1e-9 && foot[7] === "right" && foot[6] === "rgba(245,245,239,0.7)" && Math.abs(foot[2] - (w - 40 * s)) < 1e-9, foot);
  check(`${name} at ${w} px: forest green #152521 under it all`, r.calls.find(c => c[0] === "fill")[1] === "#152521");
  check(`${name} at ${w} px: the name sits below the λ and above the rule`, nameRows.every(t => t[3] > lam[3] && t[3] < w - 98 * s));
  if (px === 36) check(`${name} at ${w} px: a long name wraps onto lines 41.4 px (scaled) apart`, out.lines.length >= 2 && nameRows.length === out.lines.length && Math.abs((nameRows[1][3] - nameRows[0][3]) - 41.4 * s) < 1e-6, out.lines);
}
check("the card carries no other words (no 'LNS NAME' label, no '1 of 1')", (() => { const r = recorder(480); C.drawCard(r, "alice", 480); return r.calls.filter(c => c[0] === "text").map(c => c[1]).join("|") === "λ|alice|nameswallet.app"; })());

// ---- the desktop wallet's words (basecamp/qml/nft.mjs) ----
check("a master with 3 print rights can print 2 more copies", C.tokenLine({ state: "master", print_balance: "3" }) === "Master · can print 2 more copies");
check("a master with 2: 1 more copy", C.tokenLine({ state: "master", print_balance: "2" }) === "Master · can print 1 more copy");
check("a master with 1: no prints left", C.tokenLine({ state: "master", print_balance: "1" }) === "Master · no prints left");
check("a copy is a Copy", C.tokenLine({ state: "copy" }) === "Copy");
check("a collection without a name: 'Unreadable collection <id>'", C.collectionTitle(null, "9iHYqfAbCdEfGhJkLmNoPqRsTuVwXyZ1i3Mv") === "Unreadable collection 9iHYqf…i3Mv");
check("a collection's metadata rows, a missing one 'none given'", JSON.stringify(C.metadataRows({ printable_supply: "3", standard: "Simple", uri: "", creators: "ada" }).map(r => r.value)) === '["3","Simple","none given","ada"]');
check("unreadable metadata says so", C.metadataRows(null)[0].value === "Can't be read: the wallet shows this NFT by its IDs only.");
check("held by 1 / 2 of your accounts", C.collectionLine({ title: "Harbour at dawn", count: 1 }) === "Harbour at dawn · held by 1 of your accounts" && C.collectionLine({ title: "X", count: 2 }) === "X · held by 2 of your accounts");
check("a collection's link is nft:<program>/<collection>", C.linkOf("P", "D") === "nft:P/D");
check("an account as a row shows it: Public CCVd76…pKnk", C.accountShown("CCVd76Tk3WvFb63Wbuu4exMeLRTbSuMWHqxuvysapKnk") === "Public CCVd76…pKnk");
// ---- the LNS record side against the names project's own resolver (app/names/names.js, vendored) ----
// tests/nft04_test.py checks lez04.py against the same constants: two implementations, one answer.
const N = await import(join(here, "..", "app", "names", "names.js"));
const ALICE = Uint8Array.from(Buffer.from("59e55bfca47501b434363785c0163c79637d69d3c7d0d01307a31c49dd193531", "hex"));  // `names address alice`
check("names.js: alice's record under 6Yxj… is 7zjvesfs… (as lez04.record_address and the names CLI say)",
  (await N.recordAddress("6Yxj5k8AiuBSuMAYVQFGrYKjJGUSSaWWgoB9D9XXN3gA", ALICE)) === "7zjvesfsRuXjx5b1a7bYjQvtFvGxNtH66cLgAPZ6m3MW");
check("names.js: the owner tag of alice for the phone's account is lez04.owner_tag's",
  (await N.ownerTag(ALICE, "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin")) === "b379ab75c5db642fee925cb72c6714f4c277027c96bbe5535c90642add9fb7f2");
// a version-6 record: the layout both read the same (from 7 on the names project's records (v8 on the official testnet)
// and our rc3 registry's deed records went separate ways; names.js reads the former, lez04.decode_record the latter)
const rec = N.decodeNameRecord(Uint8Array.from(Buffer.from("06" + "b379ab75c5db642fee925cb72c6714f4c277027c96bbe5535c90642add9fb7f2" + "15cd5b0700000000" + "06000000" + Buffer.from("sealed").toString("hex") + "00", "hex")));
check("names.js reads a record's version, owner tag, expiry and sealed bytes where lez04.decode_record does", rec.version === 6 && rec.ownerTag === "b379ab75c5db642fee925cb72c6714f4c277027c96bbe5535c90642add9fb7f2" && String(rec.expires) === "123456789" && Buffer.from(rec.sealed).toString() === "sealed", rec);

// ---- LNS v8 name card reader (tiered slot ids, NameRecord v8, tied lez_nft v3 token) ----
const u32le = v => { const b = Buffer.alloc(4); b.writeUInt32LE(v >>> 0, 0); return b; };
const u64le = v => { const b = Buffer.alloc(8); b.writeBigUInt64LE(BigInt(v), 0); return b; };
const u128le = v => { const b = Buffer.alloc(16); let x = BigInt(v); for (let i = 0; i < 16; i++) { b[i] = Number(x & 0xffn); x >>= 8n; } return b; };
function encodeV8Record({ ownerTagHex, expires = (1n << 64n) - 1n, sealed = Buffer.from("sealed"), claimed = false, priceTier = 0,
  generationHex = "11".repeat(32), subnameSale = null, nftTokenIdHex = "a5".repeat(32), nftShielded = false,
  listing = null, listingNonce = 0n, siteListed = null }) {
  const parts = [Buffer.of(8), Buffer.from(ownerTagHex, "hex"), u64le(expires), u32le(sealed.length), sealed,
    Buffer.of(claimed ? 1 : 0), Buffer.of(priceTier), Buffer.from(generationHex, "hex")];
  parts.push(subnameSale ? Buffer.concat([Buffer.of(1), u128le(subnameSale.price), Buffer.from(N.base58Decode(subnameSale.payout))]) : Buffer.of(0));
  parts.push(Buffer.from(nftTokenIdHex, "hex"), Buffer.of(nftShielded ? 1 : 0));
  if (listing) {
    parts.push(Buffer.of(1), u128le(listing.price), Buffer.from(N.base58Decode(listing.payTo)),
      listing.expiresAt == null ? Buffer.of(0) : Buffer.concat([Buffer.of(1), u64le(listing.expiresAt)]),
      u64le(listing.nonce), Buffer.of(listing.inMarket ? 1 : 0));
  } else parts.push(Buffer.of(0));
  parts.push(u64le(listingNonce));
  parts.push(siteListed == null ? Buffer.of(0) : Buffer.of(1, siteListed & 0xff, (siteListed >>> 8) & 0xff));
  return Uint8Array.from(Buffer.concat(parts));
}
function encodeV8Settings({ admin, treasury, nftProgram, premiumStart = 0n }) {
  const prices = Array.from({ length: 12 }, () => u128le(1_000_000n));
  return Uint8Array.from(Buffer.concat([Buffer.of(8), Buffer.from(N.base58Decode(admin)), Buffer.from(N.base58Decode(treasury)),
    ...prices, Buffer.of(0), u128le(0n), u128le(0n), Buffer.alloc(32), u64le(0n), Buffer.from(N.base58Decode(admin)),
    u128le(premiumStart), Buffer.from(N.base58Decode(nftProgram))]));
}

const V8_REG = "7UDc3BkLYFtZnzrztiui4zZidXAcGYg1LVGbk3xqTB3U";
const V8_NFT = "7vU4ESwYdZC7TjBV6gmyP9TfLZHYm9qRLce5JcfRx3po";
const OWN = "9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin";
const OTHER = "CCVd76Tk3WvFb63Wbuu4exMeLRTbSuMWHqxuvysapKnk";
const TOKEN_HEX = "a5".repeat(32);
const NOW_MS = 1_800_000_000_000;
const ALICE_TIER = N.priceTierForLen("alice".length);
const ALICE_SLOT = await N.tieredId(ALICE, ALICE_TIER);
const ALICE_V8_ADDR = await N.recordAddress(V8_REG, ALICE_SLOT);
const ALICE_V8_OWNER = await N.ownerTag(ALICE_SLOT, OWN);
const SETTINGS_ADDR = await N.settingsAddress(V8_REG);
check("v8: alice (5 chars) is tier 0 and its tiered slot differs from its bare id", ALICE_TIER === 0 && Buffer.from(ALICE_SLOT).toString("hex") !== Buffer.from(ALICE).toString("hex"));
check("v8: tiered record address differs from legacy bare-id address", ALICE_V8_ADDR !== (await N.recordAddress(V8_REG, ALICE)));

const v8Full = encodeV8Record({
  ownerTagHex: ALICE_V8_OWNER, expires: (1n << 64n) - 1n, claimed: true, priceTier: ALICE_TIER,
  subnameSale: { price: 500_000n, payout: OWN }, nftTokenIdHex: TOKEN_HEX, nftShielded: true,
  listing: { price: 9_000_000n, payTo: OWN, expiresAt: BigInt(NOW_MS + 86_400_000), nonce: 7n, inMarket: true },
  listingNonce: 7n, siteListed: 3,
});
const decV8 = N.decodeNameRecord(v8Full);
check("v8: decodeNameRecord decodes every v8 field (ownerTag, priceTier, nftTokenId, nftShielded, listing, siteListed)",
  decV8.version === 8 && decV8.ownerTag === ALICE_V8_OWNER && decV8.claimed === true && decV8.priceTier === 0
  && decV8.nftTokenId === TOKEN_HEX && decV8.nftShielded === true && decV8.listing && decV8.listing.price === 9_000_000n
  && decV8.listing.payTo === OWN && decV8.listing.inMarket === true && decV8.listingNonce === 7 && decV8.siteListed === 3, decV8);
const settingsRaw = encodeV8Settings({ admin: OWN, treasury: OTHER, nftProgram: V8_NFT, premiumStart: 1234n });
const decSettings = N.decodeSettings(settingsRaw);
check("v8: decodeSettings reads bound lez_nft v3 program id", decSettings.version === 8 && decSettings.nftProgram === V8_NFT && decSettings.premiumStart === 1234n, decSettings);

const states = new Map([[ALICE_V8_ADDR, encodeV8Record({ ownerTagHex: ALICE_V8_OWNER, nftTokenIdHex: TOKEN_HEX })], [SETTINGS_ADDR, settingsRaw]]);
const rpcCalls = [];
let rpcFail = false;
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, opt) => {
  const body = JSON.parse(opt.body);
  rpcCalls.push(body);
  if (rpcFail) return { ok: false, status: 502, async json() { return {}; } };
  const q = body.params[0];
  const bytes = q.program_account_id === V8_REG ? states.get(q.account_id) : null;
  const result = bytes ? { nonce: 0, data: { actor_states: { [V8_REG]: Array.from(bytes) } } } : null;
  return { ok: true, status: 200, async json() { return { jsonrpc: "2.0", id: body.id, result }; } };
};
try {
  const deriveCache = new Map();
  const settingsCache = new Map();
  const r1 = await C.readNameCard(N, "/api/names/rpc", V8_REG, "", "Alice.lez", [OTHER, OWN], { nowMs: NOW_MS, deriveCache, settingsCache });
  check("v8 readNameCard: active permanent v8 name resolves via names.js with Settings nftProgram",
    r1.status === "ok" && r1.name === "alice" && r1.holder === OWN && r1.definition === TOKEN_HEX && r1.token_id === TOKEN_HEX
    && r1.program === V8_NFT && r1.shielded === false && r1.version === 8, r1);
  check("v8 readNameCard: deriveName cached base id matches `names address alice`",
    deriveCache.has("alice") && Buffer.from(deriveCache.get("alice")).equals(Buffer.from(ALICE)));
  const before = rpcCalls.length;
  const r2 = await C.readNameCard(N, "/api/names/rpc", V8_REG, "", "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache });
  check("v8 readNameCard: cached settings avoids re-fetching registry Settings", r2.status === "ok" && rpcCalls.length - before === 1, rpcCalls.length - before);
  states.set(ALICE_V8_ADDR, v8Full);
  const rShield = await C.readNameCard(N, "/api/names/rpc", V8_REG, "", "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache });
  check("v8 readNameCard: shielded v8 name marks shielded=true", rShield.status === "ok" && rShield.shielded === true && rShield.definition === TOKEN_HEX, rShield);
  states.set(ALICE_V8_ADDR, encodeV8Record({ ownerTagHex: ALICE_V8_OWNER, expires: BigInt(NOW_MS - 1), nftTokenIdHex: TOKEN_HEX }));
  check("v8 readNameCard: lapsed v8 name reports lapsed", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "lapsed");
  states.set(ALICE_V8_ADDR, encodeV8Record({ ownerTagHex: ALICE_V8_OWNER, nftTokenIdHex: TOKEN_HEX }));
  check("v8 readNameCard: held by another account reports not_yours", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OTHER], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "not_yours");
  states.set(ALICE_V8_ADDR, encodeV8Record({ ownerTagHex: ALICE_V8_OWNER, nftTokenIdHex: "00".repeat(32) }));
  check("v8 readNameCard: all-zero nftTokenId reports no_nft", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "no_nft");
  states.set(ALICE_V8_ADDR, Uint8Array.of(8, 1, 2, 3));
  check("v8 readNameCard: truncated v8 record reports unreadable", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "unreadable");
  states.delete(ALICE_V8_ADDR);
  check("v8 readNameCard: empty tiered slot reports unregistered", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "unregistered");
  rpcFail = true;
  check("v8 readNameCard: RPC error reports unreachable", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "unreachable");
  rpcFail = false;
  check("v8 readNameCard: subname is refused (no tied NFT)", (await C.readNameCard(N, "/api/names/rpc", V8_REG, V8_NFT, "blog.alice", [OWN], { nowMs: NOW_MS, deriveCache, settingsCache })).status === "unreadable");
} finally {
  globalThis.fetch = realFetch;
}
check("mergeNameRow: v8 ok replaces server unregistered/no_id and keeps own",
  (() => { const m = C.mergeNameRow({ name: "alice", own: true, status: "unregistered" }, { name: "alice", status: "ok", holder: OWN, definition: TOKEN_HEX }); return m.status === "ok" && m.own === true; })());
check("mergeNameRow: empty v8 slot keeps legacy rc3 server ok/no_nft row",
  C.mergeNameRow({ name: "alice", own: false, status: "ok", holder: OWN, definition: "DEF" }, { name: "alice", status: "unregistered" }).status === "ok"
  && C.mergeNameRow({ name: "alice", own: false, status: "no_nft", holder: OWN, claim: true }, { name: "alice", status: "unregistered" }).claim === true);
console.log(fails ? fails + " FAILED" : "all checks passed");
process.exit(fails ? 1 : 0);
