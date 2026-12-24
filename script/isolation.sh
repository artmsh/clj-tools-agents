#!/usr/bin/env bash
# script/isolation.sh [REV]   show that the suites depend on nothing around them (docs/qa/core.md, CORE-118). macOS only.
#
# Runs script/test-all.sh on REV (HEAD) in three clones: one with a clean environment, then two at the same time with
# a fake value for every environment variable that src names. Fails unless all pass with the same counts.
# Every run is in a sandbox that kills a process when it connects or sends to an address that is not loopback, or
# looks up a name: no test can swallow that. The sandbox cannot tell a listener on all addresses from one on
# loopback, so listening sockets are sampled with lsof every second; one that lives shorter can be missed.
#
# Not part of script/check.sh: it takes three times as long as the suites.
set -euo pipefail
cd "$(dirname "$0")/.."

for t in sandbox-exec lsof clojure bb git perl; do
  command -v "$t" >/dev/null || { echo "isolation: $t is not on PATH" >&2; exit 1; }
done
rev=$(git rev-parse --verify "${1:-HEAD}^{commit}")
tmp=$(mktemp -d "${TMPDIR:-/tmp}/isolation.XXXXXX")
tmp=$(cd "$tmp" && pwd -P)
pids=()
trap 'rm -rf "$tmp"' EXIT
# Each run is a process group of its own (set -m); test-all.sh in it passes the signal on.
stop() { trap - INT TERM HUP; local p; for p in ${pids[@]+"${pids[@]}"}; do kill -TERM -- "-$p" 2>/dev/null || true; done; sleep 2; exit 143; }
trap stop INT TERM HUP

cat >"$tmp/loopback.sb" <<'E'
(version 1)
(allow default)
(deny network* (with send-signal SIGKILL))
(allow network-outbound (remote ip "localhost:*"))
(allow network-bind (local ip "localhost:*"))
(allow network-inbound (local ip "localhost:*"))
E
# A sandbox that lets everything through would prove nothing. 192.0.2.1 is reserved for documentation.
sandbox-exec -f "$tmp/loopback.sb" perl -e 'exit 0'
if sandbox-exec -f "$tmp/loopback.sb" perl -MIO::Socket::INET -e \
  'IO::Socket::INET->new(PeerAddr => "192.0.2.1:9", Timeout => 2); exit 0' 2>/dev/null; then
  echo "isolation: the sandbox does not stop a connection" >&2
  exit 1
fi

# The variables, from the sources.
names=$(git grep -hoE '"[A-Z][A-Z0-9]*(_[A-Z0-9]+)+"' "$rev" -- src | tr -d '"' | sort -u)
[ -n "$names" ] || { echo "isolation: src names no variables" >&2; exit 1; }
if grep '_LIVE$' <<<"$names"; then echo "isolation: these would start live tests" >&2; exit 1; fi
mkdir "$tmp/profiles"
echo fake-token >"$tmp/token"
fake=()
for n in $names; do
  case $n in
    *_BASE_URL) v=http://127.0.0.1:9 ;; # the discard port: closed
    *_FILE) v=$tmp/token ;;
    *_DIR) v=$tmp/profiles ;;
    *) v=fake-$(tr 'A-Z_' 'a-z-' <<<"$n") ;;
  esac
  fake+=("$n=$v")
done
if perl -MIO::Socket::INET -e 'exit !IO::Socket::INET->new("127.0.0.1:9")'; then
  echo "isolation: port 9 is open on this machine" >&2
  exit 1
fi

# checkout NAME: a clone with its class paths. The clojure command works them out with a JVM of its own that looks up
# names, which the sandbox does not allow; the tests then run from its cache.
checkout() {
  local name=$1 home=$tmp/$1-home s
  git clone -q --shared --no-checkout "$(git rev-parse --path-format=absolute --git-common-dir)" "$tmp/$name"
  git -C "$tmp/$name" checkout -q --detach "$rev"
  mkdir -p "$home/tmp"
  for s in $(cd "$tmp/$name" && bb -cp test -m tools.agents.test-runner --list); do
    (cd "$tmp/$name" && env -i PATH="$PATH" HOME="$home" clojure -Spath "-M:test-$s" >/dev/null)
  done
}

