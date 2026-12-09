"""Old pre-0.5.56 timeout sends ("failed", "no answer from the messaging network") load as "unconfirmed";
real node errors stay "failed". Runs the function from app/server.py without starting the server."""
import ast, pathlib

src = pathlib.Path(__file__).resolve().parent.parent / "app" / "server.py"
tree = ast.parse(src.read_text())
keep = [n for n in tree.body if (isinstance(n, ast.FunctionDef) and n.name == "outbox_migrate_timeouts")
        or (isinstance(n, ast.Assign) and any(getattr(t, "id", "") == "OLD_TIMEOUT_ERROR" for t in n.targets))]
ns = {}
exec(compile(ast.Module(body=keep, type_ignores=[]), str(src), "exec"), ns)

d = {"items": [
    {"n": 1, "sends": [{"state": "failed", "error": "no answer from the messaging network", "payload": "p"}]},
    {"n": 2, "sends": [{"state": "failed", "error": "the network didn't take it", "payload": "q"}]},
    {"n": 3, "sends": [{"state": "sent", "error": ""}, {"state": "failed", "error": "no answer from the messaging network"}]},
    "junk",
]}
assert ns["outbox_migrate_timeouts"](d) == 2
assert d["items"][0]["sends"][0] == {"state": "unconfirmed", "error": "", "payload": "p"}
assert d["items"][1]["sends"][0]["state"] == "failed"
assert d["items"][2]["sends"][1]["state"] == "unconfirmed" and d["items"][2]["sends"][0]["state"] == "sent"
assert ns["outbox_migrate_timeouts"](d) == 0
assert ns["outbox_migrate_timeouts"]({}) == 0
print("outbox_migrate_test: ok")
