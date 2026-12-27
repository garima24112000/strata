#!/usr/bin/env bash
# The crash harness on LazyFS, a file system for Linux that forgets what was not synced (ADR-005, section 7; ADR-011): a second opinion about the
# syncs of files, with the real server, real system calls and a file system written by someone else. By hand; not part of scripts/ci.sh.
#
#   scripts/lazyfs.sh                 100 cycles for each level, then 20 with a torn write, then the proof with planted bugs
#   scripts/lazyfs.sh --cycles 10     that many for each level
#   scripts/lazyfs.sh --torn 5        that many with a torn write for each level
#
# One cycle: 8 clients load the server, kill -9, LazyFS drops what is not synced, a new start, and everything read back must be explained
# by what the clients had been told. With a torn write, LazyFS writes a part of one write of the log and dies.
# Log files of 500 bytes and a table for about every 4,000 bytes of log; one server in five has the sizes of the production server. With a
# torn write the log is one large file, so no log file is deleted.
# The proof: the same run must fail with planted bug H1 (the log counts a batch as synced without a sync) and with M5 (a table is not
# synced before the manifest names it). Then 10 more cycles for each level without a bug must pass.
# The two levels run side by side, each in a container of its own with 2 processors.
#
# Needs Docker, already running: this script never starts, stops or configures it. It builds the image strata-lazyfs:0.3.1 once (only
# this needs the network; it also fetches the two base images named in scripts/lazyfs/Dockerfile). Each run is one container with a name
# of its own, --rm, no network, the capability SYS_ADMIN and /dev/fuse, both needed to mount. It touches no other container, and compares
# the list of the others before and after.
#
# LazyFS does not test the sync of a directory: it passes creating, renaming and deleting files straight on.
# Output: build/lazyfs/<commit>-<time>/. A failure leaves the harness's directory there, in build/reports/crash/.
# Exit codes: 0 as expected; 1 a failure; 2 usage error, or Docker or /dev/fuse is not there. Works with the bash 3.2 of macOS.
set -euo pipefail

readonly IMAGE="strata-lazyfs:0.3.1"
readonly PLANTED="H1 M5"
cycles=100
torn=20
while [ "$#" -gt 0 ]; do
  case "$1" in
    --cycles) cycles=${2:-}; [ "$#" -ge 2 ] && shift; shift ;;
    --torn) torn=${2:-}; [ "$#" -ge 2 ] && shift; shift ;;
    -h|--help) awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 0 ;;
    *) echo "lazyfs: unknown argument: $1 (see --help)" >&2; exit 2 ;;
  esac
done
for n in "$cycles" "$torn"; do
  case "$n" in ''|0*|*[!0-9]*) echo "lazyfs: --cycles and --torn need a number above 0" >&2; exit 2 ;; esac
done

