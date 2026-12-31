#!/usr/bin/env bash
# NodeParityTest at the source level: every capture mixin must exist on all nodes and expose
# the same logical hooks. Version-specific method names are normalised, so 1.20.1's
# saveDataTag/readLevelData and 1.21.1's saveLevelData/readLevelDataTagRaw compare equal.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

MIXIN_DIR="src/main/java/io/github/linkfgfgui/minimalbackup/mixin"

normalise() {
    case "$1" in
        saveDataTag|saveLevelData) echo save ;;
        readLevelData|readLevelDataTagRaw) echo read ;;
        *) echo "$1" ;;
    esac
}

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

check() {
    node="$1"
    mixin="$2"
    expected="$3"
    file="$ROOT/versions/$node/$MIXIN_DIR/$mixin.java"
    if [ ! -f "$file" ]; then
        file="$ROOT/src/${node%-*}/java/${MIXIN_DIR#src/main/java/}/$mixin.java"
    fi
    if [ ! -f "$file" ]; then
        file="$ROOT/$MIXIN_DIR/$mixin.java"
    fi
    [ -f "$file" ] || fail "missing $file"
    actual="$(
        grep -vE '^[[:space:]]*(//|\*)' "$file" \
            | grep -oE '@(Inject|Redirect)\(method = "[^"]+"' \
            | sed -E 's/.*method = "([^"(]+).*/\1/' \
            | while read -r name; do normalise "$name"; done \
            | sort -u
    )"
    want="$(printf '%s\n' $expected | sort -u)"
    if [ "$actual" != "$want" ]; then
        missing="$(comm -23 <(printf '%s\n' "$want") <(printf '%s\n' "$actual") | tr '\n' ' ')"
        extra="$(comm -13 <(printf '%s\n' "$want") <(printf '%s\n' "$actual") | tr '\n' ' ')"
        fail "$node/$mixin.java hooks [$(echo $actual)]; missing [$missing] extra [$extra]"
    fi
}

source tests/nodes.sh
for node in "${NODES[@]}"; do
    check "$node" IOWorkerMixin "loadAsync scanChunk"
    check "$node" LevelStorageAccessMixin "save"
    check "$node" LevelStorageSourceMixin "read"
    check "$node" PlayerDataStorageMixin "load save"
    check "$node" RegionFileStorageMixin "write read"
    case "$node" in
        26.3-*|26.4-*)
            check "$node" LevelChunkMixin "setUnsavedListener"
            check "$node" ServerRestoreMixin "saveEverything"
            check "$node" SavedDataStorageMixin "readSavedData readTagFromDisk collectDirtyTagsToSave tryWrite"
            ;;
        1.21.4-*)
            check "$node" DimensionDataStorageMixin "readSavedData readTagFromDisk collectDirtyTagsToSave tryWrite"
            ;;
        *)
            check "$node" DimensionDataStorageMixin "readSavedData"
            check "$node" SavedDataMixin "save"
            ;;
    esac
done

echo "NODE PARITY OK (${#NODES[@]} nodes)"
