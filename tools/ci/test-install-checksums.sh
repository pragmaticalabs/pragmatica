#!/usr/bin/env bash
# #3939: the installers install no downloaded artifact unless SHA256SUMS has its line and the hash matches, and a refused run
# leaves the install directory as it was. A failed step exits non-zero and never reports success.
#
#   tools/ci/test-install-checksums.sh
#
# Runs the real install.sh, aether/install.sh, aether/upgrade.sh and jbct/install.sh offline: PATH holds only wrappers for the tools they use (so a missing
# sha tool can be simulated), with a stub curl serving files from a fixture directory, and HOME is a throwaway directory.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
UNIFIED="$ROOT/install.sh"
AETHER="$ROOT/aether/install.sh"
JBCT="$ROOT/jbct/install.sh"
UPGRADE="$ROOT/aether/upgrade.sh"
VER=9.9.9
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PASS=0
FAIL=0

case "$(uname -s)" in Linux*) OS=linux ;; *) OS=darwin ;; esac
case "$(uname -m)" in aarch64|arm64) ARCH=arm64 ;; *) ARCH=amd64 ;; esac
ARCHIVES=()
for c in node cli forge; do ARCHIVES+=("aether-$c-$VER-$OS-$ARCH.tar.gz"); done
JARS=(aether.jar aether-node.jar aether-forge.jar)

if command -v sha256sum >/dev/null 2>&1; then SHA=(sha256sum); else SHA=(shasum -a 256); fi

wrapper() {  # <bin dir> <tool>
    local real
    real="$(command -v "$2")"
    printf '#!/bin/sh\nexec "%s" "$@"\n' "$real" > "$1/$2"
    chmod +x "$1/$2"
}

# make_bin <dir> <sha tool...>: the only PATH the installer sees.
make_bin() {
    local bin="$1" t
    shift
    mkdir -p "$bin"
    for t in sh uname awk grep sed cut sort head ls mktemp rm mkdir mv cat chmod tar gzip ln "$@"; do
        wrapper "$bin" "$t"
    done
    printf '#!/bin/sh\nexit 0\n' > "$bin/java"
    printf '#!/bin/sh\nexit 1\n' > "$bin/pgrep"
    cat > "$bin/curl" <<'STUB'
#!/bin/sh
out=""; url=""; head=0; code=0
while [ $# -gt 0 ]; do
    case "$1" in
        -o) out="$2"; shift ;;
        -w) code=1; shift ;;
        --head) head=1 ;;
        http*) url="$1" ;;
    esac
    shift
done
if [ "$code" = 1 ]; then printf 200; exit 0; fi
case "$url" in
    */jbct/install.sh) name=jbct-install.sh ;;
    */aether/install.sh) name=aether-install.sh ;;
    *) name="${url##*/}" ;;
esac
[ -f "$FIXTURES/$name" ] || exit 22
[ "$head" = 1 ] && exit 0
emit() { if [ -n "$out" ]; then "$@" > "$out"; else "$@"; fi; }
if [ "$name" = "${STUB_PARTIAL:-}" ]; then
    emit printf 'exit 0\n'
    exit 18
fi
emit cat "$FIXTURES/$name"
STUB
    chmod +x "$bin/java" "$bin/pgrep" "$bin/curl"
}

sums() {  # <fixtures> <path prefix> <file...>
    local dir="$1" prefix="$2" f h
    shift 2
    : > "$dir/SHA256SUMS"
    for f in "$@"; do
        h="$(cd "$dir" && "${SHA[@]}" "$f")"
        printf '%s  %s%s\n' "${h%% *}" "$prefix" "$f" >> "$dir/SHA256SUMS"
    done
}

# new_case: fresh fixtures (every asset, a complete SHA256SUMS) and a fresh HOME holding a previous install.
new_case() {
    CASE="$(mktemp -d "$WORK/case.XXXXXX")"
    F="$CASE/fixtures"
    H="$CASE/home"
    mkdir -p "$F" "$H/.aether/lib" "$H/.jbct/lib" "$CASE/pkg"
    echo previous > "$H/.aether/lib/aether.jar"
    echo previous > "$H/.jbct/lib/jbct.jar"
    local a c launcher
    for a in "${ARCHIVES[@]}"; do
        c="${a%-"$VER"-*}"
        launcher="$c"
        [ "$c" = aether-cli ] && launcher=aether
        mkdir -p "$CASE/pkg/$c-$VER/bin"
        printf '#!/bin/sh\n' > "$CASE/pkg/$c-$VER/bin/$launcher"
        chmod +x "$CASE/pkg/$c-$VER/bin/$launcher"
        tar -czf "$F/$a" -C "$CASE/pkg" "$c-$VER"
    done
    for a in "${JARS[@]}" jbct.jar; do echo "content of $a" > "$F/$a"; done
    sums "$F" "" "${ARCHIVES[@]}" "${JARS[@]}" jbct.jar
}

