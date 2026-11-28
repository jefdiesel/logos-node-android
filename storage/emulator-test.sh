#!/usr/bin/env bash
# Runs the x86_64 Android build of the Storage node on a booted emulator (adb on PATH):
# a holder node and a client node on the same device; the client (advertising off, small
# quota) connects to the holder by address, downloads files by CID, and the sha256 of the
# bytes is checked. Records binary size, RSS/PSS, idle loopback/eth traffic over 120 s and
# time to first byte. Results go to out/results.md (also the job summary).
#
# usage: emulator-test.sh <storage binary>
set -uo pipefail
BIN=$1
OUT=out; mkdir -p "$OUT"; OUT=$(cd "$OUT" && pwd)
R=$OUT/results.md
D=/data/local/tmp/st
HP=8601; HL=8701; CP=8602; CL=8702
say() { echo "$*" | tee -a "$R"; }
fail() { say "FAIL: $*"; dump; exit 1; }
dump() {
  adb shell "tail -n 80 $D/h.log" > "$OUT/holder.log" 2>&1 || true
  adb shell "tail -n 200 $D/c.log" > "$OUT/client.log" 2>&1 || true
  adb shell "cat $D/h.log" > "$OUT/holder-full.log" 2>&1 || true
  adb shell "cat $D/c.log" > "$OUT/client-full.log" 2>&1 || true
  [ -n "${GITHUB_STEP_SUMMARY:-}" ] && cat "$R" >> "$GITHUB_STEP_SUMMARY"
}
now() { date +%s.%N; }
api() { curl -sS --max-time "${3:-30}" "http://127.0.0.1:$1/api/storage/v1/$2"; }
waitapi() { # port, label (readiness = /peerid answers)
  local t0; t0=$(now)
  for i in $(seq 1 90); do
    # (re)create the host->device forward each try; log why it fails
    adb forward "tcp:$1" "tcp:${1#1}" >>"$OUT/forward-$2.log" 2>&1 || true
    if api "$1" peerid 5 >/dev/null 2>"$OUT/waitapi-$2.err"; then
      say "- $2 API ready after $(python3 -c "print(round($(now)-$t0,1))") s"; return 0
    fi
    sleep 0.5
  done
  say "- $2 API: last error: $(cat "$OUT/waitapi-$2.err")"
  adb forward --list > "$OUT/forwards.txt" 2>&1; adb devices -l >> "$OUT/forwards.txt" 2>&1
  {
    echo "== netstat"; adb shell "netstat -ltn" 2>&1
    echo "== pids"; adb shell "pidof storage; cat $D/*.pid" 2>&1
    for p in $(adb shell "pidof storage" | tr -d '\r'); do
      echo "== $p status"; adb shell "grep -E 'State|Threads|VmRSS' /proc/$p/status" 2>&1
      echo "== $p net/tcp"; adb shell "cat /proc/$p/net/tcp /proc/$p/net/tcp6" 2>&1
      echo "== $p fds"; adb shell "ls -l /proc/$p/fd" 2>&1 | grep -c socket
      echo "== $p wchan"; adb shell "cat /proc/$p/wchan; echo; for t in /proc/$p/task/*; do echo \$t \$(cat \$t/comm) \$(cat \$t/wchan) \$(cut -d' ' -f3 \$t/stat); done" 2>&1
    done
    echo "== nc probe"; adb shell "printf 'GET /api/storage/v1/peerid HTTP/1.0\r\n\r\n' | nc -w 5 127.0.0.1 ${1#1}" 2>&1 | head -c 400
    echo; echo "== getenforce"; adb shell getenforce 2>&1
    echo "== dmesg"; adb shell "dmesg 2>/dev/null | grep -i -E 'avc|storage' | tail -20" 2>&1
  } >> "$OUT/forwards.txt" 2>&1
  adb shell "cat /proc/net/tcp /proc/net/tcp6" > "$OUT/device-tcp.txt" 2>&1
  for ep in peerid spr debug/info space; do
    echo "== $ep: $(api "$1" $ep 10 2>&1 | head -c 300)" >> "$OUT/probe-$2.txt"
  done
  return 1
}
mem() { # pid label
  local rss pss
  rss=$(adb shell "grep VmRSS /proc/$1/status" | awk '{print $2}')
  pss=$(adb shell "grep '^Pss:' /proc/$1/smaps_rollup" | awk '{print $2}')
  say "- $2: RSS $((rss/1024)) MiB, PSS $((pss/1024)) MiB"
}
netdev() { # iface -> "rx tx"
  adb shell cat /proc/net/dev | awk -v i="$1:" '$1==i {print $2, $10}'
}

