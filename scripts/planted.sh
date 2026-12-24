#!/usr/bin/env bash
# Planted-bug check: proves that the tests catch the bugs they claim to catch.
#
#   scripts/planted.sh                  check every bug in scripts/planted/bugs.tsv, on the HEAD commit
#   scripts/planted.sh P3 P10           check only the bugs named
#   scripts/planted.sh --module engine  check only the bugs whose test task is in that module
#                                       (combined with names: those bugs, which must be in it)
#   scripts/planted.sh --jobs 3         the same bugs, shared among 3 runs side by side, each in its own worktree and with
#                                       its own baseline; one table at the end. Without names it is a full run.
#
# What it does:
#   1. Refuses to run if the working tree has any uncommitted or untracked change.
#   2. Checks out exactly HEAD into a temporary git worktree.
#   3. Baseline: runs each Gradle test task named in bugs.tsv on the unpatched code. Every test must
#      pass, with none skipped or aborted; otherwise it stops.
#   4. For each bug: resets the worktree to HEAD, applies that bug's patch alone, runs its test task,
#      and reads the Open Test Reporting XML. The bug is "caught" only if the named test FAILED in the
#      way bugs.tsv says: for "timeout" bugs, on a time limit; for "fail" bugs, on the test's own
#      check (at least once), so a "fail" bug whose test failed only on its time limit is MISSED: its
#      message was never shown. Otherwise it is MISSED.
#      ERROR, never "caught": the patch no longer applies, the code does not compile, no test report
#      was written, or the run took longer than RUN_LIMIT_MINUTES (default 30).
#   5. Prints a table (bug, result, the expected test, every test that failed) and keeps the logs and
#      reports in build/planted/<commit>/<selection>/ (all, module-NAME or bugs-ID-...).
#
# It is slow (one Gradle run per bug), so it is not part of scripts/ci.sh; --module and bug names run
# a part of it, but only a full run counts for closing a section. It must pass before a
# section closes. Exit codes: 0 every bug caught; 1 a bug missed, an error, or a failing baseline;
# 2 refused or usage error; 130/143 interrupted. Works with the bash 3.2 that ships with macOS.

set -euo pipefail

RUN_LIMIT_MINUTES=${RUN_LIMIT_MINUTES:-30}

say() { printf 'planted: %s\n' "$*"; }
die() { printf 'planted: %s\n' "$*" >&2; exit 2; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; }
module=""
jobs=1
wanted=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --module) [ "$#" -ge 2 ] || die "--module needs a module name, for example --module engine"; module=$2; shift 2 ;;
    --jobs) case "${2:-}" in [1-9]) jobs=$2; shift 2 ;; *) die "--jobs needs a number from 1 to 9" ;; esac ;;
    --module=*) module=${1#--module=}; shift ;;
    -*) die "unknown option: $1 (see --help)" ;;
    *) wanted+=("$1"); shift ;;
  esac
done

root=$(git rev-parse --show-toplevel 2>/dev/null) || die "not inside a git repository"
cd "$root"
if [ -n "$(git status --porcelain --untracked-files=all)" ]; then
  git status --short >&2
  die "refusing to run: the working tree is dirty. Commit or stash first; this checks only HEAD."
fi
sha=$(git rev-parse HEAD)
short=$(git rev-parse --short=12 HEAD)
manifest=scripts/planted/bugs.tsv
[ -f "$manifest" ] || die "no $manifest"

# Bugs to check, in manifest order.
ids=()
while IFS=$'\t' read -r id _rest; do
  case "$id" in ''|'#'*) continue ;; esac
  ids+=("$id")
done < "$manifest"
field() { # id column -> that bug's field from the manifest
  awk -F'\t' -v id="$1" -v col="$2" '$1 == id { print $col; exit }' "$manifest"
}
in_module() { # id -> true if its test task is in $module
  case "$(field "$1" 3)" in ":$module:"*) return 0 ;; *) return 1 ;; esac
}

# bash 3.2 treats an empty array as unset under set -u, hence the ${a[@]+...} forms below.
if [ "${#wanted[@]}" -gt 0 ]; then
  for want in "${wanted[@]}"; do
    found=0
    for id in "${ids[@]}"; do [ "$id" = "$want" ] && found=1; done
    [ "$found" -eq 1 ] || die "unknown bug: $want (see $manifest)"
    if [ -n "$module" ] && ! in_module "$want"; then die "$want is not in module $module"; fi
  done
  ids=("${wanted[@]}")
elif [ -n "$module" ]; then
  selected=()
  for id in "${ids[@]}"; do if in_module "$id"; then selected+=("$id"); fi; done
  [ "${#selected[@]}" -gt 0 ] || die "no planted bug has its test task in module $module"
  ids=("${selected[@]}")
fi

# Each selection has its own folder, so a partial run never deletes another run's results.
if [ "${#wanted[@]}" -gt 0 ]; then
  label="bugs-$(printf '%s-' "${ids[@]}" | sed 's/-$//')"
