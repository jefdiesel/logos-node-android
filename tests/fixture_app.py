"""A copy of app/ that runs on a test-only LEZ network profile, so tests of rc3 behaviour (the bridge test network's
tokens, the rc3 signer's NFT jobs, the name claim) keep running whatever network app/lez04.json ships.

  import fixture_app; APP = fixture_app.app_dir()          # before importing lez04 / signer04 / server

The copy is app/ as it is (no links: Android refuses hard links, and the server must read real files), with
lez04.json replaced by tests/fixtures/profiles/<profile>.json and the version table's default set to that profile's
LEZ version (the rule the shipped pair keeps: the default is the shipped profile's version). Made once per process,
removed at exit. FIXTURE_APP_DIR in the environment names a copy a parent process already made (children reuse it).
"""
import atexit, json, os, shutil, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REAL_APP = os.path.normpath(os.path.join(HERE, "..", "app"))
_made = {}


def app_dir(profile="rc3-bridge"):
    key = "FIXTURE_APP_DIR_" + profile.replace("-", "_").upper()
    if os.environ.get(key) and os.path.isfile(os.path.join(os.environ[key], "server.py")):
        d = os.environ[key]
    elif profile in _made:
        d = _made[profile]
    else:
        root = tempfile.mkdtemp(prefix="fixture-app-")
        atexit.register(shutil.rmtree, root, True)
        d = os.path.join(root, "app")
        shutil.copytree(REAL_APP, d, ignore=shutil.ignore_patterns("__pycache__"))
        prof = json.load(open(os.path.join(HERE, "fixtures", "profiles", profile + ".json")))
        with open(os.path.join(d, "lez04.json"), "w") as f:
            json.dump(prof, f, indent=2)
        table = json.load(open(os.path.join(d, "lez-versions.json")))
        table["default"] = prof["lez_version"]
        with open(os.path.join(d, "lez-versions.json"), "w") as f:
            json.dump(table, f, indent=2)
        _made[profile] = d
        os.environ[key] = d
    if d not in sys.path:
        sys.path.insert(0, d)
    return d
