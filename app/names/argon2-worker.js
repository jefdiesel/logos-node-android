// The worker of argon2-page.js: Argon2id of what it is sent, nothing else (no network, no storage).
import { argon2id } from "./noble-hashes/argon2.js";

self.onmessage = ({ data: { n, password, salt, opts } }) => {
  try { self.postMessage({ n, out: argon2id(password, salt, opts) }); }
  catch (e) { self.postMessage({ n, error: String((e && e.message) || e) }); }
};
