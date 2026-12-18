#!/usr/bin/env bash
# Reproducible extraction of the vendor FunSDK bridge jar.
#
# Converts the vendor base APK's classes*.dex files into JVM class files with
# dex2jar, keeps only the vendor SDK packages, and writes
# client/funsdk/libs/funsdk-bridge.jar. Class names keep their original
# packages because the vendor lib resolves JNI by name (Java_com_lib_FunSDK_*).
#
# The jar is a proprietary vendor artifact and stays git-ignored
# (.gitignore: client/funsdk/libs/). Never commit it.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
DEX_DIR="$ROOT_DIR/apk/dex"
OUT_DIR="$ROOT_DIR/client/funsdk/libs"
OUT_JAR="$OUT_DIR/funsdk-bridge.jar"

# Packages kept in the bridge jar:
#   com/lib   — FunSDK API surface, structs, beans, the JNI entry points
#   com/basic — the struct packer vendor code calls
#   com/xm    — the SDK's own helper classes; vendor code references these
#               throughout, so leaving it out risks runtime NoClassDefFoundError
KEEP_PACKAGES=(com/lib com/basic com/xm)
DEX_NAMES=(classes.dex classes2.dex classes3.dex classes4.dex classes5.dex classes6.dex)

fail() {
    echo "extract-bridge.sh: $*" >&2
    exit 1
}

# ASM ships inside the dex2jar distribution; the rewrite step uses it without adding a
# dependency beyond the one this script already requires. Handles both the upstream layout
# (<script dir>/lib/asm-*.jar) and homebrew's wrapper (…/libexec/lib/asm-*.jar).
find_asm_classpath() {
    local d2j_bin d2j_real dir jars libdirs exec_line
    d2j_bin="$(command -v d2j-dex2jar)" || fail "d2j-dex2jar not found on PATH. Install it with: brew install dex2jar"
    d2j_real="$(readlink -f "$d2j_bin")"
    libdirs=("$(dirname "$d2j_real")/lib")
    # Homebrew's wrapper script execs a quoted libexec/<tool>.sh path; its sibling lib/ has the jars.
    exec_line=""
    if [ -f "$d2j_real" ]; then
        # `|| true` so a layout with no libexec line can't trip set -e/pipefail (grep exits 1).
        exec_line="$(grep -ohE '"[^"]*libexec/[^"]*"' "$d2j_real" 2>/dev/null | head -1 | tr -d '"' || true)"
    fi
    if [ -n "$exec_line" ]; then
        libdirs+=("$(dirname "$exec_line")/lib")
    fi
    libdirs+=("$(dirname "$d2j_real")/../libexec/lib")
    for dir in "${libdirs[@]}"; do
        jars="$(ls "$dir"/asm-*.jar 2>/dev/null || true)"
        if [ -n "$jars" ]; then
            printf '%s\n' "$jars" | tr '\n' ':' | sed 's/:$//'
            return 0
        fi
    done
    fail "ASM jars not found for dex2jar (looked in ${libdirs[*]}). Reinstall with: brew install dex2jar"
}

# android.jar sharpens verification (types like android.os.Message can then be resolved while
# checking), but verification works without it, so a missing SDK only warns. Everything here is
# read tolerantly: an absent local.properties or build.gradle.kts must not abort the script
# (set -e + pipefail turns a failing sed into a dead run).
discover_android_jar() {
    local sdk_dir compile_sdk jar
    sdk_dir=""
    if [ -f "$ROOT_DIR/client/local.properties" ]; then
        sdk_dir="$(sed -n 's/^sdk\.dir=//p' "$ROOT_DIR/client/local.properties" 2>/dev/null | head -1 | tr -d '\r' || true)"
    fi
    if [ -z "$sdk_dir" ]; then
        sdk_dir="${ANDROID_HOME:-}"
    fi
    compile_sdk=""
    if [ -f "$ROOT_DIR/client/app/build.gradle.kts" ]; then
        compile_sdk="$(sed -n 's/^[[:space:]]*compileSdk[[:space:]]*=[[:space:]]*\([0-9][0-9]*\)/\1/p' \
            "$ROOT_DIR/client/app/build.gradle.kts" 2>/dev/null | head -1 | tr -d '[:space:]' || true)"
    fi
    jar="$sdk_dir/platforms/android-$compile_sdk/android.jar"
    if [ -n "$sdk_dir" ] && [ -n "$compile_sdk" ] && [ -f "$jar" ]; then
        printf '%s' "$jar"
    else
        echo "extract-bridge.sh: warning: android.jar not found (sdk.dir=${sdk_dir:-unset}, compileSdk=${compile_sdk:-unset}) — verification is less precise" >&2
        printf '%s' ""
    fi
}

