#!/usr/bin/env bash
# Both connection layers under redis-benchmark (ADR-001, section 6: choosing the default server),
# with the real redis-server as a reference, not a target.
#
#   scripts/bench-servers.sh [--rounds 5] [--servers "threads event-loop redis"]
#                            [--clients "50 500 5000"] [--requests 200000]
#                            [--pipeline-requests 1000000] [--no-idle] [--no-pipeline]
#                            [--max-load 4] [--max-swap-mb 512] [--busy-pct 20] [--durability none]
#   scripts/bench-servers.sh --quick     the short check (README): 2 rounds, threads and event-loop,
#                                        50 clients and the pipelined case, no idle step; under 5 min
#
# Per round, the servers run one after the other, each in a fresh process: odd rounds in the order
# given, even rounds reversed, so neither Strata server always goes first. Per server:
#   1. start; memory "start";
#   2. 5,000 idle connections (redis-benchmark -I); memory "idle5000"; the connections close;
#   3. warm-up, not counted: SET and GET, 50 clients, 300,000 requests;
#   4. the cases: SET and GET with each --clients count (-n --requests), then SET and GET pipelined
#      (-P 16, 50 clients, -n --pipeline-requests); payload 3 bytes, one key (redis-benchmark's
#      defaults); latencies with 3 decimals;
#   5. memory "after"; stop.
# Memory of a Strata server: RSS, then a full GC (jcmd GC.run), then RSS again, the heap used and
# committed (GC.heap_info), and native memory tracking's total and thread stacks (VM.native_memory).
# Virtual threads' stacks live in the heap, so they are in "heap used after GC"; the platform
# threads' stacks are the NMT stack figure (on macOS NMT counts a thread's whole reserved stack as
# committed, so it is an upper bound). Of redis-server: RSS and INFO's used_memory.
# Every Strata JVM gets the same flags (JVM_FLAGS below, recorded) and a GC log; the summary gives
# the number of GC pauses and the longest, leaving out the full GCs the memory steps ask for.
#
# Every case is checked: redis-benchmark's exit code, "Could not connect", "Error from server"
# (it prints at most one error reply per second, so any error shows), and the requests completed
# against the requests asked. A case that fails a check is marked ERROR in raw.tsv and is left out
# of the medians; the summary lists it.
# Each server's run is flagged BUSY when a process outside the benchmark used more than --busy-pct
# of a core in a 1 s top sample just before the server starts or during its 500-client case (or its
# first case, without one) (the
# same sampling as bench-fairness.sh; during the load, kernel_task is not counted, because it carries
# the benchmark's own loopback traffic).
#
# Refuses to start when the 1-minute load average is above --max-load or more than --max-swap-mb of
# swap is in use. Raises the open-file limit for this script's processes only (ulimit -n), and
# changes no system setting: the listen backlog (kern.ipc.somaxconn) and the local port range are
# recorded, and before each step it waits until enough local ports are free (connections closed by
# the client wait in TIME_WAIT for 2 x MSL; counted with the kernel's TCP socket count). A step that a limit blocks is reported, not skipped
# silently.
#
# Output: build/bench-servers/<commit>-<time>/: session.txt (machine, OS, Java, redis, load, swap,
# power, limits, flags), raw.tsv (one row per round, server, case and test), memory.tsv, gc.tsv,
# summary.md (median and range over the clean rounds), and every tool's raw output per run.
# Strata runs with --durability none unless --durability always is given (its log is then in the run's
# directory, removed when the server stops); redis-server runs with persistence off (its defaults are
# recorded first). redis-benchmark sends a client's next request only after the reply, so its
# latencies understate waiting time (coordinated omission). Not part of ci.sh. Every number used
# anywhere goes in results/results-log.md. Works with the bash 3.2 that ships with macOS.
set -euo pipefail

