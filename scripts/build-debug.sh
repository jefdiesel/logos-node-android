#!/bin/bash
# scripts/build-debug.sh [out-dir]
#
# A DEBUG APK for the emulator journeys (tests/android-journeys/): the same pinned node, messaging and signer
# binaries as build-release.sh, the same commit-as-committed build, but signed with the public debug key and
# debuggable (so a journey can drive the wallet's page over WebView devtools and read the app's files with run-as).
# Never for a phone you use: a debug build can't update over the release build (different key) and is debuggable.
#
# On the MacBook, only through laptop-build.sh:
#   ANDROID_HOME=/Volumes/Bitcoin/logos-build/android-sdk ~/logos/laptop-build.sh scripts/build-debug.sh <out-dir>
set -euo pipefail
say() { printf '%s\n' "$*"; }
fail() { printf 'build-debug: %s\n' "$*" >&2; exit 1; }
REPO=$(git -C "$(dirname "$0")" rev-parse --show-toplevel 2>/dev/null) || fail "run it from a checkout of logos-node-android"
OUT=${1:-${TMPDIR:-/tmp}/logos-debug-out}
GRADLE_VERSION=8.14.3
BUILD_TOOLS=36.0.0
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

command -v gh >/dev/null && gh auth status >/dev/null 2>&1 || fail "gh must be installed and signed in (it downloads the pinned CI artifacts)"
command -v unzip >/dev/null || fail "unzip is needed"
[ -n "${ANDROID_HOME:-}" ] || fail "set ANDROID_HOME to the Android SDK (on the MacBook: /Volumes/Bitcoin/logos-build/android-sdk)"
case "$ANDROID_HOME" in "$HOME"/*|/Users/*) [ "$(uname)" = Darwin ] && fail "ANDROID_HOME is on the internal disk; put the SDK on /Volumes/Bitcoin" ;; esac
if [ ! -d "$ANDROID_HOME/platforms/android-36" ] || [ ! -x "$ANDROID_HOME/build-tools/$BUILD_TOOLS/apksigner" ]; then
  SDKM=$(command -v sdkmanager || echo "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager")
  [ -x "$SDKM" ] || fail "ANDROID_HOME lacks platform 36 or build-tools $BUILD_TOOLS, and no sdkmanager to install them"
  say "== installing platform 36 and build-tools $BUILD_TOOLS into $ANDROID_HOME"
  set +o pipefail                                   # (`yes` ends on SIGPIPE when sdkmanager is done)
  yes | "$SDKM" --sdk_root="$ANDROID_HOME" --install "platforms;android-36" "build-tools;$BUILD_TOOLS" >/dev/null || true
  set -o pipefail
  [ -d "$ANDROID_HOME/platforms/android-36" ] && [ -x "$ANDROID_HOME/build-tools/$BUILD_TOOLS/apksigner" ] \
    || fail "sdkmanager didn't install platform 36 and build-tools $BUILD_TOOLS into $ANDROID_HOME"
fi
BT="$ANDROID_HOME/build-tools/$BUILD_TOOLS"

# ---- 2. the commit, in a folder of its own -------------------------------------------------------------------------
COMMIT=$(git -C "$REPO" rev-parse HEAD)
[ -z "$(git -C "$REPO" status --porcelain --untracked-files=no)" ] \
  || say "note: this checkout has uncommitted changes; they are NOT in this build (it is built from $COMMIT as committed)"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/logos-debug.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/src"
git -C "$REPO" archive "$COMMIT" | tar -x -C "$WORK/src"
cd "$WORK/src"
say "== building commit $COMMIT in $WORK/src"

# ---- 3. the pinned binaries (as android-app.yml) -------------------------------------------------------------------
REPO_GH=jefdiesel/logos-node-android
J=android/app/src/main/jniLibs/arm64-v8a
mkdir -p "$J"
prop() { sed -n "s/^$2=//p" "$1" | tr -d '[:space:]'; }
VARIANT=$(prop android/node.properties variant); VERSION=$(prop android/node.properties version)
NODE_RUN=$(prop android/node.properties run); NODE_SHA=$(prop android/node.properties "$VARIANT.sha256")
case "$VARIANT" in patched) NAME="logos-blockchain-node-android-arm64-$VERSION-patched" ;;
                   api) NAME="logos-blockchain-node-android-arm64-$VERSION-api" ;;
                   gate) NAME="logos-blockchain-node-android-arm64-$VERSION-gate" ;;
                   unpatched) NAME="logos-blockchain-node-android-arm64-$VERSION" ;;
                   *) fail "android/node.properties: variant must be api, gate, patched or unpatched, not '$VARIANT'" ;; esac
gh run download "$NODE_RUN" -R "$REPO_GH" -n "$NAME" -D "$WORK/dl"
[ "$(sha256 "$WORK/dl/logos-blockchain-node")" = "$NODE_SHA" ] || fail "$NAME from run $NODE_RUN doesn't match the pinned sha256"
cp "$WORK/dl/logos-blockchain-node" "$J/liblogosnode.so"

MSG_RUN=$(tr -d '[:space:]' < android/messaging-run.txt)
gh run download "$MSG_RUN" -R "$REPO_GH" -p 'logos-delivery-android-arm64-*' -D "$WORK/wdl"
W=$(ls -d "$WORK"/wdl/logos-delivery-android-arm64-* 2>/dev/null | awk 'NR==1' || true)
[ -n "$W" ] || fail "waku-build run $MSG_RUN has no messaging artifact"
while read -r sum name; do
  [ -n "$name" ] || continue
  [ "$(sha256 "$W/$name")" = "$sum" ] || fail "messaging file $name from run $MSG_RUN doesn't match android/messaging.sha256"
  if [ "$name" = waku-runner ]; then cp "$W/waku-runner" "$J/libwakurunner.so"; else cp "$W/$name" "$J/"; fi
done < android/messaging.sha256

# the LEZ signers app/lez-versions.json pins, one per LEZ version that has one
python3 tools/lez-signers.py > "$WORK/signers.txt" || fail "app/lez-versions.json's signer pins can't be read"
while read -r ver lib run artifact sha; do
  rm -rf "$WORK/sdl"; gh run download "$run" -R "$REPO_GH" -n "$artifact" -D "$WORK/sdl"
  [ "$(sha256 "$WORK/sdl/names")" = "$sha" ] || fail "the $ver signer from run $run doesn't match the pinned sha256"
  grep -q ', bare, ' "$WORK/sdl/BUILD.txt" || fail "the pinned $ver signer is not the bare build"
  cp "$WORK/sdl/names" "$J/$lib"
done < "$WORK/signers.txt"

# ---- 4. build ------------------------------------------------------------------------------------------------------
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-${TMPDIR:-/tmp}/logos-release-gradle-home}
mkdir -p "$GRADLE_USER_HOME"
export ANDROID_USER_HOME=${ANDROID_USER_HOME:-${TMPDIR:-/tmp}/logos-debug-android-home}; mkdir -p "$ANDROID_USER_HOME"
GRADLE=$(command -v gradle || true)
GV=$([ -n "$GRADLE" ] && "$GRADLE" --version 2>/dev/null || true)
if ! printf '%s\n' "$GV" | grep -qx "Gradle $GRADLE_VERSION"; then
  G="$GRADLE_USER_HOME/dist/gradle-$GRADLE_VERSION"
  if [ ! -x "$G/bin/gradle" ]; then
    say "== downloading Gradle $GRADLE_VERSION into $GRADLE_USER_HOME/dist"
    mkdir -p "$GRADLE_USER_HOME/dist"
    Z="$GRADLE_USER_HOME/dist/gradle-$GRADLE_VERSION-bin.zip"
    curl -fsSL -o "$Z" "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
    want=$(curl -fsSL "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip.sha256" | tr -d '[:space:]')
    [ "$(sha256 "$Z")" = "$want" ] || { rm -f "$Z"; fail "the Gradle download doesn't match its published sha256"; }
    unzip -q -o "$Z" -d "$GRADLE_USER_HOME/dist" && rm -f "$Z"
  fi
  GRADLE="$G/bin/gradle"
fi
say "== assembleDebug (node $VERSION, $VARIANT)"
(cd android && "$GRADLE" --no-daemon assembleDebug \
  -PnodeVersion="$VERSION" -PnodeSha256="$NODE_SHA" -PnodeVariant="$VARIANT")

# ---- 5. copy it out ------------------------------------------------------------------------------------------------
A=android/app/build/outputs/apk/debug/app-debug.apk
[ -f "$A" ] || fail "no $A"
mkdir -p "$OUT"
cp "$A" "$OUT/logos-node-debug.apk"
echo "commit $COMMIT" > "$OUT/logos-node-debug.txt"
say "== done: $OUT/logos-node-debug.apk (commit $COMMIT)"
