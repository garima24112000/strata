#!/usr/bin/env bash
# Test Strata with redis-py, a real Redis client library (ADR-010, section 8). Jedis is tested by
# JedisSuiteTest inside ./gradlew build.
#
#   scripts/clients.sh                    compat/redis-py/suite against both connection layers
#   scripts/clients.sh threads            one layer (threads or event-loop)
#   scripts/clients.sh --upstream         redis-py's own tests instead: those that use only commands Strata
#                                         has, listed in compat/redis-py/upstream.tsv. Needs GitHub once.
#   scripts/clients.sh --upstream-select  print that selection again, by running redis-py's tests against a real
#                                         redis-server and recording what each sends (after a new redis-py)
#   --no-build                            use the server already in server/build/install (scripts/ci.sh)
#
# Starts the production server (its start script) on a free port of 127.0.0.1, with its log (at the default
# level) in a temporary directory, one per layer; --upstream
# starts one per test, because Strata has no FLUSHDB. Any failed, skipped or expected-to-fail test fails the run, and
# so does running none. scripts/ci.sh runs the suite on every commit; --upstream must pass before a section closes.
#
# Needs python3, 3.12 or later: a missing one is an error, not a skip. The packages are pinned with hashes in
# compat/redis-py/requirements.txt. They are installed into a virtual environment in build/clients/ of the main
# clone, also when run from another worktree, so only the first run needs PyPI.
#
# Exit codes: 0 every test did what is expected; 1 a test did not; 2 a missing tool, a failed setup or a usage
# error; 130/143 interrupted. Works with the bash 3.2 that ships with macOS.

set -euo pipefail

readonly UPSTREAM_TAG="v8.2.1"
readonly UPSTREAM_COMMIT="79639b6f82279cd1666bb5439f4c144631f09968"

die() { printf 'clients: %s\n' "$*" >&2; exit 2; }
say() { if [ "${mode:-}" = "select" ]; then printf 'clients: %s\n' "$*" >&2; else printf 'clients: %s\n' "$*"; fi; }

root=$(cd "$(dirname "$0")/.." && pwd)
suite="$root/compat/redis-py"
mode="suite"
build=1
layers=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --upstream) mode="upstream" ;;
    --upstream-select) mode="select" ;;
    --no-build) build=0 ;;
    threads|event-loop) layers="$layers $1" ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) echo "clients: unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done
layers=${layers:-threads event-loop}

work=$(mktemp -d "${TMPDIR:-/tmp}/strata-clients.XXXXXX")
pids=""
cleanup() {
  local rc=$? p
  trap '' INT TERM
  for p in $pids; do kill "$p" 2>/dev/null || true; done
  for p in $pids; do wait "$p" 2>/dev/null || true; done
  rm -rf "$work"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# --- the virtual environment

python=$(command -v python3) || die "python3 not found. It is needed to test redis-py; this is an error, not a skip."
version=$("$python" -I -c 'import sys; print("%d.%d.%d" % sys.version_info[:3]); sys.exit(sys.version_info < (3, 12))') \
  || die "python3 is $version; 3.12 or later is needed (the pinned packages need no others from there on)"

git_dir=$(git -C "$root" rev-parse --path-format=absolute --git-common-dir) || die "not inside a git repository"
cache="$(dirname "$git_dir")/build/clients"
key=$( { cat "$suite/requirements.txt"; echo "$python $version"; } | shasum -a 256 | cut -c1-16)
venv="$cache/venv-$key"
if [ ! -f "$venv/complete" ]; then
  say "installing the pinned packages into $venv"
  rm -rf "$venv"
  mkdir -p "$cache"
  "$python" -I -m venv "$venv" || die "could not make a virtual environment"
  "$venv/bin/python" -I -m pip install --quiet --disable-pip-version-check --require-hashes --only-binary :all: \
    -r "$suite/requirements.txt" || die "could not install the pinned packages (the first run needs PyPI)"
  touch "$venv/complete"
fi
py="$venv/bin/python"
say "$("$py" -I -c 'import platform, pytest, redis; print("redis-py", redis.__version__, "pytest", pytest.__version__, "Python", platform.python_version())')"

# --- the server

if [ "$build" -eq 1 ] && [ "$mode" != "select" ]; then
  (cd "$root" && ./gradlew -q --console=plain :server:installDist) || die "could not build the server"
fi
server="$root/server/build/install/server/bin/server"

run_suite() { # layer
  local log="$work/server-$1.log" port="" waited=0 pid rc=0
  "$server" --port 0 --server "$1" --dir "$work/data-$1" >"$log" 2>&1 </dev/null &
  pid=$!
  pids="$pids $pid"
  while :; do
    port=$(sed -n 's/.*Strata listening on [^ ]*:\([0-9][0-9]*\) .*/\1/p' "$log" | head -1)
    [ -z "$port" ] || break
    if ! kill -0 "$pid" 2>/dev/null || [ "$waited" -ge 200 ]; then
      cat "$log" >&2
      die "the server did not start"
    fi
    sleep 0.1
    waited=$((waited + 1))
  done
  STRATA_PORT=$port "$py" -I -B -m pytest -q -c "$suite/pytest.ini" --junitxml="$work/$1.xml" || rc=$?
  if ! kill -0 "$pid" 2>/dev/null; then
    cat "$log" >&2
    say "the server ended during the tests"
    rc=1
  fi
  kill "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  return "$rc"
}

if [ "$mode" = "suite" ]; then
  [ -x "$server" ] || die "no server in $server: run without --no-build"
  failed=0
  counts=""
  for layer in $layers; do
    say "---- redis-py's suite, Strata with --server $layer"
    rc=0
    run_suite "$layer" || rc=$?
    case "$rc" in
      0) ;;
      1) failed=1 ;;
      *) say "pytest ended with exit code $rc"; failed=1 ;;
    esac
    counts="$counts, $(sed -n 's/.*<testsuite [^>]*tests="\([0-9]*\)".*/\1/p' "$work/$layer.xml" 2>/dev/null | head -1) on $layer"
  done
  [ "$failed" -eq 0 ] || { say "FAIL"; exit 1; }
  say "PASS redis-py tests:${counts#,}"
  exit 0
