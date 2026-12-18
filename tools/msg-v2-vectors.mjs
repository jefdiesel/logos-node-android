#!/usr/bin/env node
// Generates deterministic Names Messages v2 (hybrid X25519 + ML-KEM-768) test vectors
// into tests/msg_v2_vectors.json, offline with no network. Both this JS implementation
// and the Basecamp Rust implementation verify against the resulting JSON.
//
//   node tools/msg-v2-vectors.mjs
//
// NOTE: All seeds and randomness below are FIXED TEST VALUES for reproducible vectors,
// NOT real keys or secrets.

import { cpSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const ROOT = join(here, "..");

const modDir = mkdtempSync(join(tmpdir(), "msg-v2-vec-"));
try {
  for (const dir of ["messages", "noble-curves"]) {
    cpSync(join(ROOT, "app", dir), join(modDir, dir), { recursive: true });
  }
  writeFileSync(join(modDir, "package.json"), '{"type":"module"}');

  const MC = await import(pathToFileURL(join(modDir, "messages", "msg-crypto.js")));
  const ID = await import(pathToFileURL(join(modDir, "messages", "identity.js")));

  // Fixed test value helper (NOT real secrets).
  const fixedHex = (fillByte, len) => fillByte.toString(16).padStart(2, "0").repeat(len);
  const patternHex = (seedByte, len) => {
    const out = new Uint8Array(len);
    for (let i = 0; i < len; i++) out[i] = (seedByte + i * 7) & 0xff;
    return MC.toHex(out);
  };

  // Fixed test values (NOT real secrets): sender & recipient Ed25519 seeds and per-vector randomness.
  const CASES = [
    {
      name: "name_to_name",
      seed_from: fixedHex(0x11, 32),
      seed_to: fixedHex(0x22, 32),
      eph_secret: patternHex(0x31, 32),
      kem_m: patternHex(0x41, 32),
      nonce: patternHex(0x51, 24),
      from: "alice",
      text: "hello bob — post-quantum ✓",
      ts: 1794489600000,
      plaintext_len: 512,
    },
    {
      name: "subname_sender",
      seed_from: fixedHex(0x12, 32),
      seed_to: fixedHex(0x23, 32),
      eph_secret: patternHex(0x32, 32),
      kem_m: patternHex(0x42, 32),
      nonce: patternHex(0x52, 24),
      from: "blog.alice",
      text: "hello from a subname",
      ts: 1794489660000,
      plaintext_len: 512,
    },
    {
      name: "nameless_sender",
      seed_from: fixedHex(0x13, 32),
      seed_to: fixedHex(0x24, 32),
      eph_secret: patternHex(0x33, 32),
      kem_m: patternHex(0x43, 32),
      nonce: patternHex(0x53, 24),
      from: null, // derived below as "msg-" + first 16 hex of sender's X25519 public key
      text: "hello without a name",
      ts: 1794489720000,
      plaintext_len: 512,
    },
    {
      name: "largest_padding_class",
      seed_from: fixedHex(0x14, 32),
      seed_to: fixedHex(0x25, 32),
      eph_secret: patternHex(0x34, 32),
      kem_m: patternHex(0x44, 32),
      nonce: patternHex(0x54, 24),
      from: "alice",
      text: "\u0001".repeat(1500),
      ts: 1794489780000,
      plaintext_len: 15872,
    },
  ];

  const vectors = [];
  let sampleTo = null;
  let sampleEk = null;
  let sampleEntries = null;

  for (const c of CASES) {
    const seedFrom = MC.fromHex(c.seed_from);
    const seedTo = MC.fromHex(c.seed_to);
    const idFrom = ID.identityFromSeed(seedFrom);
    const idTo = ID.identityFromSeed(seedTo);
    const pqTo = MC.mlkemKeysFromSeed(seedTo);
    const from = c.from ?? ("msg-" + MC.toHex(idFrom.publicKey).slice(0, 16));
    const entries = MC.pqEntries(pqTo.ek);
    const toEkB64Url = MC.toBase64Url(pqTo.ek);

    const wireBytes = MC.sealV2({
      to: idTo.publicKey,
      toEk: pqTo.ek,
      from,
      fromSecret: idFrom.secretKey,
      text: c.text,
      ts: c.ts,
      ephSecret: MC.fromHex(c.eph_secret),
      kemM: MC.fromHex(c.kem_m),
      nonce: MC.fromHex(c.nonce),
    });

    if (wireBytes.length !== c.plaintext_len + 1161) {
      throw new Error(`${c.name}: expected wire length ${c.plaintext_len + 1161}, got ${wireBytes.length}`);
    }
    const opened = MC.openMessage(idTo.secretKey, wireBytes, pqTo.dk);
    if (!opened || opened.v !== 2 || !opened.authentic || opened.from !== from || opened.text !== c.text || opened.ts !== c.ts) {
      throw new Error(`${c.name}: self-check openMessage failed`);
    }
    const roundEk = MC.pqKeyFromEntries({ msg: MC.toHex(idTo.publicKey), ...entries });
    if (!roundEk || MC.toBase64Url(roundEk) !== toEkB64Url) {
      throw new Error(`${c.name}: self-check pqKeyFromEntries failed`);
    }

    if (!sampleTo) {
      sampleTo = MC.toHex(idTo.publicKey);
      sampleEk = pqTo.ek;
      sampleEntries = entries;
    }

    vectors.push({
      name: c.name,
      seed_from: c.seed_from,
      seed_to: c.seed_to,
      eph_secret: c.eph_secret,
      kem_m: c.kem_m,
      nonce: c.nonce,
      from,
      text: c.text,
      ts: c.ts,
      from_x25519_pub: MC.toHex(idFrom.publicKey),
      to_x25519_pub: MC.toHex(idTo.publicKey),
      to_ek_b64url: toEkB64Url,
      "msg.pq.1": entries["msg.pq.1"],
      "msg.pq.2": entries["msg.pq.2"],
      "msg.pq.3": entries["msg.pq.3"],
      "msg.pq.4": entries["msg.pq.4"],
      plaintext_len: c.plaintext_len,
      wire: MC.toHex(wireBytes),
    });
  }

  // Invalid v2 key cases: every one must yield null from pqKeyFromEntries.
  const shortB64 = MC.toBase64Url(sampleEk.subarray(0, 1183));
  const badModEk = sampleEk.slice();
  // Set first 12-bit coefficient to 3329 (0x0d01, little-endian: b0=0x01, low nibble of b1=0x0d).
  badModEk[0] = 0x01;
  badModEk[1] = (badModEk[1] & 0xf0) | 0x0d;
  const badModB64 = MC.toBase64Url(badModEk);

  const invalid_keys = [
    {
      name: "ek_1183_bytes",
      reason: "decoded encapsulation key is 1,183 bytes instead of 1,184",
      texts: {
        msg: sampleTo,
        "msg.pq.1": shortB64.slice(0, 395),
        "msg.pq.2": shortB64.slice(395, 790),
        "msg.pq.3": shortB64.slice(790, 1185),
        "msg.pq.4": shortB64.slice(1185),
      },
    },
    {
      name: "bad_modulus",
      reason: "1,184 bytes but first 12-bit coefficient is 3329 (>= q)",
      texts: {
        msg: sampleTo,
        "msg.pq.1": badModB64.slice(0, 395),
        "msg.pq.2": badModB64.slice(395, 790),
        "msg.pq.3": badModB64.slice(790, 1185),
        "msg.pq.4": badModB64.slice(1185),
      },
    },
    {
      name: "missing_piece",
      reason: "msg.pq.4 is missing",
      texts: {
        msg: sampleTo,
        "msg.pq.1": sampleEntries["msg.pq.1"],
        "msg.pq.2": sampleEntries["msg.pq.2"],
        "msg.pq.3": sampleEntries["msg.pq.3"],
      },
    },
    {
      name: "pq_without_msg",
      reason: "msg.pq.1..4 are valid but msg entry is absent",
      texts: {
        "msg.pq.1": sampleEntries["msg.pq.1"],
        "msg.pq.2": sampleEntries["msg.pq.2"],
        "msg.pq.3": sampleEntries["msg.pq.3"],
        "msg.pq.4": sampleEntries["msg.pq.4"],
      },
    },
  ];

  for (const inv of invalid_keys) {
    if (MC.pqKeyFromEntries(inv.texts) !== null) {
      throw new Error(`invalid key case ${inv.name} unexpectedly accepted`);
    }
  }

  const out = {
    version: 2,
    note: "Fixed test values for Names Messages v2 (hybrid X25519 + ML-KEM-768). Not real keys or secrets. Generated by tools/msg-v2-vectors.mjs.",
    vectors,
    invalid_keys,
  };

  const outPath = join(ROOT, "tests", "msg_v2_vectors.json");
  writeFileSync(outPath, JSON.stringify(out, null, 2) + "\n");
  console.log(`wrote ${vectors.length} vectors and ${invalid_keys.length} invalid-key cases to ${outPath}`);
} finally {
  rmSync(modDir, { recursive: true, force: true });
}
