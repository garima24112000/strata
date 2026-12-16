#!/usr/bin/env bash
# Strata CI: the single entry point for all checks. GitHub Actions is not used in this project.
#
#   scripts/ci.sh             Run every check on the HEAD commit. Needs no GitHub access.
#   scripts/ci.sh --publish   Same, and post the result as the GitHub commit status "local-ci".
#                             HEAD must already be on GitHub, and gh must be logged in.
#
# What it does:
#   1. Refuses to run if the working tree has any uncommitted or untracked change.
#   2. Checks out exactly HEAD into a temporary git worktree, so uncommitted or ignored files in
#      this clone cannot affect the result.
#   3. Runs ./gradlew clean build there (no build cache, no daemon) and prints the tests run per
#      JUnit Platform engine. Zero tests run is a failure.
#   4. Keeps the full log and test reports in build/ci/<commit>/ (gitignored).
#   5. Always removes the worktree: on success, failure, Ctrl-C or SIGTERM.
#
# With --publish, "pending" is posted before the build. The final state is "failure" unless every
# check passed: success is posted only from the end of a fully passing run, never from an
# interrupted or failed one.
#
# Exit codes: 0 all checks passed; 1 a check failed; 2 refused or usage error; 130/143 interrupted.
# Works with the bash 3.2 that ships with macOS.

set -euo pipefail

readonly CONTEXT="local-ci"

publish=0
for arg in "$@"; do
  case "$arg" in
    --publish) publish=1 ;;
    -h|--help) sed -n '2,23p' "$0"; exit 0 ;;
    *) echo "ci: unknown argument: $arg" >&2; exit 2 ;;
  esac
done

say() { printf 'ci: %s\n' "$*"; }
die() { printf 'ci: %s\n' "$*" >&2; exit 2; }

root=$(git rev-parse --show-toplevel 2>/dev/null) || die "not inside a git repository"
cd "$root"

if [ -n "$(git status --porcelain --untracked-files=all)" ]; then
  git status --short >&2
  die "refusing to run: the working tree is dirty. Commit or stash first; CI tests only HEAD."
fi

sha=$(git rev-parse HEAD)
short=$(git rev-parse --short=12 HEAD)

if [ "$publish" -eq 1 ]; then
  command -v gh >/dev/null 2>&1 || die "--publish needs the gh CLI"
  gh api "repos/{owner}/{repo}/commits/$sha" --silent 2>/dev/null \
    || die "--publish: commit $short is not on GitHub. Push it first."
fi

# State read by the EXIT trap. result stays "failure" unless the very last step sets it.
result="failure"
description="checks failed"
pending_posted=0
build_pid=""
tmp=""
wt=""
out="$root/build/ci/$sha"
log="$out/build.log"

post_status() { # state description
  gh api -X POST "repos/{owner}/{repo}/statuses/$sha" \
    -f state="$1" -f context="$CONTEXT" -f description="$2" --silent
}

stop_build() {
  if [ -n "$build_pid" ] && kill -0 "$build_pid" 2>/dev/null; then
    say "stopping the build (process group $build_pid)"
    kill -TERM -- "-$build_pid" 2>/dev/null || true
    local waited=0
    while kill -0 -- "-$build_pid" 2>/dev/null && [ "$waited" -lt 50 ]; do
      sleep 0.2; waited=$((waited + 1))
    done
    kill -KILL -- "-$build_pid" 2>/dev/null || true
    wait "$build_pid" 2>/dev/null || true
  fi
  build_pid=""
}

# Gradle forks a single-use daemon in its own process group, which stop_build cannot signal; it
# stops by itself when its client goes away. Before the worktree is removed, wait for every process
# that still has a file or working directory inside it, and stop those that do not exit.
stop_worktree_processes() {
  [ -n "$tmp" ] && [ -d "$tmp" ] || return 0
  if ! command -v lsof >/dev/null 2>&1; then
    echo "ci: WARNING: lsof not found; cannot check for processes still using the worktree" >&2
    return 0
  fi
  local pids waited=0
  while :; do
    pids=$( (lsof -t +D "$tmp" 2>/dev/null || true) | sort -u | tr '\n' ' ')
    if [ -z "${pids// /}" ]; then
      [ "$waited" -gt 0 ] && say "processes using the worktree have exited"
      return 0
    fi
    if [ "$waited" -eq 0 ]; then
      say "waiting for processes still using the worktree: $pids"
    elif [ "$waited" -eq 50 ]; then
      say "stopping processes still using the worktree: $pids"
      # shellcheck disable=SC2086
      kill -TERM $pids 2>/dev/null || true
    elif [ "$waited" -ge 75 ]; then
      # shellcheck disable=SC2086
      kill -KILL $pids 2>/dev/null || true
      sleep 0.5
      return 0
    fi
    sleep 0.2; waited=$((waited + 1))
  done
}

save_reports() {
  [ -n "$wt" ] && [ -d "$wt" ] || return 0
  local dir module
  for dir in "$wt"/*/build/test-results "$wt"/*/build/reports; do
    [ -d "$dir" ] || continue
    module=$(basename "$(dirname "$(dirname "$dir")")")
    mkdir -p "$out/$module"
    cp -R "$dir" "$out/$module/" 2>/dev/null || true
  done
}

