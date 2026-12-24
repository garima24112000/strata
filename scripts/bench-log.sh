#!/usr/bin/env bash
# What the log costs, and how long recovery takes (ADR-004, section 12), with redis-server and its append-only file as a
# reference, not a target.
#
#   scripts/bench-log.sh [--rounds 5]     SET at 1, 50 and 500 clients: both Strata connection layers at none, everysec and always;
#                                         redis-server with appendonly yes at appendfsync everysec and always
#   scripts/bench-log.sh --recovery [--rounds 5]   the start with 1 GiB of log, with and without the log in the file cache
#   scripts/bench-log.sh --smoke [--recovery]      only checks that the script works: tiny loads, no limits, numbers mean nothing
#
# Refuses to start when the 1-minute load is 2 or more, more than 512 MB of swap is in use, or another process uses more than 20% of
# a core. A run is flagged BUSY when another process passes that during it (or just before it), and left out of the medians. Changes
# no system setting and needs no sudo.
#
# SET: redis-benchmark, 100-byte values over 100,000 keys, one request at a time for each client, latencies with 3 decimals. In each
# round every server runs once, in a fresh process on a fresh directory of the same volume; odd rounds in the listed order, even ones
# reversed. Before the cases, a warm-up of 200,000 SETs with 500 clients, not counted. redis-server runs without snapshots and
# without rewriting its file. A case with an error reply or a missing request is an ERROR and left out.
#
# Recovery: a log of 1 GiB of SETs with (almost) all keys different, once with 100-byte and once with 1,024-byte values, written by the server
# itself. Then in each round one start with the log in the file cache and one after it was dropped from it (scripts/bench/evict.py, which
# checks that it is gone). Reported: the recovery as the server's log line gives it, and the time from the process start to its first
# PONG. The server runs with the JVM's default heap, a quarter of the memory.
#
# Output: build/bench-log/<commit>-<time>/: session.txt, raw.tsv, runs.tsv, summary.md and each tool's raw output. Every number used
# anywhere goes in results/results-log.md. Works with the bash 3.2 that ships with macOS.
set -euo pipefail

rounds=5
mode=set
smoke=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --rounds) rounds=${2:?--rounds needs a number}; shift ;;
    --recovery) mode=recovery ;;
    --smoke) smoke=1; rounds=1 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "bench-log: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf 'bench-log: %s\n' "$*"; }
die() { printf 'bench-log: %s\n' "$*" >&2; exit 2; }

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
for tool in redis-benchmark redis-cli redis-server java python3 top; do
  command -v "$tool" >/dev/null 2>&1 || die "needs $tool on the PATH"
done

server_pid=""
# The busiest process that is not part of the benchmark, as name:%CPU, from top's second sample of 1 s; the top 10 go to $1. During a
# load kernel_task is left out ($2 = load): it carries the benchmark's own network and disk traffic.
sample_cpu() {
  top -l 2 -s 1 -n 20 -o cpu -stats pid,cpu,command 2>/dev/null \
    | awk -v skip=" ${server_pid:-} " '/^PID/ { n++; next }
        n == 2 && NF >= 3 && $3 != "top" && $3 !~ /^redis-bench/ && index(skip, " " $1 " ") == 0 && k++ < 10' >"$1" || true
  awk -v load="${2:-}" '!(load == "load" && $3 == "kernel_task") { printf "%s:%s", $3, $2; exit }' "$1"
}
load_now() { sysctl -n vm.loadavg | awk '{ print $2 }'; }
swap_now() { sysctl -n vm.swapusage | awk '{ for (i = 1; i <= NF; i++) if ($i == "used") { v = $(i + 2); sub(/M$/, "", v); print v } }'; }
over() { awk -v a="$1" -v b="$2" 'BEGIN { exit !(a > b) }'; }

commit=$(git rev-parse --short=7 HEAD)
[ -z "$(git status --porcelain)" ] || commit="$commit-dirty"
name="$commit-$(date +%Y%m%d-%H%M%S)-$mode"
[ "$smoke" -eq 0 ] || name="smoke-$name"
out="$root/build/bench-log/$name"
mkdir -p "$out"

say "building the production server (installDist)"
./gradlew -q :server:installDist
./gradlew -q --stop >/dev/null 2>&1 || true # no Gradle daemon left during the measurement
lib="$root/server/build/install/server/lib"
main=io.github.garima24112000.strata.server.Main

if [ "$smoke" -eq 0 ]; then
  # The build itself raises the load; it may settle, but nothing else is waited for.
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do over 2 "$(load_now)" && break; sleep 10; done
  busiest=$(sample_cpu "$out/top-start.txt")
  over 2 "$(load_now)" || die "refusing to start: the load is $(load_now), the limit is 2. Busiest: $busiest (see $out/top-start.txt)"
  if over "$(swap_now)" 512; then die "refusing to start: $(swap_now) MB of swap in use, the limit is 512"; fi
  if over "${busiest##*:}" 20; then die "refusing to start: $busiest % of a core, the limit is 20 (see $out/top-start.txt)"; fi
