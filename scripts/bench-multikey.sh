#!/usr/bin/env bash
# How long one command naming 1,048,575 keys, or reading one large list or hash, holds up other clients
# (ADR-009, section 8; ADR-010, section 6).
#
#   scripts/bench-multikey.sh [--keys 1048575] [--rounds 3] [--busy-pct 20]
#   scripts/bench-multikey.sh --collections [--elements 100000,1000000] [--rounds 3] [--busy-pct 20]
#       one command on one large list or hash instead (ADR-010, section 6): LRANGE 0 -1, LPOP of every
#       element, HGETALL, DEL of the list and of the hash; elements, fields and values of 10 bytes
#
# For each target in turn (Strata's threads layer, Strata's event loop, redis-server): starts the
# server as its own process with its default settings (redis-server with persistence off), then
# runs MultiKeyBench (server test code) in its own JVM. The client loads the keys k0000000... with
# the value v, then in each round sends EXISTS, MGET and DEL naming every key (a request of about
# 14.7 MB for 1,048,575 keys; the keys are loaded again before each DEL), and MSET of the first
# 524,287 keys with v (as many arguments, about 11.0 MB), while a second connection sends PING one
# at a time.
#
# Prints one tab-separated row per command and round:
#   target round command keys worst_ping_ms pings_during reply_ms load_1min other_before flag
# worst_ping_ms is the largest PING round trip that overlapped the command; reply_ms the time from
# the command's last byte sent to its reply's last byte read (for MGET, a reply of about 7.3 MB).
# other_before is the busiest process outside the benchmark (name:%CPU) in a 1 s sample by top
# before each target; flag is BUSY when it is above --busy-pct (percent of one core).
# Everything is kept in build/bench-multikey/<commit>-<time>/. Not part of ci.sh: it measures, and
# its numbers depend on the machine. Every number used anywhere goes in results/results-log.md.
# Needs redis-server (STRATA_REDIS_SERVER, else PATH). Works with the bash 3.2 that ships with macOS.
set -euo pipefail

keys=1048575
rounds=3
busy_pct=20
mode=run
elements=100000,1000000
while [ "$#" -gt 0 ]; do
  case "$1" in
    --keys) keys=$2; shift ;;
    --rounds) rounds=$2; shift ;;
    --collections) mode=collections ;;
    --elements) elements=$2; shift ;;
    --busy-pct) busy_pct=$2; shift ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "bench-multikey: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

[ "$mode" = run ] || keys=$elements

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
redis=${STRATA_REDIS_SERVER:-$(command -v redis-server || true)}
[ -n "$redis" ] || { echo "bench-multikey: redis-server not found" >&2; exit 2; }
commit=$(git rev-parse --short=7 HEAD)
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/bench-multikey/${commit}${dirty}-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
pids=()
cleanup() {
  for p in "${pids[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null || true; done
}
trap cleanup EXIT INT TERM

./gradlew -q :server:benchClasspath
cp=$(cat server/build/bench-classpath.txt)
client=io.github.garima24112000.strata.server.MultiKeyBench

# One 1 s CPU sample (top's second sample); prints the busiest process outside the benchmark as name:%CPU.
sample_cpu() {
  local file=$1 skip=" ${pids[*]:-} "
  top -l 2 -s 1 -n 20 -o cpu -stats pid,cpu,command 2>/dev/null \
    | awk -v skip="$skip" '/^PID/ { n++; next } n == 2 && NF >= 3 && $3 != "top" && index(skip, " " $1 " ") == 0' \
    | head -10 >"$file"
  awk 'NR == 1 { printf "%s:%s", $3, $2 }' "$file"
}

wait_port() {
  for _ in $(seq 1 200); do
    (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null && return 0
    sleep 0.1
  done
  echo "bench-multikey: nothing listens on port $1" >&2
  exit 1
}

{
  echo "commit ${commit}${dirty}; keys $keys; rounds $rounds; $(sysctl -n hw.ncpu 2>/dev/null || nproc) cores; $(uname -sr)"
  echo "java: $(java -version 2>&1 | head -1)"
  echo "redis-server: $("$redis" --version)"
} | tee "$out/info.txt"
printf 'target\tround\tcommand\tkeys\tworst_ping_ms\tpings_during\treply_ms\tload_1min\tother_before\tflag\n' | tee "$out/results.tsv"
port=17400
for target in strata-threads strata-event-loop redis; do
  port=$((port + 1))
  dir="$out/$target"
  mkdir -p "$dir"
  before=$(sample_cpu "$dir/top-before.txt")
  load=$(sysctl -n vm.loadavg 2>/dev/null | awk '{print $2}' || cut -d' ' -f1 /proc/loadavg)
  case "$target" in
    strata-*)
      java -cp "$cp" io.github.garima24112000.strata.server.Main --port "$port" --server "${target#strata-}" \
        --durability none \
        >"$dir/server.out" 2>"$dir/server.err" &
      ;;
    redis)
      "$redis" --port "$port" --save "" --appendonly no --daemonize no --dir "$dir" --logfile "$dir/redis.log" &
      ;;
  esac
  server_pid=$!; pids=("$server_pid")
  wait_port "$port"
  flag=$(printf '%s\n' "${before##*:}" | awk -v lim="$busy_pct" '$1 + 0 > lim { b = 1 } END { print b ? "BUSY" : "-" }')
  java -cp "$cp" "$client" "$mode" "$port" "$keys" "$rounds" >"$dir/client.out" 2>"$dir/client.err" \
    || { echo "bench-multikey: the client failed against $target: $(tail -5 "$dir/client.err")" >&2; exit 1; }
  awk -v t="$target" -v l="$load" -v o="${before:-?}" -v f="$flag" -F'\t' \
    '{ printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", t, $1, $2, $3, $4, $5, $6, l, o, f }' "$dir/client.out" \
    | tee -a "$out/results.tsv"
  kill "$server_pid"; wait "$server_pid" 2>/dev/null || true
  pids=()
done
echo "kept in $out"
