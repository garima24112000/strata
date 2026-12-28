#!/usr/bin/env bash
# Run the server on a simulated disk, let the power fail at every call to that disk, and check every state this can leave, or many of
# them (ADR-005).
#
#   scripts/power-loss.sh                         60 runs at always, then 60 at everysec
#   scripts/power-loss.sh --runs 6                that many for each level
#   scripts/power-loss.sh --durability everysec   one level
#
# These are the runs of PowerLossTest and PowerLossRestartTest, which scripts/ci.sh makes a few of. They take turns: four loads, several
# starts with crashes between them, and a failed sync; both connection layers. Most of them write many tables and delete log files. The
# fourth load, and one in four of the others with restarts, have the memtables of the production server and write none. Every run has a
# new seed. At everysec, a few runs with the real B of 32 MiB follow, with a total of their own. Stops a level at its first failure and prints the seed. build/power-loss/<run>/ then has failure.txt, the
# history, and the files that the power failure left.
#
# Not part of scripts/ci.sh. Output: build/power-loss/<commit>-<time>/.
# Exit codes: 0 every state is as promised; 1 a failure; 2 usage error. Works with the bash 3.2 that ships with macOS.
set -euo pipefail

runs=60
levels="always everysec"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --runs) [ "$#" -ge 2 ] || { echo "power-loss: --runs needs a number" >&2; exit 2; }; runs=$2; shift 2 ;;
    --durability) [ "$#" -ge 2 ] || { echo "power-loss: --durability needs a level" >&2; exit 2; }; levels=$2; shift 2 ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "power-loss: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
done
case "$runs" in ''|0*|*[!0-9]*) echo "power-loss: --runs needs a number above 0" >&2; exit 2 ;; esac
case "$levels" in always|everysec|"always everysec") ;; *) echo "power-loss: --durability needs always or everysec" >&2; exit 2 ;; esac

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/power-loss/$(git rev-parse --short=7 HEAD)$dirty-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
{
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z'); commit $(git rev-parse HEAD)$dirty"
  echo "load: $(sysctl -n vm.loadavg 2>/dev/null || uptime); swap: $(sysctl -n vm.swapusage 2>/dev/null || true)"
} | tee "$out/session.txt"
# A JVM of its own, not a Gradle task, as in scripts/crash.sh.
./gradlew -q --console=plain :server:benchClasspath
classpath=$(cat server/build/bench-classpath.txt)
start=$(date +%s)
failed=0
for level in $levels; do
  # The server's log lines go to a file of their own.
  java -Xmx1g -cp "$classpath" io.github.garima24112000.strata.server.PowerLossRuns "$level" "$runs" "$root/build/power-loss" \
    2>"$out/$level-server.txt" | tee "$out/$level.txt" || failed=1
  grep -q "^power-loss: PASS $level" "$out/$level.txt" || failed=1
done
echo "power-loss: took $(( $(date +%s) - start )) s" | tee -a "$out/session.txt"
[ "$failed" -eq 0 ] || { echo "power-loss: FAIL; output: $out"; exit 1; }
echo "power-loss: PASS; output: $out"
