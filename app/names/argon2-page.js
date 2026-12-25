// Argon2id for names.js, off the page's own thread. Deriving a name takes 64 MiB and about half a second of solid work
// on a fast computer, many seconds on a slow phone; on the page's thread it held up drawing, timers and sends for all
// of that time. In a browser it runs in a worker (argon2-worker.js), one name after another; without workers (Node),
// or when the worker can't start, it runs here as before. Same result either way (tests/app_key_ui.mjs).
import { argon2idAsync as here } from "./noble-hashes/argon2.js";

const IDLE = 10000;                        // ms without work before the worker is ended (its memory goes with it)
let worker = null, idle = null, next = 0;
let usable = typeof Worker !== "undefined" && typeof document !== "undefined";
const waiting = new Map();                 // number -> { ok, no }

function end(error) {
  if (worker) worker.terminate();
  worker = null;
  for (const w of waiting.values()) w.no(error);
  waiting.clear();
}

function ask(password, salt, opts) {
  clearTimeout(idle);
  if (!worker) {
    worker = new Worker(new URL("./argon2-worker.js", import.meta.url), { type: "module" });
    worker.onerror = worker.onmessageerror = () => end(new Error("the worker stopped"));
    worker.onmessage = ({ data }) => {
      const w = waiting.get(data.n);
      waiting.delete(data.n);
      if (w) data.out ? w.ok(data.out) : w.no(new Error(data.error));
      if (!waiting.size) idle = setTimeout(end, IDLE);
    };
  }
  return new Promise((ok, no) => {
    const n = ++next;
    waiting.set(n, { ok, no });
    worker.postMessage({ n, password, salt, opts });
  });
}

export async function argon2idAsync(password, salt, opts) {
  if (usable) {
    try { return await ask(password, salt, opts); } catch (e) { usable = false; }
  }
  return here(password, salt, opts);
}
