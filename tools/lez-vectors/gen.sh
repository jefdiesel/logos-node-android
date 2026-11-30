#!/bin/sh
# Golden vectors for one LEZ version of app/lez-versions.json, from the real crates at its tag:
#   tools/lez-vectors/gen.sh v0.4.1        -> tests/vectors/lez-v0.4.1.json
# Builds outside the repository (WORK, default a temp folder). Also checks that every prefix the table gives for that
# version is a literal in the LEZ source at the tag, and that a version the table calls unkeyed has no KeyedMessage.
# Heavy (it compiles the LEZ state machine): run it on a build machine, not a laptop.
set -eu
TAG=${1:?usage: gen.sh <lez tag from app/lez-versions.json>}
HERE=$(cd "$(dirname "$0")" && pwd); REPO=$(cd "$HERE/../.." && pwd)
WORK=${WORK:-${TMPDIR:-/tmp}/lez-vectors-$TAG}
FEATURE=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["versions"][sys.argv[2]]["vectors_feature"])' "$REPO/app/lez-versions.json" "$TAG")
mkdir -p "$WORK/src" "$REPO/tests/vectors"
sed -e "s/@TAG@/$TAG/g" -e "s/@FEATURE@/$FEATURE/" "$HERE/Cargo.toml.in" > "$WORK/Cargo.toml"
cp "$HERE/src/main.rs" "$WORK/src/main.rs"
[ -d "$WORK/lez/.git" ] || git clone -q --depth 1 --branch "$TAG" https://github.com/logos-blockchain/logos-execution-zone.git "$WORK/lez"
python3 -I "$HERE/check_prefixes.py" "$REPO/app/lez-versions.json" "$TAG" "$WORK/lez"
# the crates' own toolchain and third-party versions (their Cargo.lock), so the build is the one LEZ tested at that tag
cp "$WORK/lez/rust-toolchain.toml" "$WORK/rust-toolchain.toml"
[ -f "$WORK/Cargo.lock" ] || cp "$WORK/lez/Cargo.lock" "$WORK/Cargo.lock"
(cd "$WORK" && RISC0_SKIP_BUILD=1 LEZ_TAG="$TAG" cargo run -q -j "${JOBS:-4}") > "$REPO/tests/vectors/lez-$TAG.json.tmp"
python3 -I -c 'import json,sys; json.load(open(sys.argv[1]))' "$REPO/tests/vectors/lez-$TAG.json.tmp"
mv "$REPO/tests/vectors/lez-$TAG.json.tmp" "$REPO/tests/vectors/lez-$TAG.json"
echo "wrote tests/vectors/lez-$TAG.json"
