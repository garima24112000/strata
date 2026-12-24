#!/usr/bin/env bash
# Kill the server with kill -9 while clients write, start it again, and check everything (ADR-004, section 10).
#
#   scripts/crash.sh                         1,000 cycles at always, then 1,000 at everysec
#   scripts/crash.sh --cycles 100            that many for each level
#   scripts/crash.sh --durability everysec   one level
#   scripts/crash.sh --each 50               cycles on one directory before the next one starts empty
#
# These are the cycles of CrashHarnessTest, which scripts/ci.sh runs 10 of for each level: 8 clients, log files of 500 bytes, both
# connection layers taking turns. Stops at the first failure and prints its seed; the failing directory, with the log, the servers'
# output and the histories, stays in server/build/reports/crash/.
#
# Not part of scripts/ci.sh; it must pass before a section that changes the log closes. Output: build/crash/<commit>-<time>/.
# Exit codes: 0 every kill explained; 1 a failure; 2 usage error. Works with the bash 3.2 that ships with macOS.
set -euo pipefail

cycles=1000
each=50
levels="always everysec"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --cycles) cycles=${2:-}; shift 2 ;;
    --each) each=${2:-}; shift 2 ;;
    --durability) levels=${2:-}; shift 2 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "crash: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
done
case "$cycles$each" in ''|*[!0-9]*) echo "crash: --cycles and --each need a number" >&2; exit 2 ;; esac
[ "$cycles" -gt 0 ] && [ "$each" -gt 0 ] || { echo "crash: --cycles and --each must be above 0" >&2; exit 2; }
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
for level in $levels; do
  start=$(date +%s)
  if ! ./gradlew -q --console=plain :server:crash "-PcrashLevel=$level" "-PcrashCycles=$cycles" "-PcrashEach=$each" 2>&1 | tee "$out/$level.txt"; then
    echo "crash: FAIL $level; output: $out"
    exit 1
  fi
  grep -q "^crash: PASS $level: $cycles kills" "$out/$level.txt" || { echo "crash: FAIL $level: no result; output: $out"; exit 1; }
  echo "crash: $level took $(( $(date +%s) - start )) s" | tee -a "$out/session.txt"
done
echo "crash: PASS; output: $out"