: > "$R"
say "### Storage node on the Android emulator (x86_64, API $(adb shell getprop ro.build.version.sdk | tr -d '\r'))"
say ""
say "- binary: $(stat -c %s "$BIN") bytes stripped (sha256 $(sha256sum "$BIN" | cut -c1-16)…)"

adb shell "rm -rf $D; mkdir -p $D" || fail "adb"
adb push "$BIN" $D/storage >/dev/null || fail "push"
adb shell "chmod 755 $D/storage"
adb shell "$D/storage --version" > "$OUT/version.txt" 2>&1; say "- version: $(tr -d '\r' < "$OUT/version.txt" | tr '\n' ' ' | cut -c1-200)"
adb shell "$D/storage --help" > "$OUT/help.txt" 2>&1 || true
grep -q -- '--advertise-content' "$OUT/help.txt" && say "- --help lists --advertise-content" || say "- --help: see help.txt"

# holder: a normal node (advertises, default quota)
adb shell "cd $D; nohup ./storage --data-dir=$D/h --api-port=$HP --listen-port=$HL --nat=extip:127.0.0.1 --log-level=info > $D/h.log 2>&1 < /dev/null & echo \$! > $D/h.pid"
sleep 4
probe() { # device-side check that the ports really listen
  local p; p=$(adb shell cat $D/$1.pid | tr -d '\r')
  {
    echo "== $1 pid $p alive: $(adb shell "[ -d /proc/$p ] && echo yes || echo no")"
    echo "== sockets: $(adb shell "ls -l /proc/$p/fd 2>/dev/null" | grep -c socket)"
    echo "== /proc/$p/net/tcp"; adb shell "cat /proc/$p/net/tcp /proc/$p/net/tcp6"
    echo "== threads"; adb shell "for t in /proc/$p/task/*; do echo \$(cat \$t/comm) \$(cut -d' ' -f3 \$t/stat) \$(cat \$t/wchan); done"
    for port in $2 $3; do echo "== nc $port: $(adb shell "printf 'GET /api/storage/v1/peerid HTTP/1.0\r\n\r\n' | nc -w 3 127.0.0.1 $port 2>&1 | head -c 200")"; done
  } >> "$OUT/probe-$1.txt" 2>&1
}
probe h $HP $HL
waitapi 1$HP holder || fail "holder API never came up"
HPID=$(adb shell cat $D/h.pid | tr -d '\r')
api 1$HP debug/info 20 > "$OUT/holder-info.json" 2>&1 || say "- holder debug/info failed: $(head -c 200 "$OUT/holder-info.json")"
HID=$(api 1$HP peerid | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])') ; [ -n "$HID" ] || fail "holder id"
say "- holder peer $HID"

