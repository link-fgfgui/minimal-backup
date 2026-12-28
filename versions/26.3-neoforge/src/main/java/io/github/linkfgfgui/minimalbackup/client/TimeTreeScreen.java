package io.github.linkfgfgui.minimalbackup.client;

import com.daqem.uilib.api.component.IComponent;
import com.daqem.uilib.gui.AbstractScreen;
import com.daqem.uilib.gui.background.ColorBackground;
import com.daqem.uilib.gui.component.EmptyComponent;
import com.daqem.uilib.gui.component.text.TextComponent;
import com.daqem.uilib.gui.widget.ButtonWidget;
import com.mojang.blaze3d.platform.InputConstants;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import io.github.linkfgfgui.minimalbackup.server.BackupService;
import io.github.linkfgfgui.minimalbackup.server.PermissionsCompat;
import io.github.linkfgfgui.minimalbackup.server.UiBridge;
import io.github.linkfgfgui.minimalbackup.ui.BackupRequest;
import io.github.linkfgfgui.minimalbackup.ui.BackupResponse;
import io.github.linkfgfgui.minimalbackup.ui.SnapshotMeta;
import io.github.linkfgfgui.minimalbackup.ui.UiText;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * UILib 22 time tree: a custom vertical snapshot tree inside the rewritten screen/component API.
 * The tree is only built once the server has answered LIST.
 */
public final class TimeTreeScreen extends AbstractScreen {
    private static final int TREE_X = 10;
    private static final int TREE_Y = 30;
    private static final int BUTTON_WIDTH = 98;
    private static final int GAP = 4;
    private static final int BORDER_LEFT = 9;
    private static final int BORDER_TOP = 18;
    private static final int BORDER_RIGHT = 9;
    private static final int BORDER_BOTTOM = 9;

    private final List<Snapshot> snapshots = new ArrayList<>();
    private final List<IComponent> dynamic = new ArrayList<>();
    private final List<UiText.Line> statusLines = new ArrayList<>();
    private final List<UiText.Line> notice = new ArrayList<>();
    private EmptyComponent root;
    private EmptyComponent buttonLayer;
    private TreePanel treePanel;
    private ConfirmDialog dialog;
    private ButtonWidget createButton;
    private ButtonWidget restoreButton;
    private ButtonWidget renameButton;
    private ButtonWidget verifyButton;
    private ButtonWidget deleteButton;
    private int footerTop;
    private String selected = "";
    private String pendingSlot = "";
    private BackupRequest.Action pendingAction;

    public TimeTreeScreen() {
        super(Component.translatable("minimalbackup.ui.title"));
    }

