#!/usr/bin/env bash
# Compare Strata with a real Redis, byte for byte.
#
#   scripts/compat.sh            both connection layers, one after the other
#   scripts/compat.sh threads    one layer (threads or event-loop)
#   scripts/compat.sh --durability everysec [LAYER]   the log at another level (default: always)
#
# Starts a real redis-server and the production Strata server (its Main, as a separate process) on
# free loopback ports, sends the same raw bytes to both, and compares the replies byte for byte and
# how each connection ended (closed, open, reset). The cases cover the supported commands, errors,
# inline commands, pipelines, split input, half-close, QUIT and protocol errors; one more case
# compares the reply to a connection beyond the connection limit (a second redis-server with
# --maxclients 1). The cases are in server/src/test/.../CompatCompare.java.
#
# Every difference is printed. A difference must be listed in scripts/compat/known-differences.tsv
# and explained in docs/compatibility.md; the run fails on a difference that is not listed and on a
# listed case that no longer differs.
#
# Run against both connection layers (ADR-001), the comparison must pass on each, and Strata's
# outcome of every case (reply bytes and how the connection ended) must be the same on both: the
# layers differ in how they read and write, never in what a client sees.
#
# Needs redis-server: STRATA_REDIS_SERVER, else PATH, else /opt/homebrew/bin or /usr/local/bin. A
# missing redis-server is an error, not a skip. Because it needs redis-server, this is not part of
# scripts/ci.sh; it must pass before a section closes. Output and server logs: server/build/compat/.
#
# Exit codes: 0 no unexplained difference; 1 a difference to fix or document, or a stale entry;
# 2 redis-server not found or a usage error. Works with the bash 3.2 that ships with macOS.

set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)

find_redis_server() {
  if [ -n "${STRATA_REDIS_SERVER:-}" ] && [ -x "$STRATA_REDIS_SERVER" ]; then
    echo "$STRATA_REDIS_SERVER"; return 0
  fi
  if command -v redis-server >/dev/null 2>&1; then
    command -v redis-server; return 0
  fi
  for p in /opt/homebrew/bin/redis-server /usr/local/bin/redis-server; do
    if [ -x "$p" ]; then echo "$p"; return 0; fi
  done
  return 1
}

if ! redis_server=$(find_redis_server); then
  echo "compat: redis-server not found (STRATA_REDIS_SERVER, PATH, /opt/homebrew/bin, /usr/local/bin)" >&2
  exit 2
fi

echo "compat: $("$redis_server" --version)"
echo "compat: Strata at $(git -C "$root" rev-parse --short HEAD)$(git -C "$root" diff --quiet HEAD -- || echo ' with uncommitted changes')"
cd "$root"
durability=always
if [ "${1:-}" = "--durability" ]; then
  case "${2:-}" in always|everysec|none) durability=$2 ;; *) echo "compat: --durability needs always, everysec or none" >&2; exit 2 ;; esac
  shift 2
fi
layers=${1:-"threads event-loop"}
for layer in $layers; do
  case "$layer" in threads|event-loop) ;; *) echo "compat: unknown layer: $layer (threads or event-loop)" >&2; exit 2 ;; esac
done
failed=0
for layer in $layers; do
  echo "compat: ---- Strata with --server $layer --durability $durability"
  set +e
  ./gradlew -q --console=plain :server:compat -PredisServer="$redis_server" -PcompatServer="$layer" -PcompatDurability="$durability"
  status=$?
  set -e
  [ "$status" -eq 0 ] || failed=1
done
if [ "$layers" = "threads event-loop" ]; then
  if diff server/build/compat/threads/strata-outcomes.txt server/build/compat/event-loop/strata-outcomes.txt >/dev/null; then
    echo "compat: both layers: the same outcome in all $(wc -l < server/build/compat/threads/strata-outcomes.txt | tr -d ' ') cases"
  else
    echo "compat: FAIL: the two layers answered differently in:"
    diff server/build/compat/threads/strata-outcomes.txt server/build/compat/event-loop/strata-outcomes.txt \
      | awk -F'\t' '/^[<>]/ { print "  " substr($1, 3) }' | sort -u
    failed=1
  fi
fi
[ "$failed" -eq 0 ] || exit 1
