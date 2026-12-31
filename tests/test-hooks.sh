#!/usr/bin/env bash
# Hook-side tests: compile the platform-neutral mod code against a real Minecraft artifact and
# exercise COW, read capture, the restore gate and the write-path coverage table outside the game.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

find_jar() {
    local group="$1" pattern="$2"
    find "$HOME/.gradle/caches/modules-2/files-2.1/$group" -name "$pattern" ! -name '*sources*' \
        2>/dev/null | sort -V | tail -n 1 || true
}

MC_JAR="${MC_JAR:-}"
if [ -z "$MC_JAR" ]; then
    # Each ModDev artifact supplies the named classes for one Minecraft version.
    cd "$ROOT"
    source tests/nodes.sh
    if [[ -v MB_RELEASE_TAG ]]; then select_release_nodes "$MB_RELEASE_TAG"; fi
    tested=0
    for node in "${NODES[@]}"; do
        loader="${node##*-}"
        [ "$loader" != fabric ] || continue
        dir="$ROOT/versions/$node/build/moddev/artifacts"
        [ -d "$dir" ] || continue
        jar=$(find "$dir" \( -name "$loader-*.jar" -o -name "minecraft-patched-*.jar" \) ! -name '*-sources.jar' ! -name '*-merged.jar' \
            ! -name '*-client-extra*' | sort -V | tail -n 1)
        [ -n "$jar" ] || continue
        MC_VERSION="${node%-*}" MC_JAR="$jar" bash "$ROOT/tests/test-hooks.sh"
        tested=$((tested+1))
    done
    if (( tested > 0 )); then exit 0; fi
fi
if [ -z "$MC_JAR" ] || [ ! -f "$MC_JAR" ]; then
    echo "no Minecraft artifact found; run gradle :1.21.1-neoforge:createMinecraftArtifacts" >&2
    exit 1
fi

ZSTD_JAR="${ZSTD_JAR:-$(find_jar com.github.luben 'zstd-jni-*.jar')}"
MIXIN_JAR="${MIXIN_JAR:-$(find "$HOME/.gradle/caches/modules-2/files-2.1" -name 'sponge-mixin-*.jar' \
    ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | sort -V | tail -n 1 || true)}"
ANNOTATIONS_JAR="${ANNOTATIONS_JAR:-$(find_jar org.jetbrains 'annotations-*.jar')}"
# Minecraft networking classes pulled in via BackupService/ServerPlayer reference netty types.
NETTY_CP="$(find "$HOME/.gradle/caches/modules-2/files-2.1/io.netty" -name 'netty-*.jar' \
    ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | sort | tr '\n' ':' || true)"
manifest="$(dirname "$MC_JAR")/../../tmp/createMinecraftArtifacts/nfrt_artifact_manifest.properties"
manifest_jar() {
    local prefix="$1"
    [ -f "$manifest" ] || return 0
    sed -n "s/^${prefix}=//p" "$manifest" | sort -V | tail -n 1 || true
}
if [ -f "$manifest" ]; then
    GUAVA_JAR="${GUAVA_JAR:-$(manifest_jar 'com\.google\.guava\\:guava\\:[^=]*')}"
    FASTUTIL_JAR="${FASTUTIL_JAR:-$(manifest_jar 'it\.unimi\.dsi\\:fastutil\\:[^=]*')}"
    DFU_JAR="${DFU_JAR:-$(manifest_jar 'com\.mojang\\:datafixerupper\\:[^=]*')}"
    BRIGADIER_JAR="${BRIGADIER_JAR:-$(manifest_jar 'com\.mojang\\:brigadier\\:[^=]*')}"
    LOG4J_JAR="${LOG4J_JAR:-$(manifest_jar 'org\.apache\.logging\.log4j\\:log4j-api\\:[^=]*')}"
    LOGGING_JAR="${LOGGING_JAR:-$(manifest_jar 'com\.mojang\\:logging\\:[^=]*')}"
    SLF4J_JAR="${SLF4J_JAR:-$(manifest_jar 'org\.slf4j\\:slf4j-api\\:[^=]*')}"
    AUTHLIB_JAR="${AUTHLIB_JAR:-$(manifest_jar 'com\.mojang\\:authlib\\:[^=]*')}"
    JOML_JAR="${JOML_JAR:-$(manifest_jar 'org\.joml\\:joml\\:[^=]*')}"
    GSON_JAR="${GSON_JAR:-$(manifest_jar 'com\.google\.code\.gson\\:gson\\:[^=]*')}"
    COMMONS_LANG3_JAR="${COMMONS_LANG3_JAR:-$(manifest_jar 'org\.apache\.commons\\:commons-lang3\\:[^=]*')}"
    COMMONS_IO_JAR="${COMMONS_IO_JAR:-$(manifest_jar 'commons-io\\:commons-io\\:[^=]*')}"
    FML_LOADER_JAR="$(manifest_jar 'net\.neoforged\.fancymodloader\\:loader\\:[^=]*')"
    [ -n "$FML_LOADER_JAR" ] || FML_LOADER_JAR="$(manifest_jar 'net\.minecraftforge\\:fmlloader\\:[^=]*')"
    MODLAUNCHER_JAR="$(manifest_jar 'cpw\.mods\\:modlauncher\\:[^=]*')"
    SECUREJAR_JAR="$(manifest_jar 'cpw\.mods\\:securejarhandler\\:[^=]*')"
    FORGESPI_JAR="$(manifest_jar 'net\.minecraftforge\\:forgespi\\:[^=]*')"