rounds=5
servers="threads event-loop redis"
clients="50 500 5000"
requests=200000
prequests=1000000
idle=1
pipeline=1
max_load=4
max_swap_mb=512
busy_pct=20
durability=none
idle_clients=5000
warmup_requests=300000
while [ "$#" -gt 0 ]; do
  case "$1" in
    --rounds) rounds=$2; shift ;;
    --servers) servers=$2; shift ;;
    --clients) clients=$2; shift ;;
    --requests) requests=$2; shift ;;
    --pipeline-requests) prequests=$2; shift ;;
    --no-idle) idle=0 ;;
    --no-pipeline) pipeline=0 ;;
    --max-load) max_load=$2; shift ;;
    --max-swap-mb) max_swap_mb=$2; shift ;;
    --busy-pct) busy_pct=$2; shift ;;
    --durability) durability=$2; shift ;;
    --quick) rounds=2; servers="threads event-loop"; clients="50"; idle=0 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "bench-servers: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf 'bench-servers: %s\n' "$*"; }
die() { printf 'bench-servers: %s\n' "$*" >&2; exit 2; }

# Same flags for both Strata servers. NMT (summary) costs a little on both alike.
JVM_FLAGS="-Xms256m -Xmx2g -XX:+UseG1GC -XX:NativeMemoryTracking=summary"

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
for tool in redis-benchmark redis-cli redis-server java jcmd python3 netstat top; do
  command -v "$tool" >/dev/null 2>&1 || die "needs $tool on the PATH"
done

# ---- the machine must be quiet before anything starts
load1=$(sysctl -n vm.loadavg | awk '{ print $2 }')
swap_mb=$(sysctl -n vm.swapusage | awk '{ for (i = 1; i <= NF; i++) if ($i == "used") { v = $(i + 2); sub(/M$/, "", v); print int(v) } }')
if awk -v l="$load1" -v m="$max_load" 'BEGIN { exit !(l > m) }'; then
  die "refusing to start: load average (1 min) is $load1, above --max-load $max_load. Close other work and wait."
fi
if [ "${swap_mb:-0}" -gt "$max_swap_mb" ]; then
  die "refusing to start: $swap_mb MB of swap in use, above --max-swap-mb $max_swap_mb. Restart or free memory first."
fi

commit=$(git rev-parse --short=7 HEAD)
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/bench-servers/${commit}${dirty}-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"

say "building the production server (installDist)"
./gradlew -q :server:installDist
./gradlew -q --stop >/dev/null 2>&1 || true   # no Gradle daemon left running during the measurement
lib="$root/server/build/install/server/lib"
main=io.github.garima24112000.strata.server.Main

# ---- limits: open files for this script's processes only; ports and backlog are only read
want_fd=$((idle_clients * 2 + 2000))
fd_before=$(ulimit -n)
if [ "$fd_before" != "unlimited" ] && [ "$fd_before" -lt "$want_fd" ]; then
  ulimit -n "$want_fd" 2>/dev/null || say "could not raise the open-file limit to $want_fd (it stays $fd_before)"
fi
fd_now=$(ulimit -n)
somaxconn=$(sysctl -n kern.ipc.somaxconn)
port_first=$(sysctl -n net.inet.ip.portrange.first)
port_last=$(sysctl -n net.inet.ip.portrange.last)
msl=$(sysctl -n net.inet.tcp.msl)
port_total=$((port_last - port_first + 1))

