#!/bin/bash
# run_build.sh <version | local> <people: anna | anna,ben,cleo> <live: on|off> <bursts> <lines>
# One typing run end to end (tools/rtc-browser-test/README.md): a fresh scratch and data dir, server and proxy (nice'd),
# setup with freshly generated passwords (a chmod 600 file in the scratch dir, deleted with it), the driver, the Projects
# page, the `typing` scenario; then everything stopped and the scratch dir deleted. Output: the driver's damage report.
#
# <version>: runs hiki-server-<version>-linux-x64.tar.gz from HIKI_RELEASE_DIR (default server/build/release).
# local: runs HIKI_SERVER_BIN (default server/build/bin/linuxX64/releaseExecutable/hiki-server.kexe) with the web app in
#        HIKI_WEB_DIR (default app/build/dist/wasmJs/productionExecutable).
# HIKI_SCRATCH: where the run's scratch dir goes (default: a mktemp dir). HIKI_TRACE_FILE: passed on to the driver.
# SCENARIOS: driver scenarios run after the setup, before the typing, space-separated, arguments joined by ":"
#            (e.g. "1a 1b open-projects 2:0:a 2:1:b"); a screenshot per person after each (SHOTS_TO: copied there).
#            <bursts> and <lines> both 0: no typing scenario.
set -u
VERSION=$1 PEOPLE=$2 LIVE=$3 BURSTS=$4 LINES=$5
HERE=$(cd "$(dirname "$0")" && pwd)
HIKI=$(cd "$HERE/../.." && pwd)
SCRATCH_ROOT=${HIKI_SCRATCH:-$(mktemp -d)}
S=$SCRATCH_ROOT/run-$VERSION-$LIVE-${PEOPLE//,/}
rm -rf "$S"; mkdir -p "$S/data"; cd "$S" || exit 1
if [ "$VERSION" = local ]; then
    SERVER_BIN=${HIKI_SERVER_BIN:-$HIKI/server/build/bin/linuxX64/releaseExecutable/hiki-server.kexe}
    export HIKI_WEB_DIR=${HIKI_WEB_DIR:-$HIKI/app/build/dist/wasmJs/productionExecutable}
else
    tar xzf "${HIKI_RELEASE_DIR:-$HIKI/server/build/release}/hiki-server-$VERSION-linux-x64.tar.gz"
    SERVER_BIN=./hiki-server-$VERSION-linux-x64/hiki-server
fi
python3 -c "
import secrets, json
json.dump({n: 'T' + secrets.token_urlsafe(18) for n in ['admin', 'anna', 'ben', 'cleo']}, open('$S/passwords.json', 'w'))"
chmod 600 passwords.json
LIVE_ENV=""; [ "$LIVE" = off ] && LIVE_ENV="HIKI_RTC_LIVE=off"
env $LIVE_ENV nice -n 15 "$SERVER_BIN" --url http://localhost:18790 --port 18790 --data "$S/data" > server.log 2>&1 &
SERVER=$!
nice -n 15 python3 "$HERE/origin_proxy.py" http://localhost:18790 18791 > proxy.log 2>&1 &
PROXY=$!
for i in $(seq 30); do grep -q '/setup/' server.log && break; sleep 1; done
LINK=$(grep -oE 'http://localhost:18790/setup/[A-Za-z0-9_-]+' server.log | head -1)
export HIKI_TEST_PASSWORDS=$S/passwords.json HIKI_TEST_DIR=$S HIKI_DATA=$S/data HIKI_PEOPLE=$PEOPLE
echo "== $VERSION people=$PEOPLE live=$LIVE ($("$SERVER_BIN" --version))"
timeout 200 nice -n 15 python3 "$HERE/rtc_browser_driver.py" setup "$LINK" 2>&1 | grep -E "WORKSPACE|Error|error" | head -3
nice -n 15 python3 "$HERE/rtc_browser_driver.py" serve > driver.log 2>&1 &
DRIVER=$!
for i in $(seq 120); do grep -q ready driver.log && break; sleep 1; done
for SCENARIO in ${SCENARIOS:-}; do
    echo "-- scenario ${SCENARIO//:/ }"
    python3 "$HERE/rtc_browser_driver.py" scenario ${SCENARIO//:/ } 2>&1
    python3 "$HERE/rtc_browser_driver.py" run '{"anna": [["shot", "after_'"${SCENARIO//:/_}"'_anna"]], "ben": [["shot", "after_'"${SCENARIO//:/_}"'_ben"]], "cleo": [["shot", "after_'"${SCENARIO//:/_}"'_cleo"]]}' > /dev/null 2>&1
done
[ -n "${SHOTS_TO:-}" ] && mkdir -p "$SHOTS_TO" && cp "$S"/shots/*.png "$SHOTS_TO"/ 2>/dev/null
if [ "$BURSTS" != 0 ] || [ "$LINES" != 0 ]; then
    python3 "$HERE/rtc_browser_driver.py" scenario open-projects > /dev/null 2>&1
    python3 "$HERE/rtc_browser_driver.py" scenario typing 0 "$BURSTS" "$LINES" Projects
fi
echo "server log: re-anchored=$(grep -ci re-anchored server.log) warn/err=$(grep -v '"audit"' server.log | grep -ciE 'warn|error|exception')"
grep -v '"audit"' server.log | grep -iE "warn|error|exception" | cut -c1-220 | sort | uniq -c | sort -rn | head -3
kill $DRIVER $SERVER $PROXY; wait 2>/dev/null
cd "$SCRATCH_ROOT"; rm -rf "$S"
