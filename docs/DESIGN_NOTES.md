### Core Architecture

#### Strict 3-Layer Codebase
To keep the code maintainable and testable, it is strictly divided into three layers:
* **Engine (`engine/`)**: Pure Java. **Zero Minecraft dependencies** (enforced by the build script). Handles compression, delta math, and file I/O.
* **Server/Runtime (`server/`, `config/`, `ui/`)**: Uses Minecraft classes, but is loader-agnostic. Handles commands, runtime state, and UI data.
* **Platform (`versions/<node>/`)**: Thin adapters for Fabric, Forge, and NeoForge (entry points, network packets, and version-specific Mixins).

#### How Data is Stored (The Storage Engine)
* **Location**: Stored outside the save folder in `<gameDir>/mbackups/<worldName>/`.
* **Granular Targets**: Instead of zipping the whole world, it tracks individual chunks and individual `.dat` files (e.g., player data, `level.dat`). Each target gets its own append-only `.zpack` file.
* **Sparse & Incremental**:
  * **Sparse**: If a chunk is never touched by the game, it is never backed up.
  * **NBT Alignment + Zstd Deltas**: When saving a new version of a chunk, it aligns the NBT tree and uses the previous version as a Zstd compression dictionary—storing **only the byte differences (deltas)**, verified by XXH64 hashes.
* **Git-like Timeline**: Backups are "Snapshots." If you restore to an older snapshot and keep playing, the timeline **branches**.
* **Crash-Safe**: `index.properties` is replaced atomically and acts as the **only commit point**. If the server crashes mid-backup, the uncommitted data blocks are simply ignored and cleaned up later by Garbage Collection (`gc`).
* **Extra Files**: JSON, SNBT and configured extensions use `extra/` manifests and SHA-256-addressed Zstd objects, separate from `.zpack` blocks. Each slot records `FULL`, `OFF` or legacy coverage plus its frozen rules. New objects and the manifest are published before `index.properties`; the index remains the snapshot commit point. Existing JSON stores remain readable and are kept conservatively by GC.

#### How Data is Captured (Zero-Lag Interception)
The mod uses **7 Mixin hooks** to intercept Minecraft's native read/write pipelines (chunks, entities, POI, `SavedData`, player data, and `level.dat`):
* **Read-Capture & Copy-on-Write (COW)**: Before Minecraft overwrites a chunk or file for the first time, the mod captures its **original state** (Block 1) and its **new state** into an in-memory buffer (`ChangeSetBuffer`).
* **Batched I/O**: Normal gameplay writes never hit the backup disk immediately. Changes sit in RAM and are only compressed and flushed to disk during a **Checkpoint** (triggered by a timer, world unload, manual command, or when the RAM buffer hits 64 MB).

#### How Restores Work (Lazy Serving + Clean Restart)
NBT restore uses read interception. A new-format extra-file snapshot is verified and materialized before the replacement world reads `level.dat`; current exclusions and extensions protect paths outside the target scope. A full target inventory can remove newer files inside that scope.
* **Intercepting Reads**: When a restore is armed via vault-local `restore.marker`, the mod intercepts NBT reads on startup. If a requested NBT target is in the snapshot, it serves snapshot data directly into memory; otherwise it lets Minecraft read the untouched file from disk. Once loaded, it forces a standard world save (`saveEverything`) to make NBT state permanent on disk and clears `restore.marker`.
* **Dedicated Server vs. Singleplayer**: Dedicated servers rely strictly on **external restart**: restoring validates the target, takes an optional `pre-restore` checkpoint, writes `restore.marker`, disconnects all players cleanly with a readable fallback message (safe for vanilla clients), and halts cleanly so an external supervisor or operator starts the next JVM process. On singleplayer / LAN, the integrated server disconnects LAN guests cleanly, arms local reload on the host client, stops, and the client automatically reopens the local world.

#### UI, Commands, and Offline CLI
* **Commands**: Controlled via `/backup` (`create`, `restore`, `list`, `verify`, `delete`, `gc`, `baseline`, etc.). Requires OP permission (Level 2).
* **GUI**: Opened via `F9` or `/backup ui` (single-player). The UILib node-based **TimeTree screen** is the only client UI and is available on 1.20.1 (UILib 0.3.6), 1.21.1 (UILib 9.0.0) 26.3 (UILib 22.1.0) and 26.4 (UILib 23.2.0); 1.21.4 has no UILib build and is command/chat only. Without UILib the client shows a chat hint and commands still work. The tree is read-only below permission level 2 (list/status); create/restore/rename/delete/verify are disabled client-side and re-checked by the server. A second key binding (unbound by default) creates a snapshot with the default timestamp title without opening the tree. The config screen opens from the tree's Config button.
* **Standalone CLI**: Because the engine is pure Java, the mod Jar can be run from the command line outside of Minecraft to inspect, compact, heal, or roll back worlds offline.

#### Deliberate Limitations (What it *Doesn't* Do)
* **External Edits**: If you edit the world with the mod disabled or with an external tool, the mod detects it (via a `level.dat` SHA-256 hash check) and logs a warning, but won't re-scan the whole world to fix the gap.
* **Extra-file defaults (`backup.copyJson=false`)**: `backup.copyJson` remains the compatibility switch and is off by default. Current defaults capture only JSON and exclude `datapacks/`, `serverconfig/`, and `generated/`. Pre-backfill TOML inspection distinguishes missing keys from legacy `copyJson=true` (keeping JSON-only defaults without auto-adding SNBT); invalid rules disable extra capture on cold start and preserve the last valid policy on hot reload. Multi-file restores run through a persistent checksum-verified journal (`extra/restore.tx`) that resumes idempotently before world load opens and is protected from GC; incremental scans use a `WatchService` + nanosecond stat/ctime/racy-clean cache (`ExtraFileTracker`).

## Licensing

- Project license: **LGPL-3.0-only**. `LICENSE` carries the LGPLv3 text.
- Third-party dependencies: zstd-jni (BSD-2-Clause) is embedded. ForgeConfigAPIPort (MPL-2.0) is a required Fabric runtime dependency; UILib (Apache-2.0) is an optional client-side dependency. None are embedded; keep their notices when redistributing.

## Future Work (v1+)

Not part of v0:

- Restore entry from the world list / offline snapshot selection.
- 26.x port.