snapshot() {
    (cd "$1" && find . | LC_ALL=C sort && find . -type f -exec cat {} + )
}

run() {  # <bin> <script> [args...]
    local bin="$1"
    shift
    RC=0
    OUT="$(env -i HOME="$H" PATH="$bin" SHELL=/bin/sh VERSION="$VER" FIXTURES="$F" STUB_PARTIAL="${PARTIAL:-}" TMPDIR="$CASE" \
        "$bin/sh" "$@" 2>&1)" || RC=$?
}

ok() { PASS=$((PASS + 1)); echo "PASS: $1"; }
bad() { FAIL=$((FAIL + 1)); echo "FAIL: $1"; printf '%s\n' "$OUT" | sed 's/^/    /'; }

# refused <name> <install dir> <message> <bin> <script> [args...]
refused() {
    local name="$1" dir="$2" message="$3" before after
    shift 3
    before="$(snapshot "$dir")"
    run "$@"
    after="$(snapshot "$dir")"
    if [ "$RC" = 0 ]; then bad "$name: exit 0"
    elif [ "$before" != "$after" ]; then bad "$name: install directory changed (rc=$RC)"
    elif ! printf '%s\n' "$OUT" | grep -qF -- "$message"; then bad "$name: rc=$RC but no '$message'"
    else ok "$name"; fi
}

installed() {  # <name> <file that must exist afterwards> <expected content or ''> <bin> <script> [args...]
    local name="$1" file="$2" content="$3"
    shift 3
    run "$@"
    if [ "$RC" != 0 ]; then bad "$name: rc=$RC"
    elif [ ! -e "$file" ]; then bad "$name: $file missing"
    elif [ -n "$content" ] && [ "$(cat "$file")" != "$content" ]; then bad "$name: $file has the wrong content"
    else ok "$name"; fi
}

# failed <name> <success message> <expected output> <bin> <script> [args...]: a failed step, seen in the output, gives a
# non-zero exit and no success report.
failed() {
    local name="$1" success="$2" message="$3"
    shift 3
    run "$@"
    if [ "$RC" = 0 ]; then bad "$name: exit 0"
    elif printf '%s\n' "$OUT" | grep -qF -- "$success"; then bad "$name: rc=$RC but reports success"
    elif ! printf '%s\n' "$OUT" | grep -qF -- "$message"; then bad "$name: rc=$RC but no '$message'"
    else ok "$name"; fi
}

BIN="$WORK/bin"
make_bin "$BIN" "${SHA[0]}"
# One bin per install step, with that step's tool failing.
for t in tar mkdir ln; do
    make_bin "$WORK/no-$t" "${SHA[0]}"
    printf '#!/bin/sh\necho "injected %s failure" >&2\nexit 1\n' "$t" > "$WORK/no-$t/$t"
done
NOSHA="$WORK/nosha"
make_bin "$NOSHA"

# --- aether, self-contained archives ---
new_case
installed "archive: verified install" "$H/.aether/bin/aether-forge" "" "$BIN" "$AETHER"
new_case; rm "$F/SHA256SUMS"
refused "archive: SHA256SUMS download fails" "$H/.aether" "could not download SHA256SUMS" "$BIN" "$AETHER"
new_case; sums "$F" "" "${ARCHIVES[0]}" "${ARCHIVES[2]}"
refused "archive: no SHA256SUMS line" "$H/.aether" "no entry for ${ARCHIVES[1]}" "$BIN" "$AETHER"
JAR_ONLY_CMD="curl -fsSL https://raw.githubusercontent.com/pragmaticalabs/pragmatica/main/aether/install.sh | sh -s -- --jar-only"
new_case; sums "$F" "" "${JARS[@]}"
refused "archive: no SHA256SUMS line names --jar-only" "$H/.aether" "$JAR_ONLY_CMD" "$BIN" "$AETHER"
new_case; echo tampered >> "$F/${ARCHIVES[2]}"
refused "archive: hash differs" "$H/.aether" "Checksum mismatch for ${ARCHIVES[2]}" "$BIN" "$AETHER"
new_case
refused "archive: no sha tool" "$H/.aether" "neither sha256sum nor shasum" "$NOSHA" "$AETHER"
new_case; PARTIAL="${ARCHIVES[1]}"
refused "archive: download fails leaving a file" "$H/.aether" "Failed to download ${ARCHIVES[1]}" "$BIN" "$AETHER"
PARTIAL=""

