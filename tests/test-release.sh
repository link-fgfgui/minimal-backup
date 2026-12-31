#!/usr/bin/env bash
# Exercise the real publisher without credentials, network access or a Gradle build.
set -euo pipefail
cd "$(dirname "$0")/.."
unset MB_RELEASE_TAG
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/tests" "$tmp/build/libs/0.2.1"
cp publish.sh "$tmp/"
cp tests/nodes.sh "$tmp/tests/"
cd "$tmp"
cat > stonecutter.properties.toml <<'TOML'
mod.id = "sample"
mod.name = "Sample"
mod.version = "0.2.1"
["26.4"]
mod.mc_releases = ["26.4"]
[fabric."26.4"]
[neoforge."26.4"]
[fabric."26.4.1"]
TOML
export CURSEFORGE_PROJECT_ID=123 CURSEFORGE_TOKEN=test MODRINTH_PROJECT_ID=test MODRINTH_TOKEN=test
port=v0.2.1+mc26.4
touch build/libs/0.2.1/sample-{fabric,neoforge}-0.2.1+26.4.jar
# A port must not require other jars; leftover jars must not leak into the upload.
./publish.sh --dry-run --tag "$port" > port.txt
touch build/libs/0.2.1/sample-fabric-0.2.1+26.4.1.jar
MB_RELEASE_TAG="$port" ./publish.sh --dry-run > repeat.txt
cmp port.txt repeat.txt
[[ $(grep -c 'curseforge: POST' port.txt) == 2 ]]
[[ $(grep -c 'modrinth: POST' port.txt) == 2 ]]
grep -Fxq '26.4-fabric' port.txt
grep -Fxq '26.4-neoforge' port.txt
./publish.sh --dry-run --tag v0.2.1 > full.txt
[[ $(grep -c 'curseforge: POST' full.txt) == 3 ]]
./publish.sh --dry-run > default.txt
cmp full.txt default.txt
for bad in v0.2.2 v0.2.2+mc26.4 v0.2.1+mc26 v0.2.1+mc26.5 v0.2.1+mc 'v0.2.1+mc*'; do
    if ./publish.sh --dry-run --tag "$bad" > invalid.txt 2>&1 || grep -q 'POST' invalid.txt; then
        echo "FAIL: accepted $bad or attempted an upload" >&2
        exit 1
    fi
done
echo 'RELEASE TARGETS OK'