fi

# --- redis-py's own tests

checkout="$cache/redis-py-$UPSTREAM_COMMIT"
if [ ! -f "$checkout/.git/strata-complete" ]; then
  say "fetching redis-py $UPSTREAM_TAG ($UPSTREAM_COMMIT)"
  rm -rf "$checkout"
  git init --quiet "$checkout"
  git -C "$checkout" fetch --quiet --depth 1 https://github.com/redis/redis-py.git "refs/tags/$UPSTREAM_TAG" \
    || die "could not fetch redis-py's sources"
  [ "$(git -C "$checkout" rev-parse 'FETCH_HEAD^{commit}')" = "$UPSTREAM_COMMIT" ] \
    || die "redis-py's tag $UPSTREAM_TAG is no longer $UPSTREAM_COMMIT"
  git -C "$checkout" checkout --quiet --detach "$UPSTREAM_COMMIT"
  touch "$checkout/.git/strata-complete"
fi
[ "$(git -C "$checkout" rev-parse HEAD)" = "$UPSTREAM_COMMIT" ] && [ -z "$(git -C "$checkout" status --porcelain)" ] \
  || die "$checkout was changed: remove it and run again"

# The names in CommandCodec's enum: what Strata has.
STRATA_COMMANDS=$(sed -n '/enum Name {/,/[;}]/p' "$root/server/src/main/java/io/github/garima24112000/strata/server/CommandCodec.java" \
  | grep -o '[A-Z]\{3,\}' | sort -u | tr '\n' ' ')
[ -n "$STRATA_COMMANDS" ] || die "no command names found in CommandCodec.java"
export STRATA_COMMANDS

upstream_tests() { # further pytest arguments; the environment says what to run against
  (cd "$work" && PYTHONPATH="$suite" "$py" -P -B -m pytest -p upstream_plugin -p no:cacheprovider -q --tb=no --no-summary \
    -c "$checkout/pyproject.toml" --rootdir "$checkout" --protocol 2 --redis-mod-url redis://127.0.0.1:1/0 -W ignore \
    "$@" "$checkout/tests/test_commands.py")
}

if [ "$mode" = "select" ]; then
  redis_server=$(command -v redis-server) || die "redis-server not found"
  port=$("$py" -I -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
  (cd "$work" && exec "$redis_server" --port "$port" --bind 127.0.0.1 --save '' --appendonly no >"$work/redis.log" 2>&1) &
  pids="$pids $!"
  sleep 1
  STRATA_RECORD="$work/record.json" STRATA_RECORD_URL="redis://127.0.0.1:$port/0" upstream_tests >"$work/record.log" 2>&1 || true
  [ -s "$work/record.json" ] || { tail -20 "$work/record.log" >&2; die "the recording failed"; }
  "$py" -I -c 'import json, sys
d = json.load(open(sys.argv[1]))
print("\n".join(d["selected"]))
print("clients: %d of %d tests pass against Redis and send only commands Strata has" % (len(d["selected"]), d["ran"]), file=sys.stderr)' "$work/record.json"
  exit 0
fi

[ -x "$server" ] || die "no server in $server: run without --no-build"
export STRATA_SERVER="$server" STRATA_UPSTREAM_LIST="$suite/upstream.tsv"
# One server start per test is slow, so the layers run side by side: two servers and two clients at a time.
started=""
for layer in $layers; do
  STRATA_LAYER=$layer upstream_tests >"$work/upstream-$layer.log" 2>&1 &
  started="$started $layer:$!"
  pids="$pids $!"
done
failed=0
for s in $started; do
  rc=0
  wait "${s#*:}" || rc=$?
  say "---- redis-py's own tests at $UPSTREAM_TAG, Strata with --server ${s%%:*}"
  cat "$work/upstream-${s%%:*}.log"
  [ "$rc" -eq 0 ] || { say "exit code $rc"; failed=1; }
done
[ "$failed" -eq 0 ] || { say "FAIL"; exit 1; }
say "PASS"
