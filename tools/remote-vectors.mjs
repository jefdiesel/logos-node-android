// Writes tests/remote_vectors.json (copied to logos-names basecamp-module/rust-lib/testdata/).
import { writeFileSync } from "node:fs";
import { x25519 } from "../app/noble-curves/ed25519.js";
import { toHex } from "../app/messages/msg-crypto.js";
import * as R from "../app/remote/remote-crypto.js";
const fill = n => new Uint8Array(32).fill(n), pub = s => x25519.getPublicKey(s);
const cs = fill(1), ps = fill(2), secret = fill(3), c = pub(cs), p = pub(ps), link = R.linkKey(secret, c, p), check = fill(4), exp = 1798070000;
const make = (name, to, fromSecret, psk, body, n) => {
  const eph = fill(n), nonce = new Uint8Array(24).fill(n + 1), text = JSON.stringify(body);
  return { name, to: toHex(to), from_secret: toHex(fromSecret), psk: toHex(psk), eph_secret: toHex(eph), nonce: toHex(nonce), body: text, frame: toHex(R.sealFrame({ to, fromSecret, psk, body: text, eph, nonce })) };
};
const id = "00112233445566778899aabbccddeeff", iat = 1798069000000;
const frames = [
  make("pair.request", c, ps, secret, { v: 1, t: "pair.request", id, iat, exp: iat + 600000, name: "Pixel 8" }, 10),
  make("pair.check", p, cs, link, { v: 1, t: "pair.check", re: id, nonce: toHex(check) }, 50),
  make("req send", c, ps, link, { v: 1, t: "req", id, iat, exp: iat + 600000, op: "send", args: { to: "alice", amount: "1000", asset: "LEZ" } }, 20),
  make("res unicode", p, cs, link, { v: 1, t: "res", re: id, ok: false, state: "failed", error: "Refusé ✋" }, 30),
  make("2048 class", p, cs, link, { v: 1, t: "res", re: id, ok: true, value: "x".repeat(900) }, 40),
];
const bad = [];
const f0 = frames.find(f => f.name === "req send").frame;
for (const [name, at] of [["version", 0], ["ephemeral", 5], ["nonce", 40], ["ciphertext", 100], ["tag", f0.length / 2 - 1]]) {
  const h = f0.slice(0, at * 2) + ((parseInt(f0.slice(at * 2, at * 2 + 2), 16) ^ 1).toString(16).padStart(2, "0")) + f0.slice(at * 2 + 2);
  bad.push({ name: "flipped " + name, psk: toHex(link), frame: h });
}
bad.push({ name: "wrong psk", psk: toHex(secret), frame: f0 }, { name: "truncated", psk: toHex(link), frame: f0.slice(0, -2) });
writeFileSync(new URL("../tests/remote_vectors.json", import.meta.url), JSON.stringify({ computer_secret: toHex(cs), computer: toHex(c), phone_secret: toHex(ps), phone: toHex(p), secret: toHex(secret), exp, qr: R.encodeOffer({ computer: c, secret, exp }), link: toHex(link), check_nonce: toHex(check), code: R.pairCode(secret, c, p, check), frames, bad }, null, 1) + "\n");
