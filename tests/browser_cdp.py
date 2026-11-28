"""Devtools helpers for the LNS Browser's video test (tests/browser_emulator_e2e.sh). Test only, not in the app.

  python3 tests/browser_cdp.py <host:port> eval '<expression>'   the value, as JSON (Runtime.evaluate; harness JS only)
  python3 tests/browser_cdp.py <host:port> rect '<css selector>' the element's box in CSS px and the viewport width,
                                                                as JSON (DOM.getBoxModel, no page JavaScript)
  python3 tests/browser_cdp.py <host:port> media <seconds>       Media domain events for that long, one JSON per line
  python3 tests/browser_cdp.py <host:port> click <x> <y>         a mouse click at CSS px (Input.dispatchMouseEvent)
Standard library only; the WebSocket client is browser_devtools.py's.
"""
import json, os, sys, time, urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from browser_devtools import Ws  # noqa: E402


def page_ws(base):
    pages = json.load(urllib.request.urlopen(base + "/json", timeout=10))
    for p in pages:
        if p.get("type") in (None, "page") and p.get("webSocketDebuggerUrl") and "lns-site.invalid" in p.get("url", ""):
            return Ws(p["webSocketDebuggerUrl"])
    raise SystemExit("no lns-site.invalid page")


def main():
    base, cmd = "http://" + sys.argv[1], sys.argv[2]
    ws = page_ws(base)
    if cmd == "eval":
        r = ws.call("Runtime.evaluate", {"expression": sys.argv[3], "returnByValue": True})
        if "exceptionDetails" in r:
            print(json.dumps({"error": r["exceptionDetails"].get("text", "exception")}))
        else:
            print(json.dumps(r.get("result", {}).get("value")))
    elif cmd == "rect":
        root = ws.call("DOM.getDocument", {"depth": 0})["root"]
        node = ws.call("DOM.querySelector", {"nodeId": root["nodeId"], "selector": sys.argv[3]})["nodeId"]
        if not node:
            print(json.dumps(None)); return
        q = ws.call("DOM.getBoxModel", {"nodeId": node})["model"]["border"]
        xs, ys = q[0::2], q[1::2]
        m = ws.call("Page.getLayoutMetrics")
        vv = m.get("cssVisualViewport") or m.get("visualViewport") or {}
        print(json.dumps({"x": min(xs), "y": min(ys), "w": max(xs) - min(xs), "h": max(ys) - min(ys),
                          "vw": vv.get("clientWidth"), "px": vv.get("pageX", 0), "py": vv.get("pageY", 0)}))
    elif cmd == "media":
        ws.s.settimeout(1)
        ws.n += 1
        ws.send({"id": ws.n, "method": "Media.enable", "params": {}})
        end = time.time() + float(sys.argv[3])
        while time.time() < end:
            try:
                m = ws.recv()
            except Exception:
                continue
            if m.get("method", "").startswith("Media."):
                print(json.dumps(m), flush=True)
    elif cmd == "click":
        x, y = float(sys.argv[3]), float(sys.argv[4])
        for t in ("mousePressed", "mouseReleased"):
            ws.call("Input.dispatchMouseEvent", {"type": t, "x": x, "y": y, "button": "left", "clickCount": 1})
        print("clicked")


if __name__ == "__main__":
    main()
