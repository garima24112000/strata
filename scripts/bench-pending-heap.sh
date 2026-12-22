#!/usr/bin/env bash
# How much heap pending writes take when nothing commits (ADR-010, section 2, "Known limit").
#
#   scripts/bench-pending-heap.sh [--layers "event-loop threads"] [--java-opts "-Xmx512m"]
#                                 [--kinds "set-one-key set-keys rpush-one-key rpush-keys mset-pairs rpush-elements"]
#
# For each layer and kind of write: starts the production server with its default limits and heap
# (or --java-opts), the start script's -XX:+ExitOnOutOfMemoryError, and a commit stage that never commits, then three client processes that open
# connections and pipeline small writes until the pending-write credit is full, or every connection
# the server allows has its 1,024 unanswered commands. Keys are 1 byte (one-key) or 8 bytes, all
# different (keys, mset-pairs); values and elements are 1 byte; mset-pairs sends 50,000 pairs per
# command and rpush-elements 100,000 elements. gets-held sends one SET per connection, then GETs of that
# key, which wait for it and take no write credit (not in the default list).
#
# Prints the server's START, FULL and DIED lines, whether a new client's PING is still answered, and
# the server's exit code if it ended. Everything is kept in build/bench-pending-heap/<commit>-<time>/.
# Not part of ci.sh. Every number used anywhere goes in results/results-log.md. Works with bash 3.2.
set -euo pipefail

layers="event-loop threads"
kinds="set-one-key set-keys rpush-one-key rpush-keys mset-pairs rpush-elements"
java_opts=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --layers) layers=$2; shift ;;
    --kinds) kinds=$2; shift ;;
    --java-opts) java_opts=$2; shift ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "bench-pending-heap: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
commit=$(git rev-parse --short=7 HEAD)
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/bench-pending-heap/${commit}${dirty}-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
pids=()
cleanup() {
  for p in "${pids[@]:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null || true; done
}
trap cleanup EXIT INT TERM

./gradlew -q :server:benchClasspath
cp=$(cat server/build/bench-classpath.txt)
bench=io.github.garima24112000.strata.server.PendingWriteHeapBench
port=17500
echo "commit ${commit}${dirty}; java options: ${java_opts:-none}; kept in $out"
for layer in $layers; do
  for kind in $kinds; do
    port=$((port + 1))
    dir="$out/$layer-$kind"
    mkdir -p "$dir"
    # shellcheck disable=SC2086
    java -XX:+ExitOnOutOfMemoryError $java_opts -Xlog:gc:file="$dir/gc.log" -cp "$cp" "$bench" server "$port" "$layer" >"$dir/server.out" 2>"$dir/server.err" &
    server_pid=$!; pids=("$server_pid")
    for _ in $(seq 1 200); do grep -q '^START' "$dir/server.out" && break; sleep 0.1; done
    connections=3300; commands=1024
    case "$kind" in mset-pairs|rpush-elements) connections=150; commands=1 ;; esac
    for i in 0 1 2; do
      java -Xmx512m -cp "$cp" "$bench" flood "$port" "$kind" "$connections" "$commands" $((i * 100000000)) \
        >"$dir/flood-$i.out" 2>"$dir/flood-$i.err" &
      pids+=("$!")
    done
    for _ in $(seq 1 400); do
      grep -q '^FULL\|^DIED' "$dir/server.out" && break
      kill -0 "$server_pid" 2>/dev/null || break
      sleep 1
    done
    echo "== $layer $kind"
    grep '^START\|^FULL\|^DIED' "$dir/server.out" || echo "no FULL line; last: $(tail -1 "$dir/server.out")"
    if kill -0 "$server_pid" 2>/dev/null; then
      pong=$( (exec 3<>"/dev/tcp/127.0.0.1/$port" && printf 'PING\r\n' >&3 && read -r -t 20 line <&3 && printf '%s' "$line") 2>/dev/null || true)
      echo "server up; a new client's PING: ${pong:-no answer in 20 s}"
    else
      code=0; wait "$server_pid" || code=$?
      echo "server ended, exit code $code"
    fi
    cat "$dir"/flood-*.out
    grep -h "OutOfMemory" "$dir/server.err" "$dir/server.out" | sort | uniq -c | head -5 || true
    cleanup
    wait 2>/dev/null || true
    pids=()
    sleep 40 # closed connections keep their local ports for a while; two runs in a row need too many
  done
done
