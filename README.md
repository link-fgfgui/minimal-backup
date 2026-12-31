# Minimal Backup

A lightweight Minecraft backup mod that saves **per-chunk/file Zstd deltas** instead of copying whole world folders, and restores worlds via **in-memory read interception** and **clean restarts**.

| Minecraft | Fabric | Forge | NeoForge |
| :--- | :---: | :---: | :---: |
| **1.20.1** | ✅ | ✅ | — |
| **1.21.1** | ✅ | — | ✅ |
| **1.21.4** | ✅ | — | ✅ |
| **26.3** | ✅ | — | ✅ |
| **26.4** | ✅ | — | ✅ |

> *Architecture details can be found in `docs/DESIGN_NOTES.md`.*
>
> **开发计划与实机测试 / Development plan and in-game tests:** [docs/NEXT_PLAN.md](docs/NEXT_PLAN.md)

**Runtime dependencies:** Fabric builds require **ForgeConfigAPIPort**; Forge and NeoForge use
their built-in config systems. **UILib** is optional client-side and is not needed on dedicated
servers.

## Key Features

* **Delta Storage (Space-First):** Tracks individual chunks and `.dat` files in append-only `.zpack` archives. The first block is a full copy; subsequent blocks are Zstd dictionary deltas. Untouched chunks take zero space.
* **Sparse NBT Restores:** NBT data is served through read interception, falling through to disk for untouched targets. Configured extra files are restored to disk before the replacement world loads.
* **Clean Restart Restore:** On dedicated servers, restoring writes a vault-local `restore.marker`, disconnects all players with a clear readable message (safe for vanilla clients), and stops cleanly so your external supervisor or start script restarts the process and loads the snapshot. On single-player / LAN, the integrated server stops cleanly and the local host automatically reloads the world while LAN guests disconnect with a readable message.
* **Server-Side & Optional UI:** Vanilla clients can join freely. Modded clients can press **`F9`** (or `/backup ui` in single-player) for the visual **Time Tree**; it needs **UILib** (`0.3.6` on 1.20.1, `9.0.0` on 1.21.1, `22.1.0` on 26.3, `23.2.0` on 26.4; UILib has no 1.21.4 build, so 1.21.4 is command/chat only). Without it the client shows a chat hint and `/backup` commands still work. Players below permission level 2 get a read-only tree: list and status are available, while create/restore/rename/delete/verify are disabled and the server rejects those requests. A second key binding, **unbound by default**, creates a snapshot immediately using the default timestamp title; bind it in the vanilla controls screen if you want one-key backups.

## Commands (Requires OP Level 2)

```text
/backup create [name]            # Create a manual snapshot
/backup list                     # List snapshots
/backup status                   # Show runtime & vault status
/backup restore <slot> [confirm] # Preview restart and extra-file impact, then confirm
/backup disarm                   # Cancel a pending restore
/backup delete <slot>            # Soft-delete (tombstone) a snapshot
/backup rename <slot> <name>     # Rename a snapshot
/backup verify <slot>            # Verify block hashes for a snapshot
/backup gc [confirm]             # Preview or run garbage collection (compaction)
/backup baseline [confirm]       # Import all existing chunks/data into the vault
/backup reload                   # Reload server config
/backup ui                       # Open client GUI
```

Run `/backup restore <slot>` to preview the restore (including any extra-file impact), then `/backup restore <slot> confirm` to arm `restore.marker`. On dedicated servers the server stops cleanly and finishes restoring on the next external startup; on single-player the world reloads locally.

## Storage & Configuration

* **Vault Path:** Default worlds use `<gameDir>/mbackups/<worldFolderName>/`. Worlds in custom universe directories use a path-derived suffix to separate identically named worlds.
  * **Legacy vaults** without `vault.owner` can be reused automatically at the default location when the saved `world.state` fingerprint matches, no restore is pending, and the world name is unambiguous. Otherwise the mod refuses to load the vault.
  * To bind a verified legacy vault at the default location, stop the server and back up the world and vault. Check the origin of the snapshots and any pending `restore.marker` first, since it can trigger a restore on the next start. Only after confirming ownership, create `minimalbackup_snapshots/vault.owner` in the vault with one UTF-8 line such as `worldDir=/srv/minecraft/world`, using the world's actual canonical absolute path. Leave existing ownership files intact.
  * *Note:* Deleting a world keeps its backups. Renaming a world folder starts a fresh backup vault.
