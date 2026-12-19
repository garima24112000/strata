#!/usr/bin/env bash
# The event loop's fairness measurement (ADR-001, section 2: per-turn budget).
#
#   scripts/bench-fairness.sh [--budgets "64 256 1024 none"] [--floods "1 8"] [--rounds 3]
#                             [--seconds 10] [--interval-us 2000] [--layer event-loop|threads]
#                             [--patch FILE] [--flood-pause-ms N] [--busy-pct 20]
#                             [--gc-log] [--slow-ms N]
#
# For every round, budget and number of flooding clients: starts the server in its own JVM
# (LoopFairnessBench server), then that many flooding clients and one paced client, each in its own
# JVM, measuring over the same window of --seconds. A flooding client pipelines inline PINGs back to
# back (with --flood-pause-ms, its reader stops for N ms after every 1 MiB, so replies pile up on the
# server and are then written in bursts); the paced client sends one PING every --interval-us and waits for its reply. Configurations
# are interleaved within a round, so slow drift of the machine's load spreads over all of them; the
# budgets run in the order given in odd rounds and in reverse in even rounds, so none always goes
# first. --floods may include 0: the paced client alone.
# --gc-log writes a GC and safepoint log of every JVM (server, each flood, paced) into the run's
# directory, with wall-clock times; --slow-ms N makes the paced client list every PING slower than N
# ms with its send time (in paced.out, after its summary line), to line the two up.
# A budget is the commands per turn ("64", "none"), or commands and replies per turn ("64:256");
# a budget not given keeps the server's default.
#
# Prints one tab-separated row per run:
#   round budget floods flood_replies_per_s paced_count p50_us p99_us max_us load_1min
#   other_before other_during flag
# other_before and other_during are the busiest process outside the benchmark (its name:%CPU) in a
# 1 s sample by top just before the server starts and in the middle of the measuring window; the
# full samples are kept as top-before.txt and top-during.txt in the run's directory. flag is BUSY
# when either is above --busy-pct (default 20, percent of one core), and "-" otherwise. A run
# flagged BUSY measures the machine's other work too.
# and keeps everything in build/bench-fairness/<commit>-<time>/. With --patch (for example
# scripts/bench/turn-timing.patch, which prints the time of each service's read and write parts to
# the server's stderr when it stops), HEAD is checked out into a temporary worktree, the patch is
# applied there, and the server and clients run from that build; the working tree is not touched.
# Not part of ci.sh: it measures, and
# its numbers depend on the machine. Every number used anywhere goes in results/results-log.md.
set -euo pipefail

budgets="64 256 1024 none"
floods="1 8"
rounds=3
seconds=10
interval_us=2000
layer=event-loop
patch=""
pause=0
busy_pct=20
gclog=0
slow_ms=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --budgets) budgets=$2; shift ;;
    --floods) floods=$2; shift ;;
    --rounds) rounds=$2; shift ;;
    --seconds) seconds=$2; shift ;;
    --interval-us) interval_us=$2; shift ;;
    --layer) layer=$2; shift ;;
    --flood-pause-ms) pause=$2; shift ;;
    --busy-pct) busy_pct=$2; shift ;;
    --gc-log) gclog=1 ;;
    --slow-ms) slow_ms=$2; shift ;;
    --patch) patch=$(cd "$(dirname "$2")" && pwd)/$(basename "$2"); shift ;;
    *) echo "bench-fairness: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
commit=$(git rev-parse --short=7 HEAD)
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="build/bench-fairness/${commit}${dirty}-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
pids=()
worktree=""
cleanup() {
  for p in "${pids[@]:-}"; do [ -n "$p" ] && kill "$p" 2>/dev/null || true; done
  [ -z "$worktree" ] || git -C "$root" worktree remove --force "$worktree" 2>/dev/null || true
}
trap cleanup EXIT INT TERM
build=$root
if [ -n "$patch" ]; then
  worktree=$(mktemp -d "${TMPDIR:-/tmp}/strata-bench.XXXXXX")
  git worktree add -q --detach "$worktree" HEAD
  git -C "$worktree" apply "$patch"
  cp "$patch" "$out/"
  build=$worktree
fi
(cd "$build" && ./gradlew -q :server:benchClasspath)
cp=$(cat "$build/server/build/bench-classpath.txt")
main=io.github.garima24112000.strata.server.LoopFairnessBench
port=16380

