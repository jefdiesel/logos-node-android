#!/usr/bin/env bash
# The LNS Browser on an Android emulator (android-app.yml, job browser-e2e). Installs the APK (the debug build, or
# the release-type `e2e` build), opens the Browser screen with an address and reads the screen back (uiautomator)
# and the page itself (its text, over the WebView devtools socket: tests/browser_devtools.py):
#   1. lns://helloworld, a real site on our LEZ 0.4 (its page is on chain): "On chain", and the page's own text.
#   2. an unregistered name on the real chain: the one line "There's no site at lns://NAME".
#   3. lns://web, a real Storage site, with no Storage node: every file from the public gateway's raw route
#      (https://web.lnsweb.online/.lns/raw/<cid>), "Verified", and the page's own text.
#   Then against tests/browser_fixture.py (a stand-in LEZ 0.4 RPC, Storage node and gateway raw route, over adb reverse):
#   4. fixsite with the right bytes: shown, "Verified", the page's marker in the page the WebView holds.
#   5. fixsite with one byte changed (same name, same path): refused, no page, marker absent.
#   6. fixraw (not on the Storage node; the stand-in gateway's raw route has it): "Verified", its marker shown;
#      then with one byte of its raw page changed: refused, nothing shown.
#   7. fixnosite (registered, no site) and fixnobody (unregistered): the same one line, name aside.
#   8. every control has a TalkBack label; the browser ran in its own process, without the wallet's.
#   9. video (fixvideo, fixbigvideo; clips from $MEDIA_DIR, made with ffmpeg in CI): a same-site <video autoplay muted>
#      is a tap-to-play player with its size shown (no autoplay, preload none, nothing downloaded before the tap, also
#      not through an <img> naming the file); an outside <video> is a line, not a player; after a tap on the player
#      the clip is downloaded, checked and plays; with one byte changed it is refused on screen and never plays; with
#      the cap at 1 MB a 2.5 MB file of known size is a line instead of a player, and one of unknown size is cut off
#      at the cap after the tap and never plays. The player's state is read with devtools JavaScript (tests only).
#  10. members-only pages (LNS gate v1, fixgate, bytes from the real publisher): the public page as usual; a members'
#      page with no wallet open: "Unlock your wallet…"; then (debug builds: the wallet unlocked through its page) no
#      ticket: "Members only"; a ticket that ended: "Your ticket ended on <date>…"; a live ticket: the page and its
#      encrypted stylesheet, no prompt, no plain text on disk or in logcat; one byte changed: refused; wallet locked
#      again: the unlock panel. Every control on the panels has a label.
# uiautomator sees no text inside a WebView with JavaScript off, so the page is read over devtools (on in debug
# builds and in the `e2e` build only). A non-debuggable build has no run-as: the emulator's root shell writes the
# app's files instead.
# Needs: adb with a booted emulator, APK (or one apk/*.apk), python3 with argon2-cffi and cryptography, OUT, and
# MEDIA_DIR with clip.mp4 for case 9.
set -uo pipefail
cd "$(dirname "$0")/.."
PKG=io.github.jefdiesel.logosnode
ACT="$PKG/.BrowserActivity"
OUT=${OUT:-$PWD/browser-e2e}
APK=${APK:-$(ls apk/*.apk 2>/dev/null | head -1)}
RPC_PORT=18601
ST_PORT=18602
GW_PORT=18603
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

mkdir -p "$OUT/fixture/media"
if [ -n "${MEDIA_DIR:-}" ] && [ -f "$MEDIA_DIR/clip.mp4" ]; then cp "$MEDIA_DIR/clip.mp4" "$OUT/fixture/media/"; fi
python3 tests/browser_fixture.py "$RPC_PORT" "$ST_PORT" "$OUT/fixture" "$GW_PORT" > "$OUT/fixture.log" 2>&1 &
FIX=$!
trap 'kill $LOGCAT $FIX 2>/dev/null' EXIT
for _ in $(seq 60); do grep -q "^fixture:" "$OUT/fixture.log" && break; sleep 1; done
grep -q "^fixture:" "$OUT/fixture.log" || { cat "$OUT/fixture.log"; echo "fixture did not start"; exit 1; }

if adb shell "run-as $PKG true" > /dev/null 2>&1; then
  echo "build: debuggable (run-as)"
  app_sh() { adb shell "run-as $PKG sh -c '$1'"; }
  put_file() { adb shell "run-as $PKG sh -c 'mkdir -p files/wallet && cat > files/wallet/$1'" < "$2"; }
else
  # not debuggable (the release-type e2e build): the emulator's root shell, in the app's own folder; new files take
  # that folder's SELinux label, and are handed to the app's user
  APPDIR=/data/data/$PKG
  APPUID=$(adb shell stat -c %u "$APPDIR" | tr -d '\r')
  echo "build: not debuggable (root shell, app uid $APPUID)"
  [ -n "$APPUID" ] || { echo "no app folder"; exit 1; }
  app_sh() { adb shell "cd $APPDIR && sh -c '$1'"; }
  put_file() { adb shell "mkdir -p $APPDIR/files/wallet && cat > $APPDIR/files/wallet/$1 && chown -R $APPUID:$APPUID $APPDIR/files" < "$2"; }
fi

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

# ---- 3. the real chain: a Storage site with no Storage node, from the gateway's raw route ----
open_url "lns://web"
if wait_for real-web "T|Verified" "T|On chain" "${REFUSED[@]}" && has real-web "T|Verified"; then
  sleep 3; page_dom real-web
  if has real-web "C|android.webkit.WebView" && dom_has real-web "LNS web: the lns:// protocol"; then
    pass "lns://web (real Storage site, no Storage node): Verified from the gateway's raw route, the page's own text shown"
  else
    fail "lns://web: Verified, but the page's text is not in the WebView: $(cut -c1-300 "$OUT/real-web.dom" | tr '\n' ' ')"
  fi
else
  fail "lns://web (real Storage site, no Storage node): not Verified: $(grep '^T|' "$OUT/real-web.txt" | cut -c3- | tr '\n' ' ' | cut -c1-300)"
fi

# ---- the fixture chain and Storage node ----
adb reverse "tcp:$RPC_PORT" "tcp:$RPC_PORT" >/dev/null
adb reverse "tcp:$ST_PORT" "tcp:$ST_PORT" >/dev/null
adb reverse "tcp:$GW_PORT" "tcp:$GW_PORT" >/dev/null
printf '{"rpc_url": "http://127.0.0.1:%s/"}' "$RPC_PORT" > "$OUT/net04.json"
printf '{"storage_url": "http://127.0.0.1:%s/api/storage/v1", "gateway_raw_url": "http://127.0.0.1:%s/{name}/.lns/raw/{cid}"}' \
  "$ST_PORT" "$GW_PORT" > "$OUT/browser-settings.json"
put_file wallet-net04-config.json "$OUT/net04.json"
put_file lns-browser-settings.json "$OUT/browser-settings.json"
MARKER="LNS-FIXTURE-PAGE-7Q2"
TAMPERED="LNS-FIXTURE-PAGE-8Q2"

# ---- 4. good bytes ----
open_url "lns://fixsite"
if wait_for fix-good "T|Verified" "${REFUSED[@]}" && has fix-good "T|Verified"; then
  sleep 3; dump fix-good
  has fix-good "C|android.webkit.WebView" || fail "fixsite: Verified but no page"
  page_dom fix-good
  if dom_has fix-good "This page comes from the browser test's stand-in Storage node" && grep -qxF "TITLE|$MARKER" "$OUT/fix-good.dom"; then
    pass "fixsite, right bytes: Verified, the page's text is in the WebView"
  else fail "fixsite, right bytes: Verified but the page isn't in the WebView: $(cut -c1-300 "$OUT/fix-good.dom" | tr '\n' ' ')"; fi
  grep -q "network/stream tamper=0" "$OUT/fixture/storage.log" || fail "fixsite: the Storage node was not asked"
else
  fail "fixsite, right bytes: not Verified"
fi

# ---- 5. one byte changed, same name and path ----
touch "$OUT/fixture/tamper"
open_url "lns://fixsite"
if wait_for fix-tampered "T|Verified" "${REFUSED[@]}" && has fix-tampered "T|Unverified file refused"; then
  page_dom fix-tampered
  if ! has fix-tampered "C|android.webkit.WebView" && ! grep -qE "$TAMPERED|$MARKER" "$OUT/fix-tampered.dom" \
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

# ---- 6. fixraw: not on the Storage node, so from the (stand-in) gateway's raw route; then one byte changed ----
RAW_MARKER="LNS-FIXTURE-RAW-3K9"
RAW_TAMPERED="LNS-FIXTURE-RAW-4K9"
rm -f "$OUT/fixture/tamper-raw"
open_url "lns://fixraw"
if wait_for fix-raw "T|Verified" "${REFUSED[@]}" && has fix-raw "T|Verified"; then
  sleep 3; page_dom fix-raw
  if dom_has fix-raw "This page comes from the gateway's raw route" && grep -qxF "TITLE|$RAW_MARKER" "$OUT/fix-raw.dom"; then
    pass "fixraw, raw route: Verified, the page's text is in the WebView"
  else
    fail "fixraw, raw route: Verified but the page isn't in the WebView: $(cut -c1-300 "$OUT/fix-raw.dom" | tr '\n' ' ')"
  fi
  grep -q "/fixraw/.lns/raw/zDvZFixtureRawPage0001 tamper=0" "$OUT/fixture/gateway.log" || fail "fixraw: the page didn't come from the raw route"
  grep -q "zDvZFixtureRawPage0001" "$OUT/fixture/storage.log" || fail "fixraw: the Storage node was not asked first"
else
  fail "fixraw, raw route: not Verified: $(grep '^T|' "$OUT/fix-raw.txt" | tr '\n' ' ' | cut -c1-200)"
fi
touch "$OUT/fixture/tamper-raw"
open_url "lns://fixraw"
if wait_for fix-raw-tampered "T|Verified" "${REFUSED[@]}" && has fix-raw-tampered "T|Unverified file refused"; then
  page_dom fix-raw-tampered
  if ! has fix-raw-tampered "C|android.webkit.WebView" && ! grep -qE "$RAW_TAMPERED|$RAW_MARKER" "$OUT/fix-raw-tampered.dom" \
     && ! has fix-raw-tampered "T|Verified"; then
    pass "fixraw, one byte of the raw page changed: refused, nothing shown ($(grep -m1 'refused from' "$OUT/fix-raw-tampered.txt" | cut -c3- | cut -c1-120))"
  else
    fail "fixraw, one byte changed: refused, but page content or a Verified badge is on screen"
  fi
  grep -q "tamper=1" "$OUT/fixture/gateway.log" || fail "fixraw tampered: the raw route was not asked"
else
  fail "fixraw, one byte of the raw page changed: NOT refused: $(grep '^T|' "$OUT/fix-raw-tampered.txt" | tr '\n' ' ' | cut -c1-200)"
fi
rm -f "$OUT/fixture/tamper-raw"

# ---- 7. no site and unregistered: one identical line ----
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

# ---- 8. TalkBack labels on the controls ----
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

# ---- 9. video: tap to play, same site only, checked before it plays, the cap ----
cdp_setup() {  # forwards the browser's devtools socket to tcp:9224
  local pid; pid=$(adb shell pidof "$PKG:browser" | tr -d '\r')
  [ -n "$pid" ] || return 1
  adb forward --remove tcp:9224 >/dev/null 2>&1
  adb forward tcp:9224 "localabstract:webview_devtools_remote_$pid" >/dev/null 2>&1
}
cdp() { python3 tests/browser_cdp.py 127.0.0.1:9224 "$@" 2>>"$OUT/cdp.err"; }
VSTATE='(function(v){if(!v)return null;return {paused:v.paused,t:v.currentTime,played:v.played.length?v.played.end(v.played.length-1):0,err:v.error?v.error.code:0,src:v.getAttribute("src"),autoplay:v.hasAttribute("autoplay"),preload:v.getAttribute("preload"),controls:v.hasAttribute("controls")}})'
vstate() { cdp eval "$VSTATE(document.getElementById('$1'))"; }
jget() { python3 -c 'import json,sys
v=json.loads(sys.argv[1] or "null")
for k in sys.argv[2].split("."):
    v=v.get(k) if isinstance(v,dict) else None
print("" if v is None else (str(v).lower() if isinstance(v,bool) else v))' "$1" "$2" 2>/dev/null; }
tap_element() {  # tap_element <case> <element id>: a real tap (adb input) on that player's own "play" control
  # (from the screen's accessibility nodes: the player's middle can be its control bar, not the play button)
  local r b L T R B xy
  dump "$1"
  r=$(cdp rect "#$2"); [ -n "$r" ] && [ "$r" != null ] || { echo "  no element #$2"; return 1; }
  b=$(grep -o 'class="android.webkit.WebView"[^>]*bounds="[^"]*"' "$OUT/$1.xml" | grep -o 'bounds="[^"]*"' | head -1)
  read -r L T R B <<<"$(echo "$b" | tr -c '0-9' ' ')"
  [ -n "${B:-}" ] || { echo "  no WebView on screen"; return 1; }
  xy=$(python3 - "$r" "$L" "$T" "$R" "$OUT/$1.xml" <<'PY'
import json, re, sys, xml.etree.ElementTree as E
r = json.loads(sys.argv[1]); L, T, R = map(int, sys.argv[2:5]); s = (R - L) / r["vw"]
x0, y0 = L + r["x"] * s, T + r["y"] * s
x1, y1 = x0 + r["w"] * s, y0 + r["h"] * s
best = None
for n in E.parse(sys.argv[5]).getroot().iter("node"):
    if (n.get("text") or "").strip().lower() == "play" and n.get("clickable") == "true":
        a, b, c, d = map(int, re.findall(r"\d+", n.get("bounds")))
        cx, cy = (a + c) // 2, (b + d) // 2
        if x0 <= cx <= x1 and y0 <= cy <= y1:
            best = (cx, cy)
            break
print("%d %d" % (best if best else (int((x0 + x1) / 2), int((y0 + y1) / 2))) + ("" if best else " middle"))
PY
)
  echo "  tap #$2 at $xy (element $r)"
  adb shell input tap ${xy% middle}
}
answer_metered() {  # if "Download on mobile data?" comes up, answer Download (the emulator's network may be metered)
  local t=0
  while [ $t -lt 6 ]; do
    dump "$1-ask"
    if has "$1-ask" "T|Download on mobile data?"; then
      echo "INFO: $1: asked before downloading on a metered network; answering Download"
      ASKED=1
      local bb; bb=$(grep -io 'text="download"[^>]*bounds="[^"]*"' "$OUT/$1-ask.xml" | grep -o 'bounds="[^"]*"' | head -1)
      read -r a b c d <<<"$(echo "$bb" | tr -c '0-9' ' ')"
      adb shell input tap $(( (a + c) / 2 )) $(( (b + d) / 2 ))
      return 0
    fi
    sleep 2; t=$((t + 2))
  done
}
clip_gets() { gets_of zDvZFixtureVidClip001; }
gets_of() { grep -c "GET /api/storage/v1/data/$1/network/stream" "$OUT/fixture/storage.log" 2>/dev/null || true; }
play_tap() {  # play_tap <case> <element id> <cid>: tap the player until the browser asks for the file (at most 3 taps;
  # the WebView's own controls may take the first tap to show themselves), answering the metered question if asked
  local n0 n; n0=$(gets_of "$3")
  for try in 1 2 3; do
    tap_element "$1" "$2" || return 1
    answer_metered "$1"
    for _ in 1 2 3 4; do
      n=$(gets_of "$3"); [ "$n" != "$n0" ] && { echo "INFO: $1: the player asked for the file after $try tap(s)"; return 0; }
      sleep 2
    done
    dump "$1"
  done
  echo "INFO: $1: no request for the file after 3 taps"
  return 1
}

if [ ! -f "$OUT/fixture/media/clip.mp4" ]; then
  fail "video: no test clip (MEDIA_DIR/clip.mp4); case 9 not run"
else
  rm -f "$OUT/fixture/tamper-video"
  put_file lns-browser-settings.json "$OUT/browser-settings.json"
  before=$(clip_gets)
  open_url "lns://fixvideo"
  if wait_for vid "T|Verified" "${REFUSED[@]}" && has vid "T|Verified"; then
    sleep 8; dump vid; cdp_setup
    n_video=$(cdp eval 'document.querySelectorAll("video").length')
    s1=$(vstate v1)
    echo "INFO: fixvideo before the tap: $n_video video element(s); v1 $s1"
    page_dom vid
    if [ "$n_video" = 1 ] && [ "$(jget "$s1" autoplay)" = false ] && [ "$(jget "$s1" preload)" = none ] \
       && [ "$(jget "$s1" controls)" = true ] && [ "$(jget "$s1" paused)" = true ] \
       && jget "$s1" src | grep -qE '^/\.lns-media/[0-9a-f]{32}/clip\.mp4$'; then
      pass "fixvideo: one tap-to-play player (controls, preload none, no autoplay), at a per-page address"
    else
      fail "fixvideo: the player isn't the tap-to-play one: $n_video video(s), v1 $s1"
    fi
    dom_has vid "Video, " && dom_has vid "Tap play to download it" \
      && pass "fixvideo: the size is shown before playing ($(grep '^TEXT|' "$OUT/vid.dom" | grep -oE 'Video, [0-9.]+ [KM]B' | head -1))" \
      || fail "fixvideo: no size line under the player"
    dom_has vid "Video not loaded: it is not a file of this site." \
      && pass "fixvideo: the outside video is a line, not a player" || fail "fixvideo: no line for the outside video"
    [ "$(clip_gets)" = "$before" ] && ! grep -q "LnsMedia.*media /clip.mp4: verified" "$OUT/logcat.txt" \
      && pass "fixvideo: nothing downloaded before the tap (autoplay, preload and the <img> naming the file did nothing)" \
      || fail "fixvideo: the clip was downloaded before any tap"
    play_tap vid v1 zDvZFixtureVidClip001
    played=""
    for _ in $(seq 20); do
      sleep 2; s1=$(vstate v1)
      p=$(jget "$s1" played); t=$(jget "$s1" t)
      if python3 -c 'import sys; sys.exit(0 if float(sys.argv[1] or 0) > 0 or float(sys.argv[2] or 0) > 0 else 1)' "$p" "$t" 2>/dev/null; then played=1; break; fi
    done
    dump vid-played; adb exec-out screencap -p > "$OUT/vid-played.png"
    echo "INFO: v1 after the tap: $s1"
    grep "LnsMedia" "$OUT/logcat.txt" | grep -E "media /clip.mp4" | tail -3 | sed 's/^/INFO: /'
    if [ -n "$played" ] && [ "$(clip_gets)" != "$before" ] && grep -q "media /clip.mp4: verified" "$OUT/logcat.txt"; then
      pass "fixvideo: after a tap the clip was downloaded, matched its hash and played (WebView player)"
    else
      fail "fixvideo: the clip did not play after a tap: $s1"
    fi
    adb logcat -d -s chromium:V 2>/dev/null | grep -iE "media|video" | tail -5 | sed 's/^/INFO: chromium: /'
    # byte ranges from the checked copy (the clip's index is at its end), and seeking in it
    if grep -qE "LnsMedia.*media /clip.mp4: served from the checked copy, Range bytes=[1-9][0-9]*- -> 206" "$OUT/logcat.txt"; then
      [ -n "$played" ] && pass "fixvideo: a range past the start was served from the checked copy (206) and the clip played through" \
        || fail "fixvideo: ranges were served but the clip did not play"
    else
      echo "INFO: fixvideo: this WebView read the whole clip in one request (no range past the start was asked)"
    fi
    grep -qE "LnsMedia.*media /clip.mp4: served.* -> 416" "$OUT/logcat.txt" && fail "fixvideo: the player asked for a range past the end (416)"
    if [ -n "$played" ]; then
      cdp eval 'document.getElementById("v1").currentTime = 1.5' >/dev/null; sleep 3
      s1=$(vstate v1); echo "INFO: v1 after a seek to 1.5 s: $s1"
      if [ "$(jget "$s1" err)" = 0 ] && python3 -c 'import sys; sys.exit(0 if abs(float(sys.argv[1]) - 1.5) < 0.6 else 1)' "$(jget "$s1" t)" 2>/dev/null; then
        pass "fixvideo: seeking in the played clip works (no error, at 1.5 s)"
      else
        fail "fixvideo: seeking after playing failed: $s1"
      fi
    fi
  else
    fail "fixvideo: page not Verified: $(grep '^T|' "$OUT/vid.txt" | tr '\n' ' ' | cut -c1-200)"
  fi

  # one byte of the clip changed: refused on screen, never played
  touch "$OUT/fixture/tamper-video"
  open_url "lns://fixvideo"
  if wait_for vid-bad "T|Verified" "${REFUSED[@]}" && has vid-bad "T|Verified"; then
    sleep 3; dump vid-bad; cdp_setup
    play_tap vid-bad v1 zDvZFixtureVidClip001
    if wait_for vid-bad-refused "T|Video refused: it doesn't match the hash in the site's record."; then
      sleep 3; s1=$(vstate v1); echo "INFO: v1 with one byte changed: $s1"
      if [ "$(jget "$s1" played)" = 0 ] && [ "$(jget "$s1" t)" = 0 ] && grep -q "media /clip.mp4: refused" "$OUT/logcat.txt"; then
        pass "fixvideo, one byte of the clip changed: refused on screen, never played"
      else
        fail "fixvideo, one byte changed: refused, but the player shows time or played ranges: $s1"
      fi
    else
      fail "fixvideo, one byte changed: no refusal on screen: $(grep '^T|' "$OUT/vid-bad-refused.txt" | tr '\n' ' ' | cut -c1-200)"
    fi
  else
    fail "fixvideo (tampered clip): page not Verified"
  fi
  rm -f "$OUT/fixture/tamper-video"

  # the cap at 1 MB: known size over it = a line; unknown size = cut off at the cap after the tap
  printf '{"storage_url": "http://127.0.0.1:%s/api/storage/v1", "gateway_raw_url": "http://127.0.0.1:%s/{name}/.lns/raw/{cid}", "media_max_mb": 1}' \
    "$ST_PORT" "$GW_PORT" > "$OUT/browser-settings-cap1.json"
  put_file lns-browser-settings.json "$OUT/browser-settings-cap1.json"
  open_url "lns://fixbigvideo"
  if wait_for big "T|Verified" "${REFUSED[@]}" && has big "T|Verified"; then
    sleep 3; dump big; cdp_setup; page_dom big
    vb=$(vstate vb); vu=$(vstate vu)
    if [ "$vb" = null ] && dom_has big "Video not loaded: it is 2.5 MB, over this browser's 1 MB limit (Settings > Browser)."; then
      pass "fixbigvideo: a 2.5 MB file with a 1 MB cap is a line, not a player"
    else
      fail "fixbigvideo: the oversize file still has a player ($vb) or no line"
    fi
    grep -q "GET /api/storage/v1/data/zDvZFixtureVidBig0001/network/stream" "$OUT/fixture/storage.log" \
      && fail "fixbigvideo: the oversize file was downloaded" || pass "fixbigvideo: the oversize file was never downloaded"
    dom_has big "Video, size not known (up to 1 MB)." || fail "fixbigvideo: no 'size not known' line for big2.mp4"
    # on mobile data (Wi-Fi off: the emulator's cellular network, metered) a file of unknown size is asked about first
    adb shell svc wifi disable >/dev/null 2>&1; sleep 5
    echo "INFO: metered now: $(adb shell dumpsys netpolicy 2>/dev/null | grep -m1 -iE 'metered' | tr -d '\r' | cut -c1-120)"
    ASKED=0
    play_tap big vu zDvZFixtureVidBig0002
    [ "$ASKED" = 1 ] && pass "fixbigvideo: on mobile data the browser asked before downloading a file of unknown size" \
      || fail "fixbigvideo: on mobile data, no question before downloading a file of unknown size"
    adb shell svc wifi enable >/dev/null 2>&1
    if wait_for big-refused "T|Video not played: it is over this browser's 1 MB limit (Settings > Browser)."; then
      vu=$(vstate vu)
      [ "$(jget "$vu" played)" = 0 ] && [ "$(jget "$vu" t)" = 0 ] \
        && pass "fixbigvideo: a file of unknown size was cut off at the 1 MB cap after the tap, and never played" \
        || fail "fixbigvideo: cut off, but the player shows time: $vu"
      if app_sh "ls cache/lns-media 2>/dev/null" | grep -q .; then
        fail "fixbigvideo: something of the cut-off download was kept: $(app_sh 'ls cache/lns-media' | tr '\n' ' ')"
      else
        pass "fixbigvideo: nothing of the cut-off download was kept"
      fi
    else
      fail "fixbigvideo: no 'over the limit' line after the tap: $(grep '^T|' "$OUT/big-refused.txt" | tr '\n' ' ' | cut -c1-200)"
    fi
  else
    fail "fixbigvideo: page not Verified"
  fi
  put_file lns-browser-settings.json "$OUT/browser-settings.json"
fi

adb shell pidof "$PKG:wallet" > /dev/null && fail "the browser started the wallet's process" \
  || pass "the browser ran in its own process, the wallet's never started"

# ---- 10. members-only pages (LNS gate v1): fixgate, the real publisher's bytes (tests/fixtures/gate-fixture-v1.json) ----
# The wallet's ticket read is stubbed with files only: the ticket list (files/wallet/wallet-gate-tickets.json) and the
# fixture's throwaway wallet secret (files/wallet/.lez04-wallet/gate-seed). The key itself is opened by the real wallet
# code (app/gate04.py, ML-KEM-768 + AES-GCM) in the wallet's process, over the app's own IPC. No chain is asked.
GATE_PUBLIC="LNS-FIXGATE-PUBLIC-1A2"; GATE_MEMBER="LNS-FIXGATE-MEMBER-7Z9"; GATE_CSS="LNS-FIXGATE-CSS-3K8"
GATE_LOCKED="T|Unlock your wallet to open members-only pages on lns://fixgate."
GATE_NONE="T|Members only"
GATE_ENDED_RE="^T\|Your ticket ended on .*2025\. Renew to read new pages\.$"
GATE_ANY=("$GATE_LOCKED" "$GATE_NONE" "T|Verified" "T|Waiting for next publish" "T|Ticket key did not match" "${REFUSED[@]}")
rm -f "$OUT/fixture/tamper-gate"
gate_wait() {  # gate_wait <case>: until a gate panel, the page or a refusal is on screen (ended: matched by regex)
  local c=$1 t=0
  while [ $t -lt "$WAIT" ]; do
    dump "$c"
    for want in "${GATE_ANY[@]}"; do grep -qxF -- "$want" "$OUT/$c.txt" && { adb exec-out screencap -p > "$OUT/$c.png"; return 0; }; done
    grep -qE "$GATE_ENDED_RE" "$OUT/$c.txt" && { adb exec-out screencap -p > "$OUT/$c.png"; return 0; }
    sleep 3; t=$((t + 3))
  done
  echo "  (after ${WAIT}s the screen had:)"; sed 's/^/    /' "$OUT/$c.txt" | head -40
  return 1
}
no_member_text() {  # no_member_text <case>: no members' text in the WebView, on screen, in the disk cache or in logcat
  page_dom "$1"
  ! grep -qE "$GATE_MEMBER|$GATE_CSS" "$OUT/$1.dom" && ! grep -qE "$GATE_MEMBER|$GATE_CSS" "$OUT/$1.txt"
}
browser_open() {  # browser_open <address>: a fresh Browser process, leaving the wallet's process (and its unlock) alone
  local pid; pid=$(adb shell pidof "$PKG:browser" | tr -d '\r')
  [ -n "$pid" ] && adb shell kill "$pid" >/dev/null 2>&1; sleep 1
  app_sh "rm -rf cache/lns-verified"
  # a task of its own: with the wallet's screen open, a plain start only brings the app's task to the front
  # (result 3, START_TASK_TO_FRONT) and the Browser never opens; 0x18000000 = NEW_TASK | MULTIPLE_TASK
  adb shell am start -W -n "$ACT" -f 0x18000000 --es initial_url "$1" > /dev/null
}

# 10a. the public page of a gated site is an ordinary verified page
open_url "lns://fixgate/"
if wait_for gate-public "T|Verified" "${REFUSED[@]}" && has gate-public "T|Verified"; then
  sleep 3; page_dom gate-public
  dom_has gate-public "$GATE_PUBLIC" && pass "fixgate public page: Verified, its text shown" \
    || fail "fixgate public page: Verified but not shown: $(cut -c1-200 "$OUT/gate-public.dom" | tr '\n' ' ')"
else
  fail "fixgate public page: not Verified: $(grep '^T|' "$OUT/gate-public.txt" | tr '\n' ' ' | cut -c1-200)"
fi

# 10b. a members' page with no wallet open: "Unlock your wallet", an Unlock button with its label, nothing of the page
open_url "lns://fixgate/members/"
if gate_wait gate-locked && has gate-locked "$GATE_LOCKED"; then
  { has gate-locked "T|Unlock wallet" && has gate-locked "D|Open wallet to unlock"; } || fail "wallet locked: no labelled Unlock wallet button"
  ! has gate-locked "C|android.webkit.WebView" && no_member_text gate-locked \
    && pass "members' page, wallet not open: \"${GATE_LOCKED#T|}\", nothing of the page" \
    || fail "members' page, wallet not open: page content on screen"
else
  fail "members' page, wallet not open: not the unlock panel: $(grep '^T|' "$OUT/gate-locked.txt" | tr '\n' ' ' | cut -c1-200)"
fi

# 10c-e need an unlocked wallet: the test sets a PIN through the wallet page's own fetch, over the wallet WebView's
# devtools socket, which only debug builds have (WalletActivity). The e2e build stops after 10b.
wallet_js() {  # wallet_js '<expression>': evaluated in the wallet page (awaits a promise), the value as JSON
  local pid; pid=$(adb shell pidof "$PKG:wallet" | tr -d '\r')
  [ -n "$pid" ] || { echo '{"error":"no wallet process"}'; return 1; }
  adb forward --remove tcp:9225 >/dev/null 2>&1
  adb forward tcp:9225 "localabstract:webview_devtools_remote_$pid" >/dev/null 2>&1 || return 1
  python3 - "$1" <<'PYEOF'
import json, os, sys, urllib.request
sys.path.insert(0, "tests")
from browser_devtools import Ws
pages = json.load(urllib.request.urlopen("http://127.0.0.1:9225/json", timeout=10))
p = next((p for p in pages if p.get("webSocketDebuggerUrl") and "127.0.0.1:18190" in p.get("url", "")), None)
if not p:
    print(json.dumps({"error": "no wallet page", "pages": [x.get("url") for x in pages]})); sys.exit(1)
r = Ws(p["webSocketDebuggerUrl"]).call("Runtime.evaluate", {"expression": sys.argv[1], "returnByValue": True, "awaitPromise": True})
print(json.dumps(r.get("result", {}).get("value") if "exceptionDetails" not in r else {"error": r["exceptionDetails"].get("text")}))
PYEOF
}
gate_tickets() {  # gate_tickets <alive|ended|none>: the wallet's local ticket list holds that fixture ticket (or none)
  python3 - "$1" > "$OUT/gate-tickets.json" <<'PYEOF'
import json, sys
fx = json.load(open("tests/fixtures/gate-fixture-v1.json"))
rows = []
if sys.argv[1] != "none":
    t = fx["wallet"]["tickets"][sys.argv[1]]
    rows.append({"collection_id": fx["collection"], "token_id": t["tokenId"], "serial": t["serial"], "expires_ms": t["expiresMs"],
                 "sealed_b64": t["sealedB64"], "holder_key": t["holderKey"], "holding_index": t["holdingIndex"], "active": True})
print(json.dumps({"tickets": rows, "collections": {}}))
PYEOF
  put_file wallet-gate-tickets.json "$OUT/gate-tickets.json"
}
gate_unlock() {  # a fresh unlock by PIN before each case, so the wallet's idle and leave timers never decide a case
  local r; r=$(wallet_js "fetch('/api/wallet/unlock',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin:'135790'})}).then(r=>r.status)" 2>>"$OUT/cdp.err")
  [ "$r" = 200 ] || echo "INFO: unlock by PIN answered $r"
}
if adb shell "run-as $PKG true" > /dev/null 2>&1; then
  python3 -c 'import json; print(json.load(open("tests/fixtures/gate-fixture-v1.json"))["wallet"]["walletSecretHex"])' > "$OUT/gate-seed.hex"
  app_sh "mkdir -p files/wallet/.lez04-wallet"
  put_file .lez04-wallet/gate-seed "$OUT/gate-seed.hex"
  rm -f "$OUT/gate-seed.hex"
  gate_tickets none
  adb shell am start -W -n "$PKG/.WalletActivity" > /dev/null; sleep 8
fi
WALLET_UP=0
if adb shell "run-as $PKG true" > /dev/null 2>&1; then
  adb shell pidof "$PKG:wallet" > /dev/null && WALLET_UP=1
  if [ "$WALLET_UP" = 0 ] && grep -q "Fatal signal 4 (SIGILL).*ogosnode:wallet" "$OUT/logcat.txt"; then
    # the wallet's arm64 Python runs through the x86_64 image's ARM translation, which on this API level stops at an
    # instruction it doesn't know (SIGILL), before the wallet starts: a limit of the emulator image, not of the app
    echo "INFO: gate cases 10c-10g skipped on API $(adb shell getprop ro.build.version.sdk | tr -d '\r'): the wallet's process died of SIGILL under ARM translation"
  elif [ "$WALLET_UP" = 0 ]; then
    fail "the wallet's process didn't start for the gate cases"
  fi
fi
if [ "$WALLET_UP" = 1 ]; then
  SETUP=""
  for _ in $(seq 20); do
    SETUP=$(wallet_js "fetch('/api/wallet/setup',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin:'135790'})}).then(r=>r.status)" 2>>"$OUT/cdp.err")
    [ "$SETUP" = 200 ] && break; sleep 3
  done
  [ "$SETUP" = 200 ] && pass "wallet unlocked for the gate cases (a PIN set through the wallet page)" \
    || fail "couldn't unlock the wallet for the gate cases: $SETUP"
  app_sh "ls files/node 2>/dev/null" | grep -q keystore && echo "INFO: a node keystore exists; the gate seed comes from it, not the fixture's"

  # 10c. no ticket: "Members only", a Back link with its label, nothing of the page
  gate_unlock
  browser_open "lns://fixgate/members/"
  if gate_wait gate-none && has gate-none "$GATE_NONE"; then
    { has gate-none "T|Back to lns://fixgate" && has gate-none "D|Open public home page of lns://fixgate"; } || fail "no ticket: no labelled Back link"
    ! has gate-none "C|android.webkit.WebView" && no_member_text gate-none \
      && pass "members' page, no ticket: \"Members only\", nothing of the page" || fail "no ticket: page content on screen"
  else
    fail "members' page, no ticket: not Members only: $(grep '^T|' "$OUT/gate-none.txt" | tr '\n' ' ' | cut -c1-200)"
  fi

  # 10d. a ticket that ended (its key is from before the members' pages): "Your ticket ended on <date>"
  gate_tickets ended
  gate_unlock
  browser_open "lns://fixgate/members/"
  if gate_wait gate-ended && grep -qE "$GATE_ENDED_RE" "$OUT/gate-ended.txt"; then
    ! has gate-ended "C|android.webkit.WebView" && no_member_text gate-ended \
      && pass "members' page, ticket ended: \"$(grep -E "$GATE_ENDED_RE" "$OUT/gate-ended.txt" | cut -c3-)\", nothing of the page" \
      || fail "ticket ended: page content on screen"
  else
    fail "members' page, ticket ended: not the ended panel: $(grep '^T|' "$OUT/gate-ended.txt" | tr '\n' ' ' | cut -c1-200)"
  fi

  # 10e. a live ticket: the page shows with no prompt, its members-only stylesheet applied; plain text never on disk
  gate_tickets alive
  gate_unlock
  browser_open "lns://fixgate/members/"
  if gate_wait gate-open && has gate-open "T|Verified"; then
    sleep 3; page_dom gate-open
    if has gate-open "C|android.webkit.WebView" && dom_has gate-open "$GATE_MEMBER"; then
      pass "members' page, live ticket: Verified and shown, no prompt"
    else
      fail "members' page, live ticket: Verified but not shown: $(cut -c1-200 "$OUT/gate-open.dom" | tr '\n' ' ')"
    fi
    grep -q "AlertDialog\|android.app.Dialog" "$OUT/gate-open.xml" && fail "live ticket: a dialog on screen"
    W=$(cdp_setup && cdp eval "getComputedStyle(document.querySelector('.m')).fontWeight")
    [ "$W" = '"700"' ] && pass "the members-only stylesheet (encrypted, same map) applied" || fail "members-only stylesheet not applied: $W"
    app_sh "cat cache/lns-verified/* files/wallet/wallet-events.log 2>/dev/null" | grep -qE "$GATE_MEMBER|$GATE_CSS" \
      && fail "members' plain text on disk (verified-file cache or wallet log)" \
      || pass "members' plain text never on disk (ciphertext only in the verified-file cache)"
  else
    fail "members' page, live ticket: not shown: $(grep '^T|' "$OUT/gate-open.txt" | tr '\n' ' ' | cut -c1-200)"
  fi

  # 10f. one byte of the members' ciphertext changed: refused before decrypting, nothing shown
  touch "$OUT/fixture/tamper-gate"
  gate_unlock
  browser_open "lns://fixgate/members/"
  if gate_wait gate-tampered && has gate-tampered "T|Unverified file refused"; then
    ! has gate-tampered "C|android.webkit.WebView" && no_member_text gate-tampered && ! has gate-tampered "T|Verified" \
      && pass "members' ciphertext with one byte changed: refused, nothing shown" || fail "tampered members' file: content on screen"
  else
    fail "members' ciphertext with one byte changed: NOT refused: $(grep '^T|' "$OUT/gate-tampered.txt" | tr '\n' ' ' | cut -c1-200)"
  fi
  rm -f "$OUT/fixture/tamper-gate"

  # 10g. the wallet locks: the next open is "Unlock your wallet" again (the browser's key copy is dropped too)
  wallet_js "fetch('/api/wallet/lock',{method:'POST',headers:{'Content-Type':'application/json'},body:'{}'}).then(r=>r.status)" > /dev/null 2>>"$OUT/cdp.err"
  browser_open "lns://fixgate/members/"
  if gate_wait gate-relocked && has gate-relocked "$GATE_LOCKED"; then
    no_member_text gate-relocked && pass "after the wallet locks: the unlock panel again, nothing of the page" || fail "after lock: page content"
  else
    fail "after the wallet locks: not the unlock panel: $(grep '^T|' "$OUT/gate-relocked.txt" | tr '\n' ' ' | cut -c1-200)"
  fi
  grep -qE "$GATE_MEMBER|$GATE_CSS" "$OUT/logcat.txt" && fail "members' plain text in logcat" || pass "no members' plain text in logcat"
  python3 - "$OUT"/gate-locked.xml "$OUT"/gate-none.xml "$OUT"/gate-ended.xml <<'PYEOF' && pass "every control on the gate panels has a label" || fail "a gate panel control has no label"
import sys, xml.etree.ElementTree as E
bad = []
for f in sys.argv[1:]:
    try:
        root = E.parse(f).getroot()
    except Exception:
        continue
    bad += [f + ": " + n.get("class") + " " + n.get("bounds") for n in root.iter("node")
            if n.get("package") == "io.github.jefdiesel.logosnode" and n.get("clickable") == "true"
            and not (n.get("text") or n.get("content-desc"))]
print("\n".join(bad))
sys.exit(1 if bad else 0)
PYEOF
fi
adb shell "run-as $PKG true" > /dev/null 2>&1 \
  || echo "INFO: gate cases 10c-10g skipped on this build (the wallet page has devtools only in debug builds)"

grep -E "Process: $PKG|Fatal signal.*:browse" "$OUT/logcat.txt" | head -20 | grep . && fail "a crash in logcat" || true
echo
[ "$FAILS" = 0 ] && { echo "browser e2e: all passed"; exit 0; } || { echo "browser e2e: $FAILS failed"; exit 1; }
