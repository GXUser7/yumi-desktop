#!/usr/bin/env bash
#
# The unix twin of tools/build.ps1: tests, the tunnel service, the application, the packages,
# and portable archives — plus the same four-file version gate, because a release whose pieces
# disagree about its version is worse than no release.
#
# Linux builds .deb, .rpm, and -portable.tar.gz; macOS builds .dmg, .pkg, and -portable.zip.
# Host architecture is detected via uname -m (linux: amd64/arm64; macOS: arm64/x64).
# Windows is build.ps1's business.
#
# Every push builds this way, tests included; a tag publishes what this produced.

set -euo pipefail
cd "$(dirname "$0")/.."

SKIP_TESTS=0
BUILD_PACKAGES=1
BUILD_PORTABLE=1
MODE=""
GRADLE_EXTRA=()

while [ "$#" -gt 0 ]; do
    case "$1" in
        --skip-tests)
            SKIP_TESTS=1
            ;;
        --portable-only)
            if [ -n "$MODE" ] && [ "$MODE" != "portable" ]; then
                echo "Cannot combine --portable-only and --packages-only" >&2
                exit 1
            fi
            MODE="portable"
            BUILD_PACKAGES=0
            BUILD_PORTABLE=1
            ;;
        --packages-only)
            if [ -n "$MODE" ] && [ "$MODE" != "packages" ]; then
                echo "Cannot combine --portable-only and --packages-only" >&2
                exit 1
            fi
            MODE="packages"
            BUILD_PACKAGES=1
            BUILD_PORTABLE=0
            ;;
        --offline)
            GRADLE_EXTRA+=(--offline)
            ;;
        -h|--help)
            echo "Usage: $0 [--skip-tests] [--portable-only | --packages-only] [--offline]"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            exit 1
            ;;
    esac
    shift
done

: "${JAVA_HOME:?JAVA_HOME must point at a JDK 21}"
[ -x "$JAVA_HOME/bin/java" ] || { echo "JAVA_HOME does not contain bin/java: $JAVA_HOME" >&2; exit 1; }
export GOTOOLCHAIN=local
GO=${GO:-go}
GRADLE=${GRADLE:-./gradlew}
OS=$(uname -s)
UNAME_ARCH=$(uname -m)

case "$OS" in
    Linux)
        case "$UNAME_ARCH" in
            x86_64|amd64)
                DIST_ARCH=amd64
                DEB_ARCH=amd64
                RPM_ARCH=x86_64
                ;;
            aarch64|arm64)
                DIST_ARCH=arm64
                DEB_ARCH=arm64
                RPM_ARCH=aarch64
                ;;
            *)
                echo "Unsupported Linux architecture: $UNAME_ARCH" >&2
                exit 1
                ;;
        esac
        ;;
    Darwin)
        case "$UNAME_ARCH" in
            arm64|aarch64)
                DIST_ARCH=arm64
                ;;
            x86_64|amd64)
                DIST_ARCH=x64
                ;;
            *)
                echo "Unsupported macOS architecture: $UNAME_ARCH" >&2
                exit 1
                ;;
        esac
        ;;
    *)
        echo "Unsupported OS for build-unix.sh: $OS" >&2
        exit 1
        ;;
esac

# ── Version gate ─────────────────────────────────────────────────────────────────────────────
VERSION=$(sed -n 's/.*version = "\(.*\)".*/\1/p' build.gradle.kts | head -1)
[ -n "$VERSION" ] || { echo "version not found in build.gradle.kts"; exit 1; }
grep -q "releaseVersion = \"$VERSION\"" desktop/build.gradle.kts || { echo "desktop/build.gradle.kts disagrees with $VERSION"; exit 1; }
grep -q "#define AppVersion \"$VERSION\"" installer/Yumi.iss || { echo "installer/Yumi.iss disagrees with $VERSION"; exit 1; }
grep -q "AppVersion = \"$VERSION\"" desktop/src/main/kotlin/com/yumi/desktop/BuildInfo.kt || { echo "BuildInfo.kt disagrees with $VERSION"; exit 1; }
echo "Version gate: $VERSION ($OS/$DIST_ARCH)"

