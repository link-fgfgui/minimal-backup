package io.github.linkfgfgui.minimalbackup.server;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import io.github.linkfgfgui.minimalbackup.config.RestartMode;
import io.github.linkfgfgui.minimalbackup.engine.Compactor;
import io.github.linkfgfgui.minimalbackup.engine.ExtraFileStore;
import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import io.github.linkfgfgui.minimalbackup.ui.SnapshotMeta;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/**
 * The single implementation behind both {@code /backup} and the UI packets. Callers supply
 * permissions and identity; the service performs the operation and returns a structured result
 * whose message is suitable for chat and for the GUI.
 */
public final class BackupService {
    /** Vanilla permission level required for every action that changes the vault or world. */
    public static final int REQUIRED_PERMISSION = 2;
    public static final String PERMISSION_MESSAGE =
            "Minimal Backup: permission level " + REQUIRED_PERMISSION + " required";
    private static final long CONFIRM_TTL_MILLIS = 5L * 60_000L;
    private static final Map<String, PendingConfirm> PENDING_CONFIRMS = new ConcurrentHashMap<>();

    private record PendingConfirm(String slot, String token, long expiresAt) {
    }

    static void clearPendingConfirmsForTest() {
        PENDING_CONFIRMS.clear();
    }

    private BackupService() {
    }

    /** Listing and status do not touch the vault, so they stay open to every player. */
    public static boolean isReadOnly(BackupRequest.Action action) {
        return action == BackupRequest.Action.LIST
                || action == BackupRequest.Action.STATUS;
    }

    /**
     * Packet entry authorization. Read-only requests are always allowed; everything else needs
     * {@link #REQUIRED_PERMISSION}. Denials are logged once per request; the caller decides
     * whether to disconnect.
     */
    public static boolean isAllowed(ServerPlayer player, BackupRequest.Action action) {
        if (isReadOnly(action) || (player != null && PermissionsCompat.canManage(player))) {
            return true;
        }
        Log.LOGGER.warn("minimalbackup: denied {} for {} ({})", action,
                player == null ? "<unknown>" : player.getName().getString(),
                player == null ? "<unknown>" : player.getUUID());
        return false;
    }

    public static BackupResponse handle(MinecraftServer server, BackupRequest request) {
        return handle(server, request, "");
    }

    public static BackupResponse handle(MinecraftServer server, BackupRequest request,
                                        String actorKey) {
        return switch (request.action()) {
            case LIST -> list(server);
            case CREATE -> create(server, request.name(), "");
            case RESTORE -> restore(server, request.slot(), request.confirm(), request.name(),
                    actorKey);
            case DELETE -> delete(server, request.slot());
            case RENAME -> rename(server, request.slot(), request.name());
            case VERIFY -> verify(server, request.slot());
            case GC -> gc(server, request.confirm());
            case BASELINE -> baseline(server, request.confirm());
            case STATUS -> status(server);
            case DISARM -> disarm(server);
        };
    }

    public static BackupResponse list(MinecraftServer server) {
        try {
            BackupRuntime runtime = runtime(server);
            List<SnapshotMeta> snapshots = new ArrayList<>();
            for (Snapshot snapshot : runtime.snapshots()) {
                snapshots.add(SnapshotMeta.from(snapshot));
            }
            return BackupResponse.ok(snapshots.size() + " snapshot(s)", snapshots);
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("list", "List failed: " + e.getMessage());
        }
    }

    public static BackupResponse create(MinecraftServer server, String name, String createdBy) {
        if (!ConfigHolder.values().bool("backup.triggerOnManual")) {
            return BackupResponse.fail("manual-disabled",
                    "Manual snapshots are disabled (backup.triggerOnManual=false)");
        }
        try {
            BackupRuntime runtime = runtime(server);
            // Flush queued chunk writes before the checkpoint.
            server.saveEverything(true, true, true);
            Snapshot snapshot = runtime.createSnapshot("manual", name, createdBy);
            return BackupResponse.ok("Created " + snapshot.slot()
                    + " entries=" + snapshot.entryCount()
                    + " logical=" + snapshot.logicalBytes()
                    + " physical=" + snapshot.physicalBytes(), List.of(SnapshotMeta.from(snapshot)));
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("create", "Create failed: " + e.getMessage());
        }
    }

    /** Injectable collaboration layer for {@link #restore(RestoreGateway, String, boolean)}. */
    interface RestoreGateway<P> {
        boolean isSingleplayer();

