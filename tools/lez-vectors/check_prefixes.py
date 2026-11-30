"""check_prefixes.py <lez-versions.json> <tag> <LEZ source at that tag>: every prefix the table gives for the version is a
byte-string literal in the source (b"<prefix>"), and a version without keyed signing has no KeyedMessage literal."""
import json, os, sys

table, tag, src = sys.argv[1], sys.argv[2], sys.argv[3]
v = json.load(open(table))["versions"][tag]
text = []
for root, dirs, files in os.walk(src):
    dirs[:] = [d for d in dirs if d not in (".git", "target")]
    for f in files:
        if f.endswith(".rs"):
            with open(os.path.join(root, f), encoding="utf-8", errors="replace") as fh:
                text.append(fh.read())
text = "\n".join(text)
bad = []
for key in ("message_prefix_public", "keyed_prefix_public", "keyed_prefix_privacy", "public_id_prefix", "public_id_key_prefix", "pda_prefix"):
    p = v.get(key)
    if p and 'b"' + p not in text:
        bad.append("%s %r is not in the source at %s" % (key, p, tag))
if not v.get("keyed_prefix_public") and "KeyedMessage/" in text:
    bad.append("the table says %s signs the plain message hash, but the source has a KeyedMessage prefix" % tag)
for key in ("chain_rpc", "zone_rpc"):
    m = v.get(key)
    if m and 'name = "%s"' % m not in text:
        bad.append("%s %r is not an RPC method at %s" % (key, m, tag))
if bad:
    sys.exit("\n".join(bad))
print("prefixes and RPC names for %s match the source" % tag)