# ── Tests ────────────────────────────────────────────────────────────────────────────────────
if [ "$SKIP_TESTS" -eq 0 ]; then
    echo "== JVM tests"
    if [ "$OS" = "Linux" ]; then
        # TrayTest builds real AWT windows and a headless runner has none until Xvfb lends one;
        # everything else renders offscreen and runs the same either way.
        xvfb-run -a "$GRADLE" :logic:test :platform:test :desktop:test --rerun-tasks --console=plain ${GRADLE_EXTRA[@]+"${GRADLE_EXTRA[@]}"}
    else
        "$GRADLE" :logic:test :platform:test :desktop:test --rerun-tasks --console=plain ${GRADLE_EXTRA[@]+"${GRADLE_EXTRA[@]}"}
    fi
fi

echo "== Service tests and build"
mkdir -p runtime/licenses dist
if [ "$SKIP_TESTS" -eq 0 ]; then
    # The pinned-core test reads the request matrix :logic:test just wrote.
    "$GO" -C service test ./... -count=1
fi
"$GO" -C service build -trimpath -ldflags '-s -w' -o ../runtime/yumi-service .
chmod 755 runtime/yumi-service

# ── Icons ────────────────────────────────────────────────────────────────────────────────────
echo "== Icons"
if [ "$OS" = "Darwin" ]; then
    # The iconset is committed; the .icns is macOS' own conversion of it and is not portable.
    [ -f desktop/icon/yumi.icns ] || iconutil -c icns desktop/icon/yumi.iconset -o desktop/icon/yumi.icns
    ls -l desktop/icon/yumi.icns
fi

# ── Licenses ─────────────────────────────────────────────────────────────────────────────────
echo "== Licenses"
if command -v pwsh >/dev/null 2>&1; then
    pwsh -NoProfile -File tools/collect-licenses.ps1 -GoExe "$(command -v "$GO")"
else
    # Pure shell fallback for local Unix machines without PowerShell Core.
    if [ -d runtime/licenses ]; then
        chmod -R u+w runtime/licenses 2>/dev/null || true
        rm -rf runtime/licenses
    fi
    mkdir -p runtime/licenses
    : > runtime/licenses/Go-dependencies.txt
    while IFS='|' read -r mod_path mod_ver mod_dir; do
        [ -n "$mod_dir" ] && [ -d "$mod_dir" ] || continue
        printf '%s %s\n' "$mod_path" "$mod_ver" >> runtime/licenses/Go-dependencies.txt
        safe_name=$(printf '%s' "$mod_path" | sed 's/[^A-Za-z0-9.-]/_/g')
        for lic in "$mod_dir"/LICENSE* "$mod_dir"/COPYING* "$mod_dir"/NOTICE*; do
            [ -f "$lic" ] || continue
            cp "$lic" "runtime/licenses/${safe_name}-$(basename "$lic")"
        done
    done < <("$GO" -C service list -m -f '{{.Path}}|{{.Version}}|{{.Dir}}' all)
    cp THIRD_PARTY.md runtime/licenses/
    for lic in licenses/*; do
        [ -f "$lic" ] || continue
        cp "$lic" runtime/licenses/
    done
    chmod -R u+w runtime/licenses 2>/dev/null || true
fi

# ── Packages & App Image ─────────────────────────────────────────────────────────────────────
echo "== Packages"
rm -rf desktop/build/compose/binaries/main
GRADLE_TASKS=()
if [ "$BUILD_PACKAGES" -eq 1 ]; then
    GRADLE_TASKS+=(:desktop:packageDistributionForCurrentOS)
fi
if [ "$BUILD_PORTABLE" -eq 1 ]; then
    GRADLE_TASKS+=(:desktop:createDistributable)
fi
# jpackage writes its complaint to a log on this machine; show it before dying.
"$GRADLE" "${GRADLE_TASKS[@]}" --console=plain ${GRADLE_EXTRA[@]+"${GRADLE_EXTRA[@]}"} || {
    cat desktop/build/compose/logs/*/jpackage*err.txt 2>/dev/null || true
    exit 1
}

# ── Dist ─────────────────────────────────────────────────────────────────────────────────────
echo "== Dist"
mkdir -p dist
BINARIES=desktop/build/compose/binaries/main

