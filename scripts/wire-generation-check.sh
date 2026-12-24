#!/usr/bin/env bash
# Pull-request check: WIRE_GENERATION is PINNED until GA (owner ruling O-1216-WIRE; #3303 had required a bump per wire break).
#
#   scripts/wire-generation-check.sh <base-ref>
#
# Compares the wire-assignment baseline committed at HEAD with the one at the merge base of <base-ref> and HEAD.
# No backward compatibility is owed before GA, so wire breaks (a changed or removed TAG, SHAPE or ENUM line, an added SEMANTIC
# line) are ALLOWED WITHOUT a bump and are only reported. The one refusal on generation: HEAD's GENERATION line, or
# JoinGenerationGuard.WIRE_GENERATION at HEAD, differs from the base generation. A PR that bumps them (the old rule) is refused.
# After GA, restore the base+1 rule (git history of this file, #3303).
# A semantic wire break changes how replicas JUDGE an existing wire value while no TAG, SHAPE or ENUM line moves. It is
# declared in the baseline with a line  SEMANTIC <value> <one-line old->new judgement>  (illustrative:
# "SEMANTIC a.A.epoch stale-if-below -> stale-if-below-or-equal"). A SEMANTIC line ADDED at HEAD
# (absent at the merge base) is reported like a changed TAG, SHAPE or ENUM line and, like it, owes no bump. SEMANTIC lines already at the merge base are history and never re-trigger. History is append-only: a base
# SEMANTIC line that is removed or edited at HEAD is refused (exit 1, naming the line), and so is any SEMANTIC line that is
# not of the form  SEMANTIC <value> <text containing "->">.
# A candidate is a line whose first token is SEMANTIC in any case (leading whitespace allowed); a candidate not of that exact
# form is refused as malformed, and one textually identical to a line already at the merge base is a no-op: it declares
# nothing, so vary the text of a new break.
# The base generation is the base baseline's GENERATION line; a base baseline without one (before the line
# existed) counts as WIRE_GENERATION read from JoinGenerationGuard.java at the merge base.
# A runtime test cannot do this: it never sees the base commit's constant (know ea094e261d). The baseline test pins HEAD's
# GENERATION line to the constant; this script pins both to the base's value.
#
# Reads committed content only (git show), never the working tree, so the verdict is a function of the two commits.
# Exit codes, as in changelog-check.sh: 1 means the check LOOKED and refused, 2 means it COULD NOT LOOK and reports
# no verdict.
set -euo pipefail

base="${1:?usage: wire-generation-check.sh <base-ref>}"
root="$(git rev-parse --show-toplevel)"
cd "$root"

baseline="aether/node/src/test/resources/wire-assignment-baseline.txt"
guard="integrations/consensus/src/main/java/org/pragmatica/consensus/net/JoinGenerationGuard.java"

cannot_look() {
    echo "wire-generation-check: $1, so nothing was compared and this check EXAMINED NOTHING; refusing to report success" >&2
    exit 2
}

git rev-parse --verify --quiet "$base^{commit}" >/dev/null || cannot_look "base ref '$base' does not resolve to a commit"
merge_base="$(git merge-base "$base" HEAD)" || cannot_look "no merge base between '$base' and HEAD"

base_file="$(git show "$merge_base:$baseline")" || cannot_look "$baseline is absent at the merge base $merge_base"
head_file="$(git show "HEAD:$baseline")" || cannot_look "$baseline is absent at HEAD"

generation_line() {
    grep -E '^GENERATION ' <<<"$1" | awk '{print $2}' || true
}

base_generation="$(generation_line "$base_file")"
if [[ -z "$base_generation" ]]; then
    guard_file="$(git show "$merge_base:$guard")" || cannot_look "$guard is absent at the merge base $merge_base"
    base_generation="$(sed -nE 's/^[[:space:]]*int WIRE_GENERATION = ([0-9]+);.*/\1/p' <<<"$guard_file")"
    [[ -n "$base_generation" ]] || cannot_look "no GENERATION line in the base baseline and no WIRE_GENERATION in $guard at $merge_base"
    base_source="WIRE_GENERATION in $guard at the merge base"
else
    base_source="the GENERATION line at the merge base"
fi
[[ "$base_generation" =~ ^[0-9]+$ ]] || cannot_look "base generation '$base_generation' is not a number"

