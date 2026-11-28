// WCAG 2.x AA text contrast on a screen as shown: every visible element with text of its own (a direct text node, or
// an input's value), its computed colour against the background it actually sits on (the nearest ancestor with a
// background colour, layers with transparency blended down to the page's), at least 4.5:1, or 3:1 for large text
// (24 px, or 18.66 px bold). Disabled controls are exempt (WCAG 1.4.3). Returns the failures, worst first.
// tests/contrast_ui.mjs runs it on the app's screens in light and dark; the first call proves it catches a grey that fails.
export const CONTRAST_JS = `(() => {
  const parse = s => { const m = /rgba?\\(([^)]*)\\)/.exec(s || ""); if (!m) return null;
    const [r, g, b, a = 1] = m[1].split(/[ ,/]+/).filter(Boolean).map(Number); return [r, g, b, a]; };
  const over = (top, under) => { const a = top[3]; return [0, 1, 2].map(i => top[i] * a + under[i] * (1 - a)).concat([1]); };
  const lin = c => { c /= 255; return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4); };
  const lum = c => 0.2126 * lin(c[0]) + 0.7152 * lin(c[1]) + 0.0722 * lin(c[2]);
  const ratio = (a, b) => { const x = lum(a), y = lum(b); return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05); };
  const bgOf = e => { const layers = [];
    for (let n = e; n && n.nodeType === 1; n = n.parentElement) { const c = parse(getComputedStyle(n).backgroundColor); if (c && c[3] > 0) { layers.push(c); if (c[3] >= 1) break; } }
    let base = parse(getComputedStyle(document.documentElement).backgroundColor); if (!base || base[3] < 1) base = [255, 255, 255, 1];
    if (!layers.length || layers[layers.length - 1][3] < 1) layers.push(base);
    let c = layers.pop(); while (layers.length) c = over(layers.pop(), c); return c; };
  const bad = [];
  for (const e of document.querySelectorAll("body *")) {
    if (!e.getClientRects().length || e.closest("[hidden]") || e.disabled) continue;
    const cs = getComputedStyle(e); if (cs.visibility === "hidden" || parseFloat(cs.opacity) === 0) continue;
    const own = [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim()) || ((e.tagName === "INPUT" || e.tagName === "TEXTAREA") && e.value);
    if (!own) continue;
    const bg = bgOf(e), fg0 = parse(cs.color); if (!fg0) continue;
    const fg = over(fg0, bg), r = ratio(fg, bg);
    const px = parseFloat(cs.fontSize), boldish = Number(cs.fontWeight) >= 700, large = px >= 24 || (boldish && px >= 18.66);
    const need = large ? 3 : 4.5;
    if (r < need) bad.push({ el: (e.id ? "#" + e.id : e.tagName.toLowerCase() + (e.className && typeof e.className === "string" ? "." + e.className.split(" ")[0] : "")),
      text: (e.innerText || e.value || "").trim().slice(0, 40), ratio: Math.round(r * 100) / 100, need, color: cs.color, on: "rgb(" + bg.slice(0, 3).map(Math.round).join(",") + ")" });
  }
  return bad.sort((a, b) => a.ratio - b.ratio).slice(0, 12); })()`;

let proven = false;
export async function aaContrast(js, check, where) {
  if (!proven) {
    const caught = await js(`(() => { const i = document.createElement("i"); i.textContent = "faint"; i.style.cssText = "color:#bbb;background:#fff;position:fixed;top:0;left:0";
      document.body.append(i); const r = ${CONTRAST_JS}; i.remove(); return r.some(x => x.text === "faint"); })()`);
    check("the contrast check catches a grey that fails AA (#bbb on white)", caught, caught);
    proven = true;
  }
  const bad = await js(CONTRAST_JS);
  check(where + ": text contrast WCAG AA", bad.length === 0, bad);
}
