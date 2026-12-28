#!/usr/bin/env bash
# What the memtables cost (ADR-011, section 13, question 1): the same work with and without them.
#
#   scripts/bench-memtable.sh [--rounds 5]    about 5 minutes
#   scripts/bench-memtable.sh --smoke         only checks that the script works: one round, no limits, numbers mean nothing
#
#   1. The executor alone (MemtableCostBench): ns for each SET, RPUSH and HSET with a full queue, no network and no log.
#   2. The server at everysec on the event loop (MemtableServer): redis-benchmark, 50 clients, -P 16, 100-byte values; SET over
#      100,000 keys, RPUSH to one list, HSET of 100,000 fields.
#   3. The heap the memtables add for each entry.
# Each measurement has a process of its own; odd rounds run "off" first, even rounds "on".
#
# Refuses to start when the 1-minute load is 2 or more, more than 512 MB of swap is in use, or another process uses more than 20% of a
# core. A run that begins or ends with such a process is flagged BUSY and left out of the medians. A difference is real if the medians differ by at least 10% and
# the ranges do not overlap (ADR-001, section 6).
#
# Output: build/bench-memtable/<commit>-<time>/. Every number used anywhere goes in results/results-log.md. Works with bash 3.2.
set -euo pipefail

rounds=5
smoke=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --rounds) rounds=${2:?--rounds needs a number}; shift ;;
    --smoke) smoke=1; rounds=1 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "bench-memtable: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
  shift
done
say() { printf 'bench-memtable: %s\n' "$*"; }
die() { printf 'bench-memtable: %s\n' "$*" >&2; exit 2; }
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
for tool in redis-benchmark redis-cli java python3 top; do command -v "$tool" >/dev/null 2>&1 || die "needs $tool on the PATH"; done

server_pid=""
# The busiest process that is not part of the benchmark, as name:%CPU, from top's second sample of 1 s.
busiest() {
  top -l 2 -s 1 -n 20 -o cpu -stats pid,cpu,command 2>/dev/null | awk -v skip="${server_pid:-none}" '/^PID/ { n++; next }
    n == 2 && $1 != skip && $3 != "top" { printf "%s:%s", $3, $2; exit }' || true
}
load_now() { sysctl -n vm.loadavg | awk '{ print $2 }'; }
swap_now() { sysctl -n vm.swapusage | awk '{ for (i = 1; i <= NF; i++) if ($i == "used") { v = $(i + 2); sub(/M$/, "", v); print v } }'; }
at_least() { awk -v a="$1" -v b="$2" 'BEGIN { exit !(a >= b) }'; }
over() { awk -v a="$1" -v b="$2" 'BEGIN { exit !(a > b) }'; }

commit=$(git rev-parse --short=7 HEAD)
[ -z "$(git status --porcelain)" ] || commit="$commit-dirty"
out="$root/build/bench-memtable/$commit-$(date +%Y%m%d-%H%M%S)"
[ "$smoke" -eq 0 ] || out="$out-smoke"
mkdir -p "$out"
say "building"
./gradlew -q :engine:testClasses :server:benchClasspath
./gradlew -q --stop >/dev/null 2>&1 || true
cp=$(cat server/build/bench-classpath.txt)

if [ "$smoke" -eq 0 ]; then
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do at_least "$(load_now)" 2 || break; sleep 10; done # the build's own load may settle
  b=$(busiest)
  ! at_least "$(load_now)" 2 || die "refusing to start: the load is $(load_now), the limit is 2. Busiest: $b"
  ! over "$(swap_now)" 512 || die "refusing to start: $(swap_now) MB of swap in use, the limit is 512"
  ! over "${b##*:}" 20 || die "refusing to start: $b % of a core, the limit is 20"
fi
{
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z'); commit: $commit; rounds: $rounds; busiest: $(busiest)"
  echo "machine: $(sysctl -n hw.model), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GiB RAM; $(uname -sr)"
  echo "java: $(java -version 2>&1 | sed -n 2p); load: $(sysctl -n vm.loadavg); swap: $(sysctl -n vm.swapusage)"
  echo "power: $(pmset -g batt 2>/dev/null | head -1 | sed "s/^Now drawing from //; s/'//g")"
} | tee "$out/session.txt"

data=""
stop_server() {
  [ -z "$server_pid" ] || { kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; }
  server_pid=""
  [ -z "$data" ] || rm -rf "${data:?}"
  data=""
}
trap stop_server EXIT
trap 'say "interrupted"; exit 130' INT TERM

