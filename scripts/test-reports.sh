#!/usr/bin/env bash
# Reads JUnit Open Test Reporting XML files (open-test-report.xml, written by every test task) and
# prints one fact per line, tab-separated, for scripts/ci.sh and scripts/planted.sh.
#
#   scripts/test-reports.sh engines FILE...   per engine: name, tests run, successful, failed, aborted, skipped
#   scripts/test-reports.sh skipped FILE...   every SKIPPED or ABORTED node, tests and containers alike:
#                                             status, type, name, reason
#   scripts/test-reports.sh tries FILE...     per jqwik property: Class.method, tries, checks, seed
#   scripts/test-reports.sh failed FILE...    per failed test: Class.method, "timeout" or "fail", first line
#
# Containers matter for "skipped": a @Disabled test class is reported as one skipped container, and
# its tests never appear as tests. "timeout" means the failure text says the test's time limit was
# exceeded: TryTimeLimit and PropertyLimitsHook say "time limit exceeded"; JUnit Jupiter's limit says
# "<method>() timed out after <n> <unit>". A test's own bounded wait is a "fail": its socket read
# ("Read timed out") or TestServer.await ("timed out waiting for: ...") is the test's own check.
# Works with the bash 3.2 and BSD awk that ship with macOS.

set -euo pipefail

usage() { sed -n '2,15p' "$0" >&2; exit 2; }
[ "$#" -ge 1 ] || usage
cmd=$1; shift
[ "$#" -ge 1 ] || { echo "test-reports: no report files given" >&2; exit 2; }

# Shared awk: remembers each node's type, class, method and display name from its e:started line.
# BSD awk has no capture groups, so attributes are cut out with match().
common='
function attr(line, name,    s) {
  if (match(line, " " name "=\"[^\"]*\"")) { s = substr(line, RSTART + length(name) + 3, RLENGTH - length(name) - 4); return s }
  return ""
}
function key(line) { return FILENAME ":" attr(line, "id") }
/<e:started / {
  k = key($0)
  type[k] = (index($0, "<junit:type>TEST</junit:type>") ? "TEST" : "CONTAINER")
  name[k] = attr($0, "name")
  cls = attr($0, "className"); meth = attr($0, "methodName")
  n = split(cls, parts, "."); simple = (n ? parts[n] : cls)
  label[k] = (meth != "" ? simple "." meth : (simple != "" ? simple : name[k]))
  if (match($0, /\[engine:[^]]*\]/)) engine[k] = substr($0, RSTART + 8, RLENGTH - 9)
}
'

case "$cmd" in
  engines)
    awk "$common"'
      /<e:finished / {
        k = key($0)
        if (type[k] == "TEST") { st = attr($0, "status"); e = engine[k]; total[e]++; count[e "|" st]++ }
      }
      END {
        for (e in total)
          printf "%s\t%d\t%d\t%d\t%d\t%d\n", e, total[e], count[e "|SUCCESSFUL"], count[e "|FAILED"],
            count[e "|ABORTED"], count[e "|SKIPPED"]
      }' "$@" | sort
    ;;
  skipped)
    awk "$common"'
      /<e:finished / {
        k = key($0); st = attr($0, "status")
        if (st == "SKIPPED" || st == "ABORTED") {
          reason = ""
          if (match($0, /<reason>[^<]*/)) reason = substr($0, RSTART + 8, RLENGTH - 8)
          printf "%s\t%s\t%s\t%s\n", st, type[k], label[k], reason
        }
      }' "$@"
    ;;
  tries)
    # jqwik publishes its report as a report entry keyed "Class:method", with lines "tries = N" etc.
    # A property with jqwik tags gets them in front of its key: "[tag] Class:method"; they are dropped.
    awk '
      /<entry key="/ { match($0, /<entry key="[^"]*"/); k = substr($0, RSTART + 12, RLENGTH - 13); t = ""; c = ""; s = ""
                       if (k ~ /^\[[^]]*\] [^ ]+:[^ ]+$/) sub(/^\[[^]]*\] /, "", k) }
      /^tries = [0-9]+/ { t = $3 }
      /^checks = [0-9]+/ { c = $3 }
      /^seed = / { s = $3 }
      /<\/entry>/ { if (t != "" && k !~ /^\[/) { sub(":", ".", k); printf "%s\t%s\t%s\t%s\n", k, t, c, s } k = "" }
    ' "$@" | sort
    ;;
  failed)
    awk "$common"'
      /<e:finished / {
        k = key($0)
        if (attr($0, "status") == "FAILED" && type[k] == "TEST") {
          cur = k; text = $0; first = $0
          sub(/.*<!\[CDATA\[/, "", first)
          if (index($0, "]]>")) { finish(); }
          next
        }
      }
      cur != "" { text = text "\n" $0; if (index($0, "]]>")) finish() }
      function finish() {
        how = (text ~ /time limit exceeded|\) timed out after [0-9]/) ? "timeout" : "fail"
        sub(/\]\]>.*/, "", first)
        printf "%s\t%s\t%s\n", label[cur], how, substr(first, 1, 200)
        cur = ""
      }' "$@"
    ;;
  *) usage ;;
esac
