#!/bin/sh
# Install Aether from pre-built distribution archives.
#
# Self-contained archives (recommended, no JDK required):
#   curl -fsSL https://raw.githubusercontent.com/pragmaticalabs/pragmatica/main/aether/install.sh | sh
#
# Fallback: if platform-specific archives are not available, downloads JARs
# and creates wrapper scripts that require a local JDK 25+ installation.
#
# Options:
#   --version VERSION    Install specific version (default: latest)
#   --jar-only           Force JAR-only install (skip archive detection)
#
# Environment:
#   AETHER_HOME          Install directory (default: ~/.aether)
#   VERSION              Version to install (alternative to --version flag)

set -e

REPO="pragmaticalabs/pragmatica"
INSTALL_DIR="${AETHER_HOME:-$HOME/.aether}"
JAR_ONLY=0
TEMP_DIR=""
trap 'rm -rf "$TEMP_DIR"' EXIT

main() {
    require_sha_tool
    detect_platform
    get_latest_version
    # Only the availability probe belongs in the condition: errexit is off for everything run inside one, and a failed
    # install step must end the run.
    if [ "$JAR_ONLY" = "0" ] && archives_available; then
        archive_install
        setup_path
        install_completions
        print_success
    else
        check_java
        jar_install
        setup_path
        install_completions
        print_success
    fi
}

detect_platform() {
    OS="$(uname -s)"
    ARCH="$(uname -m)"

    case "$OS" in
        Linux*)  PLATFORM_OS="linux" ;;
        Darwin*) PLATFORM_OS="darwin" ;;
        MINGW*|MSYS*|CYGWIN*)
            echo "Windows detected. Aether requires WSL2 for Windows."
            echo "Install WSL2: https://learn.microsoft.com/en-us/windows/wsl/install"
            exit 1
            ;;
        *)       echo "Unsupported OS: $OS"; exit 1 ;;
    esac

    case "$ARCH" in
        x86_64|amd64)  PLATFORM_ARCH="amd64" ;;
        aarch64|arm64) PLATFORM_ARCH="arm64" ;;
        *)             echo "Unsupported architecture: $ARCH"; exit 1 ;;
    esac

    PLATFORM="${PLATFORM_OS}-${PLATFORM_ARCH}"
}

check_java() {
    if ! command -v java >/dev/null 2>&1; then
        echo "Error: Java is not installed and no platform archive available."
        echo "Either install JDK 25+ or use a platform-specific distribution archive."
        exit 1
    fi
}

# Resolve the version tag to install for an unpinned ("latest") request.
# Reads newline-separated tag names (without a leading "v") from stdin and
# prints the tag ranked highest by: major.minor.patch (numeric), then
# maturity class GA > rc-N > beta > alpha (numeric-aware N, so rc10 > rc9).
# Tags matching *-candidate are always excluded — the candidate tag is a
# moving pre-release marker, never an installable release. Tags that don't
# parse as MAJOR.MINOR.PATCH[-suffix] are skipped. Prints nothing if no tag
# qualifies.
resolve_latest_tag() {
    while IFS= read -r tag; do
        [ -n "$tag" ] || continue
        case "$tag" in
            *-candidate) continue ;;
        esac

        core="${tag%%-*}"
        case "$tag" in
            *-*) suffix="${tag#*-}" ;;
            *)   suffix="" ;;
        esac

        major=$(echo "$core" | cut -d. -f1)
        minor=$(echo "$core" | cut -d. -f2)
        patch=$(echo "$core" | cut -d. -f3)
        case "$major" in ''|*[!0-9]*) continue ;; esac
        case "$minor" in ''|*[!0-9]*) continue ;; esac
        case "$patch" in ''|*[!0-9]*) continue ;; esac

        case "$suffix" in
            "")     class=4; num=0 ;;
            rc*)    class=3; num="${suffix#rc}" ;;
            beta*)  class=2; num="${suffix#beta}" ;;
            alpha*) class=1; num="${suffix#alpha}" ;;
            *)      class=0; num=0 ;;
        esac
        case "$num" in ''|*[!0-9]*) num=0 ;; esac

        printf '%05d.%05d.%05d.%d.%05d\t%s\n' "$major" "$minor" "$patch" "$class" "$num" "$tag"
    done | LC_ALL=C sort -r | head -1 | cut -f2
}

