package io.github.linkfgfgui.minimalbackup.client;

import com.mojang.authlib.GameProfile;
import io.github.linkfgfgui.minimalbackup.engine.Snapshot;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/** One snapshot node: a 26x26 frame, a cropped skin face, and the selection ring. */
final class SnapshotNodeWidget extends AbstractWidget {
    private static final int SIZE = 30;
    private static final Identifier SELECTION = Identifier.fromNamespaceAndPath(
            "minimalbackup", "textures/gui/selection.png");
    private static final Identifier CREEPER = Identifier.withDefaultNamespace(
            "textures/entity/creeper/creeper.png");

    private final Snapshot snapshot;
    private final SnapshotNodeWidget parent;
    private final int depth;
    private boolean selected;

    SnapshotNodeWidget(Snapshot snapshot, SnapshotNodeWidget parent,
            int depth) {
        super(0, 0, SIZE, SIZE, Component.literal(snapshot.slot()));
        this.snapshot = snapshot;
        this.parent = parent;
        this.depth = depth;
    }

    Snapshot snapshot() {
        return snapshot;
    }

    SnapshotNodeWidget parent() {
        return parent;
    }

    int depth() {
        return depth;
    }

    void setSelected(boolean selected) {
        this.selected = selected;
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX,
            int mouseY, float partialTick) {
        int x = getX();
        int y = getY();
        boolean hovered = isMouseOver(mouseX, mouseY);
        if (selected || hovered) {
            graphics.fill(x, y, x + getWidth(), y + SIZE, selected ? 0x804D4000 : 0x403F6080);
        }
        var font = Minecraft.getInstance().font;
        String name = snapshot.slot() + "  " + snapshot.displayName();
        graphics.text(font, font.plainSubstrByWidth(name, Math.max(0, getWidth() - SIZE - 6)),
                x + SIZE + 4, y + (SIZE - font.lineHeight) / 2, selected ? 0xFFFFD700 : 0xFFFFFFFF, true);
        if (selected) {
            graphics.blit(SELECTION, x, y, x + SIZE, y + SIZE, 0.0F, 1.0F, 0.0F, 1.0F);
        }
        graphics.fill(x + 2, y + 2, x + 28, y + 28, 0xFF1B1B1B);
        border(graphics, x + 2, y + 2, 26, 26, selected ? 0xFFFFD700 : 0xFF6A6A6A);
        Face face = face(snapshot.createdBy());
        graphics.blit(face.id(), x + 7, y + 7, x + 23, y + 23,
                face.u0(), face.u1(), face.v0(), face.v1());
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        defaultButtonNarrationText(output);
    }

    private static Face face(String createdBy) {
        if (createdBy != null) {
            int bar = createdBy.indexOf('|');
            if (bar > 0) {
                try {
                    UUID id = UUID.fromString(createdBy.substring(0, bar));
                    String name = createdBy.substring(bar + 1);
                    Optional<PlayerSkin> skin = Minecraft.getInstance().getSkinManager()
                            .get(new GameProfile(id, name)).getNow(Optional.empty());
                    if (skin.isPresent() && skin.get().body() != null) {
                        return new Face(skin.get().body().texturePath(),
                                8.0F / 64.0F, 16.0F / 64.0F, 8.0F / 64.0F, 16.0F / 64.0F);
                    }
                } catch (RuntimeException ignored) {
                    // Fall through to the creeper face.
                }
            }
        }
        return new Face(CREEPER, 8.0F / 64.0F, 16.0F / 64.0F, 8.0F / 32.0F, 16.0F / 32.0F);
    }

    private static void border(GuiGraphicsExtractor graphics, int x, int y, int width, int height,
            int color) {
        graphics.fill(x, y, x + width, y + 1, color);
        graphics.fill(x, y + height - 1, x + width, y + height, color);
        graphics.fill(x, y, x + 1, y + height, color);
        graphics.fill(x + width - 1, y, x + width, y + height, color);
    }

    private record Face(Identifier id, float u0, float u1, float v0, float v1) {
    }
}
