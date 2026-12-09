// Just enough PNG reading for screencap's output (8-bit RGB or RGBA, not interlaced): is the app's part of the screen
// black? A secured window (FLAG_SECURE) captures as black while the status and navigation bars still draw, so the
// file size alone can't tell.
import { inflateSync } from "node:zlib";

export function decode(buf) {
  if (buf.readUInt32BE(0) !== 0x89504e47) throw new Error("not a PNG");
  let p = 8, w = 0, h = 0, depth = 0, type = 0, inter = 0;
  const idat = [];
  while (p < buf.length) {
    const len = buf.readUInt32BE(p), kind = buf.toString("ascii", p + 4, p + 8), data = buf.subarray(p + 8, p + 8 + len);
    if (kind === "IHDR") { w = data.readUInt32BE(0); h = data.readUInt32BE(4); depth = data[8]; type = data[9]; inter = data[12]; }
    else if (kind === "IDAT") idat.push(data);
    else if (kind === "IEND") break;
    p += 12 + len;
  }
  if (depth !== 8 || (type !== 6 && type !== 2) || inter) throw new Error(`unsupported PNG (depth ${depth}, type ${type}, interlace ${inter})`);
  const bpp = type === 6 ? 4 : 3, stride = w * bpp, raw = inflateSync(Buffer.concat(idat)), out = Buffer.alloc(stride * h);
  for (let y = 0; y < h; y++) {
    const f = raw[y * (stride + 1)], src = y * (stride + 1) + 1, dst = y * stride;
    for (let x = 0; x < stride; x++) {
      const a = x >= bpp ? out[dst + x - bpp] : 0, b = y ? out[dst - stride + x] : 0, c = x >= bpp && y ? out[dst - stride + x - bpp] : 0;
      let v = raw[src + x];
      if (f === 1) v += a; else if (f === 2) v += b; else if (f === 3) v += (a + b) >> 1;
      else if (f === 4) { const pp = a + b - c, pa = Math.abs(pp - a), pb = Math.abs(pp - b), pc = Math.abs(pp - c); v += pa <= pb && pa <= pc ? a : pb <= pc ? b : c; }
      out[dst + x] = v & 255;
    }
  }
  return { w, h, bpp, px: out };
}
/** The share of near-black pixels between 15% and 85% of the height (below the status bar, above the nav bar). */
export function blackShare(buf) {
  const { w, h, bpp, px } = decode(buf);
  let n = 0, dark = 0;
  for (let y = Math.floor(h * 0.15); y < Math.floor(h * 0.85); y += 4) for (let x = 0; x < w; x += 4) {
    const i = (y * w + x) * bpp; n++;
    if (px[i] + px[i + 1] + px[i + 2] < 24) dark++;
  }
  return dark / n;
}

/** The most saturated colour inside a box [x1, y1, x2, y2] of the screen: { hex, hue, sat } (sat 0 for a grey box). */
export function accentIn(buf, box) {
  const { w, h, bpp, px } = decode(buf);
  let best = { hex: "", hue: 0, sat: 0 };
  for (let y = Math.max(0, box[1]); y < Math.min(h, box[3]); y += 2) for (let x = Math.max(0, box[0]); x < Math.min(w, box[2]); x += 2) {
    const i = (y * w + x) * bpp, r = px[i] / 255, g = px[i + 1] / 255, b = px[i + 2] / 255;
    const mx = Math.max(r, g, b), mn = Math.min(r, g, b), sat = mx ? (mx - mn) / mx : 0;
    if (sat > best.sat && mx > 0.25) {
      const d = mx - mn || 1;
      let hue = mx === r ? ((g - b) / d) % 6 : mx === g ? (b - r) / d + 2 : (r - g) / d + 4;
      hue = (hue * 60 + 360) % 360;
      best = { hex: "#" + [px[i], px[i + 1], px[i + 2]].map((v) => v.toString(16).padStart(2, "0")).join(""), hue: Math.round(hue), sat: Math.round(sat * 100) / 100 };
    }
  }
  return best;
}
