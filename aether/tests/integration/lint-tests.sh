#!/bin/bash
#
# lint-tests.sh — Integration test linter
#
# Catches the 5 most common test anti-patterns identified by the 2026-05-21 audit.
# Wired into ./build.sh and run-tests.sh pre-flight in Phase 6 of the production-readiness plan
# (aether/docs/internal/production-readiness-plan-2026-05-21.md).
#
# Usage:
#   ./aether/tests/integration/lint-tests.sh [MODE] [--baseline <file>]
#
#   --strict       (default) exit non-zero on any finding not in the baseline
#   --report-only  exit 0 always; list findings to stdout
#   --capture      print findings in baseline-format to stdout; exit 0
#   --baseline F   compare against baseline file F; fail only on new findings
#                  (default: aether/tests/integration/lint-baseline.txt)
#
# Baseline keys (#2029): a finding is identified by rule + file + the NORMALISED CONTENT of the flagged line
# (`[R1] path @ function :: content — detail`), never by its line number. Keyed by number, any edit above a waived line made
# the waiver stale and the same finding "new", which aborted every run-tests.sh (it runs this under
# `set -euo pipefail`). Whitespace at the ends and runs of whitespace inside the line are normalised; any other
# change to the waived line deliberately voids its waiver. Line numbers are still printed for NEW findings, from
# a side table that is not part of the key. Two identical flagged lines in one file need two baseline entries
# (the comparison is a multiset).
#
# Opt-out mechanism: tests may add an inline comment `# WARN_PASS_OK: <reason>`
# immediately after a `log_warn ... log_pass` pattern to acknowledge an intentional
# soft-gate. The reason must be specific.
#
# Rules:
#   R1: warn-then-pass demotion (log_warn ... log_pass in same control flow)
#   R2: 2>/dev/null || true inside suites/** (silent stderr trap)
#
# `-type f` on the find-based rules (R1/R3/R5) is defence in depth, kept even though the 02s suite
# now uses an exec WRAPPER rather than a symlink — the next person to add one should not have to
# rediscover this. It is not tidiness: A suite directory may
# reach a test through a SYMLINK (suites/02s-selfdrain/ links the S19 file that lives in 02-chaos/),
# and `find` enumerates the link as a second path to the same bytes — so every finding in that file
# was counted twice, under two paths, and the baseline would have recorded 8 R1 findings in a file
# that contains 4. The grep -r rules (R2/R4) never had this problem: grep -r does not follow
# symlinks. The gate therefore disagreed with itself about what a "file" is, for as long as both
# rule families have existed; the 02s suite is simply the first thing to walk into it.
#   R3: assert_ne <var> "" on raw HTTP response (tautology — see audit §2.1)
#   R4: [ status -ge 200 ] && [ status -lt 400 ] outside lib/load.sh (3xx-as-success)
#   R5: test_* function defined but never invoked via run_test (dead code)
#   R6: a bare `sleep N` / `command sleep N` in test/test-*.sh, lib/, suites/ or scripts/ (#3792) without `# sleep-ok: <reason>` on the line (#3424).
#       A fixed sleep before an assertion ends before the event under CPU contention (#3421); wait on the asserted artifact
#       with poll_until (lib/common.sh) instead. The reason must say why a fixed duration IS the point (virtual time,
#       a timing probe, a process fixture), e.g. `sleep 600  # sleep-ok: fixture process that must outlive the probe`.
#
# References:
#   audit: aether/docs/internal/audits/integration-test-audit-2026-05-21.md
#   memory: feedback_silent_stderr_is_a_trap, feedback_prefer_aether_cli

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR" && pwd)"
SUITES_DIR="$ROOT_DIR/suites"
LIB_DIR="$ROOT_DIR/lib"
REPO_ROOT="$(cd "$ROOT_DIR/../../.." && pwd)"
DEFAULT_BASELINE="$ROOT_DIR/lint-baseline.txt"

MODE="--strict"
BASELINE="$DEFAULT_BASELINE"
while [ $# -gt 0 ]; do
    case "$1" in
        --strict|--report-only|--capture) MODE="$1"; shift ;;
        --baseline) BASELINE="$2"; shift 2 ;;
        *) echo "unknown arg: $1" >&2; exit 2 ;;
    esac
done

FINDINGS_FILE=$(mktemp)
LOCATIONS_FILE=$(mktemp)
trap "rm -f '$FINDINGS_FILE' '$LOCATIONS_FILE'" EXIT

red()    { printf "\033[31m%s\033[0m\n" "$*"; }
yellow() { printf "\033[33m%s\033[0m\n" "$*"; }
green()  { printf "\033[32m%s\033[0m\n" "$*"; }

