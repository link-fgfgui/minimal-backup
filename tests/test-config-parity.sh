#!/usr/bin/env bash
# ConfigParityTest at the source level: all platform spec builders must come from
# ConfigSchema; a literal key in a builder would let the nodes drift.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

fail() {
    echo "FAIL: $*" >&2
    exit 1
}

source tests/nodes.sh
for node in "${NODES[@]}"; do
    specs=(versions/"$node"/src/main/java/io/github/linkfgfgui/minimalbackup/config/*Config.java)
    [ "${#specs[@]}" -eq 1 ] || fail "expected one config builder for $node"
    spec="${specs[0]}"
    [ -f "$spec" ] || fail "missing spec builder: $spec"
    grep -q 'ConfigSchema.options(side)' "$spec" \
        || fail "$spec does not build from ConfigSchema.options(side)"
    if grep -Eq 'builder\.define(InRange|Enum)?\("[a-z]' "$spec"; then
        fail "$spec contains a hard-coded config key"
    fi
done

echo "CONFIG PARITY OK (${#NODES[@]} nodes)"
