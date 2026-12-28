# Shared by release and parity checks. Use the loader sections of the build manifest.
mapfile -t NODES < <(sed -nE 's/^\[([[:alnum:]_]+)\."([^"]+)"\]$/\2-\1/p' stonecutter.properties.toml | sort -Vr)
if (( ${#NODES[@]} == 0 )); then
    echo "No loader targets found in stonecutter.properties.toml" >&2
    exit 1
fi
