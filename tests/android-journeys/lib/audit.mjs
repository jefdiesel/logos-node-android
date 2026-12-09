// The plain-words audit: run on the text blocks of every captured screen (web: leaf text blocks of the page; native:
// the UI dump's texts). Each finding says the rule, the exact text and what matched.
const B58 = "[1-9A-HJ-NP-Za-km-z]";
export const RULES = {
  "full-address": "a full Public/ (or Private/) address",
  "full-account-id": "a full account id (32+ base58 characters, no Public/ in front)",
  "long-hex": "a 64-hex or other long hex string (32+ hex characters)",
  "peer-id": "a peer id (12D3Koo…)",
  "android-share": "the AndroidShare_ device name",
  "jargon": "\"LEZ 0.4\", \"beta\", \"devnet\" or \"testnet\" in body text",
  "long-block": "one text block over 25 words",
  "raw-widget": "a raw Android widget (default AlertDialog parts) on a native screen",
};
const words = (t) => t.split(/\s+/).filter((w) => /[A-Za-z0-9]/.test(w)).length;

/** blocks: [{ text, small?, near?, rid? }] -> [{ rule, text, match, near }] */
export function audit(blocks) {
  const out = [];
  const add = (rule, b, match) => out.push({ rule, text: b.text.slice(0, 400), match: String(match).slice(0, 120), near: b.near || b.rid || "" });
  for (const b of blocks) {
    const t = b.text || "";
    if (!t.trim()) continue;
    let m;
    if ((m = new RegExp(`(?:Public|Private)/${B58}{32,44}`).exec(t))) add("full-address", b, m[0]);
    else if ((m = new RegExp(`(?<![A-Za-z0-9/])${B58}{32,44}(?![A-Za-z0-9])`).exec(t)) && /\d/.test(m[0]) && /[a-z]/.test(m[0]) && /[A-Z]/.test(m[0])) add("full-account-id", b, m[0]);
    if ((m = /(?<![0-9a-fA-F])(?:0x)?[0-9a-fA-F]{32,}(?![0-9a-fA-F])/.exec(t))) add("long-hex", b, m[0]);
    if ((m = new RegExp(`12D3Koo${B58}{4,}`).exec(t))) add("peer-id", b, m[0]);
    if ((m = /AndroidShare_\w*/.exec(t))) add("android-share", b, m[0]);
    if (!b.small && words(t) > 4) {
      const j = /\bLEZ 0\.4\b|\bbeta\b|\bdevnet\b|\btestnet\b(?!\.[a-z])/i.exec(t);
      if (j) add("jargon", b, j[0]);
    }
    if (words(t) > 25) add("long-block", b, words(t) + " words");
  }
  return out;
}
/** Native-only: default AlertDialog parts in a UI dump. */
export function rawWidgets(nodes) {
  return nodes.filter((n) => /^android:id\/(button[123]|alertTitle|message|switch_widget)$/.test(n.rid))
    .map((n) => ({ rule: "raw-widget", text: n.text || n.desc || n.rid, match: n.rid + " (" + n.cls.split(".").pop() + ")", near: n.rid }));
}