        boolean isSingleplayerOwner(P player);

        boolean hasRestarter();

        /**
         * Returns {@code null} when in-process restart preflight succeeds, or a human-readable
         * reason why in-process replacement cannot run safely.
         */
        String preflightInProcessReason();

        boolean isRestoreActive() throws IOException;

        void validateBeforeFlush(String slot) throws IOException;

        default ExtraFileStore.RestorePreview extraFilePreview(String slot) throws IOException {
            return new ExtraFileStore.RestorePreview(ExtraFileStore.Coverage.OFF, 0, 0, 0, 0,
                    0, List.of(), false, "off");
        }

        default String restoreWorldIdentity() throws IOException {
            return "";
        }

        void saveEverything();

        Snapshot prepareRestore(String slot) throws IOException;

        default Snapshot prepareRestore(String slot, String extraFingerprint) throws IOException {
            return prepareRestore(slot);
        }

        List<P> players();

        boolean isConnected(P player);

        boolean supportsHold(P player);

        boolean sendSignal(P player, String slot);

        void disconnect(P player, Component reason);

        boolean scheduleRestart();

        boolean hold(List<P> players, String slot);

        void closeHold();

        void haltServer();
    }

    public static BackupResponse restore(MinecraftServer server, String slot, boolean confirm) {
        return restore(server, slot, confirm, "", "");
    }

    public static BackupResponse restore(MinecraftServer server, String slot, boolean confirm,
                                         String expectedPlanToken, String actorKey) {
        // Scope confirmations to one server lifetime, including the actor-less local API.
        String actor = System.identityHashCode(server) + ":" + (actorKey == null ? "" : actorKey);
        return restore(new ServerRestoreGateway(server), slot, confirm, expectedPlanToken, actor);
    }

    static <P> BackupResponse restore(RestoreGateway<P> gateway, String slot, boolean confirm) {
        return restore(gateway, slot, confirm, "", "");
    }