if [ "$BUILD_PACKAGES" -eq 1 ]; then
    if [ "$OS" = "Linux" ]; then
        cp "$BINARIES/deb/yumi_${VERSION}_${DEB_ARCH}.deb"     "dist/Yumi-Desktop-$VERSION-linux-$DIST_ARCH.deb"
        cp "$BINARIES/rpm/yumi-$VERSION-1.${RPM_ARCH}.rpm"     "dist/Yumi-Desktop-$VERSION-linux-$DIST_ARCH.rpm"
    else
        PKG_APP="$BINARIES/app/Yumi.app"
        if [ -d "$PKG_APP" ]; then
            PKG_SVC="$PKG_APP/Contents/app/resources/service/yumi-service"
            [ -x "$PKG_SVC" ] || {
                echo "Expected executable yumi-service missing at $PKG_SVC" >&2
                exit 1
            }
            codesign --verify --deep --strict "$PKG_APP"
        fi
        cp "$BINARIES/dmg/Yumi-$VERSION.dmg"                   "dist/Yumi-Desktop-$VERSION-macos-$DIST_ARCH.dmg"
        cp "$BINARIES/pkg/Yumi-$VERSION.pkg"                   "dist/Yumi-Desktop-$VERSION-macos-$DIST_ARCH.pkg"
    fi
fi

if [ "$BUILD_PORTABLE" -eq 1 ]; then
    echo "== Portable archive"
    PORTABLE_STAGE_ROOT=desktop/build/portable
    rm -rf "$PORTABLE_STAGE_ROOT"
    mkdir -p "$PORTABLE_STAGE_ROOT"

    MARKER_TEXT="Yumi Desktop Portable Mode marker.
Keep this file next to Yumi to store settings, subscriptions, and runtime data in ./data."

    if [ "$OS" = "Linux" ]; then
        PORTABLE_NAME="Yumi-Desktop-$VERSION-linux-$DIST_ARCH-portable"
        PORTABLE_DIR="$PORTABLE_STAGE_ROOT/$PORTABLE_NAME"
        PORTABLE_ARCHIVE="$PORTABLE_NAME.tar.gz"
        APP_IMAGE="$BINARIES/app/Yumi"

        [ -d "$APP_IMAGE" ] && [ -f "$APP_IMAGE/bin/Yumi" ] || {
            echo "Expected Linux app image missing at $APP_IMAGE" >&2
            exit 1
        }

        cp -a "$APP_IMAGE" "$PORTABLE_DIR"
        chmod 755 "$PORTABLE_DIR/bin/Yumi"

        SVC_BIN="$PORTABLE_DIR/lib/app/resources/service/yumi-service"
        [ -f "$SVC_BIN" ] || {
            echo "Expected bundled service binary missing: $SVC_BIN" >&2
            exit 1
        }
        chmod 755 "$SVC_BIN"

        if [ ! -f "$PORTABLE_DIR/lib/Yumi.png" ] && [ -f desktop/icon/yumi-256.png ]; then
            cp desktop/icon/yumi-256.png "$PORTABLE_DIR/lib/Yumi.png"
        fi

        cat > "$PORTABLE_DIR/yumi" <<'EOF'
#!/bin/sh
set -eu

