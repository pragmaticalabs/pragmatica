#!/usr/bin/env bash
# Pull-request check: a PR touches nothing under .temper/ (ruling C-MUT-BRANCH, #4269).
#
#   tools/ci/check-no-temper-paths.sh <base-ref> [<head-ref>]    (head-ref defaults to HEAD)
#
# .temper/mutants.json is a lane's local mutant spec; it is committed only on a throwaway detached worktree commit and never
# pushed. Diffs the merge base of <base-ref> and <head-ref> against <head-ref>; added, modified and renamed paths under
# .temper/ fail, deletions pass (so the PR that removes the file is admitted).
#
# Exit codes: 0 clean; 1 the check looked and refused; 2 the check could not look (an unresolvable ref, a missing merge base).
set -euo pipefail

base="${1:?usage: check-no-temper-paths.sh <base-ref> [<head-ref>]}"
head="${2:-HEAD}"
cd "$(git rev-parse --show-toplevel)"

for ref in "$base" "$head"; do
    if ! git rev-parse --verify --quiet "$ref^{commit}" >/dev/null; then
        echo "check-no-temper-paths: ref '$ref' does not resolve to a commit, so nothing was compared and this gate EXAMINED NOTHING; refusing to report success" >&2
        exit 2
    fi
done

if ! merge_base="$(git merge-base "$base" "$head")"; then
    echo "check-no-temper-paths: no merge base between '$base' and '$head' (a shallow checkout?), so nothing was compared and this gate EXAMINED NOTHING; refusing to report success" >&2
    exit 2
fi

offending="$(git diff --name-only --diff-filter=d "$merge_base" "$head" -- ':(top).temper' || true)"
echo "check-no-temper-paths: merge base $(git rev-parse --short "$merge_base"), head $(git rev-parse --short "$head"): $(printf '%s' "$offending" | grep -c . || true) path(s) under .temper/"

if [ -n "$offending" ]; then
    echo "check-no-temper-paths: FAIL - a pull request must not touch .temper/ (a lane's local mutant spec; ruling C-MUT-BRANCH); offending paths:" >&2
    printf '%s\n' "$offending" | sed 's/^/    /' >&2
    echo "    fix: drop the path from the PR (git rm --cached, or rebuild the branch without that commit); mutants belong on a throwaway detached worktree commit" >&2
    exit 1
fi