# The flagged line's text with ends trimmed and inner whitespace runs collapsed: the baseline's identity for it.
normalise_content() {
    sed -E 's/^[[:space:]]+//;s/[[:space:]]+$//;s/[[:space:]]+/ /g'
}

emit_finding() {
    local rule="$1" file="$2" line="$3" detail="$4"
    # Normalize: strip $REPO_ROOT prefix to make findings portable across checkouts.
    local rel="${file#$REPO_ROOT/}"
    local content key fn
    content=$(sed -n "${line}p" "$file" | normalise_content)
    # Detail text may cite other line numbers (R3 "from line 14"); they are location, not identity. The R1 detail carries the
    # text of the preceding log_warn instead, so the key names the pair, not just the log_pass line.
    detail=$(printf '%s' "$detail" | sed -E 's/ (from |at )?line [0-9]+//g' | normalise_content)
    # The enclosing shell function, so fixing one waived finding while adding an identical one in ANOTHER function is a
    # new finding, not a swap the count cannot see. (Same text in the same function is the same finding.)
    fn=$(awk -v target="$line" 'NR <= target && /^[[:space:]]*[A-Za-z_][A-Za-z0-9_]*\(\)[[:space:]]*\{/ { f = $1; sub(/\(\).*/, "", f) } END { print f }' "$file")
    key=$(printf "[%s] %s @ %s :: %s — %s" "$rule" "$rel" "${fn:--}" "$content" "$detail")
    printf '%s\n' "$key" >> "$FINDINGS_FILE"
    printf '%s\t%s:%s\n' "$key" "$rel" "$line" >> "$LOCATIONS_FILE"
}

# Print each key from stdin followed by the file:line it was found at.
with_locations() {
    awk -F'\t' 'NR == FNR { loc[$1] = loc[$1] " " $2; next } { print $0 "\n      at" loc[$0] }' "$LOCATIONS_FILE" -
}

# ============================================================
# R1 — warn-then-pass demotion
# ============================================================
lint_r1_warn_then_pass() {
    local file="$1"
    awk '
        /^[[:space:]]*test_[A-Za-z_][A-Za-z0-9_]*\(\)[[:space:]]*\{/ { in_test = 1; brace = 1; next }
        in_test && /\{/ { for (i=1; i<=NF; i++) if ($i ~ /\{/) brace++ }
        in_test && /\}/ { for (i=1; i<=NF; i++) if ($i ~ /\}/) brace--; if (brace == 0) { in_test = 0; next } }
        !in_test { next }
        /log_warn/ {
            warn_line = NR
            warn_text = $0
            gsub(/^[ \t]+|[ \t]+$/, "", warn_text)
            gsub(/[ \t]+/, " ", warn_text)
            warn_seen = 1
            opt_out = 0
            next
        }
        warn_seen && /# WARN_PASS_OK:/ { opt_out = 1; next }
        warn_seen && (/^[[:space:]]*return/ || /log_fail/ || /^[[:space:]]*\}/) {
            warn_seen = 0; opt_out = 0; next
        }
        warn_seen && /log_pass/ {
            if (!opt_out && (NR - warn_line) <= 5) {
                print FILENAME ":" NR ":warn-then-pass-demotion (preceding " warn_text ")"
            }
            warn_seen = 0
        }
    ' "$file"
}

while IFS= read -r line; do
    [ -z "$line" ] && continue
    file=$(echo "$line" | cut -d: -f1)
    lineno=$(echo "$line" | cut -d: -f2)
    detail=$(echo "$line" | cut -d: -f3-)
    emit_finding R1 "$file" "$lineno" "$detail"
done < <(find "$SUITES_DIR" -type f -name "*.sh" -exec bash -c "$(declare -f lint_r1_warn_then_pass); lint_r1_warn_then_pass \"\$1\"" _ {} \;)

# ============================================================
# R2 — silent stderr trap
# ============================================================
while IFS=: read -r file lineno match; do
    [ -z "$file" ] && continue
    emit_finding R2 "$file" "$lineno" "$(echo "$match" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
done < <(grep -rnE --include='*.sh' '2>/dev/null[[:space:]]*\|\|[[:space:]]*true' "$SUITES_DIR" 2>/dev/null)

