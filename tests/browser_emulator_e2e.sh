#!/usr/bin/env bash
# The LNS Browser on an Android emulator (android-app.yml, job browser-e2e). Installs the debug APK, opens the
# Browser screen with an address and reads the screen back (uiautomator):
#   1. lns://helloworld, a real site on our LEZ 0.4 (its page is on chain): shown, "On chain".
#   2. an unregistered name on the real chain: the one line "There's no site at lns://NAME".
#   3. lns://jef, a real Storage site, with no Storage node: logged only (the public gateway rewrites HTML, so
#      its bytes never match the pinned hash and the page is refused).
#   Then against tests/browser_fixture.py (a stand-in LEZ 0.4 RPC and Storage node, reached over adb reverse):
#   4. fixsite with the right bytes: shown, "Verified", the page's marker in the page the WebView holds.
#   5. fixsite with one byte changed (same name, same path): refused, no page, marker absent.
#   6. fixnosite (registered, no site) and fixnobody (unregistered): the same one line, name aside.
#   7. every control has a TalkBack label; the browser ran in its own process, without the wallet's.
# The page itself is read from the debug build's WebView devtools socket (its title): uiautomator sees no text
# inside a WebView with JavaScript off.
# Needs: adb with a booted emulator, APK (or one apk/*.apk), python3 with argon2-cffi and cryptography, OUT.
set -uo pipefail
cd "$(dirname "$0")/.."
PKG=io.github.jefdiesel.logosnode
ACT="$PKG/.BrowserActivity"
OUT=${OUT:-$PWD/browser-e2e}
APK=${APK:-$(ls apk/*.apk 2>/dev/null | head -1)}
RPC_PORT=18601
ST_PORT=18602
WAIT=${WAIT:-240}
mkdir -p "$OUT"
FAILS=0
pass() { echo "PASS: $*"; }
fail() { echo "FAIL: $*"; FAILS=$((FAILS + 1)); }

[ -f "$APK" ] || { echo "no APK"; exit 1; }
adb wait-for-device
echo "abilist: $(adb shell getprop ro.product.cpu.abilist | tr -d '\r')"
echo "WebView: $(adb shell dumpsys webviewupdate 2>/dev/null | grep -m1 -i 'Current WebView package' | tr -d '\r')"
adb root >/dev/null 2>&1; sleep 4; adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done
adb install -r -g "$APK" || { echo "install failed"; exit 1; }
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb logcat -c
adb logcat -v time > "$OUT/logcat.txt" 2>&1 &
LOGCAT=$!

python3 tests/browser_fixture.py "$RPC_PORT" "$ST_PORT" "$OUT/fixture" > "$OUT/fixture.log" 2>&1 &
FIX=$!
trap 'kill $LOGCAT $FIX 2>/dev/null' EXIT
for _ in $(seq 60); do grep -q "^fixture:" "$OUT/fixture.log" && break; sleep 1; done
grep -q "^fixture:" "$OUT/fixture.log" || { cat "$OUT/fixture.log"; echo "fixture did not start"; exit 1; }

app_sh() { adb shell "run-as $PKG sh -c '$1'"; }
put_file() { adb shell "run-as $PKG sh -c 'mkdir -p files/wallet && cat > files/wallet/$1'" < "$2"; }

# Every text and content-desc on screen, one per line, as "T|text" / "D|desc" / "C|class".
screen() {
  python3 - "$1" <<'EOF'
import sys, xml.etree.ElementTree as E
try:
    root = E.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit(0)
for n in root.iter("node"):
    if n.get("class"): print("C|" + n.get("class"))
    if n.get("text"): print("T|" + n.get("text"))
    if n.get("content-desc"): print("D|" + n.get("content-desc"))
EOF
}

dump() {  # dump <case>: the screen now, into $OUT/<case>.xml and .txt
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb exec-out cat /sdcard/ui.xml > "$OUT/$1.xml" 2>/dev/null
  screen "$OUT/$1.xml" > "$OUT/$1.txt"
}

open_url() {  # open_url <address>: a fresh Browser screen (no in-memory cache), verified-file cache emptied
  adb shell am force-stop "$PKG"
  app_sh "rm -rf cache/lns-verified"
  adb shell am start -W -n "$ACT" --es initial_url "$1" > /dev/null
}

wait_for() {  # wait_for <case> <line ...>: until one of the lines (exact, "T|..."/"D|...") is on screen
  local c=$1; shift
  local t=0
  while [ $t -lt "$WAIT" ]; do
    dump "$c"
    for want in "$@"; do grep -qxF -- "$want" "$OUT/$c.txt" && { adb exec-out screencap -p > "$OUT/$c.png"; return 0; }; done
    sleep 3; t=$((t + 3))
  done
  adb exec-out screencap -p > "$OUT/$c.png"
  echo "  (after ${WAIT}s the screen had:)"; sed 's/^/    /' "$OUT/$c.txt" | head -40
  return 1
}

has() { grep -qxF -- "$2" "$OUT/$1.txt"; }
page_title() {  # page_title <case>: "title|url" of each page in the browser's WebView, into $OUT/<case>.pages
  local pid; pid=$(adb shell pidof "$PKG:browser" | tr -d '\r')
  : > "$OUT/$1.pages"
  [ -n "$pid" ] || return 0
  adb forward --remove tcp:9223 >/dev/null 2>&1
  adb forward tcp:9223 "localabstract:webview_devtools_remote_$pid" >/dev/null 2>&1 || return 0
  python3 -c 'import json, urllib.request
for p in json.load(urllib.request.urlopen("http://127.0.0.1:9223/json", timeout=10)): print(p.get("title", "") + "|" + p.get("url", ""))' > "$OUT/$1.pages" 2>/dev/null
  return 0
}
page_dom() {  # page_dom <case>: URL|, TITLE| and TEXT| (the document's text) of the WebView's page, into $OUT/<case>.dom
  local pid; pid=$(adb shell pidof "$PKG:browser" | tr -d '\r')
  : > "$OUT/$1.dom"
  [ -n "$pid" ] || return 0
  adb forward --remove tcp:9223 >/dev/null 2>&1
  adb forward tcp:9223 "localabstract:webview_devtools_remote_$pid" >/dev/null 2>&1 || return 0
  python3 tests/browser_devtools.py 127.0.0.1:9223 > "$OUT/$1.dom" 2> "$OUT/$1.dom.err"
  return 0
}
dom_has() { grep '^TEXT|' "$OUT/$1.dom" | grep -qF -- "$2"; }
has_part() { grep -qF -- "$2" "$OUT/$1.txt"; }
NO_SITE_RE="^T\|There's no site at lns://"
REFUSED=("T|Unverified file refused" "T|Could not open site" "T|Page not found")

# ---- 1. the real chain: helloworld (on-chain page) ----
rm -f "$OUT/fixture/tamper"
app_sh "rm -f files/wallet/wallet-net04-config.json files/wallet/lns-browser-settings.json"
open_url "lns://helloworld"
if wait_for real-helloworld "T|On chain" "T|Verified" "${REFUSED[@]}"; then
  if has real-helloworld "T|On chain" || has real-helloworld "T|Verified"; then
    sleep 3; page_dom real-helloworld
    echo "INFO: helloworld page: $(grep -E '^(URL|TITLE)\|' "$OUT/real-helloworld.dom" | tr '\n' ' ')"
    if has real-helloworld "C|android.webkit.WebView" && dom_has real-helloworld "This page lives directly on the Logos Execution Zone"; then
      pass "lns://helloworld (real, LEZ 0.4): the page's own text is in the WebView, badge $(grep -xE 'T\|(On chain|Verified)' "$OUT/real-helloworld.txt" | cut -c3-)"
    else
      fail "lns://helloworld: badge, but the page's text is not in the WebView: $(cut -c1-300 "$OUT/real-helloworld.dom" | tr '\n' ' ')"
    fi
  else
    fail "lns://helloworld refused: $(grep '^T|' "$OUT/real-helloworld.txt" | tr '\n' ' ')"
  fi
else
  fail "lns://helloworld: nothing after ${WAIT}s"
fi

# ---- 2. the real chain: an unregistered name ----
NOBODY="lnse2e-nobody-$(date +%s)"
open_url "lns://$NOBODY"
if wait_for real-nobody "T|There's no site at lns://$NOBODY" "${REFUSED[@]}" && has real-nobody "T|There's no site at lns://$NOBODY"; then
  ! has real-nobody "C|android.webkit.WebView" && ! grep -qxE 'T\|(Verified|Unverified|On chain)' "$OUT/real-nobody.txt" \
    && pass "unregistered $NOBODY (real chain): the one line, no page, no badge" || fail "unregistered: more than the one line"
else
  fail "unregistered $NOBODY (real chain): not the no-site line"
fi

# ---- 3. the real chain: a Storage site with no Storage node (logged only) ----
open_url "lns://jef"
wait_for real-jef "T|Verified" "T|On chain" "${REFUSED[@]}" >/dev/null
echo "INFO: lns://jef with no Storage node: $(grep '^T|' "$OUT/real-jef.txt" | cut -c3- | tr '\n' ' ' | cut -c1-300)"

# ---- the fixture chain and Storage node ----
adb reverse "tcp:$RPC_PORT" "tcp:$RPC_PORT" >/dev/null
adb reverse "tcp:$ST_PORT" "tcp:$ST_PORT" >/dev/null
printf '{"rpc_url": "http://127.0.0.1:%s/"}' "$RPC_PORT" > "$OUT/net04.json"
printf '{"storage_url": "http://127.0.0.1:%s/api/storage/v1"}' "$ST_PORT" > "$OUT/browser-settings.json"
put_file wallet-net04-config.json "$OUT/net04.json"
put_file lns-browser-settings.json "$OUT/browser-settings.json"
MARKER="LNS-FIXTURE-PAGE-7Q2"
TAMPERED="LNS-FIXTURE-PAGE-8Q2"

# ---- 4. good bytes ----
open_url "lns://fixsite"
if wait_for fix-good "T|Verified" "${REFUSED[@]}" && has fix-good "T|Verified"; then
  sleep 3; dump fix-good
  has fix-good "C|android.webkit.WebView" || fail "fixsite: Verified but no page"
  page_title fix-good
  if grep -q "^$MARKER|" "$OUT/fix-good.pages"; then pass "fixsite, right bytes: Verified, the page is in the WebView ($(head -1 "$OUT/fix-good.pages"))"
  else fail "fixsite, right bytes: Verified but the page isn't in the WebView: $(tr '\n' ' ' < "$OUT/fix-good.pages")"; fi
  grep -q "network/stream tamper=0" "$OUT/fixture/storage.log" || fail "fixsite: the Storage node was not asked"
else
  fail "fixsite, right bytes: not Verified"
fi

# ---- 5. one byte changed, same name and path ----
touch "$OUT/fixture/tamper"
open_url "lns://fixsite"
if wait_for fix-tampered "T|Verified" "${REFUSED[@]}" && has fix-tampered "T|Unverified file refused"; then
  page_title fix-tampered
  if ! has fix-tampered "C|android.webkit.WebView" && ! grep -qE "$TAMPERED|$MARKER" "$OUT/fix-tampered.pages" \
     && ! has fix-tampered "T|Verified"; then
    pass "fixsite, one byte changed: refused, nothing of the page shown ($(grep -m1 'refused from' "$OUT/fix-tampered.txt" | cut -c3- | cut -c1-120))"
  else
    fail "fixsite, one byte changed: refused, but page content or a Verified badge is on screen"
  fi
  grep -q "tamper=1" "$OUT/fixture/storage.log" || fail "fixsite tampered: the Storage node was not asked"
else
  fail "fixsite, one byte changed: NOT refused: $(grep '^T|' "$OUT/fix-tampered.txt" | tr '\n' ' ' | cut -c1-200)"
fi
rm -f "$OUT/fixture/tamper"

# ---- 6. no site and unregistered: one identical line ----
for n in fixnosite fixnobody; do
  open_url "lns://$n"
  if wait_for "fix-$n" "T|There's no site at lns://$n" "${REFUSED[@]}" && has "fix-$n" "T|There's no site at lns://$n"; then
    lines=$(grep -c '^T|' "$OUT/fix-$n.txt")
    ! has "fix-$n" "C|android.webkit.WebView" && ! grep -qxE 'T\|(Verified|Unverified|On chain)' "$OUT/fix-$n.txt" \
      && pass "lns://$n: the one line" || fail "lns://$n: page or badge beside the line"
  else
    fail "lns://$n: not the no-site line"
  fi
done
# the screens differ only in the name
diff <(grep -E '^T\|' "$OUT/fix-fixnosite.txt" | sed 's/fixnosite/NAME/g' | grep -v '^T|lns://') \
     <(grep -E '^T\|' "$OUT/fix-fixnobody.txt" | sed 's/fixnobody/NAME/g' | grep -v '^T|lns://') >/dev/null \
  && pass "no site and unregistered: identical screens, name aside" || fail "no site and unregistered screens differ"
grep -q getAccountView "$OUT/fixture/rpc.log" || fail "the fixture RPC was never asked"

# ---- 7. TalkBack labels on the controls ----
for d in "D|Back to wallet" "D|LNS address" "D|Open address" "D|Back" "D|Forward" "D|Reload page"; do
  has fix-good "$d" || fail "no TalkBack label '${d#D|}'"
done
python3 - "$OUT/fix-good.xml" <<'EOF' && pass "every clickable control has a label" || fail "a clickable control has no label"
import sys, xml.etree.ElementTree as E
bad = [n.get("class") + " " + n.get("bounds") for n in E.parse(sys.argv[1]).getroot().iter("node")
       if n.get("package") == "io.github.jefdiesel.logosnode" and n.get("clickable") == "true"
       and "WebView" not in (n.get("class") or "") and not (n.get("text") or n.get("content-desc"))]
print("\n".join(bad))
sys.exit(1 if bad else 0)
EOF

adb shell pidof "$PKG:wallet" > /dev/null && fail "the browser started the wallet's process" \
  || pass "the browser ran in its own process, the wallet's never started"
grep -E "Process: $PKG|Fatal signal.*:browse" "$OUT/logcat.txt" | head -20 | grep . && fail "a crash in logcat" || true
echo
[ "$FAILS" = 0 ] && { echo "browser e2e: all passed"; exit 0; } || { echo "browser e2e: $FAILS failed"; exit 1; }