# One 1 s CPU sample (top's second sample; its first is an average since boot). Writes the top 10
# processes to $1, leaving out the benchmark's own JVMs and top, and prints the busiest one left as
# name:%CPU. ps is not used: its %CPU is a decaying average, not the last second.
sample_cpu() {
  local file=$1 skip=" ${pids[*]:-} "
  top -l 2 -s 1 -n 20 -o cpu -stats pid,cpu,command 2>/dev/null \
    | awk -v skip="$skip" '/^PID/ { n++; next } n == 2 && NF >= 3 && $3 != "top" && index(skip, " " $1 " ") == 0' \
    | head -10 >"$file"
  awk 'NR == 1 { printf "%s:%s", $3, $2 }' "$file"
}

echo "commit ${commit}${dirty}; patch ${patch:-none}; flood pause ${pause} ms; layer $layer; $(sysctl -n hw.ncpu 2>/dev/null || nproc) cores; $(uname -sr)" | tee "$out/info.txt"
printf 'round\tbudget\tfloods\tflood_replies_per_s\tpaced_count\tp50_us\tp99_us\tmax_us\tload_1min\tother_before\tother_during\tflag\n' | tee "$out/results.tsv"
# gc_flags ROLE RUNDIR: the JVM flags of one process
gc_flags() {
  # The file name is quoted for -Xlog: a run's folder name has a colon (b64:256).
  [ "$gclog" = 1 ] && printf '%s' "-Xlog:gc,safepoint:file=\"$2/gc-$1.log\":time,uptime,level,tags"
  return 0
}
budgets_rev=$(echo "$budgets" | awk '{ for (i = NF; i > 0; i--) printf "%s%s", $i, (i > 1 ? " " : "") }')
for round in $(seq 1 "$rounds"); do
  if [ $((round % 2)) -eq 1 ]; then order=$budgets; else order=$budgets_rev; fi
  for f in $floods; do
    for b in $order; do
      port=$((port + 1))
      run="$out/r${round}-b${b}-f${f}"
      mkdir -p "$run"
      before=$(sample_cpu "$run/top-before.txt")
      load=$(sysctl -n vm.loadavg 2>/dev/null | awk '{print $2}' || cut -d' ' -f1 /proc/loadavg)
      # shellcheck disable=SC2046
      java $(gc_flags server "$run") -cp "$cp" "$main" server "$port" "$b" "$layer" >"$run/server.out" 2>"$run/server.err" &
      server_pid=$!; pids=("$server_pid")
      for _ in $(seq 1 100); do grep -q ready "$run/server.out" 2>/dev/null && break; sleep 0.1; done
      grep -q ready "$run/server.out" || { echo "server did not start: $(cat "$run/server.err")" >&2; exit 1; }
      start=$(( $(date +%s) * 1000 + 3000 ))
      client_pids=()
      i=0
      while [ "$i" -lt "$f" ]; do   # not seq: BSD seq 1 0 counts down
        i=$((i + 1))
        # shellcheck disable=SC2046
        java $(gc_flags "flood$i" "$run") -cp "$cp" "$main" flood "$port" "$start" "$seconds" "$pause" >"$run/flood$i.out" 2>"$run/flood$i.err" &
        client_pids+=("$!")
      done
      # shellcheck disable=SC2046
      java $(gc_flags paced "$run") -cp "$cp" "$main" paced "$port" "$start" "$seconds" "$interval_us" "$slow_ms" >"$run/paced.out" 2>"$run/paced.err" &
      client_pids+=("$!")
      pids+=("${client_pids[@]}")
      during_file="$run/top-during.txt"
      ( sleep $(( (start - $(date +%s) * 1000) / 1000 + seconds / 2 )); sample_cpu "$during_file" >/dev/null ) &
      sampler_pid=$!
      for p in "${client_pids[@]}"; do wait "$p" || { echo "a client failed in $run" >&2; exit 1; }; done
      wait "$sampler_pid" 2>/dev/null || true
      during=$(awk 'NR == 1 { printf "%s:%s", $3, $2 }' "$during_file" 2>/dev/null)
      kill "$server_pid"; wait "$server_pid" 2>/dev/null || true
      flag=$(printf '%s\n%s\n' "${before##*:}" "${during##*:}" \
        | awk -v lim="$busy_pct" '$1 + 0 > lim { b = 1 } END { print b ? "BUSY" : "-" }')
      total=$( (cat "$run"/flood*.out 2>/dev/null || true) | awk '{ s += $3 } END { printf "%.0f", s }')
      paced=$(awk '/^paced/ { print $3 "\t" $5 "\t" $7 "\t" $9 }' "$run/paced.out")
      printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$round" "$b" "$f" "$total" "$paced" "$load" \
        "${before:-?}" "${during:-?}" "$flag" | tee -a "$out/results.tsv"
      grep '^timing' "$run/server.err" | sed "s/^/  r${round} b${b} f${f} /" | tee -a "$out/timing.txt" || true
    done
  done
done
echo "kept in $out"