for t in tar mkdir ln; do
    new_case
    failed "archive: $t fails" "installed to" "injected $t failure" "$WORK/no-$t" "$AETHER"
done

# --- aether, JARs only ---
new_case
installed "jar: verified install" "$H/.aether/lib/aether.jar" "content of aether.jar" "$BIN" "$AETHER" --jar-only
new_case; sums "$F" "some/module/target/" "${JARS[@]}"
installed "jar: entries listed under build paths (rc4)" "$H/.aether/lib/aether.jar" "content of aether.jar" "$BIN" "$AETHER" --jar-only
new_case; rm "$F/SHA256SUMS"
refused "jar: SHA256SUMS download fails" "$H/.aether" "could not download SHA256SUMS" "$BIN" "$AETHER" --jar-only
new_case; cp "$F/aether.jar" "$F/x-aether.jar"; sums "$F" "" x-aether.jar aether-node.jar aether-forge.jar
refused "jar: no SHA256SUMS line" "$H/.aether" "no entry for aether.jar" "$BIN" "$AETHER" --jar-only
new_case; echo tampered >> "$F/aether-forge.jar"
refused "jar: hash differs" "$H/.aether" "Checksum mismatch for aether-forge.jar" "$BIN" "$AETHER" --jar-only
new_case
refused "jar: no sha tool" "$H/.aether" "neither sha256sum nor shasum" "$NOSHA" "$AETHER" --jar-only
new_case; PARTIAL=aether-node.jar
refused "jar: download fails leaving a file" "$H/.aether" "Downloading aether-node.jar" "$BIN" "$AETHER" --jar-only
PARTIAL=""

# --- jbct ---
new_case
installed "jbct: verified install" "$H/.jbct/lib/jbct.jar" "content of jbct.jar" "$BIN" "$JBCT"
new_case; rm "$F/SHA256SUMS"
refused "jbct: SHA256SUMS download fails" "$H/.jbct" "could not download SHA256SUMS" "$BIN" "$JBCT"
new_case; cp "$F/jbct.jar" "$F/x-jbct.jar"; sums "$F" "" aether.jar x-jbct.jar
refused "jbct: no SHA256SUMS line" "$H/.jbct" "no entry for jbct.jar" "$BIN" "$JBCT"
new_case; echo tampered >> "$F/jbct.jar"
refused "jbct: hash differs" "$H/.jbct" "Checksum mismatch for jbct.jar" "$BIN" "$JBCT"
new_case
refused "jbct: no sha tool" "$H/.jbct" "neither sha256sum nor shasum" "$NOSHA" "$JBCT"
new_case; PARTIAL=jbct.jar
refused "jbct: download fails leaving a file" "$H/.jbct" "Downloading" "$BIN" "$JBCT"
PARTIAL=""

# --- aether upgrade ---
archive_install() {  # a previous self-contained install, which selects upgrade.sh's archive mode
    mkdir -p "$H/.aether/aether-node-1.0.0/jre"
    echo previous > "$H/.aether/aether-node-1.0.0/jre/release"
}
up=(--version "$VER")

new_case; archive_install
installed "upgrade archive: verified" "$H/.aether/bin/aether-forge" "" "$BIN" "$UPGRADE" "${up[@]}"
new_case; archive_install; rm "$F/SHA256SUMS"
refused "upgrade archive: SHA256SUMS download fails" "$H/.aether" "could not download SHA256SUMS" "$BIN" "$UPGRADE" "${up[@]}"
new_case; archive_install; sums "$F" "" "${ARCHIVES[0]}" "${ARCHIVES[2]}"
refused "upgrade archive: no SHA256SUMS line" "$H/.aether" "no entry for ${ARCHIVES[1]}" "$BIN" "$UPGRADE" "${up[@]}"
new_case; archive_install; sums "$F" "" "${JARS[@]}"
refused "upgrade archive: no SHA256SUMS line names --jar-only" "$H/.aether" "$JAR_ONLY_CMD" "$BIN" "$UPGRADE" "${up[@]}"
new_case; archive_install; echo tampered >> "$F/${ARCHIVES[2]}"
refused "upgrade archive: hash differs" "$H/.aether" "Checksum mismatch for ${ARCHIVES[2]}" "$BIN" "$UPGRADE" "${up[@]}"
new_case; archive_install
refused "upgrade archive: no sha tool" "$H/.aether" "neither sha256sum nor shasum" "$NOSHA" "$UPGRADE" "${up[@]}"
new_case; archive_install; PARTIAL="${ARCHIVES[1]}"
refused "upgrade archive: download fails leaving a file" "$H/.aether" "Failed to download ${ARCHIVES[1]}" "$BIN" "$UPGRADE" "${up[@]}"
PARTIAL=""