fi

JVM_FLAGS="-Xms256m -Xmx2g -XX:+UseG1GC"
[ "$mode" = set ] || JVM_FLAGS="(the defaults)"
{
  [ "$smoke" -eq 0 ] || echo "SMOKE RUN: the numbers mean nothing"
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z'); commit: $commit; mode: $mode; rounds: $rounds"
  echo "machine: $(sysctl -n hw.model), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GiB RAM; $(sw_vers -productName) $(sw_vers -productVersion), $(uname -sr)"
  echo "java: $(java -version 2>&1 | sed -n 2p); redis: $(redis-server --version | cut -d' ' -f1-3)"
  echo "load: $(sysctl -n vm.loadavg); swap: $(sysctl -n vm.swapusage)"
  echo "power: $(pmset -g batt 2>/dev/null | head -1 | sed "s/^Now drawing from //; s/'//g")"
  echo "jvm flags: $JVM_FLAGS"
} | tee "$out/session.txt"

data="" # the directory of the running server, removed when it has stopped
stop_server() {
  [ -z "$server_pid" ] || { kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; }
  server_pid=""
}
remove_data() {
  [ -z "$data" ] || rm -rf "${data:?}"
  data=""
}
trap 'stop_server; remove_data' EXIT
trap 'echo >&2; say "interrupted"; exit 130' INT TERM

port=17500
await_pong() {
  for _ in $(seq 1 12000); do
    [ "$(redis-cli -p "$port" ping 2>/dev/null)" = PONG ] && return 0
    kill -0 "$server_pid" 2>/dev/null || break
    sleep 0.01
  done
  die "the server did not start; see $1"
}

# ---------------------------------------------------------------- SET

start_server() { # NAME DIR
  port=$((port + 1))
  data="$2/data"
  mkdir -p "$data"
  case "$1" in
    redis-*)
      redis-server --port "$port" --save "" --appendonly yes --appendfsync "${1#redis-}" --auto-aof-rewrite-percentage 0 \
        --daemonize no --dir "$data" --logfile "$2/redis.log" & ;;
    *) # LAYER-LEVEL
      # shellcheck disable=SC2086
      java $JVM_FLAGS -cp "$lib/*" "$main" --port "$port" --server "${1%-*}" --durability "${1##*-}" --dir "$data" \
        >"$2/server.out" 2>"$2/server.err" & ;;
  esac
  server_pid=$!
  await_pong "$2"
}

one_case() { # ROUND SERVER CLIENTS REQUESTS DIR
  local log="$5/c$3.txt" rc=0 during flag=- sampler
  ( sample_cpu "$5/top-c$3.txt" load >"$5/busiest-c$3" ) &
  sampler=$!
  redis-benchmark -p "$port" -c "$3" -n "$4" -d 100 -r 100000 -t set --precision 3 >"$log.raw" 2>&1 || rc=$?
  wait "$sampler" || true
  during=$(cat "$5/busiest-c$3")
  if over "${during##*:}" 20 || over "${before##*:}" 20; then flag=BUSY; fi
  tr '\r' '\n' <"$log.raw" | grep -v 'rps=' >"$log"
  if [ "$rc" -ne 0 ] || grep -q -E "Could not connect|Error from server" "$log"; then flag=ERROR; fi
  awk -v r="$1" -v s="$2" -v c="$3" -v n="$4" -v flag="$flag" -v b="$before" -v d="$during" '
    /requests completed in/ { done = $1 }
    /throughput summary:/ { rps = $3 }
    /avg +min +p50/ { getline; p50 = $3; p99 = $5; mx = $6 }
    END { if (done + 0 != n + 0) flag = "ERROR"
      printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", r, s, c, n, rps, p50, p99, mx, flag, b, d }' "$log" >>"$out/raw.tsv"
  tail -1 "$out/raw.tsv" | awk -F'\t' '{ printf "  r%s %-20s c%-4s %9s rps  p50 %s  p99 %s  %s\n", $1, $2, $3, $5, $6, $7, $9 }'
}

run_set() {
  local servers="event-loop-none threads-none event-loop-everysec threads-everysec redis-everysec event-loop-always threads-always redis-always"
  local reversed order round s dir n c warmup=200000
  [ "$smoke" -eq 0 ] || warmup=2000
  reversed=$(echo "$servers" | awk '{ for (i = NF; i > 0; i--) printf "%s ", $i }')
  printf 'round\tserver\tclients\trequests\trps\tp50_ms\tp99_ms\tmax_ms\tflag\tbusiest_before\tbusiest_during\n' >"$out/raw.tsv"
  printf 'round\tserver\tload\tswap_mb\tmax_unsynced_bytes\tlog_bytes\n' >"$out/runs.tsv"
  for round in $(seq 1 "$rounds"); do
    if [ $((round % 2)) -eq 1 ]; then order=$servers; else order=$reversed; fi
    say "round $round of $rounds"
    for s in $order; do
      dir="$out/r$round-$s"
      mkdir -p "$dir"
      before=$(sample_cpu "$dir/top-before.txt")
      start_server "$s" "$dir"
      redis-benchmark -p "$port" -c 500 -n "$warmup" -d 100 -r 100000 -t set -q >"$dir/warmup.txt" 2>&1 || true
      for c in 1 50 500; do
        case "$c-${s##*-}" in 1-always) n=3000 ;; 50-always) n=100000 ;; 500-always) n=500000 ;; 1-*) n=80000 ;; *) n=700000 ;; esac
        [ "$smoke" -eq 0 ] || n=1000
        one_case "$round" "$s" "$c" "$n" "$dir"
      done
      redis-cli -p "$port" info persistence | tr -d '\r' >"$dir/info.txt"
      printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$round" "$s" "$(load_now)" "$(swap_now)" \
        "$(awk -F: '$1 == "max_unsynced_bytes" { v = $2 } END { print (v == "" ? "-" : v) }' "$dir/info.txt")" \
        "$(awk -F: '$1 == "log_bytes" || $1 == "aof_current_size" { v = $2 } END { print (v == "" ? "-" : v) }' "$dir/info.txt")" >>"$out/runs.tsv"
      stop_server
      remove_data
    done
  done
}