# Confirm a specific version exists as a published release (not just any
# tag), so an explicitly requested version fails loudly up front instead of
# falling through to a download 404 buried inside the install steps.
verify_version_exists() {
    version="$1"
    code=$(curl -s -o /dev/null -w '%{http_code}' "https://api.github.com/repos/$REPO/releases/tags/v$version")
    [ "$code" = "200" ]
}

get_latest_version() {
    if [ -n "${VERSION:-}" ]; then
        echo "Using specified version: $VERSION"
        if ! verify_version_exists "$VERSION"; then
            echo "Error: version 'v$VERSION' not found in $REPO releases."
            echo "  See: https://github.com/$REPO/releases"
            exit 1
        fi
        return
    fi
    echo "Fetching latest version..."
    VERSION=$(curl -fsSL "https://api.github.com/repos/$REPO/releases" \
        | grep '"tag_name"' \
        | sed -E 's/.*"v?([^"]+)".*/\1/' \
        | resolve_latest_tag)
    if [ -z "$VERSION" ]; then
        echo "Error: could not determine latest version (no non-candidate releases found)"
        exit 1
    fi
    echo "Latest version: $VERSION"
}

# Remove all launcher scripts, libs, and versioned archive directories from
# any prior install generation. jar_install always (re)writes every launcher
# it manages, so this guarantees no stale binstub from an earlier archive-
# mode or jar-mode install can survive into the new one.
clean_install_dir() {
    rm -f "$INSTALL_DIR/bin/aether" "$INSTALL_DIR/bin/aether-node" "$INSTALL_DIR/bin/aether-forge"
    rm -rf "$INSTALL_DIR/lib"
    rm -rf "$INSTALL_DIR"/aether-node-* "$INSTALL_DIR"/aether-cli-* "$INSTALL_DIR"/aether-forge-*
}

# --- Checksum verification (#3939): nothing is installed unless SHA256SUMS lists it and the hash matches ---

require_sha_tool() {
    if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
        echo "Error: neither sha256sum nor shasum found; downloads cannot be verified."
        exit 1
    fi
}

# Downloads SHA256SUMS of release $1 into $TEMP_DIR.
fetch_checksums() {
    if ! curl -fsSL "$1/SHA256SUMS" -o "$TEMP_DIR/SHA256SUMS"; then
        echo "Error: could not download SHA256SUMS for $VERSION; refusing to install unverified files."
        exit 1
    fi
}

# Verifies $TEMP_DIR/$1 against its SHA256SUMS line. Older releases list build paths, so only the last path segment of
# the listed name is compared.
verify_checksum() {
    expected=$(awk -v name="$1" '{ n = $2; sub(/^\*/, "", n); sub(/.*\//, "", n); if (n == name) print $1 }' "$TEMP_DIR/SHA256SUMS")
    if [ -z "$expected" ]; then
        echo "Error: SHA256SUMS has no entry for $1"
        case "$1" in
            *.tar.gz)
                echo "  To install the JARs instead (requires JDK 25+), run:"
                echo "    curl -fsSL https://raw.githubusercontent.com/$REPO/main/aether/install.sh | sh -s -- --jar-only"
                ;;
        esac
        exit 1
    fi
    if command -v sha256sum >/dev/null 2>&1; then
        actual=$(sha256sum "$TEMP_DIR/$1" | awk '{print $1}')
    else
        actual=$(shasum -a 256 "$TEMP_DIR/$1" | awk '{print $1}')
    fi
    if [ "$expected" != "$actual" ]; then
        echo "Error: Checksum mismatch for $1"
        echo "  Expected: $expected"
        echo "  Actual:   $actual"
        exit 1
    fi
}

# --- Self-contained archive install (includes bundled JRE) ---