{
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z')"
  echo "commit: ${commit}${dirty} ($(git rev-parse HEAD))"
  echo "machine: $(sysctl -n hw.model), $(sysctl -n hw.ncpu) cores, $(( $(sysctl -n hw.memsize) / 1073741824 )) GiB RAM"
  echo "os: $(sw_vers -productName) $(sw_vers -productVersion) ($(sw_vers -buildVersion)), $(uname -sr)"
  echo "java: $(java -version 2>&1 | head -2 | tail -1)"
  echo "redis-server: $(redis-server --version)"
  echo "redis-benchmark: $(redis-benchmark --version 2>&1 | head -1)"
  echo "load average at start: $(sysctl -n vm.loadavg)"
  echo "swap at start: $(sysctl -n vm.swapusage)"
  echo "power: $(pmset -g batt 2>/dev/null | head -1 | sed "s/^Now drawing from //; s/'//g")"
  echo "open files (ulimit -n): $fd_before before, $fd_now for this run (kern.maxfilesperproc $(sysctl -n kern.maxfilesperproc))"
  echo "listen backlog: kern.ipc.somaxconn $somaxconn (Strata and redis-server ask for 511; the kernel caps it)"
  echo "local ports: $port_first-$port_last ($port_total), TCP MSL $msl ms (TIME_WAIT $((2 * msl / 1000)) s)"
  echo "jvm flags (both Strata servers): $JVM_FLAGS -Xlog:gc:file=<run>/gc.log:time,uptime,level,tags"
  echo "rounds $rounds; servers $servers; clients $clients; requests $requests; pipelined: $([ "$pipeline" = 1 ] && echo "-P 16, 50 clients, $prequests requests" || echo no); idle step: $([ "$idle" = 1 ] && echo "$idle_clients connections" || echo no); warm-up $warmup_requests requests, 50 clients"
  echo "Strata runs with --durability $durability; redis-server runs with save \"\" and appendonly no."
} >"$out/session.txt"
cat "$out/session.txt"

server_pid=""
helper_pid=""
cleanup() {
  [ -z "$helper_pid" ] || kill "$helper_pid" 2>/dev/null || true
  [ -z "$server_pid" ] || { kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; }
}
trap cleanup EXIT
trap 'echo >&2; say "interrupted"; exit 130' INT TERM

# redis-server's own persistence defaults, before they are turned off for the measurement.
port=17000
redis-server --port "$port" --daemonize no --dir "$out" --logfile "$out/redis-defaults.log" &
server_pid=$!
for _ in $(seq 1 50); do [ "$(redis-cli -p "$port" ping 2>/dev/null)" = PONG ] && break; sleep 0.1; done
{ echo "redis-server defaults (no config file):"; redis-cli -p "$port" config get save; redis-cli -p "$port" config get appendonly; \
  redis-cli -p "$port" config get tcp-backlog; redis-cli -p "$port" config get maxclients; } | tee -a "$out/session.txt"
redis-cli -p "$port" shutdown nosave >/dev/null 2>&1 || kill "$server_pid" 2>/dev/null || true
wait "$server_pid" 2>/dev/null || true; server_pid=""

# ---- helpers
# One 1 s CPU sample (top's second sample). Writes the top 10 processes to $1, leaving out the
# server under test, redis-benchmark and top, and prints the busiest one left as name:%CPU. With a
# second argument "load", kernel_task is left out of the busiest too (it is still in the file): during
# the load it carries the benchmark's own loopback TCP traffic.
sample_cpu() {
  local file=$1 skip=" ${server_pid:-} "
  top -l 2 -s 1 -n 20 -o cpu -stats pid,cpu,command 2>/dev/null \
    | awk -v skip="$skip" '/^PID/ { n++; next }
        n == 2 && NF >= 3 && $3 != "top" && $3 !~ /^redis-bench/ && index(skip, " " $1 " ") == 0 && k++ < 10' \
    >"$file" || true
  awk -v load="${2:-}" '!(load == "load" && $3 == "kernel_task") { printf "%s:%s", $3, $2; exit }' "$file"
}

used_ports() { # TCP sockets on this machine in any state, TIME_WAIT included (an upper bound on
  # the local ports in use). netstat is not used: it sometimes printed nothing, with exit code 0,
  # while thousands of sockets were open (journal, step 3.3).
  sysctl -n net.inet.tcp.pcbcount
}

# wait_ports NEED LABEL: until NEED ephemeral ports are free; returns 1 after 3 x TIME_WAIT.
wait_ports() {
  local need=$1 label=$2 limit=$((6 * msl / 1000)) waited=0 used free
  while :; do
    used=$(used_ports); free=$((port_total - used))
    [ "$free" -ge "$need" ] && return 0
    if [ "$waited" -ge "$limit" ]; then
      say "$label: only $free local ports free after ${waited}s, $need needed"
      return 1
    fi
    [ "$waited" -eq 0 ] && say "$label: waiting for local ports ($free free, $need needed)"
    sleep 2; waited=$((waited + 2))
  done
}

