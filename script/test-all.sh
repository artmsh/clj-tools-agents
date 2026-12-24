#!/usr/bin/env bash
# script/test-all.sh   run every suite on every supported runtime. Any failure fails the script, and so
# does a suite that ran no tests.
#
# Three lanes run side by side, at most two of them JVMs: the anthropic suite on the JVM, which takes as
# long as the other JVM suites together; those others; and everything on Babashka. The output of a suite
# is printed when it ends. The suites are the ones test/tools/agents/test_runner.clj knows.
# BB_PROPS: Java properties (-Dname=value ...) for bb, as JAVA_OPTS is for clojure; script/check.sh sets both.
set -euo pipefail
cd "$(dirname "$0")/.."

tmp=$(mktemp -d "${TMPDIR:-/tmp}/test-all.XXXXXX")
pids=()
# Each lane is a process group of its own (set -m), so that stopping the script stops its tests too.
stop() { trap - INT TERM HUP; for pid in "${pids[@]}"; do kill -TERM -- "-$pid" 2>/dev/null || true; done; exit 143; }
trap 'rm -rf "$tmp"' EXIT
trap stop INT TERM HUP

# run RUNTIME SUITE COMMAND...
run() {
  local name="$1 $2" out="$tmp/$1-$2" rc=0
  shift 2
  echo "── $name: started"
  "$@" >"$out" 2>&1 </dev/null || rc=$?
  if [ $rc = 0 ] && ! grep -qE '^Ran [1-9][0-9]* tests' "$out"; then
    echo "$name: no tests ran" >>"$out"
    rc=1
  fi
  [ $rc = 0 ] || echo "FAILED $name (exit $rc)" >>"$out"
  until mkdir "$tmp/printing" 2>/dev/null; do sleep 0.1; done
  echo "── $name: output"
  cat "$out"
  rmdir "$tmp/printing"
  return $rc
}
jvm() { local rc=0 s; for s in "$@"; do run JVM "$s" clojure "-M:test-$s" || rc=1; done; return $rc; }
# shellcheck disable=SC2086 # BB_PROPS is a list
bb_() { local rc=0 s; for s in "$@"; do run Babashka "$s" bb ${BB_PROPS-} "test-$s" || rc=1; done; return $rc; }

suites=$(bb -cp test -m tools.agents.test-runner --list)
[ -n "$suites" ] || { echo "the test runner names no suites" >&2; exit 1; }
others=$(grep -vx anthropic <<<"$suites")

set -m
# `clojure`, not `clj`: the latter wraps the former in rlwrap, which aborts
# with "My terminal reports width=0" when there is no TTY — i.e. under CI.
jvm anthropic & pids+=($!)
# shellcheck disable=SC2086 # lists of names
jvm $others & pids+=($!)
# shellcheck disable=SC2086
bb_ $suites & pids+=($!)

fail=0
for pid in "${pids[@]}"; do wait "$pid" || fail=1; done
echo
if [ "$fail" -eq 0 ]; then
  echo "all runtimes green"
else
  echo "FAILURES — see above"
fi
exit "$fail"
