"""The signers app/lez-versions.json pins, one line each: "<version> <lib> <run> <artifact> <sha256>", for the APK build
(android-app.yml, scripts/build-release.sh) to download, check and bundle. Versions without a pinned signer (run and
sha256 both null) are left out: the app reads there but can't sign. A half-pinned signer, two versions with one lib, or a
lib name the app wouldn't look for is an error. With --unpinned: "<version> <names_rev> <names_source_lez_tag> <lez_tag>
<artifact> <lib>" for each signer still to build (signer-build.yml)."""
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
t = json.load(open(os.path.join(HERE, "..", "app", "lez-versions.json")))
libs, out = set(), []
for tag, v in t["versions"].items():
    s = v.get("signer") or {}
    if not s:
        continue
    if not re.fullmatch(r"libnames0[0-9]*\.so", s.get("lib", "")) or s["lib"] in libs:
        sys.exit("lez-versions.json: %s's signer lib %r isn't libnames0<n>.so or is used twice" % (tag, s.get("lib")))
    libs.add(s["lib"])
    pinned = (s.get("run"), s.get("sha256"))
    if (pinned[0] is None) != (pinned[1] is None):
        sys.exit("lez-versions.json: %s's signer has a run without a sha256 or the other way round" % tag)
    if "--unpinned" in sys.argv:
        if pinned[0] is None:
            out.append(" ".join([tag, s["names_rev"], s["names_source_lez_tag"], v["lez_tag"], s["artifact"], s["lib"]]))
    elif pinned[0] is not None:
        if not re.fullmatch(r"[0-9a-f]{64}", s["sha256"]) or not str(s["run"]).isdigit():
            sys.exit("lez-versions.json: %s's signer pin is malformed" % tag)
        out.append(" ".join([tag, s["lib"], str(s["run"]), s["artifact"], s["sha256"]]))
if not out and "--unpinned" not in sys.argv:
    sys.exit("lez-versions.json pins no signer at all")
print("\n".join(out))
