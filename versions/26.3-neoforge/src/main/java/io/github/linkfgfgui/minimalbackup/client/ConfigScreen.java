package io.github.linkfgfgui.minimalbackup.client;

import io.github.linkfgfgui.minimalbackup.config.ConfigHolder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Client config screen, ported to the 26.3 render-state extraction API. */
public final class ConfigScreen extends Screen {
    private final Screen parent;
    private static final String[] BOOLEAN_KEYS = {
            "ui.showTombstones",
    };

    public ConfigScreen(Screen parent) {
        super(Component.translatable("minimalbackup.config.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int left = 12;
        int right = this.width - 112;
        int y = 40;
        for (int i = 0; i < BOOLEAN_KEYS.length; i++) {
            String key = BOOLEAN_KEYS[i];
            addRenderableWidget(Button.builder(label(key),
                    b -> {
                        ConfigHolder.persist(key, !ConfigHolder.values().bool(key));
                        b.setMessage(label(key));
                    }).bounds(right, y + i * 24, 100, 20).build());
        }

        addRenderableWidget(Button.builder(Component.translatable("minimalbackup.ui.done"),
                b -> onClose()).bounds(left, this.height - 28, 80, 20).build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        graphics.text(this.font, this.title, 12, 16, 0xFFFFFFFF, false);
        int y = 40;
        for (String key : BOOLEAN_KEYS) {
            graphics.text(this.font, label(key), 12, y + 6, 0xFFC8C8C8, false);
            y += 24;
        }
        Component hint = Component.translatable("minimalbackup.config.hint");
        int maxWidth = Math.max(80, this.width - 24);
        int hintHeight = this.font.split(hint, maxWidth).size() * this.font.lineHeight;
        int hintY = Math.max(y + 8, this.height - 34 - hintHeight);
        graphics.textWithWordWrap(this.font, hint, 12, hintY, maxWidth, 0xFF9A9A9A, false);
    }

    @Override
    public void onClose() {
        ClientScreens.open(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static Component label(String key) {
        return Component.translatable("minimalbackup.config." + key,
                Component.translatable(ConfigHolder.values().bool(key) ? "minimalbackup.config.on"
                        : "minimalbackup.config.off"));
    }
}