* **Configs:** `config/minimalbackup-server.toml` (`config/minimalbackup-local.toml` on 26.3 NeoForge and both 26.4 loaders) and `config/minimalbackup-client.toml`.
  * **Triggers:** Auto-backup on world unload (`triggerOnUnload=true`) or timer (`triggerOnInterval` + `intervalMinutes`).
  * **Retention & Compression:** Configure `retentionKeep`, `retentionMaxBytes`, and `zstdLevel`.
  * Enable `fullBaseline` to import untouched worlds. `backup.copyJson` keeps its old name for config compatibility and enables recursive snapshots of ordinary files. `backup.extraFileExtensions` defaults to `["json"]`; add `"snbt"` to include FTB data. `backup.extraFileExcludes` defaults to `["datapacks/**", "serverconfig/**", "generated/**"]`. The exclusion list replaces the whole default list when edited, so keep these three entries when adding another rule. Patterns use `/`; `*` matches within one path segment and `**` matches zero or more segments.
  * `backup.copyJson` is off by default. Existing `copyJson=false` stays off; `copyJson=true` now scans nested JSON files too. This transition build does not rename or infer the old setting. An enabled file snapshot is a full inventory of its configured scope; restoring it can delete matching files created after that snapshot. Review the file scope before using restores on an existing world.
  * **Dedicated Server Restore:** Dedicated servers always use external restart via vault-local `restore.marker` (clean player disconnect + normal shutdown; automatic restart depends on your external supervisor or start script). Legacy `restore.restartMode` entries in existing `minimalbackup-server.toml` files are ignored safely.

## Limitations (Non-Goals)

* **Mod Files:** `datapacks/`, `serverconfig/`, and `generated/` are excluded by default. Other recursive JSON files can be captured with `backup.copyJson=true`. SNBT and other extensions require adding them to `backup.extraFileExtensions`. Database, log and NBT region extensions are blocked from this generic file store.
* **Extra-file restore recovery:** File snapshots are written before NBT snapshot publication and verified before restore. Restore previews report added, replaced, deleted, unchanged, and skipped files; deletion and partial-coverage risks require a matching confirmation. Multi-file restore writes and deletions run through a persistent checksum-verified journal (`extra/restore.tx`) that resumes idempotently before world load opens and is protected from GC. `backup.copyJson` remains `false` by default while multi-client GUI acceptance is finalized.
* **Local & Version-Locked:** Backups are local only (`<gameDir>/mbackups`) and cannot be restored across different Minecraft versions.
* **Dedicated Server External Restart:** Dedicated servers rely on an external process supervisor (systemd, Docker, Pterodactyl, restart script, etc.) or manual start to bring the server back up after a restore shutdown; clients reconnect manually once the server is back online.

## Offline CLI Tool

The mod jar can be run directly with Java (while the world is stopped) for offline maintenance:

```bash
java -cp <mod.jar> engine.cli.Main list     <gameDir> <worldKey>              # List snapshots & sizes
java -cp <mod.jar> engine.cli.Main rollback <gameDir> <worldKey> <slot> <dir> # Rebuild world into <dir>
java -cp <mod.jar> engine.cli.Main compact  <gameDir> <worldKey>              # Run garbage collection
java -cp <mod.jar> engine.cli.Main heal     <gameDir> <worldKey>              # Clean up interrupted writes
java -cp <mod.jar> engine.cli.Main scan-extra <worldDir> [extensions] [excludes] # Read-only scope report
```

`rollback` applies the target's extra-file manifest as well as its NBT snapshot. Stop the server
before using the offline CLI. Older snapshots retain their legacy JSON-only behavior.

## Building & Publishing

Run Gradle 9.8.0 on JDK 25. The build selects Java 17, 21 or 25 for each target.

`zstd-jni` is bundled automatically; players do not need to install it.

```bash
# Build (replace node with 1.20.1-fabric, 1.20.1-forge, 1.21.1-fabric, 1.21.1-neoforge,
# 1.21.4-fabric, 1.21.4-neoforge, 26.3-fabric, 26.3-neoforge, 26.4-fabric, or 26.4-neoforge)
./gradlew :1.21.1-neoforge:buildAndCollect   # Output: build/libs/<version>/

# Publish to Modrinth / CurseForge (requires MODRINTH_TOKEN / CURSEFORGE_TOKEN)
./publish.sh --dry-run
./publish.sh
```

### Release tags

Push **one** tag on the commit containing the code to release. The release workflow checks
`mod.version` in that commit, runs tests and publishes to CurseForge:

| Tag | Example | What gets built and published |
| --- | --- | --- |
| `v<mod.version>` | `v0.2.2` | All configured Minecraft versions and loaders |
| `v<mod.version>+mc<target>` | `v0.2.1+mc26.4` | Only the loaders configured for the exact `26.4` target |

For example, to add 26.4 **after** releasing `v0.2.1`, leave `mod.version` at `0.2.1`.
Commit the port and workflow changes first. Do not move the original tag.

```bash
./publish.sh --dry-run --tag v0.2.1+mc26.4  # optional; requires the two collected jars
git tag v0.2.1+mc26.4
git push origin refs/tags/v0.2.1+mc26.4
```

Use the build target from `stonecutter.properties.toml`, not a compatibility alias.
The tag suffix selects files; it does not change the mod version or jar names. A normal
push to `main` still runs full CI without publishing. Manual Release runs take an existing
release tag and repeat its upload, so do not rerun a successful release. The workflow uses
the `CURSEFORGE_TOKEN` secret and the `CURSEFORGE_PROJECT_ID` repository variable.

## Codec addons

The engine ships `zstd/1`. A codec addon implements
`io.github.linkfgfgui.minimalbackup.engine.api.CodecProvider` — `codecId()`, `compressFull`,
`compressDelta` and `decompress` — and calls `CodecRegistry.register(...)` from its loader
entrypoint. No mixin into core is required. The active id is stamped into `index.properties`;
**vaults are never interchangeable between codecs**, and a vault written by an addon refuses to
load once the addon is removed. Roll back (or copy the world out) before uninstalling, and install
at most one codec addon.

A complete provider looks like this (`MyBackend` stands for the addon's codec):

```java
import io.github.linkfgfgui.minimalbackup.engine.api.CodecProvider;
import io.github.linkfgfgui.minimalbackup.engine.api.CodecRegistry;
import java.io.IOException;

public final class MyCodec implements CodecProvider {

    @Override
    public String codecId() {
        return "mycodec/1";
    }

    @Override
    public byte[] compressFull(byte[] raw, int level, int subTargetType) throws IOException {
        return MyBackend.compressFull(raw, level);
    }

    @Override
    public byte[] compressDelta(byte[] target, byte[] dict, int level, int subTargetType)
            throws IOException {
        return MyBackend.compressDelta(target, dict, level);
    }

    @Override
    public byte[] decompress(byte[] patch, byte[] dict, int originalLength, int subTargetType)
            throws IOException {
        return MyBackend.decompress(patch, dict, originalLength);
    }
}
```

Register it once from the loader entrypoint, before the first world or vault is opened:

```java
CodecRegistry.register(new MyCodec());
```

The engine calls a six-argument `compressDelta` overload that also carries long-distance
matching hints (`longMode`, `longWindowLog`). `CodecProvider` provides a default implementation
that ignores the hints and forwards to the four-argument method, so the example above is complete;
override it only if your backend supports long mode.

The contract is exact byte round-trip: `decompress(compressFull(raw))` and
`decompress(compressDelta(target, dict), dict)` must return the original bytes. `dict` is
`null` for FULL blocks; `subTargetType` is `0` for a whole file and `1` for a chunk. Do not
retain the input arrays. `codecId` is stamped into `index.properties`, so changing it later makes
existing vaults unreadable; only one non-default id can be registered at a time.

The prototype addons (`hdiff-lzma2/1`, `customast-zstd/1`, `customast-lzma/1`) are not part of
this repository and are no longer maintained; their measurements are kept only as history in
`docs/BENCH.md`. The `CodecProvider` API is the supported integration point.

## Tests

```bash
./build.sh                       # engine + node parity: javac -Werror + E0-E15 + H0/H1
./tests/test-node-parity.sh      # every capture mixin exists on all configured nodes with the same hooks
./tests/test-package.sh          # packaged jars: Forge refmap, Fabric loader floors, mixin configs
./tests/test-hooks.sh            # hook layer against a real Minecraft artifact: H3-H9
./tests/test-config-parity.sh    # all spec builders come from ConfigSchema
```

All test scripts live in `tests/`; see `tests/README.md` for prerequisites.
`tests/test-hooks.sh` needs a Minecraft artifact produced by Gradle
(`./gradlew :1.21.1-neoforge:createMinecraftArtifacts`) and the dependency jars in the Gradle
cache.

## License

GNU Lesser General Public License v3.0 only (`LGPL-3.0-only`). See `LICENSE`.
