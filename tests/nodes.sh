# Shared by release and parity checks. Use the loader sections of the build manifest.
mapfile -t NODES < <(sed -nE 's/^\[([[:alnum:]_]+)\."([^"]+)"\]$/\2-\1/p' stonecutter.properties.toml | sort -Vr)
if (( ${#NODES[@]} == 0 )); then
    echo "No loader targets found in stonecutter.properties.toml" >&2
    exit 1
fi

# A plain mod tag selects every node. A port tag selects an exact build target,
# not a compatibility range or a prefix (e.g. 26.4 must not match 26.4.1).
select_release_nodes() {
    local tag=$1 version node
    local -a selected=()
    version=$(sed -n 's/^mod\.version[[:space:]]*=[[:space:]]*"\([^"]*\)"/\1/p' stonecutter.properties.toml)
    [[ -n $version ]] || { echo 'Missing mod.version' >&2; return 1; }
    if [[ $tag == "v$version" ]]; then
        return 0
    fi
    for node in "${NODES[@]}"; do
        if [[ $tag == "v$version+mc${node%-*}" ]]; then
            selected+=("$node")
        fi
    done
    if (( ${#selected[@]} == 0 )); then
        echo "Invalid release tag '$tag': expected v$version or v$version+mc<configured Minecraft version>" >&2
        return 1
    fi
    NODES=("${selected[@]}")
}
