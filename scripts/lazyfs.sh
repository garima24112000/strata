#!/usr/bin/env bash
# The crash harness on LazyFS, a file system for Linux that forgets what was not synced (ADR-005, section 7): a second opinion about the
# syncs of files, with the real server, real system calls and a file system written by someone else. By hand; not part of scripts/ci.sh.
#
#   scripts/lazyfs.sh                 100 cycles for each level, then 20 with a torn write, then the proof with a planted bug
#   scripts/lazyfs.sh --cycles 10     that many for each level
#   scripts/lazyfs.sh --torn 5        that many with a torn write for each level
#
# One cycle: 8 clients load the server, kill -9, LazyFS drops what is not synced, a new start, and everything read back must be explained
# by what the clients had been told. With a torn write, LazyFS writes a part of one write of the log and dies.
# The proof: with planted bug H1 (the log counts a batch as synced without a sync) the same run must fail.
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
cidfile="$work/container"
stop_own() { # the container whose id this script was given, and no other
  if [ -s "$cidfile" ]; then docker kill "$(cat "$cidfile")" >/dev/null 2>&1 || true; fi
}
cleanup() {
  stop_own
  git -C "$root" worktree remove --force "$work/h1" >/dev/null 2>&1 || true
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
  local name=$1 classes=$2 rc=0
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

start=$(date +%s)
failed=0
prepare "$root" "$work/classes"
for kind in clear torn; do
  for level in always everysec; do
    count=$cycles; [ "$kind" = clear ] || count=$torn
    if run "$level-$kind" "$work/classes" "$level" "$kind" "$count"; then
      grep "^lazyfs: PASS" "$out/$level-$kind/run.txt" | tee -a "$out/session.txt" || { failed=1; echo "lazyfs: FAIL $level $kind: no result"; }
    else
      failed=1
      echo "lazyfs: FAIL $level $kind; the end of $out/$level-$kind/run.txt:" | tee -a "$out/session.txt"
      tail -n 15 "$out/$level-$kind/run.txt"
    fi
  done
done

# The proof that it bites, with HEAD and the bug. Only missing writes count, not a run that failed for another reason.
git worktree add --quiet --detach "$work/h1" HEAD
git -C "$work/h1" apply "$root/scripts/planted/H1-batch-counted-as-synced-without-a-sync.patch"
prepare "$work/h1" "$work/h1-classes"
if run planted-H1 "$work/h1-classes" always clear 10; then
  failed=1
  echo "lazyfs: FAIL: planted bug H1 was not found" | tee -a "$out/session.txt"
elif grep -q -E "^lazyfs: FAIL.*(acknowledged, but the log ends at seq|the log is damaged)" "$out/planted-H1/run.txt"; then
  echo "lazyfs: planted bug H1 was found: synced writes are missing, as they must be" | tee -a "$out/session.txt"
else
  failed=1
  echo "lazyfs: FAIL: the run with planted bug H1 failed for another reason; see $out/planted-H1/run.txt" | tee -a "$out/session.txt"
fi

others >"$out/containers-after.txt"
if ! diff "$out/containers-before.txt" "$out/containers-after.txt"; then
  echo "lazyfs: the list of containers changed during the run, as shown above" | tee -a "$out/session.txt"
fi
echo "lazyfs: took $(( $(date +%s) - start )) s. The image stays; to remove it: docker image rm $IMAGE" | tee -a "$out/session.txt"
[ "$failed" -eq 0 ] || { echo "lazyfs: FAIL; output: $out"; exit 1; }
echo "lazyfs: PASS; output: $out"
