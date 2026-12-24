#!/usr/bin/env python3
"""Names Remote frames (a paired computer's, first byte 0x10) in app/server.py: never a message.

  python3 tests/messaging_remote_test.py

Like messaging_switch_test.py (the app embedded, a fake messaging node), on its own ports. Frames arrive apart from
the messages, count nowhere, push nothing out, aren't backed up or restored as messages, survive a reload of the
file, and go when the page has read them. Sending one goes out once, and says "sent": null when nobody knows.
"""
import base64, json, os, re, subprocess, sys, tempfile, threading, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import wallet_test as W  # noqa: E402

PORT = 8098
W.BASE = "http://127.0.0.1:%d" % PORT
call, check = W.call, W.check
NODE, CTL, PIN = 18683, 18688, "246824"
fake = subprocess.Popen([sys.executable, os.path.join(HERE, "fake_waku.py"), str(CTL), str(NODE)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
data = tempfile.mkdtemp()
os.environ.update(APP_EMBEDDED="android", APP_PORT=str(PORT), APP_DATA=data, NODE_BIN="/nonexistent", UPDATE_URL="",
                  WAKU_API="http://127.0.0.1:%d" % NODE, MESSAGING_POLL_SECONDS="0.2", MESSAGING_HEALTH_SECONDS="0.3", MESSAGING_PENDING_MAX="3")
sys.path.insert(0, os.path.join(HERE, "..", "app"))
import server  # noqa: E402

threading.Thread(target=server.main, daemon=True).start()
for _ in range(80):
    try:
        if call("/api/wallet")[0] == 200:
            break
    except Exception:
        pass
    time.sleep(0.1)


def until(name, f, seconds=8):
    end = time.time() + seconds
    while time.time() < end:
        v = f()
        if v:
            return check(name, True) or v
        time.sleep(0.1)
    check(name, False, f())


def control(what, body=None):
    return urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:%d/%s" % (CTL, what), data=json.dumps(body or {}).encode(), method="POST"), timeout=5).read()


def b64(raw):
    return base64.b64encode(raw).decode()


def frame(size=585, n=0):
    return bytes([0x10]) + n.to_bytes(4, "big") + os.urandom(size - 5)


def inject(raw):
    control("inject/0", {"topic": topic, "payload": b64(raw)})


def get(path):
    return call(path, session=s)[1]


try:
    s = call("/api/wallet/setup", {"pin": PIN})[1]["session"]
    secret = bytes(range(1, 33))
    public = server.x25519(secret, (9).to_bytes(32, "little")).hex()
    check("a messaging key is kept", call("/api/messages/key", {"secret": secret.hex(), "public": public}, session=s)[0] == 200)
    topic = server.inbox_topic(public)
    until("the inbox is subscribed", lambda: (lambda d: d["node"]["reachable"] and d["subscribed"])(get("/api/messages/status")))
    frames = lambda: get("/api/messages/remote/inbox")["frames"]

    # ---- in ----
    sent = [frame(n) for n in (585, 2121, 8265)]
    for f in sent:
        inject(f)
    until("frames of all three sizes arrive", lambda: len(frames()) == 3)
    check("whole and in order", [f["payload"] for f in frames()] == [b64(f) for f in sent], None)
    inject(sent[0]); control("dup/0")
    for bad in (frame(600), b"\x10", frame(584)):
        inject(bad)
    inject(b"\x01" + b"m" * 100)                    # a message, after them all
    until("a message still arrives", lambda: len(get("/api/messages/inbox")["items"]) == 1)
    check("a frame that came twice is here once; other sizes are no frames", len(frames()) == 3, len(frames()))
    box, st = get("/api/messages/inbox"), get("/api/messages/status")
    check("frames are no messages: not in the inbox, not unread", len(box["items"]) == 1 and len(box["unread"]) == 1, box["unread"])
    check("not in the dropped ones", get("/api/messages/inbox?dropped=1")["items"] == [])
    check("not in the count a notification uses", server.messaging_inbox_count() == 1, server.messaging_inbox_count())
    check("not in the status", st["unread"] == 1 and st["inbox"] == 1, st)
    n = box["items"][0]["n"]
    for i in range(6):
        inject(frame(585, i))
    until("more frames than messages may wait", lambda: len(frames()) == 9)
    check("and they push no message out, and none counts as lost", get("/api/messages/inbox")["items"][0]["n"] == n and not server.inbox.get("lost"), server.inbox.get("lost"))
    for i in range(5):
        inject(b"\x01" + bytes([i]) * 100)
    until("a flood of messages keeps to its own limit", lambda: len(get("/api/messages/inbox")["items"]) == 3)
    check("and pushes no frame out", len(frames()) == 9)

    # ---- backup and restore ----
    chat = server.chat_backup(True)
    check("a backup holds no frame", not any(i["payload"].startswith("EA") for i in chat["inbox"]) and "frames" not in chat, None)
    server.chat_restore({"inbox": [{"payload": b64(frame()), "received": None, "read": False, "k": ""}, {"payload": b64(b"\x01" + b"r" * 90), "received": None, "read": True, "k": "c"}]}, False)
    items = get("/api/messages/inbox")["items"]
    check("a restore takes the message and not the frame", any(i["payload"] == b64(b"\x01" + b"r" * 90) for i in items) and not any(server.frame_like(i["payload"]) for i in items), None)

    # ---- the file ----
    with server.msg_lock:
        server.inbox_save()
        old = json.load(open(server.INBOX_FILE))
        check("the file keeps the frames apart", len(old["frames"]) == 9)
        check("a reload has them", len(server.inbox_load()["frames"]) == 9)
        keep, old["frames"] = old["frames"], None
        old["items"].append({"n": 999, "payload": b64(frame()), "received": None, "read": False, "k": ""})
        server._durable_save(server.INBOX_FILE, old)
        d = server.inbox_load()
        check("an older version's file: no frames yet, and one taken for a message is dropped", d["frames"] == [] and not any(i["n"] == 999 for i in d["items"]), None)
        server.inbox_save()
        server.inbox["frames"] = [{"n": i, "payload": b64(frame(585, i))} for i in range(400)]
        server.inbox_save()
        check("at most FRAMES_MAX, the newest", len(server.inbox["frames"]) == server.FRAMES_MAX and server.inbox["frames"][-1]["n"] == 399 and server.inbox["frames"][0]["n"] == 100)
        server.inbox["frames"] = [{"n": i, "payload": b64(frame(8265, i))} for i in range(300)]
        server.inbox_save()
        check("and at most FRAMES_BYTES", 100 < len(server.inbox["frames"]) <= server.FRAMES_BYTES // 8265 and server.inbox["frames"][-1]["n"] == 299, len(server.inbox["frames"]))
        server.inbox["frames"] = keep
        server.inbox_save()

    # ---- read ----
    ns = [f["n"] for f in frames()]
    code, d = call("/api/messages/remote/done", {"ids": ns[:2] + [True, "x", 12345]}, session=s)
    check("read ones go", (code, d) == (200, {"removed": 2}) and [f["n"] for f in frames()] == ns[2:], (code, d))
    inject(sent[0]); time.sleep(0.6)
    check("and don't come back when the network delivers them again", len(frames()) == 7, len(frames()))

    # ---- out ----
    to = server.inbox_topic("ab" * 32)
    f = frame()
    code, d = call("/api/messages/remote/send", {"topic": to, "payload": b64(f)}, session=s)
    check("a frame goes out", (code, d) == (200, {"sent": True}), (code, d))
    posts = json.loads(urllib.request.urlopen("http://127.0.0.1:%d/posts/0" % CTL).read())
    check("once, to its topic, and is kept nowhere", len(posts) == 1 and get("/api/messages/outbox")["items"] == [], posts)
    for name, body in (("another first byte", {"topic": to, "payload": b64(b"\x01" + f[1:])}), ("another size", {"topic": to, "payload": b64(f + b"x")}),
                       ("no base64", {"topic": to, "payload": "%%"}), ("no payload", {"topic": to}), ("another topic", {"topic": "/x/1/y/proto", "payload": b64(f)})):
        code, d = call("/api/messages/remote/send", body, session=s)
        check("refused, and surely not sent: " + name, code == 400 and d["sent"] is False, (code, d))
    real = server.waku
    for answer, want in (((0, None), None), ((500, "x"), None), ((200, "x"), None), ((200, {"requestId": 5}), None), ((503, None), None), ((503, "Service Unavailable"), None), ((503, {"error": "busy"}), None), ((504, None), None), ((408, None), None), ((413, None), False), ((404, None), False), ((429, None), False), ((400, None), False)):
        server.waku = lambda method, path, *a, **k: answer if path == "/messaging/v1/messages" else real(method, path, *a, **k)
        code, d = call("/api/messages/remote/send", {"topic": to, "payload": b64(f)}, session=s)
        check("the node says %s: sent is %s" % (answer, want), d["sent"] is want and code in (502, 503) and d.get("error"), (code, d))
    # the app's own runner, on its socket: "busy" is said before the request is read, so it is a sure no; nothing else is
    real_api, server.waku_api = server.waku_api, lambda: "unix:/nowhere"
    for answer, want in (((503, {"error": "busy"}), False), ((503, {"error": "Send failed"}), None), ((503, None), None), ((500, {"error": "busy"}), None)):
        server.waku = lambda method, path, *a, **k: answer if path == "/messaging/v1/messages" else (0, None)
        code, d = call("/api/messages/remote/send", {"topic": to, "payload": b64(f)}, session=s)
        check("the runner says %s: sent is %s" % (answer, want), d["sent"] is want, (code, d))
    server.waku_api = real_api
    server.waku = real
    for path, body in (("/api/messages/remote/send", {"topic": to, "payload": b64(f)}), ("/api/messages/remote/done", {"ids": ns}), ("/api/messages/remote/inbox", None)):
        code, d = call(path, body) if body else call(path)
        check("locked: refused " + path, code in (401, 403) and "frames" not in d, (code, d))
    events = "".join(open(os.path.join(p, x), errors="replace").read() for p, _, xs in os.walk(data) for x in xs if x.endswith(".log"))
    check("nothing about frames in the event log", "message sent" not in events and "remote" not in events, None)
    server.set_waku_api(None)
    until("the node is switched off", lambda: get("/api/messages/status")["node"]["configured"] is False)
    code, d = call("/api/messages/remote/send", {"topic": to, "payload": b64(f)}, session=s)
    check("off: surely not sent", code == 503 and d["sent"] is False, (code, d))

    # ---- the page's files ----
    for name, want in (("remote-crypto.js", 200), ("remote-core.js", 200), ("nothing.js", 404), ("../server.py", 404), ("..%2fserver.py", 404)):
        try:
            r = urllib.request.urlopen(W.BASE + "/remote/" + name, timeout=5)
            code, kind = r.status, r.headers.get("Content-Type", "")
        except urllib.error.HTTPError as e:
            code, kind = e.code, ""
        check("/remote/%s: %d" % (name, want), (code == want or want == 404 and code in (401, 403)) and (code != 200 or "javascript" in kind), (code, kind))
    print("all checks passed")
finally:
    fake.terminate()