command -v d2j-dex2jar >/dev/null 2>&1 ||
    fail "d2j-dex2jar not found on PATH. Install it with: brew install dex2jar"
command -v jar >/dev/null 2>&1 ||
    fail "'jar' not found on PATH. Install a JDK (e.g. brew install openjdk)"
command -v java >/dev/null 2>&1 ||
    fail "'java' not found on PATH. Install a JDK (e.g. brew install openjdk)"
[ -d "$DEX_DIR" ] ||
    fail "missing $DEX_DIR — put the vendor base APK's classes*.dex files there first"

ANDROID_JAR="$(discover_android_jar)"

WORK_DIR="${EXTRACT_BRIDGE_WORKDIR:-$(mktemp -d "${TMPDIR:-/tmp}/funsdk-bridge.XXXXXX")}"
KEEP_WORK_DIR=0
[ -n "${EXTRACT_BRIDGE_WORKDIR:-}" ] && KEEP_WORK_DIR=1
trap '[ "$KEEP_WORK_DIR" -eq 1 ] || rm -rf "$WORK_DIR"' EXIT

for name in "${DEX_NAMES[@]}"; do
    [ -f "$DEX_DIR/$name" ] || fail "missing dex file: $DEX_DIR/$name"
done

mkdir -p "$OUT_DIR" "$WORK_DIR/merge"

# 1. Each dex file -> its own jar.
# dex2jar's per-file "dex2jar X -> Y" chatter goes to stderr; only stdout is
# silenced so a conversion failure still prints its actual error.
# dex2jar also exits 0 even when a conversion fails, so its exit code is not
# trusted: each output jar is verified to actually contain classes.
for name in "${DEX_NAMES[@]}"; do
    d2j-dex2jar --force -o "$WORK_DIR/$name.jar" "$DEX_DIR/$name" >/dev/null ||
        fail "dex2jar failed on $DEX_DIR/$name (see its error above)"
    jar tf "$WORK_DIR/$name.jar" 2>/dev/null | grep -q '\.class$' ||
        fail "dex2jar produced no jar with classes for $DEX_DIR/$name (see its error above)"
done

# 2. Merge the jars into one class tree (later dex files win on collisions).
for name in "${DEX_NAMES[@]}"; do
    (cd "$WORK_DIR/merge" && jar xf "$WORK_DIR/$name.jar")
done

# 3. Keep only the vendor SDK packages.
rm -f "$OUT_JAR"
(cd "$WORK_DIR/merge" && jar cf "$OUT_JAR" "${KEEP_PACKAGES[@]}")

# 4. Recompute StackMapTable frames on every class.
# dex2jar emits Java-8 class files with NO StackMapTable attributes. Modern JVMs dropped the
# inference-verifier failover, so any class with a branch throws VerifyError on load — which made
# the jar unusable in JVM unit tests (the whole point of the FunSdkApi seam). ASM recomputes the
# frames; com.android's D8 re-dexes for on-device use and does not depend on them either way.
ASM_CP="$(find_asm_classpath)"
JAVA_BIN="java"
[ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ] && JAVA_BIN="$JAVA_HOME/bin/java"
cp "$OUT_JAR" "$WORK_DIR/pre-frames.jar"
"$JAVA_BIN" -cp "$ASM_CP" "$SCRIPT_DIR/fix-bridge-frames.java" "$OUT_JAR" "$WORK_DIR/fixed.jar" ||
    fail "frame recomputation failed (see the errors above)"
mv "$WORK_DIR/fixed.jar" "$OUT_JAR"

# 5. Prove the rewrite never broke a class that linked before it.
# The jar is expected to still contain classes that cannot link on a JVM (classes the extraction
# deliberately dropped, android.* types): those were broken before the rewrite too. A class that
# linked before and fails now IS a regression and fails the build.
# The android.jar argument is passed only when it was found; an empty path would make the tool
# throw while opening the jar and mask the real result as a verification failure.
VERIFY_ARGS=("$OUT_JAR" "$WORK_DIR/pre-frames.jar")
if [ -n "$ANDROID_JAR" ]; then
    VERIFY_ARGS+=("$ANDROID_JAR")
fi
"$JAVA_BIN" "$SCRIPT_DIR/verify-bridge-jar.java" "${VERIFY_ARGS[@]}" ||
    fail "bridge jar verification failed (see the regressions above)"

COUNT="$(jar tf "$OUT_JAR" | grep -c '\.class$')"
echo "wrote $OUT_JAR ($COUNT classes from ${#DEX_NAMES[@]} dex files)"
