#!/usr/bin/env bash
# Verify every configured release jar, including its actual loader metadata and mixin classes.
set -euo pipefail
cd "$(dirname "$0")/.."
source tests/nodes.sh
if [[ -v MB_RELEASE_TAG ]]; then select_release_nodes "$MB_RELEASE_TAG"; fi
python3 - "${NODES[@]}" <<'PY'
import json
from pathlib import Path
import sys
import tomllib
from zipfile import ZipFile

props = tomllib.loads(Path("stonecutter.properties.toml").read_text())
mod = props["mod"]
version = mod["version"]
for node in sys.argv[1:]:
    mc, loader = node.rsplit("-", 1)
    config = props[loader][mc]
    jar = Path("build/libs") / version / f"{mod['id']}-{loader}-{version}+{mc}.jar"
    with ZipFile(jar) as archive:
        names = set(archive.namelist())

        def check(ok, message):
            if not ok:
                raise SystemExit(f"FAIL {jar}: {message}")

        if loader == "fabric":
            meta = json.loads(archive.read("fabric.mod.json"))
            floor = ".".join(config["deps"]["fabric_loader"].split(".")[:2])
            check(meta["depends"]["fabricloader"] == ">=" + floor, "wrong Fabric loader floor")
            configs = meta["mixins"]
            check(configs == [config["mixin_config"]], "wrong mixin list")
            if "accessWidener" in meta:
                check(meta["accessWidener"] in names, "missing access widener")
        else:
            check("minimalbackup.fabric.mixins.json" not in names, "ships Fabric-only config")
            if loader == "neoforge":
                meta = tomllib.loads(archive.read("META-INF/neoforge.mods.toml").decode())
                configs = [entry["config"] for entry in meta["mixins"]]
                check(configs == [config["mixin_config"]], "wrong NeoForge mixin list")
                mod_entry = meta["mods"][0]
                if mc.startswith("26."):
                    check("iconFile" in mod_entry and "logoFile" not in mod_entry,
                          "NeoForge 26.x should use iconFile instead of deprecated logoFile")
                else:
                    check("logoFile" in mod_entry, "NeoForge <26.1 should declare logoFile")
            else:
                manifest = archive.read("META-INF/MANIFEST.MF").decode().splitlines()
                configs = next(line.split(": ", 1)[1] for line in manifest
                               if line.startswith("MixinConfigs: ")).split(",")
        for name in configs:
            mixins = json.loads(archive.read(name))
            if loader == "forge":
                check(mixins.get("refmap") in names, "missing Forge refmap")
            for side in ("mixins", "client", "server"):
                for cls in mixins.get(side, []):
                    path = (mixins["package"] + "." + cls).replace(".", "/") + ".class"
                    check(path in names, f"{name} references missing {path}")
        print(f"PASS {node}")
PY