# ---------------------------------------------------------------- recovery

start_installed() { # DIR: on $data
  port=$((port + 1))
  "$root/server/build/install/server/bin/server" --port "$port" --durability everysec --dir "$data" >"$1/server.out" 2>&1 &
  server_pid=$!
  await_pong "$1"
}
millis() { python3 -c 'import time; print(time.time_ns() // 1000000)'; }

run_recovery() {
  local size n bytes=1073741824 dir run state round order flag before t0 t1
  [ "$smoke" -eq 0 ] || bytes=3000000
  printf 'round\tvalue_bytes\tcache\tresident_before\trecovery_line\tuntil_pong_ms\tflag\tbusiest_before\tload\n' >"$out/raw.tsv"
  for size in 100 1024; do
    dir="$out/log-$size"
    data="$dir/data"
    mkdir -p "$data"
    n=$((bytes / (78 + size))) # 62 bytes for each SET, a key of 16, the value
    say "writing a log of $n SETs with $size-byte values"
    start_installed "$dir"
    redis-benchmark -p "$port" -c 50 -P 16 -n "$n" -d "$size" -r 2000000000 -t set -q >"$dir/fill.txt" 2>&1
    redis-cli -p "$port" info persistence | tr -d '\r' >"$dir/info.txt"
    redis-cli -p "$port" dbsize >"$dir/dbsize.txt"
    stop_server
    say "$(du -sh "$data" | cut -f1) of log, $(cat "$dir/dbsize.txt") keys"
    [ "$smoke" -eq 1 ] || sleep 20
    for round in $(seq 1 "$rounds"); do
      if [ $((round % 2)) -eq 1 ]; then order="cached cold"; else order="cold cached"; fi
      for state in $order; do
        run="$dir/r$round-$state"
        mkdir -p "$run"
        if [ "$state" = cold ]; then
          python3 -I "$root/scripts/bench/evict.py" "$data"/*.log >"$run/cache.txt" || die "the log could not be dropped from the file cache; see $run/cache.txt"
        else
          cat "$data"/*.log >/dev/null
          python3 -I "$root/scripts/bench/evict.py" --look "$data"/*.log >"$run/cache.txt"
        fi
        before=$(sample_cpu "$run/top-before.txt")
        flag=-
        if over "${before##*:}" 20; then flag=BUSY; fi
        t0=$(millis)
        start_installed "$run"
        t1=$(millis)
        printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$round" "$size" "$state" "$(tail -1 "$run/cache.txt")" \
          "$(grep -m1 'records recovered' "$run/server.out")" "$((t1 - t0))" "$flag" "$before" "$(load_now)" >>"$out/raw.tsv"
        tail -1 "$out/raw.tsv"
        stop_server
      done
    done
    remove_data
  done
}

"run_$mode"
[ "$smoke" -eq 0 ] || echo "SMOKE RUN: the numbers mean nothing"
python3 -I "$root/scripts/bench/log-summary.py" "$out" | tee "$out/summary.md"
say "kept in $out"