# ============================================================
# R3 — assert_ne on raw HTTP response
# ============================================================
lint_r3_raw_response() {
    local file="$1"
    awk '
        /^[[:space:]]*test_[A-Za-z_][A-Za-z0-9_]*\(\)[[:space:]]*\{/ { in_test = 1; brace = 1; delete src; next }
        in_test && /\{/ { for (i=1; i<=NF; i++) if ($i ~ /\{/) brace++ }
        in_test && /\}/ { for (i=1; i<=NF; i++) if ($i ~ /\}/) brace--; if (brace == 0) { in_test = 0; delete src; next } }
        !in_test { next }
        /^[[:space:]]*local[[:space:]]+[a-zA-Z_][a-zA-Z0-9_]*=[[:space:]]*\$\(/ ||
        /^[[:space:]]*[a-zA-Z_][a-zA-Z0-9_]*=[[:space:]]*\$\(/ {
            varname = $0
            sub(/^[[:space:]]*(local[[:space:]]+)?/, "", varname)
            sub(/=.*/, "", varname)
            if ($0 ~ /(curl|api_get|api_post|api_put|api_delete|node_api_get|node_api_post|app_get|app_post)/) {
                src[varname] = NR
            }
        }
        /assert_ne[[:space:]]+"\$[a-zA-Z_][a-zA-Z0-9_]*"[[:space:]]+""/ {
            match($0, /assert_ne[[:space:]]+"\$[a-zA-Z_][a-zA-Z0-9_]*"/)
            if (RSTART > 0) {
                v = substr($0, RSTART + 10, RLENGTH - 10)
                gsub(/[" $]/, "", v)
                if (v in src && (NR - src[v]) <= 15) {
                    print FILENAME ":" NR ":tautological assert_ne on raw response (var $" v " from line " src[v] ")"
                }
            }
        }
    ' "$file"
}

while IFS= read -r line; do
    [ -z "$line" ] && continue
    file=$(echo "$line" | cut -d: -f1)
    lineno=$(echo "$line" | cut -d: -f2)
    detail=$(echo "$line" | cut -d: -f3-)
    emit_finding R3 "$file" "$lineno" "$detail"
done < <(find "$SUITES_DIR" -type f -name "*.sh" -exec bash -c "$(declare -f lint_r3_raw_response); lint_r3_raw_response \"\$1\"" _ {} \;)

# ============================================================
# R4 — 3xx-as-success outside lib/load.sh
# ============================================================
while IFS=: read -r file lineno match; do
    [ -z "$file" ] && continue
    emit_finding R4 "$file" "$lineno" "$(echo "$match" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
done < <(grep -rnE --include='*.sh' '\[[[:space:]]*"?\$?[a-zA-Z_]+"?[[:space:]]+-ge[[:space:]]+200[[:space:]]*\][[:space:]]*&&[[:space:]]*\[[[:space:]]*"?\$?[a-zA-Z_]+"?[[:space:]]+-lt[[:space:]]+400[[:space:]]*\]' "$SUITES_DIR" 2>/dev/null)

# ============================================================
# R5 — test_* defined but never invoked
# ============================================================
lint_r5_dead_test() {
    local file="$1"
    local defined invoked
    defined=$(grep -nE '^[[:space:]]*test_[A-Za-z_][A-Za-z0-9_]*\(\)[[:space:]]*\{' "$file" | awk -F: '{
        sub(/\(\).*/, "", $2);
        sub(/^[[:space:]]*/, "", $2);
        print $1 ":" $2
    }')
    invoked=$(grep -oE 'run_test[[:space:]]+"[^"]*"[[:space:]]+test_[A-Za-z_][A-Za-z0-9_]*' "$file" | awk '{print $NF}' | sort -u)
    invoked="$invoked
$(grep -oE 'run_test[[:space:]]+test_[A-Za-z_][A-Za-z0-9_]*' "$file" | awk '{print $NF}' | sort -u)"
    invoked=$(echo "$invoked" | sort -u | grep -v '^$')

    while IFS=: read -r lineno name; do
        [ -z "$name" ] && continue
        if ! echo "$invoked" | grep -qx "$name"; then
            echo "$file:$lineno:$name defined but never invoked via run_test"
        fi
    done <<< "$defined"
}

while IFS= read -r line; do
    [ -z "$line" ] && continue
    file=$(echo "$line" | cut -d: -f1)
    lineno=$(echo "$line" | cut -d: -f2)
    detail=$(echo "$line" | cut -d: -f3-)
    emit_finding R5 "$file" "$lineno" "$detail"
done < <(find "$SUITES_DIR" -type f -name "test-*.sh" -exec bash -c "$(declare -f lint_r5_dead_test); lint_r5_dead_test \"\$1\"" _ {} \;)

# ============================================================
# R6 — bare sleep in test/test-*.sh, lib/, suites/, scripts/ without `# sleep-ok: <reason>`
# ============================================================
lint_r6_bare_sleep() {
    local file="$1"
    # `code` = the line up to the first real comment, with quoted text removed (the quotes stay): a `#` opens a comment only
    # outside quotes and at a word start, so `echo "step #1"; sleep 3` keeps its sleep, and `echo "a sleep 3"` has none.
    # Inside a double-quoted string only a `$( ... )` substitution is code, and a backslash makes the next character literal (`\"`). The sleep may be reached by any path (`/bin/sleep 9`).
    # The `# sleep-ok: <reason>` marker counts only in the real comment (`cmt`), never inside a string.
    awk '
        {
            line = $0; code = ""; cmt = ""; q = ""; d = 0; n = length(line)
            for (i = 1; i <= n; i++) {
                c = substr(line, i, 1)
                if (q == "") {
                    if (c == "\\") { code = code c substr(line, i + 1, 1); i++; continue }
                    if (c == "\047" || c == "\"") q = c
                    else if (c == "#" && (i == 1 || substr(line, i - 1, 1) ~ /[[:space:];&|(]/)) { cmt = substr(line, i); break }
                } else if (d > 0) {
                    if (c == "(") d++; else if (c == ")") d--
                } else if (q == "\"" && c == "\\") { i++; continue }   # \" and \\ inside double quotes: the next char is literal
                else if (c == q) q = ""
                else if (q == "\"" && c == "$" && substr(line, i + 1, 1) == "(") { d = 1; code = code "$("; i++; continue }
                else continue
                code = code c
            }
        }
        code ~ /(^|[^[:alnum:]_.\047"^-])(command[[:space:]]+)?sleep[[:space:]]+[0-9$"\047]/ {
            if (cmt !~ /^#[[:space:]]*sleep-ok:[[:space:]]*[^[:space:]]/) print FILENAME ":" NR ":bare-sleep"
        }
    ' "$file"
}

while IFS= read -r line; do
    [ -z "$line" ] && continue
    file=$(echo "$line" | cut -d: -f1)
    lineno=$(echo "$line" | cut -d: -f2)
    emit_finding R6 "$file" "$lineno" "bare sleep: poll the asserted artifact with poll_until, or mark '# sleep-ok: <reason>'"
done < <({
    [ -d "$ROOT_DIR/test" ] && find "$ROOT_DIR/test" -type f -name "test-*.sh"
    for d in "$LIB_DIR" "$SUITES_DIR" "$ROOT_DIR/scripts"; do
        [ -d "$d" ] && find "$d" -type f -name "*.sh"
    done
} | sort | while IFS= read -r f; do lint_r6_bare_sleep "$f"; done)

# ============================================================
# Report
# ============================================================

sort -o "$FINDINGS_FILE" "$FINDINGS_FILE"
TOTAL=$(wc -l < "$FINDINGS_FILE" | tr -d ' ')

case "$MODE" in
    --capture)
        cat "$FINDINGS_FILE"
        exit 0
        ;;
    --report-only)
        sed 's|^|  |' "$FINDINGS_FILE"
        echo ""
        if [ "$TOTAL" -eq 0 ]; then
            green "lint: 0 findings"
        else
            yellow "lint: $TOTAL findings (report-only mode, exit 0)"
        fi
        exit 0
        ;;
    --strict)
        if [ ! -f "$BASELINE" ]; then
            sed 's|^|  |' "$FINDINGS_FILE"
            echo ""
            if [ "$TOTAL" -eq 0 ]; then
                green "lint: 0 findings"
                exit 0
            fi
            red "lint: $TOTAL findings (strict mode, no baseline file at $BASELINE)"
            exit 1
        fi
        # Diff current findings against baseline
        NEW_FINDINGS=$(comm -23 <(sort "$FINDINGS_FILE") <(sort "$BASELINE"))
        STALE_BASELINE=$(comm -13 <(sort "$FINDINGS_FILE") <(sort "$BASELINE"))
        NEW_COUNT=$(echo -n "$NEW_FINDINGS" | grep -c '^' || true)
        STALE_COUNT=$(echo -n "$STALE_BASELINE" | grep -c '^' || true)
        if [ "$STALE_COUNT" -gt 0 ]; then
            yellow "lint: $STALE_COUNT baseline entries no longer present (please remove from baseline):"
            echo "$STALE_BASELINE" | sed 's|^|  |'
            echo ""
        fi
        if [ "$NEW_COUNT" -gt 0 ]; then
            red "lint: $NEW_COUNT NEW finding(s) not in baseline ($BASELINE):"
            echo "$NEW_FINDINGS" | with_locations | sed 's|^|  |'
            echo ""
            red "Total: $TOTAL findings (baseline allows $(wc -l < "$BASELINE" | tr -d ' '))."
            red "To accept these as known issues, append to $BASELINE."
            exit 1
        fi
        green "lint: $TOTAL findings (all in baseline; 0 new)"
        exit 0
        ;;
esac