    static <P> BackupResponse restore(RestoreGateway<P> gateway, String slot, boolean confirm,
                                      String expectedPlanToken, String actorKey) {
        if (!ConfigHolder.values().bool("restore.restoreMarker")) {
            return BackupResponse.fail("marker-disabled",
                    "Restore requires restore.restoreMarker=true: the world is reloaded");
        }
        if (RestoreSwap.swapping) {
            return BackupResponse.fail("restore-in-progress",
                    "A restore is already in progress");
        }

        // Phase A preflight: resolve the effective restart strategy before flushing or arming.
        RestorePlan plan;
        try {
            if (gateway.isRestoreActive()) {
                return BackupResponse.fail("restore-in-progress",
                        "A restore is already armed and waiting for restart");
            }
            gateway.validateBeforeFlush(slot);
            plan = resolvePlan(gateway, slot, gateway.extraFilePreview(slot));
        } catch (PlanRejectedException rejected) {
            return BackupResponse.fail(rejected.code, rejected.getMessage());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("restore", "Restore failed: " + e.getMessage());
        }

        String actor = actorKey == null ? "" : actorKey;
        if (!confirm) {
            rememberConfirm(actor, plan);
            return new BackupResponse(true, plan.previewCode(), plan.describeForPrompt(), List.of());
        }

        // Re-check strategy consistency between confirmation and execution.
        boolean gui = expectedPlanToken != null && !expectedPlanToken.isEmpty();
        PendingConfirm pending = takeConfirm(actor, slot);
        if ((gui && !expectedPlanToken.equals(plan.token()))
                || (pending != null && !pending.token().equals(plan.token()))) {
            rememberConfirm(actor, plan);
            return new BackupResponse(false, plan.changedCode(),
                    "Restart strategy changed since confirmation. " + plan.describeForPrompt(),
                    List.of());
        }
        boolean confirmedPreview = gui && expectedPlanToken.equals(plan.token())
                || pending != null && pending.token().equals(plan.token());
        if (plan.extraFiles().needsConfirmation() && !confirmedPreview) {
            rememberConfirm(actor, plan);
            return new BackupResponse(false, gui ? plan.changedCode() : "confirm-required",
                    "Review the file impact and confirm again. " + plan.describeForPrompt(),
                    List.of());
        }
        if (pending == null && plan.requiresManualStart() && !gui) {
            rememberConfirm(actor, plan);
            return new BackupResponse(false, "confirm-required",
                    "External restart needs a fresh confirmation. " + plan.describeForPrompt(),
                    List.of());
        }

        if (RestoreSwap.swapping || !RestoreSwap.tryBeginRestore()) {
            return BackupResponse.fail("restore-in-progress",
                    "A restore is already in progress");
        }
        try {
            // Phase A/B: flush, checkpoint, and atomically arm markers. Any failure keeps the
            // old server live and writable without scheduling a restart.
            Snapshot target;
            try {
                if (gateway.isRestoreActive()) {
                    return BackupResponse.fail("restore-in-progress",
                            "A restore is already armed and waiting for restart");
                }
                // D3: flush queued writes before the pre-restore checkpoint.
                gateway.saveEverything();
                gateway.validateBeforeFlush(slot);
                if (plan.extraFiles().coverage() != ExtraFileStore.Coverage.OFF) {
                    RestorePlan refreshed = resolvePlan(gateway, slot,
                            gateway.extraFilePreview(slot));
                    if (!plan.token().equals(refreshed.token())) {
                        rememberConfirm(actor, refreshed);
                        return new BackupResponse(false, refreshed.changedCode(),
                                "The restore impact changed after saving the world. Review and confirm "
                                        + "again. " + refreshed.describeForPrompt(), List.of());
                    }
                }
                target = gateway.prepareRestore(slot, plan.extraFiles().fingerprint());
            } catch (IOException | RuntimeException e) {
                return BackupResponse.fail("restore", "Restore failed: " + e.getMessage());
            }

            // Phase C: markers are committed and writes are suppressed. Notification, hold, and
            // restart scheduling are best-effort; halting the old server is mandatory.
            boolean restarting = false;
            try {
                List<P> players = safePlayers(gateway);
                List<P> held = new ArrayList<>();
                Component reconnect = RestoreHandoff.reconnectMessage();
                switch (plan.effectiveMode()) {
                    case LOCAL_RELOAD -> {
                        // Single player keeps only the host's local connection open across the
                        // stop. LAN guests cannot reopen the integrated server.
                        for (P player : players) {
                            try {
                                if (player == null || !safeIsConnected(gateway, player)) {
                                    continue;
                                }
                                if (gateway.isSingleplayerOwner(player)) {
                                    if (safeSupportsHold(gateway, player)
                                            && safeSendSignal(gateway, player, target.slot())
                                            && safeIsConnected(gateway, player)) {
                                        held.add(player);
                                    }
                                } else {
                                    safeDisconnect(gateway, player, reconnect);
                                }
                            } catch (RuntimeException e) {
                                Log.LOGGER.warn("restore: failed handling local/LAN player: {}",
                                        e.toString());
                            }
                        }
                        if (!held.isEmpty()) {
                            try {
                                gateway.hold(held, target.slot());
                            } catch (RuntimeException e) {
                                Log.LOGGER.warn("restore: failed to hold singleplayer connection: {}",
                                        e.toString());
                                safeCloseHold(gateway);
                            }
                        }
                    }
                    case IN_PROCESS -> {
                        for (P player : players) {
                            try {
                                if (player == null || !safeIsConnected(gateway, player)) {
                                    continue;
                                }
                                boolean signaled = safeSupportsHold(gateway, player)
                                        && safeSendSignal(gateway, player, target.slot());
                                if (signaled && safeIsConnected(gateway, player)) {
                                    held.add(player);
                                } else if (!signaled) {
                                    safeDisconnect(gateway, player, reconnect);
                                }
                            } catch (RuntimeException e) {
                                Log.LOGGER.warn("restore: failed handling player during handoff: {}",
                                        e.toString());
                                safeDisconnect(gateway, player, reconnect);
                            }
                        }
                        try {
                            restarting = gateway.scheduleRestart();
                        } catch (RuntimeException e) {
                            Log.LOGGER.error("restore: cannot schedule restart after arming {}: {}",
                                    target.slot(), e.toString());
                            restarting = false;
                        }
                        if (restarting) {
                            if (!held.isEmpty()) {
                                try {
                                    if (!gateway.hold(held, target.slot())) {
                                        disconnectAll(gateway, held, reconnect);
                                    }
                                } catch (RuntimeException e) {
                                    Log.LOGGER.error("restore: hold failed after scheduling restart: {}",
                                            e.toString());
                                    safeCloseHold(gateway);
                                    disconnectAll(gateway, held, reconnect);
                                }
                            }
                        } else {
                            disconnectAll(gateway, held, reconnect);
                        }
                    }
                    case EXTERNAL -> {
                        // External restarts cannot hold connections across JVM processes. Send
                        // Signal to capable clients so they reuse RestoreReconnect's retry loop
                        // after disconnect, and disconnect everyone cleanly with fallback text.
                        Log.LOGGER.info("restore: armed {} with mode=EXTERNAL; stopping normally. "
                                + "Automatic restart depends on the external supervisor/script.",
                                target.slot());
                        for (P player : players) {
                            try {
                                if (player == null || !safeIsConnected(gateway, player)) {
                                    continue;
                                }
                                if (safeSupportsHold(gateway, player)) {
                                    safeSendSignal(gateway, player, target.slot());
                                }
                                safeDisconnect(gateway, player, reconnect);
                            } catch (RuntimeException e) {
                                Log.LOGGER.warn("restore: external notify/disconnect failed: {}",
                                        e.toString());
                                safeDisconnect(gateway, player, reconnect);
                            }
                        }
                    }
                }
            } catch (RuntimeException e) {
                Log.LOGGER.error("restore: post-arm error for {}; halting server anyway: {}",
                        target.slot(), e.toString());
            } finally {
                try {
                    gateway.haltServer();
                } catch (Throwable t) {
                    Log.LOGGER.error("restore: failed to halt server after arming {}: {}",
                            target.slot(), t.toString());
                }
            }
            if (plan.effectiveMode() == RestorePlan.EffectiveMode.IN_PROCESS && !restarting) {
                String message = "Armed " + target.slot() + " but restart scheduling failed. "
                        + "Start the server manually to finish restoring the snapshot.";
                Log.LOGGER.error("{}", message);
                return new BackupResponse(true, "armed|EXTERNAL", message, List.of());
            }
            return new BackupResponse(true, plan.armedCode(), plan.describeArmedMessage(), List.of());
        } finally {
            RestoreSwap.endRestore();
        }
    }