head_generation="$(generation_line "$head_file")"
if [[ ! "$head_generation" =~ ^[0-9]+$ ]]; then
    echo "wire-generation-check: HEAD's $baseline has no numeric GENERATION line; re-record it with WireAssignmentBaselineWriter" >&2
    exit 1
fi

wire_lines() {
    grep -E '^(TAG|SHAPE|ENUM) ' <<<"$1" | tr -s ' ' | sort -u || true
}

# SEMANTIC declaration candidates (first token SEMANTIC in any case, optional leading whitespace), compared verbatim (an edit,
# even of whitespace, is an edit of history). LC_ALL=C: the same bytes get the same verdict on every host, as in the Java reader.
semantic_lines() {
    LC_ALL=C grep -E '^[[:space:]]*[Ss][Ee][Mm][Aa][Nn][Tt][Ii][Cc]($|[[:space:]])' <<<"$1" | sort -u || true
}

broken="$(comm -23 <(wire_lines "$base_file") <(wire_lines "$head_file"))"
base_semantic="$(semantic_lines "$base_file")"
head_semantic="$(semantic_lines "$head_file")"

malformed="$(printf '%s\n' "$head_semantic" | sed '/^$/d' | LC_ALL=C grep -Ev '^SEMANTIC [^[:space:]]+ [^[:space:]].*->.*[^[:space:]]$' || true)"
if [[ -n "$malformed" ]]; then
    echo "wire-generation-check: REFUSED: malformed SEMANTIC line(s) at HEAD; the form is: SEMANTIC <value> <one-line old->new judgement>:" >&2
    sed 's/^/  - /' <<<"$malformed" >&2
    exit 1
fi

semantic_gone="$(comm -23 <(printf '%s\n' "$base_semantic" | sed '/^$/d') <(printf '%s\n' "$head_semantic" | sed '/^$/d'))"
if [[ -n "$semantic_gone" ]]; then
    echo "wire-generation-check: REFUSED: SEMANTIC line(s) of the base removed or edited at HEAD; the declaration history is append-only:" >&2
    sed 's/^/  - /' <<<"$semantic_gone" >&2
    exit 1
fi

semantic_added="$(comm -13 <(printf '%s\n' "$base_semantic" | sed '/^$/d') <(printf '%s\n' "$head_semantic" | sed '/^$/d'))"

echo "wire-generation-check: merge base $merge_base, base generation $base_generation ($base_source), HEAD generation $head_generation"
if [[ -n "$broken" ]]; then
    echo "wire-generation-check: $(wc -l <<<"$broken" | tr -d ' ') TAG/SHAPE/ENUM line(s) of the base changed or removed at HEAD (a wire break; allowed pre-GA, no bump owed):"
    sed 's/^/  - /' <<<"$broken"
fi
if [[ -n "$semantic_added" ]]; then
    echo "wire-generation-check: $(wc -l <<<"$semantic_added" | tr -d ' ') SEMANTIC line(s) added at HEAD (a declared semantic wire break; allowed pre-GA, no bump owed):"
    sed 's/^/  - /' <<<"$semantic_added"
fi

if [[ "$head_generation" -ne "$base_generation" ]]; then
    echo "wire-generation-check: REFUSED: HEAD generation is $head_generation, the base is $base_generation; owner ruling O-1216-WIRE pins WIRE_GENERATION until GA (no backward compatibility is owed pre-GA), so a PR must not change the GENERATION line or JoinGenerationGuard.WIRE_GENERATION. Wire breaks land without a bump" >&2
    exit 1
fi

guard_now="$(git show "HEAD:$guard")" || cannot_look "$guard is absent at HEAD"
guard_head="$(sed -nE 's/^[[:space:]]*int WIRE_GENERATION = ([0-9]+);.*/\1/p' <<<"$guard_now")"
if [[ "$guard_head" != "$base_generation" ]]; then
    echo "wire-generation-check: REFUSED: WIRE_GENERATION in $guard is '${guard_head:-absent}' at HEAD, the base generation is $base_generation; owner ruling O-1216-WIRE pins it until GA" >&2
    exit 1
fi
echo "wire-generation-check: OK: HEAD generation $head_generation equals the base ($base_generation), pinned until GA (O-1216-WIRE)"