elif [ -n "$module" ]; then
  label="module-$module"
else
  label="all"
fi
out="$root/build/planted/$sha/$label"

# ---- several runs of this script side by side, and one table
if [ "$jobs" -gt 1 ]; then
  rm -rf "${out:?}"
  mkdir -p "$out"
  part_pids=""
  trap 'trap "" INT TERM; [ -z "$part_pids" ] || kill -TERM $part_pids 2>/dev/null; wait; exit 143' INT TERM
  for job in $(seq 1 "$jobs"); do
    part=$(printf '%s\n' "${ids[@]}" | awk -v j="$job" -v n="$jobs" 'NR % n == j % n')
    [ -n "$part" ] || continue
    # shellcheck disable=SC2086
    "$root/scripts/planted.sh" $part >"$out/part-$job.txt" 2>&1 &
    part_pids="$part_pids $!"
  done
  rc=0
  for p in $part_pids; do wait "$p" || rc=1; done
  grep -h -E "^planted: +(baseline|[A-Za-z-]+ +[0-9]+ tests)" "$out"/part-*.txt || true
  echo
  echo "Planted-bug check on $short, $jobs parts side by side"
  cat "$out"/part-*.txt | grep -E "^[A-Z][0-9]+[a-zA-Z]* +(caught|MISSED|ERROR) " | sort -V | tee "$out/table.txt"
  caught=$(grep -c -E "^[^ ]+ +caught " "$out/table.txt" || true)
  if [ "$rc" -ne 0 ] || [ "$caught" -ne "${#ids[@]}" ]; then
    say "FAIL: $caught of ${#ids[@]} planted bugs caught; see $out/part-*.txt"
    exit 1
  fi
  say "PASS: all ${#ids[@]} planted bugs caught"
  exit 0
fi
tmp=""
wt=""
run_pid=""
rm -rf "$out"
mkdir -p "$out"

stop_run() {
  if [ -n "$run_pid" ] && kill -0 "$run_pid" 2>/dev/null; then
    kill -TERM -- "-$run_pid" 2>/dev/null || true
    local waited=0
    while kill -0 -- "-$run_pid" 2>/dev/null && [ "$waited" -lt 50 ]; do sleep 0.2; waited=$((waited + 1)); done
    kill -KILL -- "-$run_pid" 2>/dev/null || true
    wait "$run_pid" 2>/dev/null || true
  fi
  run_pid=""
}