    private static <P> RestorePlan resolvePlan(RestoreGateway<P> gateway, String slot,
                                                ExtraFileStore.RestorePreview extraFiles)
            throws IOException {
        String worldIdentity = gateway.restoreWorldIdentity();
        if (gateway.isSingleplayer()) {
            return RestorePlan.of(slot, ConfigHolder.values().restartMode(),
                    RestorePlan.EffectiveMode.LOCAL_RELOAD, false, "", worldIdentity, extraFiles);
        }
        RestartMode configured = ConfigHolder.values().restartMode();
        if (configured == RestartMode.EXTERNAL) {
            return RestorePlan.of(slot, configured, RestorePlan.EffectiveMode.EXTERNAL, true, "",
                    worldIdentity, extraFiles);
        }
        String reason = null;
        if (!gateway.hasRestarter()) {
            reason = "in-process restarter is not available on this platform";
        } else {
            try {
                reason = gateway.preflightInProcessReason();
            } catch (RuntimeException e) {
                reason = e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }
        if (reason != null && !reason.isBlank()) {
            if (configured == RestartMode.IN_PROCESS) {
                throw new PlanRejectedException("in-process-unavailable",
                        "Cannot restore with restore.restartMode=IN_PROCESS: " + reason);
            }
            return RestorePlan.of(slot, configured, RestorePlan.EffectiveMode.EXTERNAL, true,
                    reason, worldIdentity, extraFiles);
        }
        return RestorePlan.of(slot, configured, RestorePlan.EffectiveMode.IN_PROCESS, false, "",
                worldIdentity, extraFiles);
    }

    private static final class PlanRejectedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String code;

        PlanRejectedException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static void rememberConfirm(String actor, RestorePlan plan) {
        if (actor.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (PENDING_CONFIRMS.size() > 64) {
            PENDING_CONFIRMS.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        }
        PENDING_CONFIRMS.put(actor, new PendingConfirm(plan.slot(), plan.token(),
                now + CONFIRM_TTL_MILLIS));
    }

    private static PendingConfirm takeConfirm(String actor, String slot) {
        PendingConfirm pending = PENDING_CONFIRMS.remove(actor);
        return pending != null && pending.expiresAt() > System.currentTimeMillis()
                && pending.slot().equals(slot) ? pending : null;
    }

    private static <P> List<P> safePlayers(RestoreGateway<P> gateway) {
        try {
            List<P> players = gateway.players();
            return players == null ? List.of() : new ArrayList<>(players);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore: cannot read player list: {}", e.toString());
            return List.of();
        }
    }

    private static <P> boolean safeIsConnected(RestoreGateway<P> gateway, P player) {
        try {
            return gateway.isConnected(player);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static <P> boolean safeSupportsHold(RestoreGateway<P> gateway, P player) {
        try {
            return gateway.supportsHold(player);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore: capability check failed: {}", e.toString());
            return false;
        }
    }

    private static <P> boolean safeSendSignal(RestoreGateway<P> gateway, P player, String slot) {
        try {
            return gateway.sendSignal(player, slot);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore: signal failed: {}", e.toString());
            return false;
        }
    }

    private static <P> void safeDisconnect(RestoreGateway<P> gateway, P player, Component reason) {
        try {
            gateway.disconnect(player, reason);
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore: disconnect failed: {}", e.toString());
        }
    }

    private static <P> void disconnectAll(RestoreGateway<P> gateway, List<P> players,
                                          Component reason) {
        for (P player : players) {
            safeDisconnect(gateway, player, reason);
        }
    }

    private static <P> void safeCloseHold(RestoreGateway<P> gateway) {
        try {
            gateway.closeHold();
        } catch (RuntimeException e) {
            Log.LOGGER.warn("restore: closeHold failed: {}", e.toString());
        }
    }

    private static final class ServerRestoreGateway implements RestoreGateway<ServerPlayer> {
        private final MinecraftServer server;
        // Each request has its own gateway. Only the confirmed request's capture is scheduled.
        private ServerRestartContext restartContext;

        private ServerRestoreGateway(MinecraftServer server) {
            this.server = server;
        }

        @Override
        public boolean isSingleplayer() {
            return server.isSingleplayer();
        }

        @Override
        public boolean isSingleplayerOwner(ServerPlayer player) {
            //? if >=26.1 {
            /*return server.isSingleplayerOwner(player.nameAndId());
            *///?} else {
            return server.isSingleplayerOwner(player.getGameProfile());
            //?}
        }

        @Override
        public boolean hasRestarter() {
            return RestoreHandoff.hasRestarter();
        }

        @Override
        public String preflightInProcessReason() {
            if (server.isSingleplayer()) {
                return null;
            }
            try {
                restartContext = ServerRestartCoordinator.validateAndCapture(server);
                return null;
            } catch (IOException | RuntimeException e) {
                return e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }

        @Override
        public boolean isRestoreActive() throws IOException {
            BackupRuntime rt = runtime(server);
            return rt.isRestoring() && rt.armedSlot() != null;
        }

        @Override
        public void validateBeforeFlush(String slot) throws IOException {
            runtime(server).validateRestoreTarget(slot);
        }

        @Override
        public ExtraFileStore.RestorePreview extraFilePreview(String slot) throws IOException {
            return runtime(server).previewExtraFiles(slot);
        }

        @Override
        public String restoreWorldIdentity() throws IOException {
            return runtime(server).restoreWorldIdentity();
        }

        @Override
        public void saveEverything() {
            server.saveEverything(true, true, true);
        }

        @Override
        public Snapshot prepareRestore(String slot) throws IOException {
            return runtime(server).prepareRestore(slot);
        }

        @Override
        public Snapshot prepareRestore(String slot, String extraFingerprint) throws IOException {
            return runtime(server).prepareRestore(slot, extraFingerprint);
        }

        @Override
        public List<ServerPlayer> players() {
            return new ArrayList<>(server.getPlayerList().getPlayers());
        }

        @Override
        public boolean isConnected(ServerPlayer player) {
            if (player == null || player.connection == null) {
                return false;
            }
            var getter = RestoreHold.connectionGetter;
            if (getter == null) {
                return true;
            }
            Connection connection = getter.apply(player);
            return connection != null && connection.isConnected();
        }

        @Override
        public boolean supportsHold(ServerPlayer player) {
            return RestoreHandoff.supportsHold(server, player);
        }

        @Override
        public boolean sendSignal(ServerPlayer player, String slot) {
            return RestoreHandoff.sendSignal(server, player, slot);
        }

        @Override
        public void disconnect(ServerPlayer player, Component reason) {
            if (player != null && player.connection != null) {
                player.connection.disconnect(reason);
            }
        }

        @Override
        public boolean scheduleRestart() {
            return RestoreHandoff.restart(server, restartContext);
        }

        @Override
        public boolean hold(List<ServerPlayer> players, String slot) {
            return RestoreHold.hold(server, players, slot);
        }

        @Override
        public void closeHold() {
            RestoreHold.close();
        }

        @Override
        public void haltServer() {
            server.halt(false);
        }
    }

    public static BackupResponse delete(MinecraftServer server, String slot) {
        try {
            runtime(server).deleteSnapshot(slot);
            return BackupResponse.ok("Deleted " + slot + " (tombstone kept so later snapshots stay valid)");
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("delete", "Delete failed: " + e.getMessage());
        }
    }

    public static BackupResponse rename(MinecraftServer server, String slot, String name) {
        try {
            runtime(server).renameSnapshot(slot, name);
            return BackupResponse.ok("Renamed " + slot + " to " + name);
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("rename", "Rename failed: " + e.getMessage());
        }
    }

    public static BackupResponse verify(MinecraftServer server, String slot) {
        try {
            BackupRuntime.VerifyReport report = runtime(server).verify(slot);
            StringBuilder message = new StringBuilder("Verified " + slot + ": targets="
                    + report.targets + " present=" + report.present + " absent=" + report.absent
                    + " passThrough=" + report.passThrough + " failures=" + report.failures);
            for (String error : report.errors) {
                message.append('\n').append("  ").append(error);
            }
            return new BackupResponse(report.failures == 0, report.failures == 0 ? "ok" : "verify",
                    message.toString(), List.of());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("verify", "Verify failed: " + e.getMessage());
        }
    }

    public static BackupResponse gc(MinecraftServer server, boolean confirm) {
        try {
            BackupRuntime runtime = runtime(server);
            if (!confirm) {
                Path root = runtime.snapshotRoot();
                long[] totals = new long[2];
                if (Files.isDirectory(root)) {
                    try (var stream = Files.walk(root)) {
                        stream.filter(Files::isRegularFile).forEach(path -> {
                            try {
                                totals[0]++;
                                totals[1] += Files.size(path);
                            } catch (IOException ignored) {
                                // vanished during the walk
                            }
                        });
                    }
                }
                return BackupResponse.ok("Vault holds " + totals[0] + " files, " + totals[1]
                        + " bytes; run gc confirm to compact");
            }
            Compactor.Report report = runtime.collectGarbage();
            return BackupResponse.ok("GC files=" + report.filesScanned()
                    + " compacted=" + report.filesCompacted()
                    + " deleted=" + report.filesDeleted()
                    + " blocksKept=" + report.blocksKept()
                    + " blocksDropped=" + report.blocksDropped());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("gc", "GC failed: " + e.getMessage());
        }
    }

    public static BackupResponse baseline(MinecraftServer server, boolean confirm) {
        if (!confirm) {
            return BackupResponse.ok("A full baseline reads every region chunk and can stall the "
                    + "server; run baseline confirm in a quiet moment.");
        }
        try {
            FullBaselineImporter.Report report = FullBaselineImporter.run(runtime(server), server);
            return new BackupResponse(report.failures == 0, report.failures == 0 ? "ok" : "baseline",
                    "Full baseline: regions=" + report.regions + " chunksRead=" + report.chunksRead
                            + " chunksPresent=" + report.chunksPresent + " filesRead="
                            + report.filesRead + " filesCaptured=" + report.filesCaptured
                            + " failures=" + report.failures, List.of());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("baseline", "Full baseline failed: " + e.getMessage());
        }
    }

    public static BackupResponse status(MinecraftServer server) {
        try {
            return BackupResponse.ok(runtime(server).statusText());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("status", "Status failed: " + e.getMessage());
        }
    }

    public static BackupResponse disarm(MinecraftServer server) {
        try {
            BackupRuntime runtime = runtime(server);
            String slot = runtime.armedSlot();
            runtime.disarm();
            return BackupResponse.ok("Disarmed " + (slot == null ? "no slot" : slot)
                    + "; coverHits=" + runtime.coverHits());
        } catch (IOException | RuntimeException e) {
            return BackupResponse.fail("disarm", "Disarm failed: " + e.getMessage());
        }
    }

    public static String identity(ServerPlayer player) {
        return player == null ? "" : player.getUUID() + "|" + player.getName().getString();
    }

    private static BackupRuntime runtime(MinecraftServer server) throws IOException {
        return BackupRuntime.init(server.getWorldPath(LevelResource.ROOT));
    }
}
