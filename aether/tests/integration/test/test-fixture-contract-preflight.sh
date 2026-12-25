#!/bin/bash
# test-fixture-contract-preflight.sh — pins lib/verify-blueprint-fixtures.sh against a fixture that is
# PRESENT but compiled before the current route-security contract (#2048).
#
# No external test runner; invoke directly:
#   bash aether/tests/integration/test/test-fixture-contract-preflight.sh
#
# The preflight used to check only that each referenced coordinate had a jar. A slice jar built by an older
# slice processor passed that check and then failed at deploy (`routeSecurityContract=0, current N`).
#
#   C1  a repository where every fixture is current passes (rc 0) — the refusal below is not a blanket refusal;
#   C2  THE DEFECT: one fixture whose *Routes class has no routeSecurityContract() (a pre-contract jar) is
#       refused with rc 1;
#   C3  the refusal names the stale artifact, its stamp and how to rebuild it;
#   C4  a fixture stamped below the tree's current contract is refused as well (the stamp, not only the
#       absent method, is compared);
#   C5  a stamp above the tree's value is not refused (the preflight refuses < current only);
#   C7  a non-constant stamp is refused as unreadable; C8 bipush/sipush stamps (100, 1000) parse;
#   C9/C10  a truncated slice, coordinate or blueprint jar is refused and named;
#   C11 a blueprint-listed slice jar absent from the repository is refused (no WARN, no 'current' PASS);
#   C6  a stale jar directly under a coordinate (not via its blueprint's slice list) is refused too.
# Fixtures are compiled here with javac from a stub source: the preflight reads the same thing the runtime's
# factory exposes, a `routeSecurityContract()` method on the class listed in META-INF/services.
#
# JDK starts dominate this suite's time (#4632). So each distinct jar is built once and copied where it is needed
# (one per stamp, one blueprint jar per slice coordinate), and the preflight runs are started together. Every case
# owns its repository, so no case sees another's edit and no preflight result is reused.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INTEG_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PREFLIGHT="${INTEG_DIR}/lib/verify-blueprint-fixtures.sh"
FACTORY_SRC="${INTEG_DIR}/../../http-routing-adapter/src/main/java/org/pragmatica/aether/http/adapter/SliceRouterFactory.java"

PASS=0; FAIL=0
ok()   { echo "  PASS  $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL  $1"; FAIL=$((FAIL + 1)); }

for tool in javac jar; do
    command -v "$tool" > /dev/null 2>&1 || { echo "  FAIL  '${tool}' is required to build the fixture jars"; exit 2; }
