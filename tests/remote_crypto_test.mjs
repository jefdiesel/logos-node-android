import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fromHex, toHex, openMessage, publicKeyOf } from "../app/messages/msg-crypto.js";
import * as R from "../app/remote/remote-crypto.js";
const v = JSON.parse(readFileSync(new URL("./remote_vectors.json", import.meta.url)));
const h = fromHex, secrets = { [v.computer]: h(v.computer_secret), [v.phone]: h(v.phone_secret) };
const o = R.decodeOffer(v.qr);
assert.equal(toHex(o.computer), v.computer); assert.equal(toHex(o.secret), v.secret); assert.equal(o.exp, v.exp);
assert.equal(toHex(R.linkKey(o.secret, o.computer, h(v.phone))), v.link);
assert.equal(R.pairCode(o.secret, o.computer, h(v.phone), h(v.check_nonce)), v.code);
assert.equal(R.pairCode(...[0x11, 0x22, 0x33, 0x44].map(n => new Uint8Array(32).fill(n))), "192325");      // the check value of REMOTE-V1.md
assert.throws(() => R.pairCode(o.secret, o.computer, h(v.phone)));      // never from the QR alone
for (const f of v.frames) {
  const made = R.sealFrame({ to: h(f.to), fromSecret: h(f.from_secret), psk: h(f.psk), body: f.body, eph: h(f.eph_secret), nonce: h(f.nonce) });
  assert.equal(toHex(made), f.frame, f.name);
  const got = R.openFrame({ secret: secrets[f.to], psk: h(f.psk), frame: made });
  assert.deepEqual(got.body, JSON.parse(f.body), f.name);
  assert.equal(toHex(got.from), toHex(publicKeyOf(h(f.from_secret))), f.name);
  let old = null; try { old = openMessage(secrets[f.to], made); } catch { /* refused */ }
  assert.equal(old, null, "Names Messages must not read a frame");
}
for (const b of v.bad) assert.equal(R.openFrame({ secret: secrets[v.computer], psk: h(b.psk), frame: h(b.frame) }), null, b.name);
for (const q of ["", "names-pair:1:", "names-pair:2:" + v.qr.slice(13), v.qr + "A", v.qr.slice(0, -4), "msg:" + v.computer]) assert.equal(R.decodeOffer(q), null, q);
assert.throws(() => R.sealFrame({ to: h(v.phone), fromSecret: h(v.computer_secret), psk: h(v.link), body: { x: "y".repeat(9000) } }));
console.log("remote crypto: ok");