cleanup() {
  local rc=$?
  trap '' INT TERM
  stop_build
  stop_worktree_processes
  save_reports
  if [ -n "$wt" ]; then
    git -C "$root" worktree remove --force "$wt" >/dev/null 2>&1 || true
  fi
  [ -n "$tmp" ] && rm -rf "$tmp"
  git -C "$root" worktree prune >/dev/null 2>&1 || true
  if [ -n "$wt" ] && [ -e "$wt" ]; then
    echo "ci: WARNING: worktree $wt still exists" >&2
    rc=1
  fi

  if [ "$rc" -ne 0 ]; then result="failure"; fi
  if [ "$publish" -eq 1 ] && [ "$pending_posted" -eq 1 ]; then
    if [ "$result" = "success" ]; then
      post_status success "$description" || { echo "ci: could not post the success status" >&2; rc=1; }
    else
      post_status failure "$description" || echo "ci: could not post the failure status" >&2
    fi
    say "posted $CONTEXT=$result for $short"
  fi
  [ -d "$out" ] && say "log and reports: $out"
  if [ "$result" = "success" ] && [ "$rc" -eq 0 ]; then
    say "PASS $short"
  else
    say "FAIL $short (exit $rc)"
  fi
  exit "$rc"
}

on_signal() { # exit code
  description="interrupted"
  result="failure"
  echo >&2
  say "interrupted"
  exit "$1"
}

trap cleanup EXIT
trap 'on_signal 130' INT
trap 'on_signal 143' TERM

rm -rf "$out"
mkdir -p "$out"

if [ "$publish" -eq 1 ]; then
  post_status pending "running scripts/ci.sh" || { description="could not post pending"; exit 1; }
  pending_posted=1
fi

tmpbase=${TMPDIR:-/tmp}
tmp=$(mktemp -d "${tmpbase%/}/strata-ci.XXXXXX")
wt="$tmp/worktree"
git worktree add --detach --quiet "$wt" "$sha"
say "testing $short in $wt"

# The build runs as a background job in its own process group (set -m), so an interrupt can stop
# it and every process it started (Gradle, test JVMs) before the worktree is removed.
set -m
( cd "$wt" && ./gradlew clean build --no-build-cache --no-daemon --console=plain </dev/null 2>&1 | tee "$log" ) &
build_pid=$!
set +m
build_rc=0
wait "$build_pid" || build_rc=$?
build_pid=""

# Tests per engine, from the JUnit Open Test Reporting XML (one TEST event per test, with its
# engine in the unique ID), cross-checked against the Gradle JUnit XML totals.
reports=$(find "$wt" -path '*/build/test-results/*/open-test-report.xml' -type f | sort)
engine_table=""
platform_total=0
if [ -n "$reports" ]; then
  # shellcheck disable=SC2086
  engine_table=$(awk '
    /<e:started / && /<junit:type>TEST<\/junit:type>/ {
      match($0, / id="[^"]*"/); id = FILENAME ":" substr($0, RSTART + 5, RLENGTH - 6)
      match($0, /\[engine:[^]]*\]/); engine[id] = substr($0, RSTART + 8, RLENGTH - 9)
    }
    /<e:finished / {
      match($0, / id="[^"]*"/); id = FILENAME ":" substr($0, RSTART + 5, RLENGTH - 6)
      if (id in engine) {
        match($0, /status="[^"]*"/); st = substr($0, RSTART + 8, RLENGTH - 9)
        e = engine[id]; total[e]++; count[e "|" st]++
      }
    }
    END {
      for (e in total)
        printf "%-16s %4d run: %d successful, %d failed, %d aborted, %d skipped\n", e, total[e],
          count[e "|SUCCESSFUL"], count[e "|FAILED"], count[e "|ABORTED"], count[e "|SKIPPED"]
    }' $reports | sort)
  platform_total=$(printf '%s\n' "$engine_table" | awk 'NF { n += $2 } END { print n + 0 }')
fi
gradle_total=$(find "$wt" -path '*/build/test-results/*/TEST-*.xml' -type f -exec cat {} + 2>/dev/null \
  | awk 'match($0, /<testsuite [^>]*/) { s = substr($0, RSTART, RLENGTH)
           if (match(s, / tests="[0-9]+"/)) n += substr(s, RSTART + 8, RLENGTH - 9) }
         END { print n + 0 }')

{
  echo
  echo "Tests per engine (commit $short):"
  if [ -n "$engine_table" ]; then printf '%s\n' "$engine_table"; else echo "  (no Open Test Reporting output found)"; fi
  echo "Total: $platform_total by engine; $gradle_total in Gradle's JUnit XML"
} | tee -a "$log"

if [ "$build_rc" -ne 0 ]; then
  description="gradle build failed (exit $build_rc)"
  say "$description"
  exit 1
fi
if [ "$platform_total" -eq 0 ]; then
  description="zero tests ran"
  say "$description"
  exit 1
fi
if [ "$platform_total" -ne "$gradle_total" ]; then
  description="test counts disagree: $platform_total by engine, $gradle_total in Gradle XML"
  say "$description"
  exit 1
fi

summary=$(printf '%s\n' "$engine_table" | awk 'NF { printf "%s%s %d", sep, $1, $2; sep = ", " }')
description="passed: $summary tests; $(uname -s) $(uname -m), JDK $(java -version 2>&1 | awk -F'"' 'NR==1{print $2}')"
description=${description:0:140}
result="success"
exit 0
