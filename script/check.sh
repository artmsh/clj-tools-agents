#!/usr/bin/env bash
# script/check.sh [lint|static|test|gate]...   every check that main is gated by, or only those named,
# on the files of this checkout. The merge gate (hooks/reference-transaction) runs it on an export of a commit.
#
#   lint     script/lint.sh: clj-kondo, no warnings, on the :clj and on the :bb reader branches
#   static   Clojure files lie only where they belong, none in place of another; script/static_check.clj on
#            both runtimes: src and examples load, without reflection in src, and the library has no
#            dependencies; the shell scripts parse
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
[ -z "$static$test" ] || need clojure bb # and a Java that clojure finds: a Nix wrapper brings one that is not on PATH
[ -z "$static" ] || need git
[ -z "$gate" ] || need bb git perl

# Files that would decide what runs without being asked: src, test and the top directory are on the class path, where
# Clojure loads user.clj and data_readers.clj by itself, a clojure/test.clj would stand in for the real one, and
# of two files for one namespace each runtime picks its own. A .cpcache in git would stand in for deps.edn.
layout() {
  local files stray twice
  files=$(git ls-files -co --exclude-standard | while IFS= read -r f; do [ ! -e "$f" ] || printf '%s\n' "$f"; done) || return 1
  [ -n "$files" ] || { echo "git lists no files"; return 1; }
  stray=$(grep -E '^\.cpcache/|\.(clj[a-z]*|bb|class|jar)$' <<<"$files" |
    grep -vE '^(src/tools/agents|test/tools/agents|examples|script|\.spec)/' || true)
  twice=$(sed -nE 's#^(src|test)/(.*)\.(clj[a-z]*|bb|class)$#\2#p' <<<"$files" | sort | uniq -d)
  [ -z "$stray" ] || printf 'does not belong here: %s\n' $stray
  [ -z "$twice" ] || printf 'more than one file for this namespace: %s\n' $twice
  [ -z "$stray$twice" ]
}

static_checks() {
  local rc=0 f first n=0
  echo "── layout"
  layout || rc=1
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