archives_available() {
    BASE_URL="https://github.com/$REPO/releases/download/v$VERSION"

    # Check if platform archives exist for this release
    echo "Checking for self-contained archives ($PLATFORM)..."

    NODE_ARCHIVE="aether-node-${VERSION}-${PLATFORM}.tar.gz"
    CLI_ARCHIVE="aether-cli-${VERSION}-${PLATFORM}.tar.gz"
    FORGE_ARCHIVE="aether-forge-${VERSION}-${PLATFORM}.tar.gz"

    # Test if the node archive exists (HEAD request)
    if ! curl -fsSL --head "$BASE_URL/$NODE_ARCHIVE" >/dev/null 2>&1; then
        echo "  Platform archives not available. Falling back to JAR install."
        return 1
    fi
}

archive_install() {
    echo "  Found platform archives. Downloading..."
    TEMP_DIR=$(mktemp -d) || exit 1
    fetch_checksums "$BASE_URL"

    for archive in "$NODE_ARCHIVE" "$CLI_ARCHIVE" "$FORGE_ARCHIVE"; do
        echo "  Downloading $archive..."
        if ! curl -fsSL "$BASE_URL/$archive" -o "$TEMP_DIR/$archive"; then
            echo "Error: Failed to download $archive"
            exit 1
        fi
        verify_checksum "$archive"
    done
    echo "  Checksums verified."

    echo "  Extracting..."
    rm -rf "$INSTALL_DIR"
    mkdir -p "$INSTALL_DIR/bin"

    # Extract each archive and symlink launchers into a unified bin/
    for archive in "$NODE_ARCHIVE" "$CLI_ARCHIVE" "$FORGE_ARCHIVE"; do
        tar -xzf "$TEMP_DIR/$archive" -C "$INSTALL_DIR"
    done

    # Create unified bin/ with symlinks
    NODE_DIR="$INSTALL_DIR/aether-node-${VERSION}"
    CLI_DIR="$INSTALL_DIR/aether-cli-${VERSION}"
    FORGE_DIR="$INSTALL_DIR/aether-forge-${VERSION}"

    [ -x "$NODE_DIR/bin/aether-node" ]  && ln -sf "$NODE_DIR/bin/aether-node" "$INSTALL_DIR/bin/aether-node"
    [ -x "$CLI_DIR/bin/aether" ]        && ln -sf "$CLI_DIR/bin/aether" "$INSTALL_DIR/bin/aether"
    [ -x "$FORGE_DIR/bin/aether-forge" ] && ln -sf "$FORGE_DIR/bin/aether-forge" "$INSTALL_DIR/bin/aether-forge"

    for bin in aether aether-node aether-forge; do
        [ -e "$INSTALL_DIR/bin/$bin" ] || echo "  Warning: $bin archive not available for $VERSION; launcher not installed."
    done

    INSTALL_MODE="archive"
    rm -rf "$TEMP_DIR"
}

# --- JAR-only install (requires local JDK) ---

jar_install() {
    BASE_URL="https://github.com/$REPO/releases/download/v$VERSION"

    echo "Downloading Aether $VERSION (JAR-only, requires JDK)..."
    TEMP_DIR=$(mktemp -d)
    fetch_checksums "$BASE_URL"

    for jar in aether.jar aether-node.jar aether-forge.jar; do
        echo "  Downloading $jar..."
        curl -fsSL "$BASE_URL/$jar" -o "$TEMP_DIR/$jar"
        verify_checksum "$jar"
    done
    echo "  Checksums verified."

    clean_install_dir
    mkdir -p "$INSTALL_DIR/lib" "$INSTALL_DIR/bin"
    for jar in aether.jar aether-node.jar aether-forge.jar; do
        mv "$TEMP_DIR/$jar" "$INSTALL_DIR/lib/$jar"
    done

    # Create wrapper scripts
    write_jar_wrappers

    INSTALL_MODE="jar"
}