fi
GUAVA_JAR="${GUAVA_JAR:-$(find_jar com.google.guava 'guava-*.jar')}"
FASTUTIL_JAR="${FASTUTIL_JAR:-$(find_jar it.unimi.dsi 'fastutil-*.jar')}"
DFU_JAR="${DFU_JAR:-$(find_jar com.mojang 'datafixerupper-*.jar')}"
BRIGADIER_JAR="${BRIGADIER_JAR:-$(find_jar com.mojang 'brigadier-*.jar')}"
LOG4J_JAR="${LOG4J_JAR:-$(find_jar org.apache.logging.log4j 'log4j-api-*.jar')}"
LOGGING_JAR="${LOGGING_JAR:-$(find_jar com.mojang 'logging-*.jar')}"
SLF4J_JAR="${SLF4J_JAR:-$(find_jar org.slf4j 'slf4j-api-*.jar')}"
JOML_JAR="${JOML_JAR:-$(find_jar org.joml 'joml-*.jar')}"
GSON_JAR="${GSON_JAR:-$(find_jar com.google.code.gson 'gson-*.jar')}"
COMMONS_LANG3_JAR="${COMMONS_LANG3_JAR:-$(find_jar org.apache.commons 'commons-lang3-*.jar')}"
COMMONS_IO_JAR="${COMMONS_IO_JAR:-$(find_jar commons-io 'commons-io-*.jar')}"
AUTHLIB_JAR="${AUTHLIB_JAR:-$(find_jar com.mojang 'authlib-*.jar')}"

for jar in "$ZSTD_JAR" "$GUAVA_JAR" "$FASTUTIL_JAR" "$DFU_JAR" "$BRIGADIER_JAR" "$LOG4J_JAR" "$MIXIN_JAR" "$ANNOTATIONS_JAR" "$AUTHLIB_JAR"; do
    if [ -z "$jar" ] || [ ! -f "$jar" ]; then
        echo "missing dependency jar (set the matching *_JAR variable)" >&2
        exit 1
    fi
done

# ModDev splits patched Minecraft and the NeoForge extensions in recent releases.
CP_EXTENSIONS=""
if [[ $(basename "$MC_JAR") == minecraft-patched-* ]]; then
    extensions=$(sed -n 's/^.*:universal=//p' "$manifest" | grep "/net.neoforged/neoforge/")
    CP_EXTENSIONS=":$extensions"
fi
[ -z "${FML_LOADER_JAR:-}" ] || CP_EXTENSIONS="$CP_EXTENSIONS:$FML_LOADER_JAR"
[ -z "${MODLAUNCHER_JAR:-}" ] || CP_EXTENSIONS="$CP_EXTENSIONS:$MODLAUNCHER_JAR"
[ -z "${SECUREJAR_JAR:-}" ] || CP_EXTENSIONS="$CP_EXTENSIONS:$SECUREJAR_JAR"
[ -z "${FORGESPI_JAR:-}" ] || CP_EXTENSIONS="$CP_EXTENSIONS:$FORGESPI_JAR"