SELF=$0
case "$SELF" in
    */*) ;;
    *)
        if FOUND=$(command -v "$SELF" 2>/dev/null); then
            SELF=$FOUND
        fi
        ;;
esac
case "$SELF" in
    /*) ;;
    *) SELF="./$SELF" ;;
esac

HOPS=0
while [ -L "$SELF" ] && [ "$HOPS" -lt 40 ]; do
    DIR=$(CDPATH= cd -P -- "$(dirname -- "$SELF")" && pwd)
    TARGET=$(readlink "$SELF" 2>/dev/null || ls -ld "$SELF" | sed -n 's/.* -> //p')
    [ -n "$TARGET" ] || break
    case "$TARGET" in
        /*) SELF=$TARGET ;;
        *)  SELF="$DIR/$TARGET" ;;
    esac
    HOPS=$((HOPS + 1))
done

ROOT=$(CDPATH= cd -P -- "$(dirname -- "$SELF")" && pwd)
YUMI_PORTABLE=1
YUMI_PORTABLE_DIR="$ROOT"
export YUMI_PORTABLE YUMI_PORTABLE_DIR
exec "$ROOT/bin/Yumi" "$@"
EOF
        chmod 755 "$PORTABLE_DIR/yumi"

        printf '%s\n' "$MARKER_TEXT" > "$PORTABLE_DIR/yumi.portable"
        cp -a runtime/licenses "$PORTABLE_DIR/licenses"
        cp LICENSE "$PORTABLE_DIR/LICENSE"
        cp README.md "$PORTABLE_DIR/README.md"

        rm -f "dist/$PORTABLE_ARCHIVE" "dist/$PORTABLE_ARCHIVE.sha256"
        tar -C "$PORTABLE_STAGE_ROOT" -czf "dist/$PORTABLE_ARCHIVE" "$PORTABLE_NAME"
    else
        PORTABLE_NAME="Yumi-Desktop-$VERSION-macos-$DIST_ARCH-portable"
        PORTABLE_DIR="$PORTABLE_STAGE_ROOT/$PORTABLE_NAME"
        PORTABLE_ARCHIVE="$PORTABLE_NAME.zip"
        APP_BUNDLE="$BINARIES/app/Yumi.app"

        [ -d "$APP_BUNDLE" ] && [ -f "$APP_BUNDLE/Contents/MacOS/Yumi" ] || {
            echo "Expected macOS app bundle missing at $APP_BUNDLE" >&2
            exit 1
        }

        mkdir -p "$PORTABLE_DIR"
        cp -Rp "$APP_BUNDLE" "$PORTABLE_DIR/Yumi.app"
        chmod 755 "$PORTABLE_DIR/Yumi.app/Contents/MacOS/Yumi"

        SVC_COUNT=0
        while IFS= read -r svc; do
            chmod 755 "$svc"
            [ -x "$svc" ] || {
                echo "Failed to mark bundled yumi-service executable: $svc" >&2
                exit 1
            }
            SVC_COUNT=$((SVC_COUNT + 1))
        done < <(find "$PORTABLE_DIR/Yumi.app" -name 'yumi-service' -type f)
        if [ "$SVC_COUNT" -eq 0 ]; then
            echo "Expected bundled yumi-service missing inside $PORTABLE_DIR/Yumi.app" >&2
            exit 1
        fi

        # Keep yumi.portable both beside Yumi.app and inside Contents/Resources so dragging
        # Yumi.app alone still activates portable mode relative to its parent folder.
        mkdir -p "$PORTABLE_DIR/Yumi.app/Contents/Resources"
        printf '%s\n' "$MARKER_TEXT" > "$PORTABLE_DIR/Yumi.app/Contents/Resources/yumi.portable"
        printf '%s\n' "$MARKER_TEXT" > "$PORTABLE_DIR/yumi.portable"

        # Re-sign the bundle ad-hoc after modifying permissions and adding yumi.portable
        # inside Contents/Resources so macOS arm64 does not reject the invalidated seal.
        codesign --force --deep --sign - "$PORTABLE_DIR/Yumi.app"
        codesign --verify --deep --strict "$PORTABLE_DIR/Yumi.app"

        cp -Rp runtime/licenses "$PORTABLE_DIR/licenses"
        cp LICENSE "$PORTABLE_DIR/LICENSE"
        cp README.md "$PORTABLE_DIR/README.md"

        rm -f "dist/$PORTABLE_ARCHIVE" "dist/$PORTABLE_ARCHIVE.sha256"
        ABS_DIST="$(cd dist && pwd)"
        if command -v zip >/dev/null 2>&1; then
            (cd "$PORTABLE_STAGE_ROOT" && zip -qry "$ABS_DIST/$PORTABLE_ARCHIVE" "$PORTABLE_NAME")
        else
            ditto -c -k --norsrc --keepParent "$PORTABLE_DIR" "$ABS_DIST/$PORTABLE_ARCHIVE"
        fi
    fi
fi

cd dist
for f in *; do
    [ -f "$f" ] || continue
    case "$f" in
        *.sha256|*.sig) continue ;;
    esac
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$f" > "$f.sha256"
    else
        shasum -a 256 "$f" > "$f.sha256"
    fi
    cat "$f.sha256"
done