# suites NAME [VARIABLE=VALUE]...
suites() {
  local name=$1 home=$tmp/$1-home props
  shift
  props="-Duser.home=$home -Djava.io.tmpdir=$home/tmp"
  env -i PATH="$PATH" HOME="$home" TMPDIR="$home/tmp" JAVA_OPTS="$props" BB_PROPS="$props" "$@" \
    sandbox-exec -f "$tmp/loopback.sb" bash "$tmp/$name/script/test-all.sh" >"$tmp/$name.log" 2>&1 </dev/null
}

# listeners: what the processes below this script listen on, except loopback.
listeners() {
  local tree
  tree=$(ps -axo pid=,ppid= | perl -e '
    my %c; while (<STDIN>) { my ($p, $q) = split; push @{$c{$q}}, $p }
    my @t = @ARGV; my @all; while (defined(my $p = shift @t)) { push @t, @{$c{$p} || []}; push @all, $p }
    print join ",", @all' $$)
  lsof -nP -a -iTCP -sTCP:LISTEN -p "$tree" 2>/dev/null | awk 'NR > 1' >"$tmp/now" || true
  wc -l <"$tmp/now" >>"$tmp/samples"
  grep -vE 'TCP (127\.[0-9.]+|\[::1\]|\[::ffff:127\.[0-9.]+\]):' "$tmp/now" >>"$tmp/strangers" || true
}

counts() { # the result of each suite: RUNTIME SUITE Ran N tests containing M assertions.
  awk '/^── .*: output$/ { s = $2 " " $3 } /^Ran [0-9]+ tests/ { print s, $0 }' "$tmp/$1.log" | sort
}

fail=0
finish() { # NAME PID
  local rc=0
  wait "$2" || rc=$?
  echo "$1: exit $rc, $(counts "$1" | wc -l | tr -d ' ') suites, $(grep -c '^SKIPPED ' "$tmp/$1.log" || true) live tests skipped"
  if [ $rc != 0 ]; then
    fail=1
    grep -E -A 8 '^(FAIL|ERROR) in |^FAILED |Killed' "$tmp/$1.log" | head -n 60 || true
  fi
}
watch() { while kill -0 "$@" 2>/dev/null; do listeners; sleep 1; done; }

echo "variables: $(tr '\n' ' ' <<<"$names")"
for name in clean fake1 fake2; do checkout $name; done
set -m
suites clean & pids=($!)
set +m
watch "${pids[0]}"
finish clean "${pids[0]}"
set -m
suites fake1 "${fake[@]}" & pids=($!)
suites fake2 "${fake[@]}" & pids+=($!)
set +m
watch "${pids[0]}"
watch "${pids[1]}"
finish fake1 "${pids[0]}"
finish fake2 "${pids[1]}"

counts clean
for name in fake1 fake2; do
  diff <(counts clean) <(counts "$name") || { echo "$name: other counts than in a clean environment"; fail=1; }
  diff <(grep '^SKIPPED ' "$tmp/clean.log" | sort) <(grep '^SKIPPED ' "$tmp/$name.log" | sort) ||
    { echo "$name: other live tests skipped"; fail=1; }
done
for n in $(git grep -hoE '"[A-Z_]+_LIVE"' "$rev" -- test | tr -d '"' | sort -u); do
  grep -q "^SKIPPED .*$n" "$tmp/fake1.log" || { echo "no live test says that it is skipped for want of $n"; fail=1; }
done
seen=$(awk '$1 > 0' "$tmp/samples" | wc -l | tr -d ' ')
echo "listeners seen in $seen of $(wc -l <"$tmp/samples" | tr -d ' ') samples"
[ "$seen" -gt 0 ] || fail=1
if [ -s "$tmp/strangers" ]; then echo "listening beyond loopback:"; sort -u "$tmp/strangers"; fail=1; fi
[ $fail = 0 ] || { echo "FAILED isolation"; exit 1; }
echo "isolation holds at $(git rev-parse --short "$rev")"
