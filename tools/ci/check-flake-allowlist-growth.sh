#!/usr/bin/env bash
# Pull-request check: the flake allow-list never grows. See testing/src/test/resources/flake-scan-allowlist.txt.
#
#   tools/ci/check-flake-allowlist-growth.sh <base-ref> [<head-ref>]    (head-ref defaults to HEAD)
#
# Compares the allow-list at the merge base of <base-ref> and <head-ref> with the allow-list at <head-ref>. The entries
# (every line that is neither blank nor a `#` comment) are compared as multisets: the check fails when any entry occurs
# more often at the head than at the merge base. Deleting entries, editing comments and reordering lines all pass; an
# added or re-hashed entry line fails. This replaces the hand-kept COMMITTED_ENTRIES count in FlakeScanTest, which every
# shrinking PR had to edit and every re-merge had to recount.
#
# Exit codes: 0 no entry added; 1 the check looked and refused; 2 the check could not look (an unresolvable ref, a
# missing merge base, an unreadable file) and is reporting no verdict.
set -euo pipefail

base="${1:?usage: check-flake-allowlist-growth.sh <base-ref> [<head-ref>]}"
head="${2:-HEAD}"
path="testing/src/test/resources/flake-scan-allowlist.txt"
root="$(git rev-parse --show-toplevel)"
cd "$root"

for ref in "$base" "$head"; do
    if ! git rev-parse --verify --quiet "$ref^{commit}" >/dev/null; then
        echo "check-flake-allowlist-growth: ref '$ref' does not resolve to a commit, so nothing was compared and this gate EXAMINED NOTHING; refusing to report success" >&2
        exit 2
    fi
done

if ! merge_base="$(git merge-base "$base" "$head")"; then
    echo "check-flake-allowlist-growth: no merge base between '$base' and '$head' (a shallow checkout?), so nothing was compared and this gate EXAMINED NOTHING; refusing to report success" >&2
    exit 2
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# Temp files rather than process substitutions, so each git exit status is actually checked.
entries() {
    local ref="$1" out="$2"
    git cat-file -e "$ref:$path" 2>/dev/null || { echo "check-flake-allowlist-growth: $path does not exist at $ref; refusing to report success" >&2; exit 2; }
    git show "$ref:$path" >"$work/raw"
    { grep -Ev '^[[:space:]]*(#|$)' "$work/raw" || true; } | LC_ALL=C sort >"$out"
}

entries "$merge_base" "$work/base.txt"
entries "$head" "$work/head.txt"

# Lines (with multiplicity) that the head holds beyond the merge base: comm -13 on two sorted multisets.
LC_ALL=C comm -13 "$work/base.txt" "$work/head.txt" >"$work/added.txt"

echo "check-flake-allowlist-growth: merge base $(git rev-parse --short "$merge_base"): $(wc -l <"$work/base.txt" | tr -d ' ') entries; head $(git rev-parse --short "$head"): $(wc -l <"$work/head.txt" | tr -d ' ') entries; added: $(wc -l <"$work/added.txt" | tr -d ' ')"

if [ -s "$work/added.txt" ]; then
    echo "check-flake-allowlist-growth: FAIL - the allow-list may only shrink; this change adds these entries to $path:" >&2
    sed 's/^/    + /' "$work/added.txt" >&2
    echo "    fix: remove the flake pattern from the flagged test line (wait with org.pragmatica.testing.PollUntil, take a free port, assert structurally, wait at least 5 s) instead of listing it" >&2
    exit 1
fi