    @Override
    protected void init() {
        setBackground(new ColorBackground(0x80101010));
        pendingAction = null;
        pendingSlot = "";
        rebuildAll();
        request(BackupRequest.of(BackupRequest.Action.LIST));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick) {
        // The world is already in the framebuffer here, the GUI is not: a clean cover frame.
        ThumbnailCapture.capturePending();
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public void tick() {
        super.tick();
        updateButtons();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void rebuildAll() {
        if (root != null) {
            removeComponent(root);
        }
        dynamic.clear();
        dialog = null;
        root = new EmptyComponent(0, 0, width, height);
        addComponent(root);
        root.addComponent(new TextComponent(10, 8, this.title, 0xFFFFFF));
        buttonLayer = new EmptyComponent(0, 0, width, height);
        root.addComponent(buttonLayer);
        buttonLayer.addWidget(new ButtonWidget(width - 10 - 60, 6, 60, 18,
                Component.translatable("minimalbackup.config.title"),
                button -> ClientScreens.open(new ConfigScreen(this))));

        int treeWidth = Math.min(width - TREE_X * 2, 480);
        int treeHeight = Math.max(96, height - TREE_Y - 52);
        int innerWidth = treeWidth - BORDER_LEFT - BORDER_RIGHT;
        int innerHeight = treeHeight - BORDER_TOP - BORDER_BOTTOM;
        if (snapshots.isEmpty()) {
            treePanel = null;
            root.addComponent(new TextComponent(TREE_X + BORDER_LEFT, TREE_Y + BORDER_TOP + 8,
                    Component.translatable("minimalbackup.ui.empty"), 0xD8D8D8));
        } else {
            treePanel = new TreePanel(this, TREE_X + BORDER_LEFT, TREE_Y + BORDER_TOP,
                    innerWidth, innerHeight);
            for (SnapshotNodeWidget node : buildNodes()) {
                treePanel.addNode(node);
            }
            treePanel.layoutNodes();
            treePanel.setSelected(selected);
            root.addComponent(treePanel);
        }
        addFooter(treeHeight);
        rebuildStatus();
    }

    private void addFooter(int treeHeight) {
        int first = TREE_Y + treeHeight + 6;
        footerTop = first;
        int second = first + 22;
        createButton = addButton(10, first,
                Component.translatable("minimalbackup.ui.create"), this::askCreate);
        restoreButton = addButton(10 + (BUTTON_WIDTH + GAP), first,
                Component.translatable("minimalbackup.ui.restore"), this::askRestore);
        renameButton = addButton(10 + (BUTTON_WIDTH + GAP) * 2, first,
                Component.translatable("minimalbackup.ui.rename"), this::askRename);
        verifyButton = addButton(10 + (BUTTON_WIDTH + GAP) * 3, first,
                Component.translatable("minimalbackup.ui.verify"), this::askVerify);
        deleteButton = addButton(10, second,
                Component.translatable("minimalbackup.ui.delete"), this::askDelete);
        addButton(10 + (BUTTON_WIDTH + GAP), second,
                Component.translatable("minimalbackup.ui.refresh"),
                () -> request(BackupRequest.of(BackupRequest.Action.LIST)));
        addButton(10 + (BUTTON_WIDTH + GAP) * 2, second,
                Component.translatable("gui.done"), this::onClose);
        updateButtons();
    }

    private ButtonWidget addButton(int x, int y, Component label, Runnable action) {
        return addButton(x, y, BUTTON_WIDTH, label, action);
    }

    private ButtonWidget addButton(int x, int y, int width, Component label, Runnable action) {
        ButtonWidget button = new ButtonWidget(x, y, width, 18, label,
                pressed -> action.run());
        buttonLayer.addWidget(button);
        return button;
    }

    /** Create plus every selected-snapshot action needs OP 2, including read-only verify. */
    private void updateButtons() {
        boolean has = !selected.isEmpty();
        boolean canModify = canModify();
        if (createButton != null) {
            createButton.active = canModify;
        }
        for (ButtonWidget button : new ButtonWidget[]{
                restoreButton, renameButton, verifyButton, deleteButton}) {
            if (button != null) {
                button.active = canModify && has;
            }
        }
    }

    /** The client's synced vanilla permission level; the server re-checks it on every packet. */
    private static boolean canModify() {
        Minecraft client = Minecraft.getInstance();
        return client.player != null && PermissionsCompat.canManage(client.player);
    }

    private void askCreate() {
        if (!canModify()) {
            return;
        }
        openNameDialog(Component.translatable("minimalbackup.ui.dialog.create.title"),
                Component.translatable("minimalbackup.ui.dialog.create.message"),
                Component.translatable("minimalbackup.ui.create.default",
                        ClientOptions.defaultBackupName()).getString(),
                name -> request(new BackupRequest(BackupRequest.Action.CREATE, "", name, false)));
    }

    private void askVerify() {
        if (!canModify()) {
            return;
        }
        request(new BackupRequest(BackupRequest.Action.VERIFY, selected, "", false));
    }

    private void askRename() {
        if (!canModify()) {
            return;
        }
        String slot = selected;
        String current = snapshots.stream()
                .filter(snapshot -> snapshot.slot().equals(slot))
                .map(Snapshot::displayName)
                .filter(name -> !name.isEmpty())
                .findFirst()
                .orElseGet(() -> Component.translatable("minimalbackup.ui.create.default",
                        ClientOptions.defaultBackupName()).getString());
        openNameDialog(Component.translatable("minimalbackup.ui.dialog.rename.title"),
                Component.translatable("minimalbackup.ui.dialog.rename.message"),
                current,
                name -> request(new BackupRequest(BackupRequest.Action.RENAME, slot, name, false)));
    }

    /** Human label for a slot: its name when set, otherwise the generation. */
    private String label(String slot) {
        return snapshots.stream()
                .filter(snapshot -> snapshot.slot().equals(slot))
                .map(snapshot -> snapshot.displayName().isEmpty()
                        ? Component.translatable("minimalbackup.ui.tip.generation",
                                snapshot.generation()).getString()
                        : snapshot.displayName())
                .findFirst()
                .orElse(slot);
    }

    private void rebuildStatus() {
        for (IComponent component : new ArrayList<>(dynamic)) {
            root.removeComponent(component);
        }
        dynamic.clear();
        int maxWidth = Math.max(40, width - 20);
        for (int i = 0; i < statusLines.size() && i < 3; i++) {
            UiText.Line line = statusLines.get(i);
            Component text = line.literal()
                    ? Component.literal(String.valueOf(line.args().get(0)))
                    : Component.translatable(line.key(), line.args().toArray());
            TextComponent component = new TextComponent(10, 18 + i * 9,
                    Component.literal(fit(text.getString(), maxWidth)),
                    line.error() ? 0xFF7070 : 0xD8D8D8);
            dynamic.add(component);
            root.addComponent(component);
        }
    }

    private String fit(String text, int maxWidth) {
        if (getFont().width(text) <= maxWidth) {
            return text;
        }
        String cut = text;
        while (!cut.isEmpty() && getFont().width(cut + "...") > maxWidth) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut + "...";
    }

    private void setStatus(List<UiText.Line> lines) {
        statusLines.clear();
        statusLines.addAll(lines);
        queue(this::rebuildStatus);
    }

    private List<SnapshotNodeWidget> buildNodes() {
        Map<String, Snapshot> bySlot = new LinkedHashMap<>();
        for (Snapshot snapshot : snapshots) {
            bySlot.put(snapshot.slot(), snapshot);
        }
        Map<String, SnapshotNodeWidget> widgets = new LinkedHashMap<>();
        for (Snapshot snapshot : snapshots) {
            SnapshotNodeWidget parent = null;
            String parentSlot = snapshot.parentSlot();
            if (!parentSlot.isEmpty() && !parentSlot.equals(snapshot.slot())) {
                parent = widgets.get(parentSlot);
            }
            int depth = parent == null ? 0 : Math.min(8, parent.depth() + 1);
            SnapshotNodeWidget widget = new SnapshotNodeWidget(snapshot, parent, depth);
            widgets.put(snapshot.slot(), widget);
        }
        return new ArrayList<>(widgets.values());
    }

    void select(Snapshot snapshot) {
        selected = snapshot.slot();
        notice.clear();
        if (treePanel != null) {
            treePanel.setSelected(selected);
        }
        setStatus(List.of(UiText.literal(selected + "  " + label(selected), false)));
        updateButtons();
    }

    private void clearSelection() {
        selected = "";
        notice.clear();
        if (treePanel != null) {
            treePanel.setSelected("");
        }
        setStatus(List.of());
        updateButtons();
    }

    private void request(BackupRequest request) {
        if (pendingAction != null) {
            // One request at a time: every create ends in a full world save on the server thread,
            // so a stack of them stalls the tick (a 100-create burst tripped the watchdog).
            return;
        }
        pendingAction = request.action();
        pendingSlot = request.slot();
        UiBridge.sendRequest(request);
        if (request.action() != BackupRequest.Action.LIST) {
            setStatus(List.of(UiText.key("minimalbackup.ui.working")));
        }
    }

    /** Called by the loader client handler with the service result. */
    public void acceptResponse(BackupResponse response) {
        BackupRequest.Action action = pendingAction;
        String slot = pendingSlot;
        pendingAction = null;
        pendingSlot = "";
        if (action == BackupRequest.Action.LIST && response.ok()) {
            snapshots.clear();
            boolean showTombstones = io.github.linkfgfgui.minimalbackup.config.ConfigHolder
                    .values().bool("ui.showTombstones");
            for (SnapshotMeta meta : response.snapshots()) {
                if (meta.tombstone() && !showTombstones) {
                    continue;
                }
                snapshots.add(meta.toSnapshot());
            }
            snapshots.sort(Comparator.comparingInt(Snapshot::generation));
            if (!selected.isEmpty() && snapshots.stream().noneMatch(s -> s.slot().equals(selected))) {
                selected = "";
            }
            statusLines.clear();
            if (notice.isEmpty()) {
                statusLines.addAll(UiText.lines(BackupRequest.Action.LIST, "", response));
            } else {
                statusLines.addAll(notice);
                notice.clear();
            }
            rebuildAll();
            return;
        }
        if (action == BackupRequest.Action.RESTORE
                && (isRestorePlanCode(response.code(), true, response.ok())
                        || isRestorePlanCode(response.code(), false, response.ok()))) {
            boolean changed = response.code().startsWith("plan-changed|");
            setStatus(List.of());
            openRestorePlanDialog(slot, response.code(), changed);
            return;
        }
        if (action == null) {
            setStatus(List.of(UiText.literal(response.message(), !response.ok())));
            return;
        }
        setStatus(UiText.lines(action, slot, response));
        if (response.ok() && action != BackupRequest.Action.RESTORE
                && action != BackupRequest.Action.STATUS
                && action != BackupRequest.Action.DISARM) {
            notice.clear();
            notice.addAll(statusLines);
            request(BackupRequest.of(BackupRequest.Action.LIST));
        }
    }

    private void askRestore() {
        if (!canModify()) {
            return;
        }
        request(new BackupRequest(BackupRequest.Action.RESTORE, selected, "", false));
    }

    private static boolean isRestorePlanCode(String code, boolean preview, boolean ok) {
        if (code == null) {
            return false;
        }
        return preview ? (ok && code.startsWith("preview|"))
                : (!ok && code.startsWith("plan-changed|"));
    }

    private void openRestorePlanDialog(String slot, String code, boolean changed) {
        String[] parts = code.split("\\|", 4);
        String mode = parts.length > 1 ? parts[1] : "";
        String token = parts.length > 2 ? parts[2] : "";
        String reason = parts.length > 3 ? parts[3] : "";
        Component body;
        if ("IN_PROCESS".equals(mode)) {
            body = Component.translatable("minimalbackup.ui.dialog.restore.message.in_process",
                    label(slot));
        } else if ("EXTERNAL".equals(mode)) {
            body = reason.isEmpty()
                    ? Component.translatable("minimalbackup.ui.dialog.restore.message.external",
                            label(slot))
                    : Component.translatable(
                            "minimalbackup.ui.dialog.restore.message.external_fallback",
                            label(slot), reason);
        } else {
            body = Component.translatable("minimalbackup.ui.dialog.restore.message", label(slot));
        }
        if (changed) {
            body = Component.translatable("minimalbackup.ui.dialog.restore.changed", body);
        }
        openDialog(Component.translatable("minimalbackup.ui.dialog.restore.title"),
                body,
                () -> request(new BackupRequest(BackupRequest.Action.RESTORE, slot, token, true)));
    }

    private void askDelete() {
        if (!canModify()) {
            return;
        }
        String slot = selected;
        openDialog(Component.translatable("minimalbackup.ui.dialog.delete.title"),
                Component.translatable("minimalbackup.ui.dialog.delete.message"),
                () -> request(new BackupRequest(BackupRequest.Action.DELETE, slot, "", false)));
    }

    private void openDialog(Component title, Component message, Runnable onConfirm) {
        closeDialog();
        dialog = new ConfirmDialog(this, title, message,
                () -> {
                    closeDialog();
                    onConfirm.run();
                }, this::closeDialog);
        root.addComponent(dialog);
    }

    private void openNameDialog(Component title, Component message, String initial,
            Consumer<String> onConfirm) {
        closeDialog();
        dialog = new ConfirmDialog(this, title, message, initial,
                value -> {
                    closeDialog();
                    onConfirm.accept(value);
                }, this::closeDialog);
        root.addComponent(dialog);
    }

    private void closeDialog() {
        if (dialog != null) {
            root.removeComponent(dialog);
            dialog = null;
        }
    }

    boolean hasDialog() {
        return dialog != null;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (dialog != null) {
            dialog.mouseClicked(event, doubleClick);
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && treePanel != null
                && treePanel.contains(event.x(), event.y())) {
            SnapshotNodeWidget node = treePanel.nodeAt(event.x(), event.y());
            if (node != null) {
                select(node.snapshot());
            } else if (!selected.isEmpty()) {
                clearSelection();
            }
            return true;
        }
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && !selected.isEmpty()
                && event.y() < footerTop) {
            clearSelection();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (dialog != null) {
            return true;
        }
        if (treePanel != null && treePanel.contains(mouseX, mouseY) && scrollY != 0) {
            treePanel.scroll(-scrollY * 12);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (dialog != null) {
            return dialog.keyPressed(event);
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (dialog != null) {
            return dialog.charTyped(event);
        }
        return super.charTyped(event);
    }

    @Override
    public void onClose() {
        TreeUi.closed(this);
        super.onClose();
    }

    private void queue(Runnable action) {
        Minecraft.getInstance().execute(() -> {
            if (ClientScreens.current() == this) {
                action.run();
            }
        });
    }
}
