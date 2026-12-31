# Tests

Shell-level checks live here. All scripts resolve the repository root themselves, so they can be
run from any directory.

| Script | Checks | Prerequisites |
| --- | --- | --- |
| `test-config-parity.sh` | All configured loader spec builders translate `ConfigSchema`, including string lists; no hard-coded keys | none |
| `test-node-parity.sh` | Every capture mixin exists on all configured nodes with the same logical hooks | none |
| `test-release.sh` | Full and MC-only release selection, invalid tags and stale jars (dry run) | Bash and Python 3 |
| `test-package.sh` | Packaged jars: Forge refmap wiring, Fabric loader floors, mixin configs | Python 3.11+ and all built jars under `build/libs/` |
| `test-hooks.sh` | COW, read capture, restore gate, recursive extra-file restore, namespace isolation, missing-file restore, permission policy against a real Minecraft artifact (H3-H9) | `createMinecraftArtifacts` output + Gradle cache |

The pure-Java engine suite (E0-E17, H0-H2) is compiled and run by `../build.sh`, which also calls
`test-node-parity.sh`.

```bash
./build.sh
./tests/test-config-parity.sh
./tests/test-node-parity.sh
./tests/test-release.sh
./tests/test-package.sh
./tests/test-hooks.sh
```

## 26.3 and 26.4 dedicated server restore regression

Run on both Fabric and NeoForge with a disposable world, the default restore settings and
the EULA accepted by the operator. Use the console or RCON. Wait for the chunk to load
after forcing it.

```text
forceload add 0 0
setblock 0 90 0 diamond_block
scoreboard objectives add mbtest dummy
scoreboard players set probe mbtest 17
save-all flush
backup baseline confirm
backup create original
setblock 0 90 0 emerald_block
scoreboard players set probe mbtest 92
backup create modified
backup restore S1 confirm
```

Use the actual original slot if it differs from S1. Wait for the server to exit, then restart it
with the same world. Verify both commands below succeed with the diamond block and 17 points.

```text
execute if block 0 90 0 minecraft:diamond_block
scoreboard players get probe mbtest
```

Repeat the emerald block and 92 point edits, flush and restore the original again.
Check both values, then issue `stop` and wait for the JVM to exit. Start a fresh JVM
with the same world and verify the values again with `backup status` showing `armed=no`.
This last check detects a restore that served snapshot reads but lost dirty flags during
the dedicated server startup save.