# Create wrapper scripts for jar-mode launchers. Each wrapper validates its
# target jar exists before exec, so a partial or stale install fails with an
# actionable message instead of a bare "Unable to access jarfile". Called
# unconditionally on every jar-mode install/upgrade so a stale bin/ entry
# from a prior generation (symlink, archive-mode launcher, hand edit) never
# survives.
write_jar_wrappers() {
    # rm -f first: bin/aether* may currently be a symlink left by a prior
    # archive-mode install (possibly dangling). "cat >" writes THROUGH a
    # symlink instead of replacing it, which would either fail outright or
    # silently clobber whatever the symlink still points at. Removing the
    # entry guarantees each wrapper below is always a fresh regular file.
    rm -f "$INSTALL_DIR/bin/aether" "$INSTALL_DIR/bin/aether-node" "$INSTALL_DIR/bin/aether-forge"

    cat > "$INSTALL_DIR/bin/aether" << WRAPPER
#!/bin/sh
if [ ! -f "$INSTALL_DIR/lib/aether.jar" ]; then
    echo "Error: $INSTALL_DIR/lib/aether.jar not found." >&2
    echo "The installation is incomplete or corrupted. Run install.sh again." >&2
    exit 1
fi
exec java -XX:+UseCompactObjectHeaders -jar "$INSTALL_DIR/lib/aether.jar" "\$@"
WRAPPER

    cat > "$INSTALL_DIR/bin/aether-node" << WRAPPER
#!/bin/sh
if [ ! -f "$INSTALL_DIR/lib/aether-node.jar" ]; then
    echo "Error: $INSTALL_DIR/lib/aether-node.jar not found." >&2
    echo "The installation is incomplete or corrupted. Run install.sh again." >&2
    exit 1
fi
exec java -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders -XX:+UseZGC \${AETHER_JAVA_OPTS:-} -jar "$INSTALL_DIR/lib/aether-node.jar" "\$@"
WRAPPER

    cat > "$INSTALL_DIR/bin/aether-forge" << WRAPPER
#!/bin/sh
if [ ! -f "$INSTALL_DIR/lib/aether-forge.jar" ]; then
    echo "Error: $INSTALL_DIR/lib/aether-forge.jar not found." >&2
    echo "The installation is incomplete or corrupted. Run install.sh again." >&2
    exit 1
fi
exec java -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders -XX:+UseZGC \${AETHER_JAVA_OPTS:-} -jar "$INSTALL_DIR/lib/aether-forge.jar" "\$@"
WRAPPER

    chmod +x "$INSTALL_DIR/bin/aether" "$INSTALL_DIR/bin/aether-node" "$INSTALL_DIR/bin/aether-forge"
}

install_completions() {
    mkdir -p "$INSTALL_DIR/completions"

    # Bash completions
    if [ -n "${BASH_VERSION:-}" ] || [ "${SHELL:-}" = "/bin/bash" ] || [ -f "$HOME/.bashrc" ]; then
        "$INSTALL_DIR/bin/aether" generate-completion > "$INSTALL_DIR/completions/aether.bash" 2>/dev/null || true
        if [ -f "$INSTALL_DIR/completions/aether.bash" ]; then
            COMPLETION_LINE="source \"$INSTALL_DIR/completions/aether.bash\""
            for rc in "$HOME/.bashrc" "$HOME/.bash_profile"; do
                if [ -f "$rc" ] && ! grep -q "aether.bash" "$rc" 2>/dev/null; then
                    echo "" >> "$rc"
                    echo "# Aether shell completions" >> "$rc"
                    echo "$COMPLETION_LINE" >> "$rc"
                    break
                fi
            done
        fi
    fi

    # Zsh completions
    if [ -n "${ZSH_VERSION:-}" ] || [ "${SHELL:-}" = "/bin/zsh" ] || [ -f "$HOME/.zshrc" ]; then
        "$INSTALL_DIR/bin/aether" generate-completion > "$INSTALL_DIR/completions/_aether" 2>/dev/null || true
        if [ -f "$INSTALL_DIR/completions/_aether" ] && [ -f "$HOME/.zshrc" ]; then
            FPATH_LINE="fpath=($INSTALL_DIR/completions \$fpath)"
            if ! grep -q "aether/completions" "$HOME/.zshrc" 2>/dev/null; then
                echo "" >> "$HOME/.zshrc"
                echo "# Aether shell completions" >> "$HOME/.zshrc"
                echo "$FPATH_LINE" >> "$HOME/.zshrc"
                echo "autoload -Uz compinit && compinit" >> "$HOME/.zshrc"
            fi
        fi
    fi

    # Fish completions
    if [ "${SHELL:-}" = "/usr/bin/fish" ] || [ -d "$HOME/.config/fish" ]; then
        mkdir -p "$HOME/.config/fish/completions"
        "$INSTALL_DIR/bin/aether" generate-completion > "$HOME/.config/fish/completions/aether.fish" 2>/dev/null || true
    fi
}

