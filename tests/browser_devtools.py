"""Reads the page the LNS Browser's WebView holds, over the WebView devtools socket (tests/browser_emulator_e2e.sh).

  python3 tests/browser_devtools.py <host:port>

Prints, for each page target: "URL|<url>", "TITLE|<title>", then "TEXT|<the document's visible text>" (from
DOM.getDocument and DOM.getOuterHTML, which need no JavaScript in the page: the browser runs with it off).
Standard library only (a minimal WebSocket client). Test only, not in the app.
"""
import base64, html, json, os, re, socket, sys, urllib.request
from urllib.parse import urlparse


class Ws:
    def __init__(self, url, timeout=15):
        u = urlparse(url)
        self.s = socket.create_connection((u.hostname, u.port or 80), timeout=timeout)
        key = base64.b64encode(os.urandom(16)).decode()
        self.s.sendall((f"GET {u.path} HTTP/1.1\r\nHost: {u.hostname}:{u.port}\r\nUpgrade: websocket\r\n"
                        f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.s.recv(1)
            if not chunk:
                raise IOError("devtools closed during handshake")
            head += chunk
        if b" 101 " not in head.split(b"\r\n")[0]:
            raise IOError("devtools handshake refused: " + head.split(b"\r\n")[0].decode(errors="replace"))
        self.n = 0

    def _read(self, n):
        out = b""
        while len(out) < n:
            chunk = self.s.recv(n - len(out))
            if not chunk:
                raise IOError("devtools closed")
            out += chunk
        return out

    def send(self, obj):
        data = json.dumps(obj).encode()
        mask = os.urandom(4)
        hdr = bytes([0x81])
        n = len(data)
        if n < 126:
            hdr += bytes([0x80 | n])
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + n.to_bytes(2, "big")
        else:
            hdr += bytes([0x80 | 127]) + n.to_bytes(8, "big")
        self.s.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def recv(self):
        msg = b""
        while True:
            b0, b1 = self._read(2)
            n = b1 & 0x7F
            if n == 126:
                n = int.from_bytes(self._read(2), "big")
            elif n == 127:
                n = int.from_bytes(self._read(8), "big")
            payload = self._read(n)
            op = b0 & 0x0F
            if op in (0x1, 0x0):
                msg += payload
                if b0 & 0x80:
                    return json.loads(msg)
            elif op == 0x8:
                raise IOError("devtools closed")

    def call(self, method, params=None):
        self.n += 1
        self.send({"id": self.n, "method": method, "params": params or {}})
        while True:
            m = self.recv()
            if m.get("id") == self.n:
                if "error" in m:
                    raise IOError(f"{method}: {m['error']}")
                return m.get("result", {})


def visible_text(markup):
    markup = re.sub(r"(?is)<(head|style|script|template)\b.*?</\1\s*>", " ", markup)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"(?s)<[^>]+>", " ", markup))).strip()


def main():
    base = "http://" + sys.argv[1]
    pages = json.load(urllib.request.urlopen(base + "/json", timeout=10))
    for p in pages:
        if p.get("type") not in (None, "page"):
            continue
        print("URL|" + p.get("url", ""))
        print("TITLE|" + p.get("title", ""))
        ws_url = p.get("webSocketDebuggerUrl")
        if not ws_url:
            continue
        try:
            ws = Ws(ws_url)
            root = ws.call("DOM.getDocument", {"depth": -1})["root"]
            outer = ws.call("DOM.getOuterHTML", {"nodeId": root["nodeId"]})["outerHTML"]
            print("TEXT|" + visible_text(outer))
        except Exception as e:  # the title and URL above still say what is there
            print("ERROR|" + str(e))


if __name__ == "__main__":
    main()
