#!/usr/bin/env bash
# Kill the server with kill -9 while clients write, start it again, and check everything (ADR-004, section 10).
#
#   scripts/crash.sh                         1,000 cycles at always, then 1,000 at everysec
#   scripts/crash.sh --cycles 100            that many for each level
#   scripts/crash.sh --durability everysec   one level
#   scripts/crash.sh --each 50               cycles on one directory before the next one starts empty
#   scripts/crash.sh --jobs 2                harnesses side by side for each level, which share the cycles (default 2)
#
# These are the cycles of CrashHarnessTest, which scripts/ci.sh runs 10 of for each level: 8 clients, both connection layers
# taking turns, log files of 500 bytes and a table for about every 4,000 bytes of log. One server in five has the sizes of the production
# server. After each kill the tables are also checked without the log. Stops at the first failure and prints its seed; the failing directory, with the log, the servers'
# output and the histories, stays in server/build/reports/crash/.
#
# Not part of scripts/ci.sh; it must pass before a section that changes the log closes. Output: build/crash/<commit>-<time>/.
# Exit codes: 0 every kill explained; 1 a failure; 2 usage error. Works with the bash 3.2 that ships with macOS.
set -euo pipefail

cycles=1000
each=50
jobs=2
levels="always everysec"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --cycles) cycles=${2:-}; shift 2 ;;
    --each) each=${2:-}; shift 2 ;;
    --jobs) jobs=${2:-}; shift 2 ;;
    --durability) levels=${2:-}; shift 2 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "crash: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
done
for n in "$cycles" "$each" "$jobs"; do
  case "$n" in ''|0|*[!0-9]*) echo "crash: --cycles, --each and --jobs need a number above 0" >&2; exit 2 ;; esac
done
[ "$jobs" -le "$cycles" ] || jobs=$cycles
case "$levels" in always|everysec|"always everysec") ;; *) echo "crash: --durability needs always or everysec" >&2; exit 2 ;; esac

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/crash/$(git rev-parse --short=7 HEAD)$dirty-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
{
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z'); commit $(git rev-parse HEAD)$dirty"
  echo "load: $(sysctl -n vm.loadavg 2>/dev/null || uptime); swap: $(sysctl -n vm.swapusage 2>/dev/null || true)"
  echo "busiest process: $(ps -Ao pcpu,comm -r | sed -n 2p)"
} | tee "$out/session.txt"
# A JVM of its own, not a Gradle task: "gradlew --stop" in another window would end a run of many minutes.
./gradlew -q --console=plain :server:benchClasspath
classpath=$(cat server/build/bench-classpath.txt)
start=$(date +%s)
pids=""
stop() { for p in $pids; do pkill -P "$p" 2>/dev/null || true; kill "$p" 2>/dev/null || true; done; }
trap 'stop; exit 130' INT TERM
for level in $levels; do
  for job in $(seq 1 "$jobs"); do
    share=$((cycles / jobs + (job <= cycles % jobs ? 1 : 0)))
    ( cd server && exec java -cp "$classpath" io.github.garima24112000.strata.server.CrashCycles "$level" "$share" "$each" ) \
      >"$out/$level-$job.txt" 2>&1 &
    pids="$pids $!"
  done
done
failed=0
for p in $pids; do wait "$p" || failed=1; done
for level in $levels; do
  cat "$out/$level"-*.txt | grep -v "^crash: PASS" || true
  # The parts' totals, added up. Every part must have printed one.
  cat "$out/$level"-*.txt | awk -v level="$level" -v want="$cycles" -v jobs="$jobs" '
    /^crash: PASS/ { parts++; kills += $4; writes += $6; kept += $8; replies += $15; found += $17; files += $23; mid += $26; tables += $36; deleted += $38; flush += $42; deletion += $50 }
    END { ok = parts == jobs && kills == want
      if (want >= 200 && mid == 0) { ok = 0; print "crash: no kill hit a new file: the count or the harness is broken" }
      if (want >= 200 && (flush == 0 || deletion == 0)) { ok = 0; print "crash: no kill hit a flush or a deletion: the count or the harness is broken" }
      printf "crash: %s %s: %d of %d kills explained; %d acknowledged writes, all kept; %d writes; %d replies; %d writes found without a reply; %d log files; %d kills while a new file had no record yet; %d tables; %d log files deleted; %d kills in the middle of a flush; %d before the end of a deletion\n",
        ok ? "PASS" : "FAIL", level, kills, want, kept, writes, replies, found, files, mid, tables, deleted, flush, deletion
      exit !ok }' | tee -a "$out/session.txt" || failed=1
done
echo "crash: took $(( $(date +%s) - start )) s" | tee -a "$out/session.txt"
[ "$failed" -eq 0 ] || { echo "crash: FAIL; output: $out; the failing directory: server/build/reports/crash/"; exit 1; }
echo "crash: PASS; output: $out"