# In CI (disableRecompilation=true), NeoFormRuntime's binary-patch path injects the signed
# forge-*-universal.jar and remaps SRG classes without stripping META-INF/*.SF|RSA|DSA|EC.
# That leaves stale digests alongside signature files, causing JarVerifier to throw
# SecurityException when loading Forge classes on a plain JVM classpath.
RUN_MC_JAR="$MC_JAR"
STRIPPED_MC_JAR="$ROOT/build/hook-mc.jar"
rm -f "$STRIPPED_MC_JAR"
if python3 - "$MC_JAR" "$STRIPPED_MC_JAR" <<'PY'
import os, re, sys, zipfile

src, dst = sys.argv[1], sys.argv[2]
sig_re = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.IGNORECASE)
with zipfile.ZipFile(src, "r") as zin:
    if not any(sig_re.match(n) for n in zin.namelist()):
        sys.exit(1)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    seen = set()
    with zipfile.ZipFile(dst, "w", compression=zipfile.ZIP_STORED) as zout:
        for info in zin.infolist():
            if sig_re.match(info.filename) or info.filename in seen:
                continue
            seen.add(info.filename)
            zout.writestr(info.filename, zin.read(info.filename))
PY
then
    RUN_MC_JAR="$STRIPPED_MC_JAR"
fi

CP="$RUN_MC_JAR${CP_EXTENSIONS}:$ZSTD_JAR:$GUAVA_JAR:$FASTUTIL_JAR:$DFU_JAR:$BRIGADIER_JAR:$LOG4J_JAR:$MIXIN_JAR:$ANNOTATIONS_JAR:$AUTHLIB_JAR:$NETTY_CP:$LOGGING_JAR:$SLF4J_JAR:$JOML_JAR:$GSON_JAR:$COMMONS_LANG3_JAR:$COMMONS_IO_JAR"
MAIN_OUT="$ROOT/build/hook-classes"
TEST_OUT="$ROOT/build/hook-test-classes"
PREP="$ROOT/build/hook-src"
rm -rf "$MAIN_OUT" "$TEST_OUT" "$PREP"
mkdir -p "$MAIN_OUT" "$TEST_OUT"

# The shared sources use Stonecutter comment switches; resolve them for the node whose artifact
# was found (1.21.1 when MC_JAR is set by hand).
NODE="$(printf '%s' "$MC_JAR" | sed -n 's#.*/versions/\([^/]*\)/build/.*#\1#p')"
VERSION="${MC_VERSION:-${NODE:-1.21.1-neoforge}}"
VERSION="${VERSION%-fabric}"; VERSION="${VERSION%-neoforge}"; VERSION="${VERSION%-forge}"
python3 "$ROOT/tests/preprocess.py" "$ROOT/src/main/java" "$PREP" "$VERSION"

case "$VERSION" in
    26.*)     RELEASE=25 ;;
    1.21.*)   RELEASE=21 ;;
    1.20.[5-9]*) RELEASE=21 ;;
    *)        RELEASE=17 ;;
esac

mapfile -t MAIN_SRC < <(find "$PREP" -name '*.java' ! -path '*/client/*' | sort)
mapfile -t TEST_SRC < <(find "$ROOT/src/test-hooks/java" -name '*.java' | sort)

echo "[H] javac --release $RELEASE (main + hook tests)"
javac --release "$RELEASE" -Xlint:all,-classfile -Werror -cp "$CP" -d "$MAIN_OUT" "${MAIN_SRC[@]}"
javac --release "$RELEASE" -Xlint:all,-classfile -Werror -cp "$CP:$MAIN_OUT" -d "$TEST_OUT" "${TEST_SRC[@]}"

echo "[H3-H9] running hook tests against $(basename "$MC_JAR")"
# No Log4j2 provider is on this classpath; silence the API's "could not find a provider" status line.
java -Dlog4j2.statusLoggerLevel=OFF -cp "$CP:$MAIN_OUT:$TEST_OUT" \
    io.github.linkfgfgui.minimalbackup.server.HookTestMain
