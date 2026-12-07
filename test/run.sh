#!/bin/bash
# Starts a proxy on the test calendar, runs the conformance test against it and stops it again.
#
#   test/run.sh <command that starts the proxy>      e.g.  test/run.sh python3 python/proxy.py
#
# The proxy has to listen on $PORT (default 8080).
set -u
here="$(cd "$(dirname "$0")" && pwd)"
export PORT="${PORT:-8080}"
export ICAL_TEST_FEED="$here/fixture.ics"

# Own process group, so whatever the command starts (a wrapper's child, dotnet's app) stops with it
set -m
"$@" &
pid=$!
set +m

stop() {
    kill -TERM -- -$pid 2>/dev/null
    for _ in $(seq 1 20); do
        kill -0 -- -$pid 2>/dev/null || return 0
        sleep 0.25
    done
    kill -KILL -- -$pid 2>/dev/null
    return 0
}
trap stop EXIT

for _ in $(seq 1 120); do
    curl -s -o /dev/null "http://127.0.0.1:$PORT/" && break
    kill -0 $pid 2>/dev/null || { echo "The proxy stopped before it answered"; exit 1; }
    sleep 0.5
done

python3 "$here/conformance.py" "http://127.0.0.1:$PORT/"
