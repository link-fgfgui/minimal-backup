package io.github.linkfgfgui.minimalbackup.client;

import com.daqem.uilib.api.widget.IWidget;
import com.daqem.uilib.gui.component.AbstractComponent;
import com.daqem.uilib.gui.widget.ButtonWidget;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Modal panel for confirmations and for text input, built from 26.3 vanilla widgets. */
final class ConfirmDialog extends AbstractComponent {
    private static final int PANEL_WIDTH = 260;
    private static final int BUTTON_WIDTH = 96;
    private static final int BUTTON_HEIGHT = 18;
    private static final int FIELD_HEIGHT = 18;
    private static final int MAX_INPUT = 48;

    private final Component title;
    private final List<String> lines;
    private final Consumer<String> onConfirm;
    private final Runnable onCancel;
    private final int panelX;
    private final int panelY;
    private final int panelHeight;
    private final EditBox input;

    ConfirmDialog(TimeTreeScreen screen, Component title, Component message, Runnable onConfirm,
            Runnable onCancel) {
        this(screen, title, message, null, value -> onConfirm.run(), onCancel);
    }

    ConfirmDialog(TimeTreeScreen screen, Component title, Component message, String initialInput,
            Consumer<String> onConfirm, Runnable onCancel) {
        super(0, 0, screen.width, screen.height);
        this.title = title;
        this.onConfirm = onConfirm;
        this.onCancel = onCancel;
        Font font = Minecraft.getInstance().font;
        this.lines = wrap(font, message.getString(), PANEL_WIDTH - 20);
        this.panelHeight = 26 + lines.size() * 10
                + (initialInput == null ? 0 : FIELD_HEIGHT + 6) + 30;
        this.panelX = (screen.width - PANEL_WIDTH) / 2;
        this.panelY = (screen.height - panelHeight) / 2;

        if (initialInput != null) {
            input = new EditBox(font, panelX + 10, fieldY(), PANEL_WIDTH - 20, FIELD_HEIGHT,
                    title);
            input.setMaxLength(MAX_INPUT);
            input.setValue(initialInput);
            input.setFocused(true);
        } else {
            input = null;
        }
        addWidget(new ButtonWidget(cancelX(), buttonY(), BUTTON_WIDTH, BUTTON_HEIGHT,
                Component.translatable("minimalbackup.ui.dialog.cancel"),
                button -> this.onCancel.run()));
        addWidget(new ButtonWidget(confirmX(), buttonY(), BUTTON_WIDTH, BUTTON_HEIGHT,
                Component.translatable("minimalbackup.ui.dialog.confirm"),
                button -> confirm()));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick, int parentWidth, int parentHeight) {
        graphics.fill(0, 0, getWidth(), getHeight(), 0x90000000);
        graphics.fill(panelX - 1, panelY - 1, panelX + PANEL_WIDTH + 1,
                panelY + panelHeight + 1, 0xFF4A4A4A);
        graphics.fill(panelX, panelY, panelX + PANEL_WIDTH, panelY + panelHeight, 0xFF141414);

        Font font = Minecraft.getInstance().font;
        graphics.text(font, title, panelX + 10, panelY + 8, 0xFFFFD700, false);
        int y = panelY + 24;
        for (String line : lines) {
            graphics.text(font, line, panelX + 10, y, 0xFFD8D8D8, false);
            y += 10;
        }
        if (input != null) {
            input.extractRenderState(graphics, mouseX, mouseY, partialTick);
        }
    }

    boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (input != null && input.mouseClicked(event, doubleClick)) {
            return true;
        }
        for (IWidget widget : getWidgets()) {
            if (widget.mouseClicked(event, doubleClick)) {
                return true;
            }
        }
        return true;
    }

    boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            onCancel.run();
            return true;
        }
        if (event.isConfirmation()) {
            confirm();
            return true;
        }
        return input != null && input.keyPressed(event);
    }

    boolean charTyped(CharacterEvent event) {
        return input != null && input.charTyped(event);
    }

    private void confirm() {
        onConfirm.accept(input == null ? "" : input.getValue().trim());
    }

    private int cancelX() {
        return panelX + PANEL_WIDTH / 2 - BUTTON_WIDTH - 4;
    }

    private int confirmX() {
        return panelX + PANEL_WIDTH / 2 + 4;
    }

    private int buttonY() {
        return panelY + panelHeight - BUTTON_HEIGHT - 8;
    }

    private int fieldY() {
        return panelY + 24 + lines.size() * 10 + 2;
    }

    /** Breaks at spaces when possible so English stays readable; falls back to chars for CJK. */
    private static List<String> wrap(Font font, String text, int width) {
        List<String> out = new ArrayList<>();
        for (String paragraph : text.split("\n")) {
            String remaining = paragraph.trim();
            while (!remaining.isEmpty()) {
                int fit = remaining.length();
                while (fit > 0 && font.width(remaining.substring(0, fit)) > width) {
                    fit--;
                }
                if (fit <= 0) {
                    fit = 1;
                }
                int cut = fit;
                if (fit < remaining.length()) {
                    int space = remaining.lastIndexOf(' ', fit);
                    if (space > 0) {
                        cut = space;
                    }
                }
                out.add(remaining.substring(0, cut).trim());
                remaining = remaining.substring(cut).trim();
            }
        }
        return out;
    }
}
