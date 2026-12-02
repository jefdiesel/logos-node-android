#!/usr/bin/env python3
"""After an update to a node release with a new database layout (0.4.0: state/db-v2 beside 0.3's state/db), the app
says the node is syncing again (not an error), and removes the earlier database once the node is Online.

  python3 tests/resync_test.py
"""
import os, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
home = tempfile.mkdtemp()
os.environ.update(NODE_CFG=os.path.join(home, "user_config.yaml"), APP_DATA=tempfile.mkdtemp())
sys.path.insert(0, os.path.join(HERE, "..", "app"))
import server  # noqa: E402

FAILS = []


def check(name, ok, detail=""):
    print(("ok   " if ok else "FAIL ") + name + (" - " + str(detail) if not ok and detail != "" else ""))
    if not ok:
        FAILS.append(name)


state = os.path.join(home, "state")
check("no state folder: not a resync", server.node_resync() is False)
os.makedirs(os.path.join(state, "db"))
open(os.path.join(state, "db", "CURRENT"), "w").write("x")
check("only the earlier database (a 0.3 node, or before the first 0.4 start): not a resync", server.node_resync() is False)
os.makedirs(os.path.join(state, "db-v2"))
check("both: the node syncs again after the update", server.node_resync({"state": "Bootstrapping"}) is True and server.node_resync(None) is True)
check("...and nothing is removed while it isn't Online", os.path.isdir(os.path.join(state, "db")))
check("Online: not a resync any more", server.node_resync({"state": "Online"}) is False)
for _ in range(50):
    if not os.path.exists(os.path.join(state, "db")):
        break
    time.sleep(0.1)
check("...and the earlier database is removed, the new one kept", not os.path.exists(os.path.join(state, "db")) and os.path.isdir(os.path.join(state, "db-v2")))
check("then: not a resync", server.node_resync({"state": "Online"}) is False and server.node_resync(None) is False)
page = open(os.path.join(HERE, "..", "app", "index.html")).read()
check("the Wallet says it plainly while it syncs again", "The node was updated and is syncing the chain again from the start, about an hour." in page)
print("\n%d failed" % len(FAILS) if FAILS else "\nall checks passed")
sys.exit(1 if FAILS else 0)