established() { # TCP connections ESTABLISHED held by the server process
  lsof -nP -a -p "$server_pid" -iTCP -sTCP:ESTABLISHED 2>/dev/null | awk 'NR > 1' | wc -l | tr -d ' '
}

# mem ROUND SERVER POINT RUNDIR: one row of memory.tsv
mem() {
  local r=$1 s=$2 point=$3 dir=$4 rss rss_gc heap_used heap_comm nmt threads stack used_memory
  rss=$(ps -o rss= -p "$server_pid" | tr -d ' ')
  if [ "$s" = redis ]; then
    used_memory=$(redis-cli -p "$port" info memory | awk -F: '$1 == "used_memory" { print int($2 / 1024) }')
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$r" "$s" "$point" "$rss" "-" "$used_memory" "-" "-" "-" "-" >>"$out/memory.tsv"
    return
  fi
  jcmd "$server_pid" GC.run >/dev/null
  sleep 0.5
  rss_gc=$(ps -o rss= -p "$server_pid" | tr -d ' ')
  jcmd "$server_pid" GC.heap_info >"$dir/heap-$point.txt"
  jcmd "$server_pid" VM.native_memory summary >"$dir/nmt-$point.txt"
  heap_used=$(awk '/garbage-first heap/ { for (i = 1; i <= NF; i++) if ($i == "used") { v = $(i + 1); sub(/K.*/, "", v); print v; exit } }' "$dir/heap-$point.txt")
  heap_comm=$(awk '/garbage-first heap/ { for (i = 1; i <= NF; i++) if ($i == "total") { v = $(i + 1); sub(/K.*/, "", v); print v; exit } }' "$dir/heap-$point.txt")
  nmt=$(awk '/^Total:/ { match($0, /committed=[0-9]+KB/); print substr($0, RSTART + 10, RLENGTH - 12); exit }' "$dir/nmt-$point.txt")
  threads=$(awk '/\(threads? #[0-9]+\)/ { match($0, /#[0-9]+/); print substr($0, RSTART + 1, RLENGTH - 1); exit }' "$dir/nmt-$point.txt")
  stack=$(awk '/\(stack: reserved=/ { match($0, /committed=[0-9]+KB/); print substr($0, RSTART + 10, RLENGTH - 12); exit }' "$dir/nmt-$point.txt")
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$r" "$s" "$point" "$rss" "$rss_gc" "$heap_used" "$heap_comm" \
    "${nmt:--}" "${threads:--}" "${stack:--}" >>"$out/memory.tsv"
}

# bench ROUND SERVER CASE CLIENTS PIPELINE REQUESTS RUNDIR FLAG: one redis-benchmark call (SET, GET)
bench() {
  local r=$1 s=$2 case=$3 c=$4 p=$5 n=$6 dir=$7 flag=$8 log rc=0 note
  log="$dir/$case.txt"
  if ! wait_ports $((2 * c + 500)) "r$r $s $case"; then
    printf '%s\t%s\t%s\tSET,GET\t%s\t%s\t%s\t-\t-\t-\t-\t-\tBLOCKED\tnot enough free local ports\t%s\n' \
      "$r" "$s" "$case" "$c" "$p" "$n" "$flag" >>"$out/raw.tsv"
    return
  fi
  redis-benchmark -p "$port" -c "$c" -n "$n" -P "$p" -t set,get --precision 3 >"$log.raw" 2>&1 || rc=$?
  tr '\r' '\n' <"$log.raw" | grep -v 'rps=' >"$log"
  note=""
  [ "$rc" -eq 0 ] || note="exit $rc"
  grep -q "Could not connect" "$log" && note="${note:+$note; }could not connect"
  grep -q "Error from server" "$log" && note="${note:+$note; }error replies: $(grep -m1 'Error from server' "$log" | cut -c1-80)"
  awk -v r="$r" -v s="$s" -v cs="$case" -v c="$c" -v p="$p" -v n="$n" -v note="$note" -v flag="$flag" '
    /^====== .* ======$/ { t = $2; next }
    /requests completed in/ { done[t] = $1 }
    /throughput summary:/ { rps[t] = $3 }
    /avg +min +p50/ { getline; p50[t] = $3; p99[t] = $5; mx[t] = $6; order[++k] = t }
    END {
      split("SET GET", want, " ")
      for (i = 1; i <= 2; i++) {
        t = want[i]; st = "ok"; why = note
        if (!(t in done)) { st = "ERROR"; why = why (why ? "; " : "") "no result" }
        else if (done[t] + 0 != n + 0) { st = "ERROR"; why = why (why ? "; " : "") done[t] " of " n " requests completed" }
        else if (note != "") st = "ERROR"
        printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", r, s, cs, t, c, p, n,
          (t in done) ? done[t] : "-", (t in rps) ? rps[t] : "-", (t in p50) ? p50[t] : "-",
          (t in p99) ? p99[t] : "-", (t in mx) ? mx[t] : "-", st, (why ? why : "-"), flag
      }
    }' "$log" >>"$out/raw.tsv"
  tail -2 "$out/raw.tsv" | awk -F'\t' '{ printf "  r%s %-10s %-6s %-3s %9s rps  p50 %s  p99 %s  max %s  %s %s\n", $1, $2, $3, $4, $9, $10, $11, $12, $13, ($14 == "-" ? "" : $14) }'
}