command -v docker >/dev/null 2>&1 || { echo "lazyfs: there is no docker command. Nothing was run." >&2; exit 2; }
docker info >/dev/null 2>&1 || { echo "lazyfs: Docker is not running, and this script never starts it. Nothing was run." >&2; exit 2; }

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
dirty=""; [ -z "$(git status --porcelain)" ] || dirty="-dirty"
out="$root/build/lazyfs/$(git rev-parse --short=7 HEAD)$dirty-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$out"
work=$(mktemp -d "${TMPDIR:-/tmp}/strata-lazyfs.XXXXXX")
stop_own() { # the containers whose ids this script was given, and no other
  local cidfile
  for cidfile in "$work"/container-*; do
    if [ -s "$cidfile" ]; then docker kill "$(cat "$cidfile")" >/dev/null 2>&1 || true; fi
  done
}
cleanup() {
  stop_own
  for bug in $PLANTED; do git -C "$root" worktree remove --force "$work/$bug" >/dev/null 2>&1 || true; done
  rm -rf "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

others() { docker ps -a --no-trunc --format '{{.ID}} {{.Names}} {{.Image}} {{.State}}' | sort; }
others >"$out/containers-before.txt"
{
  echo "date: $(date '+%Y-%m-%d %H:%M:%S %Z'); commit $(git rev-parse HEAD)$dirty"
  echo "load: $(sysctl -n vm.loadavg 2>/dev/null || uptime); swap: $(sysctl -n vm.swapusage 2>/dev/null || true)"
  echo "busiest process: $(ps -Ao pcpu,comm -r | sed -n 2p)"
  echo "docker: $(docker version --format '{{.Server.Version}} {{.Server.Os}}/{{.Server.Arch}} {{.Server.KernelVersion}}' 2>/dev/null || true)"
} | tee "$out/session.txt"

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "lazyfs: building the image $IMAGE; log: $out/image.log"
  docker build --tag "$IMAGE" "$root/scripts/lazyfs" >"$out/image.log" 2>&1 \
    || { tail -n 20 "$out/image.log" >&2; echo "lazyfs: FAIL: the image could not be built" >&2; exit 1; }
fi

# prepare DIR TO: the test classes and libraries of the checkout in DIR, under numbers, and the class path they have in the container
prepare() {
  local n=0 entry
  ( cd "$1" && ./gradlew -q --console=plain :server:benchClasspath )
  mkdir -p "$2"
  : >"$2/classpath"
  while IFS= read -r entry; do
    [ -e "$entry" ] || continue
    n=$((n + 1))
    if [ -d "$entry" ]; then cp -R "$entry" "$2/$n"; else cp "$entry" "$2/$n.jar"; fi
    if [ -d "$entry" ]; then printf '/strata/%s:' "$n"; else printf '/strata/%s.jar:' "$n"; fi >>"$2/classpath"
  done < <(tr ':' '\n' <"$1/server/build/bench-classpath.txt")
}

# run NAME CLASSES LEVEL KIND CYCLES -> the exit code of the run in a container of its own; its output is in $out/NAME/run.txt
run() {
  local name=$1 classes=$2 rc=0 cidfile="$work/container-$1"
  mkdir -p "$out/$name"
  rm -f "$cidfile"
  docker run --rm --cidfile "$cidfile" --name "strata-lazyfs-$$-$name" --label strata=lazyfs --network none \
    --cap-add SYS_ADMIN --device /dev/fuse --memory 3g --cpus 2 \
    -v "$classes:/strata:ro" -v "$root/scripts/lazyfs:/lazyfs-scripts:ro" -v "$out/$name:/out" -w /out "$IMAGE" \
    /opt/java/bin/java -Xmx512m -cp "$(cat "$classes/classpath")" io.github.garima24112000.strata.server.LazyFsCycles \
    "$3" "$4" "$5" 20 /mnt/lazyfs /var/lib/lazyfs /run/lazyfs-commands /run/lazyfs-finished /lazyfs-scripts/mount.sh \
    >"$out/$name/run.txt" 2>&1 || rc=$?
  rm -f "$cidfile"
  return "$rc"
}

# levels SUFFIX KIND CYCLES: both levels at the same time, without a bug
levels() {
  local level pids="" pid
  for level in always everysec; do
    run "$level-$1" "$work/classes" "$level" "$2" "$3" &
    pids="$pids $!"
  done
  for level in always everysec; do
    pid=${pids# }; pid=${pid%% *}; pids=${pids# "$pid"}
    if wait "$pid" && grep "^lazyfs: PASS" "$out/$level-$1/run.txt" | tee -a "$out/session.txt"; then continue; fi
    failed=1
    echo "lazyfs: FAIL $level $1; the end of $out/$level-$1/run.txt:" | tee -a "$out/session.txt"
    tail -n 15 "$out/$level-$1/run.txt"
  done
}

start=$(date +%s)
failed=0
prepare "$root" "$work/classes"
for bug in $PLANTED; do
  git worktree add --quiet --detach "$work/$bug" HEAD
  git -C "$work/$bug" apply "$root/scripts/planted/$bug"-*.patch
  prepare "$work/$bug" "$work/$bug-classes"
done
levels clear clear "$cycles"
levels torn torn "$torn"

# The proof that it bites, with HEAD and one bug. Only the damage that the bug must do counts, not a run that failed for another reason.
for bug in $PLANTED; do
  if run "planted-$bug" "$work/$bug-classes" always clear 10; then
    failed=1
    echo "lazyfs: FAIL: planted bug $bug was not found" | tee -a "$out/session.txt"
    continue
  fi
  case "$bug" in
    H1) sign="acknowledged, but the log ends at seq|the log is damaged" ;;
    M5) sign="table-[0-9]+[^ ]* is damaged" ;;
  esac
  # What the checker says, or why the server refused to start after the power failure.
  evidence="$out/planted-$bug/evidence.txt"
  cp "$out/planted-$bug/run.txt" "$evidence"
  find "$out/planted-$bug/build" -name 'after-*.log' -exec cat {} + >>"$evidence" 2>/dev/null || true
  if grep -q "^lazyfs: FAIL" "$out/planted-$bug/run.txt" && found=$(grep -o -m 1 -E ".{0,60}($sign).{0,160}" "$evidence"); then
    echo "lazyfs: planted bug $bug was found: $(printf %s "$found" | head -n 1)" | tee -a "$out/session.txt"
  else
    failed=1
    echo "lazyfs: FAIL: the run with planted bug $bug failed for another reason; see $out/planted-$bug/run.txt" | tee -a "$out/session.txt"
  fi
done
levels clean-again clear 10

others >"$out/containers-after.txt"
if ! diff "$out/containers-before.txt" "$out/containers-after.txt"; then
  echo "lazyfs: the list of containers changed during the run, as shown above" | tee -a "$out/session.txt"
fi
echo "lazyfs: took $(( $(date +%s) - start )) s. The image stays; to remove it: docker image rm $IMAGE" | tee -a "$out/session.txt"
[ "$failed" -eq 0 ] || { echo "lazyfs: FAIL; output: $out"; exit 1; }
echo "lazyfs: PASS; output: $out"