# As in scripts/ci.sh: Gradle's single-use daemon and test JVMs run in their own process groups, so
# wait for (then stop) every process still using the worktree before it is removed.
stop_worktree_processes() {
  [ -n "$tmp" ] && [ -d "$tmp" ] || return 0
  command -v lsof >/dev/null 2>&1 || return 0
  local pids waited=0
  while :; do
    pids=$( (lsof -t +D "$tmp" 2>/dev/null || true) | sort -u | tr '\n' ' ')
    [ -z "${pids// /}" ] && return 0
    if [ "$waited" -eq 50 ]; then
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

cleanup() {
  local rc=$?
  trap '' INT TERM
  stop_run
  stop_worktree_processes
  if [ -n "$wt" ]; then git -C "$root" worktree remove --force "$wt" >/dev/null 2>&1 || true; fi
  [ -n "$tmp" ] && rm -rf "$tmp"
  git -C "$root" worktree prune >/dev/null 2>&1 || true
  say "logs and reports: $out"
  exit "$rc"
}
trap cleanup EXIT
trap 'echo >&2; say "interrupted"; exit 130' INT
trap 'echo >&2; say "interrupted"; exit 143' TERM

tmpbase=${TMPDIR:-/tmp}
tmp=$(mktemp -d "${tmpbase%/}/strata-planted.XXXXXX")
wt="$tmp/worktree"
git worktree add --detach --quiet "$wt" "$sha"
say "checking $short in $wt"
# From here on, everything is read from the worktree (HEAD), not from the working tree, which may
# change while this runs.
manifest="$wt/scripts/planted/bugs.tsv"
reports_tool="$wt/scripts/test-reports.sh"

reset_worktree() {
  git -C "$wt" reset --quiet --hard "$sha"
  git -C "$wt" clean -fdq   # removes files a patch added; build output is ignored, so it stays
}

# run_task task log -> exit code of Gradle, or 124 if it ran over the limit
run_task() {
  local task=$1 log=$2 module results limit elapsed=0 rc=0
  module=${task#:}; module=${module%%:*}
  results="$wt/$module/build/test-results/${task##*:}"
  rm -rf "$results"
  limit=$((RUN_LIMIT_MINUTES * 60))
  set -m
  ( cd "$wt" && exec ./gradlew "$task" --rerun --no-daemon --no-build-cache --console=plain </dev/null >"$log" 2>&1 ) &
  run_pid=$!
  set +m
  while kill -0 "$run_pid" 2>/dev/null; do
    if [ "$elapsed" -ge "$limit" ]; then
      echo "planted: run stopped after $RUN_LIMIT_MINUTES minutes" >>"$log"
      stop_run
      stop_worktree_processes
      return 124
    fi
    sleep 1; elapsed=$((elapsed + 1))
  done
  wait "$run_pid" || rc=$?
  run_pid=""
  stop_worktree_processes
  return "$rc"
}

report_of() { # task -> path of its Open Test Reporting XML
  local module=${1#:}; module=${module%%:*}
  echo "$wt/$module/build/test-results/${1##*:}/open-test-report.xml"
}

# ---- baseline: the unpatched code must pass every task used
tasks=$(for id in "${ids[@]}"; do field "$id" 3; done | sort -u)
for task in $tasks; do
  name=$(echo "$task" | tr ':' '_')
  log="$out/baseline$name.log"
  say "baseline: $task on the unpatched code"
  rc=0; run_task "$task" "$log" || rc=$?
  report=$(report_of "$task")
  [ -f "$report" ] && cp "$report" "$out/baseline$name.xml"
  if [ "$rc" -ne 0 ] || [ ! -f "$report" ]; then
    say "baseline FAILED: $task exited $rc on the unpatched code; see $log"
    exit 1
  fi
  engines=$("$reports_tool" engines "$report")
  notpassed=$("$reports_tool" skipped "$report")
  printf '%s\n' "$engines" | awk -F'\t' '{ printf "planted:   %-14s %5d tests, %d failed, %d aborted, %d skipped\n", $1, $2, $4, $5, $6 }'
  if [ -n "$notpassed" ] || printf '%s\n' "$engines" | awk -F'\t' '$4 + $5 + $6 > 0 { bad = 1 } END { exit !bad }'; then
    printf '%s\n' "$notpassed"
    say "baseline FAILED: $task has failed, skipped or aborted tests on the unpatched code"
    exit 1
  fi
done

# ---- each bug alone
results=()
for id in "${ids[@]}"; do
  patch=$(field "$id" 2); task=$(field "$id" 3); expected=$(field "$id" 4); how=$(field "$id" 5)
  log="$out/$id.log"
  reset_worktree
  result=""; detail=""; failing=""
  if ! git -C "$wt" apply --check "$wt/scripts/planted/$patch" 2>"$out/$id.apply.txt"; then
    result="ERROR"; detail="patch no longer applies (see $id.apply.txt)"
  else
    git -C "$wt" apply "$wt/scripts/planted/$patch"
    say "$id: $(field "$id" 6)"
    rc=0; run_task "$task" "$log" || rc=$?
    report=$(report_of "$task")
    [ -f "$report" ] && cp "$report" "$out/$id.xml"
    if [ "$rc" -eq 124 ]; then
      result="ERROR"; detail="run took longer than $RUN_LIMIT_MINUTES minutes"
    elif grep -q -E "Compilation failed|Execution failed for task '[^']*compile" "$log"; then
      result="ERROR"; detail="does not compile (a compile error is not a caught bug)"
    elif [ ! -f "$report" ]; then
      result="ERROR"; detail="no test report (Gradle exit $rc)"
    else
      failing=$("$reports_tool" failed "$report")
      printf '%s\n' "$failing" >"$out/$id.failed.txt"
      # The ways the expected test failed ("fail" and/or "timeout"; a parameterized test can fail
      # more than once).
      ways=$(printf '%s\n' "$failing" | awk -F'\t' -v t="$expected" '$1 == t { print $2 }' | sort -u | tr '\n' ' ')
      if [ -z "$ways" ]; then
        result="MISSED"; detail="$expected did not fail"
      elif [ "$how" = "timeout" ] && [ "${ways#*timeout}" = "$ways" ]; then
        result="MISSED"; detail="$expected failed, but not on a time limit"
      elif [ "$how" = "fail" ] && [ "${ways#*fail}" = "$ways" ]; then
        result="MISSED"; detail="$expected failed only on its time limit, not on its own check"
      else
        result="caught"; detail="$expected ($how)"
      fi
    fi
  fi
  count=$(printf '%s' "$failing" | awk 'NF' | cut -f1 | sort -u | awk 'END { print NR }')
  say "$id: $result: $detail; $count tests failed"
  results+=("$id"$'\t'"$result"$'\t'"$detail"$'\t'"$count")
done
reset_worktree

# ---- table
echo
echo "Planted-bug check on $short"
printf '%-4s  %-7s  %-70s  %s\n' "Bug" "Result" "By which test (expected; how it must fail)" "Tests failed"
missed=0
for r in "${results[@]}"; do
  IFS=$'\t' read -r id result detail count <<<"$r"
  printf '%-4s  %-7s  %-70s  %s\n' "$id" "$result" "$detail" "$count"
  [ "$result" = "caught" ] || missed=$((missed + 1))
done
echo
echo "All failing tests per bug: $out/<bug>.failed.txt"
if [ "$missed" -gt 0 ]; then
  say "FAIL: $missed of ${#results[@]} planted bugs not caught"
  exit 1
fi
say "PASS: all ${#results[@]} planted bugs caught"
