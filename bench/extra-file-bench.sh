#!/usr/bin/env bash
# P3: Compile and run the 2,000 x 4 KiB incremental extra-file scan benchmark.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ZSTD_JAR="${ZSTD_JAR:-}"
if [ -z "$ZSTD_JAR" ]; then
    ZSTD_JAR="$(find "$HOME/.gradle/caches/modules-2/files-2.1/com.github.luben/zstd-jni" \
        -name 'zstd-jni-*.jar' ! -name '*-sources.jar' 2>/dev/null | sort | tail -n 1 || true)"
fi
if [ -z "$ZSTD_JAR" ] || [ ! -f "$ZSTD_JAR" ]; then
    echo "zstd-jni jar not found; set ZSTD_JAR=/path/to/zstd-jni.jar" >&2
    exit 1
fi

if [ ! -d "$ROOT/build/classes" ]; then
    "$ROOT/build.sh" >/dev/null
fi

BENCH_OUT="$ROOT/build/bench-extra-classes"
rm -rf "$BENCH_OUT"
mkdir -p "$BENCH_OUT"

javac --release 17 -Xlint:all -Werror -cp "$ZSTD_JAR:$ROOT/build/classes" -d "$BENCH_OUT" \
    "$ROOT/bench/src/io/github/linkfgfgui/minimalbackup/bench/ExtraFileBench.java"

java --enable-native-access=ALL-UNNAMED -cp "$ZSTD_JAR:$ROOT/build/classes:$BENCH_OUT" \
    io.github.linkfgfgui.minimalbackup.bench.ExtraFileBench
