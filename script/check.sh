#!/usr/bin/env bash
# script/check.sh [lint|static|test|gate]...   every check that main is gated by, or only those named,
# on the files of this checkout. The merge gate (hooks/reference-transaction) runs it on an export of a commit.
#
#   lint     script/lint.sh: clj-kondo, no warnings, on the :clj and on the :bb reader branches
#   static   script/static_check.clj on both runtimes: src and examples load, without reflection in src,
#            and the library has no dependencies; the shell scripts parse
#   test     script/test-all.sh: every suite on both runtimes, no suite empty
#   gate     script/gate_test.clj: the gate's own test, in throwaway repositories
#
# The checks get a bare environment: no API keys, *_LIVE or *_BASE_URL variables, a temporary HOME, user.home
# and temporary directory, and a dead proxy for any address but loopback. Only the Maven repository is
# shared, because the clojure command finds it without HOME. A missing tool fails.
set -euo pipefail

if [ -z "${CHECK_TMP:-}" ]; then
  cd "$(dirname "$0")/.."
  tmp=$(mktemp -d "${TMPDIR:-/tmp}/check.XXXXXX")
  tmp=$(cd "$tmp" && pwd -P)
  mkdir "$tmp/home" "$tmp/tmp"
  props="-Duser.home=$tmp/home -Djava.io.tmpdir=$tmp/tmp"
  props="$props -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9"
  keep=()
  for v in LANG LC_ALL JAVA_HOME JAVA_CMD; do [ -z "${!v:-}" ] || keep+=("$v=${!v}"); done
  exec env -i PATH="$PATH" HOME="$tmp/home" TMPDIR="$tmp/tmp" CHECK_TMP="$tmp" JAVA_OPTS="$props" BB_PROPS="$props" \
    ${keep[@]+"${keep[@]}"} bash script/check.sh "$@"
fi

pids=()
stop() { trap - INT TERM HUP; for pid in ${pids[@]+"${pids[@]}"}; do kill -TERM -- "-$pid" 2>/dev/null || true; done; exit 143; }
trap 'rm -rf "$CHECK_TMP"' EXIT
trap stop INT TERM HUP

[ $# -gt 0 ] || set -- lint static test gate
lint='' static='' test='' gate=''
for stage in "$@"; do
  case $stage in
    lint) lint=1 ;; static) static=1 ;; test) test=1 ;; gate) gate=1 ;;
    *) echo "check: no stage $stage; there are lint, static, test and gate" >&2; exit 2 ;;
  esac
done

need() { for t in "$@"; do command -v "$t" >/dev/null || { echo "FAILED tools: $t is not on PATH"; exit 1; }; done; }
[ -z "$lint" ] || need clj-kondo
[ -z "$static$test" ] || need clojure java bb
[ -z "$gate" ] || need bb git perl

static_checks() {
  local rc=0 f first n=0
  echo "── JVM"
  clojure -Sdeps '{:aliases {:root {:extra-paths ["."]}}}' -M:root script/static_check.clj || rc=1
  echo "── Babashka"
  # shellcheck disable=SC2086 # a list of options
  bb $BB_PROPS -cp src:. script/static_check.clj || rc=1
  for f in script/* hooks/*; do
    first=
    read -r first <"$f" || true
    case $first in
      '#!'*bash) bash -n "$f" || rc=1 ;;
      '#!'*/sh) sh -n "$f" || rc=1 ;;
      *) continue ;;
    esac
    n=$((n + 1))
  done
  echo "── $n shell scripts parsed"
  [ $n -gt 0 ] || rc=1
  return $rc
}

fail=0
stage() { # NAME COMMAND...: the quick stages, all of them even when one fails
  echo "== $1"
  local name=$1
  shift
  "$@" || { echo "FAILED $name"; fail=1; }
}
[ -z "$lint" ] || stage lint ./script/lint.sh
[ -z "$static" ] || stage static static_checks
[ $fail = 0 ] || exit 1

# The slow ones side by side; the output of the gate's test waits until the suites are done.
set -m
if [ -n "$test" ]; then
  echo "== test"
  ./script/test-all.sh </dev/null & tests=$!
  pids+=("$tests")
fi
if [ -n "$gate" ]; then
  bb script/gate_test.clj >"$CHECK_TMP/gate.out" 2>&1 </dev/null & gates=$!
  pids+=("$gates")
fi
if [ -n "$test" ]; then wait "$tests" || { echo "FAILED test"; fail=1; }; fi
if [ -n "$gate" ]; then
  rc=0
  wait "$gates" || rc=$?
  echo "== gate"
  cat "$CHECK_TMP/gate.out"
  if [ $rc = 0 ] && ! grep -qE '^Ran [1-9][0-9]* tests' "$CHECK_TMP/gate.out"; then echo "no tests ran"; rc=1; fi
  [ $rc = 0 ] || { echo "FAILED gate"; fail=1; }
fi
[ $fail = 0 ] || exit 1
echo "checks passed: $*"