# test files
head -c 1048576 /dev/urandom > "$OUT/f1"
head -c 10485760 /dev/urandom > "$OUT/f10"
CID1=$(curl -sS --max-time 120 -X POST -H 'Content-Type: application/octet-stream' --data-binary @"$OUT/f1" http://127.0.0.1:1$HP/api/storage/v1/data) || fail "upload 1"
CID10=$(curl -sS --max-time 300 -X POST -H 'Content-Type: application/octet-stream' --data-binary @"$OUT/f10" http://127.0.0.1:1$HP/api/storage/v1/data) || fail "upload 10"
say "- uploaded to holder: 1 MiB $CID1, 10 MiB $CID10"

# client: read-only settings
CFLAGS="--data-dir=$D/c --api-port=$CP --listen-port=$CL --nat=extip:127.0.0.1 --advertise-content=false --storage-quota=256MiB --max-peers=16 --log-level=info"
say "- client flags: \`$CFLAGS\`"
T0=$(now)
adb shell "cd $D; nohup ./storage $CFLAGS > $D/c.log 2>&1 < /dev/null & echo \$! > $D/c.pid"
waitapi 1$CP client || fail "client API never came up"
CPID=$(adb shell cat $D/c.pid | tr -d '\r')
sleep 5
mem "$CPID" "client RAM at start (idle, no peers)"
mem "$HPID" "holder RAM after uploads"
adb shell "grep -i 'advertis' $D/c.log | head -3" | tee -a "$OUT/client-advertise.txt"

# connect by address, then fetch
TC0=$(now)
CONN=$(api 1$CP "connect/$HID?addrs=/ip4/127.0.0.1/tcp/$HL" 60) || fail "connect: $CONN"
say "- connect: '$CONN' in $(python3 -c "print(round($(now)-$TC0,2))") s"

fetch() { # cid file label
  local w
  w=$(curl -sS --max-time 180 -o "$OUT/got-$3" -w '%{time_starttransfer} %{time_total} %{size_download}' \
      "http://127.0.0.1:1$CP/api/storage/v1/data/$1/network/stream") || { say "- $3 fetch FAILED ($w)"; return 1; }
  local want got
  want=$(sha256sum "$2" | cut -d' ' -f1); got=$(sha256sum "$OUT/got-$3" | cut -d' ' -f1)
  if [ "$want" = "$got" ]; then
    say "- $3 fetch OK: sha256 match ${got:0:16}…; first byte $(echo "$w" | awk '{print $1}') s, total $(echo "$w" | awk '{print $2}') s, $(echo "$w" | awk '{print $3}') bytes"
  else
    say "- $3 fetch MISMATCH: want $want got $got ($w)"; return 1
  fi
}
OK=1
fetch "$CID1" "$OUT/f1" "1MiB" || OK=0
fetch "$CID10" "$OUT/f10" "10MiB" || OK=0
mem "$CPID" "client RAM after fetching 11 MiB"
say "- client space: $(api 1$CP space | tr -d '\n' | cut -c1-200)"

# idle traffic: both nodes running and connected, nothing requested, 120 s.
# Loopback carries holder<->client (both directions counted once each on lo);
# eth0 is everything leaving the emulator (no bootstrap nodes configured).
L0=$(netdev lo); E0=$(netdev eth0); W0=$(netdev wlan0)
sleep 120
L1=$(netdev lo); E1=$(netdev eth0); W1=$(netdev wlan0)
d() { python3 -c "a='$1'.split();b='$2'.split();print(f'rx {int(b[0])-int(a[0])} B, tx {int(b[1])-int(a[1])} B') if a and b else print('n/a')"; }
say "- idle 120 s, lo (holder<->client): $(d "$L0" "$L1")"
say "- idle 120 s, eth0: $(d "$E0" "$E1"); wlan0: $(d "$W0" "$W1")"
mem "$CPID" "client RAM after 2 min idle"
adb shell "cat /proc/$CPID/stat" | awk '{print "- client CPU: utime " $14 " stime " $15 " ticks (since start)"}' | tee -a "$R"

# does the client still serve what it fetched? (expected: yes to connected peers, it just doesn't announce)
api 1$CP "data/$CID1/exists" > "$OUT/exists.txt" 2>&1; say "- client holds CID1 locally: $(cat "$OUT/exists.txt" | tr -d '\n')"

adb shell "kill $CPID $HPID" || true
[ "$OK" = 1 ] && say "RESULT: PASS" || say "RESULT: FAIL"
dump
[ "$OK" = 1 ]