engine_cp="$root/engine/build/classes/java/test:$cp"
bench=io.github.garima24112000.strata.engine.MemtableCostBench
flag() { if over "${1##*:}" 20 || over "${2##*:}" 20; then echo BUSY; else echo -; fi; }
port=17600
for part in executor server; do
  for round in $(seq 1 "$rounds"); do
    if [ $((round % 2)) -eq 1 ]; then order="off on"; else order="on off"; fi
    for mode in $order; do
      before=$(busiest)
      run="$out/$part-r$round-$mode"
      if [ "$part" = executor ]; then
        java -Xms4g -Xmx4g -XX:+UseG1GC -cp "$engine_cp" "$bench" "$mode" >"$run.txt"
        after=$(busiest)
        f=$(flag "$before" "$after")
        awk -F'\t' -v r="$round" -v f="$f" -v b="$before" -v a="$after" -v OFS='\t' '{ print "executor", $2, $1, r, $3, f, b, a }' "$run.txt" | tee -a "$out/raw.tsv"
      else
        port=$((port + 1))
        data=$(mktemp -d "$out/data.XXXXXX")
        java -Xms2g -Xmx2g -XX:+UseG1GC -cp "$cp" io.github.garima24112000.strata.server.MemtableServer "$mode" "$port" "$data" >"$run.server.txt" 2>&1 &
        server_pid=$!
        for _ in $(seq 1 500); do [ "$(redis-cli -p "$port" ping 2>/dev/null)" = PONG ] && break; sleep 0.02; done
        redis-benchmark -p "$port" -c 50 -P 16 -n 500000 -d 100 -r 100000 -t set -q >/dev/null 2>&1
        : >"$run.txt"
        for t in set rpush hset; do
          redis-benchmark -p "$port" -c 50 -P 16 -n 1000000 -d 100 -r 100000 -t "$t" --csv >>"$run.txt" 2>&1
        done
        redis-cli -p "$port" info persistence | tr -d '\r' >"$run.info.txt"
        after=$(busiest)
        f=$(flag "$before" "$after")
        [ "$(grep -c '^"[SRH]' "$run.txt")" -eq 3 ] && ! grep -qi 'error' "$run.txt" "$run.server.txt" || f=ERROR
        grep '^"[SRH]' "$run.txt" | tr -d '"' | awk -F, -v r="$round" -v m="$mode" -v f="$f" -v b="$before" -v a="$after" -v OFS='\t' '{ print "server", $1, m, r, $2, f, b, a }' | tee -a "$out/raw.tsv"
        stop_server
      fi
    done
  done
done
java -Xms2g -Xmx2g -XX:+UseG1GC -cp "$engine_cp" "$bench" heap | tee "$out/heap.txt"
echo "load at the end: $(sysctl -n vm.loadavg); swap: $(sysctl -n vm.swapusage)" | tee -a "$out/session.txt"

python3 -I - "$out/raw.tsv" <<'PY' | tee "$out/summary.txt"
import statistics, sys
runs = {}
for line in open(sys.argv[1]):
    part, case, mode, _, value, flag, *_ = line.rstrip("\n").split("\t")
    runs.setdefault((part, case), {"off": [], "on": []})[mode].append((float(value), flag))
for (part, case), modes in runs.items():
    clean = {m: [v for v, f in r if f == "-"] for m, r in modes.items()}
    shown = {m: " ".join(f"{v:.1f}" + ("" if f == "-" else f) for v, f in r) for m, r in modes.items()}
    unit = "ns for each command, less is better" if part == "executor" else "commands/s"
    print(f"{part} {case} ({unit})\n  without: {shown['off']}\n  with:    {shown['on']}")
    if min(len(c) for c in clean.values()) < 3:
        print("  not measured: fewer than 3 undisturbed runs")
        continue
    off, on = statistics.median(clean["off"]), statistics.median(clean["on"])
    apart = max(clean["off"]) < min(clean["on"]) or max(clean["on"]) < min(clean["off"])
    throughput = (off / on if part == "executor" else on / off) - 1
    print(f"  medians {off:.1f} and {on:.1f}: throughput {throughput:+.1%}; ranges {'apart' if apart else 'overlap'}; "
          f"{'A REAL DIFFERENCE (over 10%)' if apart and abs(throughput) >= 0.1 else 'no real difference (under 10%, or the ranges overlap)'}")
PY
[ "$smoke" -eq 0 ] || echo "SMOKE RUN: the numbers mean nothing"
say "kept in $out"