done
CURRENT=$(sed -n 's/.*int ROUTE_SECURITY_CONTRACT = \([0-9][0-9]*\);.*/\1/p' "$FACTORY_SRC" | head -1)
[ -n "$CURRENT" ] || { echo "  FAIL  cannot read the current contract from ${FACTORY_SRC}"; exit 2; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# make_jar <jarfile> <stamp|none>: a slice jar whose registered factory class stamps <stamp>, or has no stamp method.
make_jar() {
    local jarfile="$1" stamp="$2" tpl="${WORK}/stamp-${2}.jar"
    [ -f "$tpl" ] || compile_jar "$tpl" "$stamp"
    mkdir -p "$(dirname "$jarfile")"
    cp "$tpl" "$jarfile" || { echo "cp failed"; exit 2; }
}

compile_jar() {
    local jarfile="$1" stamp="$2" b
    b="$(mktemp -d "${WORK}/jar.XXXXXX")"
    mkdir -p "$b/src/fx" "$b/out/META-INF/services"
    if [ "$stamp" = "none" ]; then
        echo 'package fx; public final class FxRoutes { }' > "$b/src/fx/FxRoutes.java"
    elif [ "$stamp" = "field" ]; then
        echo 'package fx; public final class FxRoutes { private int v = Integer.parseInt("1"); public int routeSecurityContract() { return v; } }' > "$b/src/fx/FxRoutes.java"
    else
        echo "package fx; public final class FxRoutes { public int routeSecurityContract() { return ${stamp}; } }" > "$b/src/fx/FxRoutes.java"
    fi
    javac -d "$b/out" "$b/src/fx/FxRoutes.java" || { echo "javac failed"; exit 2; }
    echo "fx.FxRoutes" > "$b/out/META-INF/services/org.pragmatica.aether.http.adapter.SliceRouterFactory"
    jar cf "$jarfile" -C "$b/out" . || { echo "jar failed"; exit 2; }
}

# make_blueprint <jarfile> <slice artifact coordinate>: a blueprint jar listing one slice, as jbct:generate-blueprint writes it.
make_blueprint() {
    local jarfile="$1" tpl="${WORK}/bp-${2//:/_}.jar" b
    if [ ! -f "$tpl" ]; then
        b="$(mktemp -d "${WORK}/bp.XXXXXX")"
        mkdir -p "$b/META-INF"
        printf '[[slices]]\nartifact = "%s"\ninstances = 1\n' "$2" > "$b/META-INF/blueprint.toml"
        jar cf "$tpl" -C "$b" META-INF || { echo "jar failed"; exit 2; }
    fi
    cp "$tpl" "$jarfile" || { echo "cp failed"; exit 2; }
}

# build_repo <dir> <stamp>: every coordinate the suites reference, as the real build leaves it: a plain jar and
# a blueprint jar under the coordinate, and the slice artifact <artifact>-fx-slice the blueprint lists; all stamped <stamp>.
build_repo() {
    local repo="$1" stamp="$2" coord group rest artifact version dir sdir
    while IFS= read -r coord; do
        [ -n "$coord" ] || continue
        group="${coord%%:*}"; rest="${coord#*:}"; artifact="${rest%%:*}"; version="${rest##*:}"
        dir="${repo}/${group//.//}/${artifact}/${version}"
        make_jar "${dir}/${artifact}-${version}.jar" "$stamp"
        sdir="${repo}/${group//.//}/${artifact}-fx-slice/${version}"
        make_jar "${sdir}/${artifact}-fx-slice-${version}.jar" "$stamp"
        make_blueprint "${dir}/${artifact}-${version}-blueprint.jar" "${group}:${artifact}-fx-slice:${version}"
    done < <(grep -rhoE 'org\.pragmatica\.aether\.(example|test):[a-zA-Z0-9_-]+:[0-9]+\.[0-9]+\.[0-9]+' \
                 "${INTEG_DIR}/suites" "${INTEG_DIR}/lib" 2> /dev/null | sort -u)
}

# start_preflight <case> <repo>: run the preflight in the background. collect <case>: output in $OUT, rc in $RC.
start_preflight() {
    ( AETHER_JAVA_OPTS="-Dmaven.repo.local=$2" bash "$PREFLIGHT" > "${WORK}/$1.out" 2>&1; echo $? > "${WORK}/$1.rc" ) &
}
collect() { OUT="$(cat "${WORK}/$1.out")"; RC="$(cat "${WORK}/$1.rc")"; }

# new_repo <case>: a fresh all-current repository for one case, path in $R.
new_repo() {
    R="${WORK}/repo-$1"
    cp -R "$REPO" "$R" || { echo "  FAIL  cannot copy the fixture repository"; exit 2; }
}
# first_jar <find predicates...>: the first matching jar of repository $R.
first_jar() { find "$R" "$@" | sort | head -1; }
truncate_jar() { head -c 100 "$1" > "${1}.cut" && mv "${1}.cut" "$1"; }

REPO="${WORK}/repo"
build_repo "$REPO" "$CURRENT"
# The stale fixture is a slice artifact reached only through a blueprint's slice list: the shape of the observed defect.
R="$REPO"
FIRST="$(first_jar -name '*-fx-slice-*.jar')"
[ -n "$FIRST" ] || { echo "  FAIL  no fixture jars were built, the test examined nothing"; exit 2; }
STALE_ARTIFACT="$(basename "$(dirname "$(dirname "$FIRST")")")"

start_preflight c1 "$REPO"

new_repo c2; make_jar "$(first_jar -name '*-fx-slice-*.jar')" none
start_preflight c2 "$R"

if [ "$CURRENT" -gt 0 ]; then
    new_repo c4; make_jar "$(first_jar -name '*-fx-slice-*.jar')" "$((CURRENT - 1))"
    start_preflight c4 "$R"
fi

new_repo c5; make_jar "$(first_jar -name '*-fx-slice-*.jar')" "$((CURRENT + 1))"
start_preflight c5 "$R"

new_repo c6
OWN6="$(first_jar -name '*[0-9].jar' ! -name '*-fx-slice-*' ! -name '*-blueprint.jar')"
make_jar "$OWN6" none
start_preflight c6 "$R"

new_repo c7
F7="$(first_jar -name '*-fx-slice-*.jar')"
make_jar "$F7" field
start_preflight c7 "$R"

for big in 100 1000; do
    new_repo "c8-${big}"; make_jar "$(first_jar -name '*-fx-slice-*.jar')" "$big"
    start_preflight "c8-${big}" "$R"
done

new_repo c9
F9="$(first_jar -name '*-fx-slice-*.jar')"
truncate_jar "$F9"
start_preflight c9 "$R"

new_repo c10a
F10="$(first_jar -name '*[0-9].jar' ! -name '*-fx-slice-*' ! -name '*-blueprint.jar')"
truncate_jar "$F10"
start_preflight c10a "$R"

new_repo c10b
B10="$(first_jar -name '*-blueprint.jar')"
truncate_jar "$B10"
start_preflight c10b "$R"

new_repo c11
F11="$(first_jar -name '*-fx-slice-*.jar')"
rm -f "$F11"
start_preflight c11 "$R"

wait

collect c1
if [ "$RC" -eq 0 ] && echo "$OUT" | grep -q "present and current"; then ok "C1 all-current repository passes"; else fail "C1 all-current repository refused (rc ${RC}): ${OUT}"; fi

collect c2
if [ "$RC" -eq 1 ]; then ok "C2 pre-contract fixture refused (rc 1)"; else fail "C2 pre-contract fixture NOT refused (rc ${RC}); the preflight checks presence only"; fi
if echo "$OUT" | grep -q "$STALE_ARTIFACT" && echo "$OUT" | grep -q "routeSecurityContract=0" && echo "$OUT" | grep -q "current ${CURRENT}" && echo "$OUT" | grep -q "clean install"; then
    ok "C3 refusal names ${STALE_ARTIFACT}, the stamp, the current contract and the rebuild command"
else
    fail "C3 refusal lacks artifact/stamp/current/rebuild: ${OUT}"
fi

if [ "$CURRENT" -gt 0 ]; then
    collect c4
    if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "routeSecurityContract=$((CURRENT - 1))"; then ok "C4 fixture stamped below current refused"; else fail "C4 below-current stamp not refused (rc ${RC}): ${OUT}"; fi
fi

collect c5
if [ "$RC" -eq 0 ]; then ok "C5 fixture stamped above current accepted"; else fail "C5 above-current stamp refused (rc ${RC}): ${OUT}"; fi

# C6: the coordinate's own plain jar is read too (the blueprint module's jar carries a factory in the real build).
collect c6
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$OWN6")"; then ok "C6 stale coordinate jar refused, named"; else fail "C6 stale coordinate jar not refused (rc ${RC}): ${OUT}"; fi

# C7: a stamp that is not a constant cannot be read, so it is refused (never read as current).
collect c7
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$F7")" && echo "$OUT" | grep -q "unreadable"; then ok "C7 non-constant stamp refused, named, 'unreadable'"; else fail "C7 non-constant stamp not refused (rc ${RC}): ${OUT}"; fi

# C8: stamps compiled to bipush / sipush (above iconst_5) are parsed: 100 and 1000 are current-or-newer, so accepted.
for big in 100 1000; do
    collect "c8-${big}"
    if [ "$RC" -eq 0 ]; then ok "C8 stamp ${big} (bipush/sipush) parsed and accepted"; else fail "C8 stamp ${big} refused (rc ${RC}): ${OUT}"; fi
done

# C9: a truncated slice jar is refused and named (empty read must not pass as 'not a slice jar').
collect c9
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$F9")"; then ok "C9 truncated slice jar refused, named"; else fail "C9 truncated slice jar not refused (rc ${RC}): ${OUT}"; fi

# C10: a truncated coordinate jar and a truncated blueprint jar are refused and named too.
collect c10a
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$F10")"; then ok "C10a truncated coordinate jar refused, named"; else fail "C10a truncated coordinate jar not refused (rc ${RC}): ${OUT}"; fi
collect c10b
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$B10")"; then ok "C10b truncated blueprint jar refused, named"; else fail "C10b truncated blueprint jar not refused (rc ${RC}): ${OUT}"; fi

# C11: a slice jar the blueprint lists but the repository lacks is refused (not warned), and the PASS wording
# "current" is reserved for a run where every listed slice was read.
collect c11
if [ "$RC" -eq 1 ] && echo "$OUT" | grep -q "$(basename "$F11")" && ! echo "$OUT" | grep -q "present and current"; then ok "C11 missing blueprint-listed slice jar refused, named"; else fail "C11 missing listed slice not refused (rc ${RC}): ${OUT}"; fi

echo ""
echo "  ----"
echo "  passed: ${PASS}"
echo "  failed: ${FAIL}"
[ "$FAIL" -eq 0 ] || exit 1