setup_path() {
    BIN_DIR="$INSTALL_DIR/bin"

    # Detect shell config file
    if [ -n "${ZSH_VERSION:-}" ] || [ -f "$HOME/.zshrc" ]; then
        SHELL_RC="$HOME/.zshrc"
    elif [ -f "$HOME/.bashrc" ]; then
        SHELL_RC="$HOME/.bashrc"
    elif [ -f "$HOME/.bash_profile" ]; then
        SHELL_RC="$HOME/.bash_profile"
    else
        SHELL_RC=""
    fi

    # Check if already in PATH
    case ":$PATH:" in
        *":$BIN_DIR:"*) PATH_CONFIGURED=1 ;;
        *) PATH_CONFIGURED=0 ;;
    esac

    if [ "$PATH_CONFIGURED" = "0" ] && [ -n "$SHELL_RC" ]; then
        # Match on the export line's own content (fixed string, not the "#
        # Aether" comment) so the guard keeps working even if the comment
        # text changes, and isn't defeated by a case mismatch against it.
        if ! grep -qF '.aether/bin' "$SHELL_RC" 2>/dev/null; then
            echo "" >> "$SHELL_RC"
            echo "# Aether" >> "$SHELL_RC"
            echo "export PATH=\"\$HOME/.aether/bin:\$PATH\"" >> "$SHELL_RC"
            ADDED_TO_RC=1
        fi
    fi
}

print_success() {
    echo ""
    echo "Aether $VERSION installed to $INSTALL_DIR"

    if [ "${INSTALL_MODE:-jar}" = "archive" ]; then
        echo "  (self-contained — no JDK required)"
    else
        echo "  (JAR-only — requires JDK 25+)"
    fi

    echo ""
    echo "Installed tools:"
    echo "  aether        - Cluster management CLI"
    echo "  aether-node   - Run a cluster node"
    echo "  aether-forge  - Cluster simulator with load and chaos API"
    echo ""

    if [ "$PATH_CONFIGURED" = "0" ]; then
        if [ "${ADDED_TO_RC:-0}" = "1" ]; then
            echo "PATH updated in $SHELL_RC"
            echo "Run: source $SHELL_RC"
        else
            echo "Add to your PATH:"
            echo "  export PATH=\"\$HOME/.aether/bin:\$PATH\""
        fi
        echo ""
    fi

    echo "Quick start:"
    echo "  aether --help       # CLI help"
    echo "  aether-forge        # Start simulator at http://localhost:8888"
}

# Parse arguments
while [ $# -gt 0 ]; do
    case "$1" in
        --version)
            VERSION="$2"
            shift 2
            ;;
        --version=*)
            VERSION="${1#*=}"
            shift
            ;;
        --jar-only)
            JAR_ONLY=1
            shift
            ;;
        --help|-h)
            echo "Usage: install.sh [--version VERSION] [--jar-only]"
            echo ""
            echo "Options:"
            echo "  --version VERSION  Install specific version (default: latest)"
            echo "  --jar-only         Skip archive detection, download JARs only (requires JDK)"
            echo ""
            echo "Environment:"
            echo "  AETHER_HOME        Install directory (default: ~/.aether)"
            echo "  VERSION            Version to install (alternative to --version flag)"
            exit 0
            ;;
        *)
            echo "Unknown option: $1"
            exit 1
            ;;
    esac
done

main