new_case
installed "upgrade jar: verified" "$H/.aether/lib/aether.jar" "content of aether.jar" "$BIN" "$UPGRADE" "${up[@]}"
new_case; rm "$F/SHA256SUMS"
refused "upgrade jar: SHA256SUMS download fails" "$H/.aether" "could not download SHA256SUMS" "$BIN" "$UPGRADE" "${up[@]}"
new_case; cp "$F/aether.jar" "$F/x-aether.jar"; sums "$F" "" x-aether.jar aether-node.jar aether-forge.jar
refused "upgrade jar: no SHA256SUMS line" "$H/.aether" "no entry for aether.jar" "$BIN" "$UPGRADE" "${up[@]}"
new_case; echo tampered >> "$F/aether-forge.jar"
refused "upgrade jar: hash differs" "$H/.aether" "Checksum mismatch for aether-forge.jar" "$BIN" "$UPGRADE" "${up[@]}"
new_case
refused "upgrade jar: no sha tool" "$H/.aether" "neither sha256sum nor shasum" "$NOSHA" "$UPGRADE" "${up[@]}"
new_case; PARTIAL=aether-node.jar
refused "upgrade jar: download fails leaving a file" "$H/.aether" "Downloading aether-node.jar" "$BIN" "$UPGRADE" "${up[@]}"
PARTIAL=""
new_case; archive_install
failed "upgrade archive: tar fails" "Upgrade complete" "injected tar failure" "$WORK/no-tar" "$UPGRADE" "${up[@]}"

# A host with shasum and no sha256sum (macOS) still verifies.
if command -v shasum >/dev/null 2>&1; then
    SHASUM="$WORK/shasum"
    make_bin "$SHASUM" shasum
    new_case
    installed "shasum only: verified install" "$H/.jbct/lib/jbct.jar" "content of jbct.jar" "$SHASUM" "$JBCT"
    new_case; echo tampered >> "$F/jbct.jar"
    refused "shasum only: hash differs" "$H/.jbct" "Checksum mismatch for jbct.jar" "$SHASUM" "$JBCT"
    new_case
    installed "shasum only: verified upgrade" "$H/.aether/lib/aether.jar" "content of aether.jar" "$SHASUM" "$UPGRADE" "${up[@]}"
    new_case; echo tampered >> "$F/aether.jar"
    refused "shasum only: upgrade hash differs" "$H/.aether" "Checksum mismatch for aether.jar" "$SHASUM" "$UPGRADE" "${up[@]}"
fi

# --- unified installer: each sub-installer is downloaded, then run ---
unified_case() {
    new_case
    printf 'echo "jbct $*" >> "$HOME/ran"\n' > "$F/jbct-install.sh"
    printf 'echo "aether $*" >> "$HOME/ran"\n' > "$F/aether-install.sh"
}
done_msg="All tools installed successfully"

unified_case
installed "unified: both installers run" "$H/ran" "$(printf 'jbct \naether ')" "$BIN" "$UNIFIED"
unified_case
installed "unified: versions are passed on" "$H/ran" "$(printf 'jbct --version 1.2.3\naether --version 4.5.6')" \
    "$BIN" "$UNIFIED" --jbct-version 1.2.3 --aether-version 4.5.6
for tool in jbct aether; do
    unified_case; rm "$F/$tool-install.sh"
    failed "unified: $tool installer download fails" "$done_msg" "could not download" "$BIN" "$UNIFIED"
    unified_case; PARTIAL="$tool-install.sh"
    failed "unified: $tool installer download fails partway" "$done_msg" "could not download" "$BIN" "$UNIFIED"
    PARTIAL=""
    unified_case; echo 'exit 3' > "$F/$tool-install.sh"
    failed "unified: $tool installer fails" "$done_msg" "Installing" "$BIN" "$UNIFIED"
done

echo "install-checksums: $PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
