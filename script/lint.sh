#!/usr/bin/env bash
# script/lint.sh   lint src, test, examples and script with clj-kondo. Any warning fails.
#
# Two passes, because .cljc files are read differently by the two runtimes and clj-kondo does not know
# the :bb reader feature: the files as they are, which covers the :clj branches, and then with "#?(:bb"
# reading "#?(:clj", so that the Babashka branch is the one linted. That works only while :bb comes first
# in its reader conditional, so any other place fails here. Both passes read a copy that holds no
# configuration but .clj-kondo/config.edn: clj-kondo would also load what lies in directories beside it.
set -euo pipefail
cd "$(dirname "$0")/.."

command -v clj-kondo >/dev/null || { echo "lint: clj-kondo is not on PATH" >&2; exit 1; }
config=$PWD/.clj-kondo/config.edn
[ -f "$config" ] || { echo "lint: $config is missing" >&2; exit 1; }
paths=(src test examples script)

tmp=$(mktemp -d "${TMPDIR:-/tmp}/lint.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/.clj-kondo"
cp "$config" "$tmp/.clj-kondo/"
cp -R "${paths[@]}" "$tmp/"
lint() { (cd "$tmp" && clj-kondo --cache false --fail-level warning --lint "${paths[@]}"); }

rc=0
echo "── clj-kondo, :clj branches"
lint || rc=1

{ grep -rlE '#\?@?\(:bb' "${paths[@]}" --include='*.clj*' || true; } | while read -r f; do
  sed -E 's/(#\?@?\():bb([[:space:]]|$)/\1:clj\2/g' "$f" >"$tmp/$f"
done
# A :bb after another branch would be skipped by the second pass without a word.
if grep -rnE --include='*.cljc' '(^|[[:space:]]):bb([[:space:]]|$)' "$tmp/src" "$tmp/test" "$tmp/examples" "$tmp/script"; then
  echo "lint: put :bb first in the reader conditionals above" >&2
  exit 1
fi
echo "── clj-kondo, :bb branches (positions are those of the original files)"
lint || rc=1
exit $rc