start_server() { # SERVER RUNDIR
  local s=$1 dir=$2
  port=$((port + 1))
  if [ "$s" = redis ]; then
    redis-server --port "$port" --save "" --appendonly no --daemonize no --dir "$dir" --logfile "$dir/redis.log" &
  else
    # shellcheck disable=SC2086
    java $JVM_FLAGS "-Xlog:gc:file=$dir/gc.log:time,uptime,level,tags" -cp "$lib/*" "$main" \
      --port "$port" --server "$s" --durability "$durability" --dir "$dir/data" >"$dir/server.out" 2>"$dir/server.err" &
  fi
  server_pid=$!
  for _ in $(seq 1 100); do [ "$(redis-cli -p "$port" ping 2>/dev/null)" = PONG ] && return 0; sleep 0.1; done
  die "$s did not start; see $dir"
}

stop_server() {
  kill "$server_pid" 2>/dev/null || true
  wait "$server_pid" 2>/dev/null || true
  server_pid=""
  rm -rf "$out"/*/data # the log of the server that has just stopped
}

gc_row() { # ROUND SERVER RUNDIR: pauses, not counting the full GCs the memory steps ask for
  # (jcmd GC.run is logged as "Pause Full (Diagnostic Command)")
  local r=$1 s=$2 dir=$3
  if [ "$s" = redis ]; then return; fi
  awk -v r="$r" -v s="$s" '
    /Pause/ && !/Diagnostic Command|System.gc/ && match($0, /[0-9.]+ms$/) { v = substr($0, RSTART, RLENGTH - 2) + 0; n++; tot += v; if (v > mx) mx = v }
    /Pause Full/ && !/Diagnostic Command|System.gc/ { full++ }
    END { printf "%s\t%s\t%d\t%.3f\t%.3f\t%d\n", r, s, n, mx, tot, full }' "$dir/gc.log" >>"$out/gc.tsv"
}

printf 'round\tserver\tcase\ttest\tclients\tpipeline\trequests\tcompleted\trps\tp50_ms\tp99_ms\tmax_ms\tstatus\tnote\tflag\n' >"$out/raw.tsv"
printf 'round\tserver\tpoint\trss_kb\trss_after_gc_kb\theap_used_after_gc_kb\theap_committed_kb\tnmt_committed_kb\tthreads\tthread_stacks_committed_kb\n' >"$out/memory.tsv"
printf 'round\tserver\tpauses\tlongest_ms\ttotal_ms\tfull_gcs\n' >"$out/gc.tsv"
printf 'round\tserver\tother_before\tother_during\tflag\tload_1min\tswap\tidle_reached\n' >"$out/runs.tsv"

# The CPU sample during the load is taken in the 500-client case, or the first case without one.
sample_case=500
case " $clients " in *" 500 "*) ;; *) sample_case=${clients%% *} ;; esac
order_fwd=$servers
order_rev=$(echo "$servers" | awk '{ for (i = NF; i > 0; i--) printf "%s%s", $i, (i > 1 ? " " : "") }')
for round in $(seq 1 "$rounds"); do
  if [ $((round % 2)) -eq 1 ]; then order=$order_fwd; else order=$order_rev; fi
  say "round $round of $rounds: $order"
  for s in $order; do
    dir="$out/r$round-$s"
    mkdir -p "$dir"
    wait_ports $((idle_clients + 500)) "r$round $s start" || true
    before=$(sample_cpu "$dir/top-before.txt")
    load=$(sysctl -n vm.loadavg | awk '{ print $2 }')
    swap=$(sysctl -n vm.swapusage | awk '{ for (i = 1; i <= NF; i++) if ($i == "used") print $(i + 2) }')
    start_server "$s" "$dir"
    sleep 1
    mem "$round" "$s" start "$dir"

    reached="-"
    if [ "$idle" = 1 ]; then
      if wait_ports $((idle_clients + 500)) "r$round $s idle"; then
        redis-benchmark -p "$port" -I -c "$idle_clients" >"$dir/idle.txt" 2>&1 &
        helper_pid=$!
        reached=0
        for _ in $(seq 1 90); do
          reached=$(established)
          [ "$reached" -ge "$idle_clients" ] && break
          kill -0 "$helper_pid" 2>/dev/null || break
          sleep 1
        done
        sleep 2
        reached=$(established)
        if [ "$reached" -ge "$idle_clients" ]; then
          mem "$round" "$s" idle$idle_clients "$dir"
        else
          say "r$round $s: only $reached of $idle_clients idle connections were established; memory not taken"
          printf '%s\t%s\tidle%s\tBLOCKED: %s of %s connections\n' "$round" "$s" "$idle_clients" "$reached" "$idle_clients" >>"$out/memory.tsv"
        fi
        kill "$helper_pid" 2>/dev/null || true; wait "$helper_pid" 2>/dev/null || true; helper_pid=""
      else
        reached="BLOCKED (ports)"
      fi
    fi

    wait_ports 1000 "r$round $s warm-up" || true
    redis-benchmark -p "$port" -c 50 -n "$warmup_requests" -t set,get -q >"$dir/warmup.txt" 2>&1 || true

    during="?"
    flag="-"
    for c in $clients; do
      if [ "$c" = "$sample_case" ]; then
        ( sample_cpu "$dir/top-during.txt" load >"$dir/top-during.busiest" ) &
        sampler=$!
      fi
      bench "$round" "$s" "c$c" "$c" 1 "$requests" "$dir" "?"
      if [ "$c" = "$sample_case" ]; then
        wait "$sampler" 2>/dev/null || true
        during=$(cat "$dir/top-during.busiest" 2>/dev/null || true)
      fi
    done
    if [ "$pipeline" = 1 ]; then
      bench "$round" "$s" "p16" 50 16 "$prequests" "$dir" "?"
    fi
    flag=$(printf '%s\n%s\n' "${before##*:}" "${during##*:}" \
      | awk -v lim="$busy_pct" '$1 + 0 > lim { b = 1 } END { print b ? "BUSY" : "-" }')
    # The run's flag goes on each of its rows (the cases were written with "?").
    awk -F'\t' -v OFS='\t' -v r="$round" -v s="$s" -v f="$flag" '$1 == r && $2 == s && $15 == "?" { $15 = f } { print }' \
      "$out/raw.tsv" >"$out/raw.tmp" && mv "$out/raw.tmp" "$out/raw.tsv"

    mem "$round" "$s" after "$dir"
    stop_server
    gc_row "$round" "$s" "$dir"
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$round" "$s" "${before:-?}" "${during:-?}" "$flag" "$load" "$swap" "$reached" >>"$out/runs.tsv"
    say "r$round $s: other busiest before ${before:-?}, during ${during:-?}: ${flag}"
  done
done

python3 -I "$root/scripts/bench/servers-summary.py" "$out" | tee "$out/summary.md"
say "kept in $out"
