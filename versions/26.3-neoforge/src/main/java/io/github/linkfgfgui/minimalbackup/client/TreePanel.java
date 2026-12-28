package io.github.linkfgfgui.minimalbackup.client;

import com.daqem.uilib.gui.component.AbstractComponent;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Simple vertical tree panel. UILib 22's SkillTreeWidget assumes it owns the whole screen, so the
 * snapshot tree keeps its own tiny layout: one row per snapshot, columns by parent depth.
 */
final class TreePanel extends AbstractComponent {
    private static final int ROW_HEIGHT = 40;
    private static final int COLUMN_WIDTH = 44;
    private static final int MARGIN = 6;

    private final TimeTreeScreen screen;
    private final List<SnapshotNodeWidget> nodes = new ArrayList<>();
    private int scroll;
    private int contentHeight;

    TreePanel(TimeTreeScreen screen, int x, int y, int width, int height) {
        super(x, y, width, height);
        this.screen = screen;
    }

    void addNode(SnapshotNodeWidget node) {
        nodes.add(node);
        // Nodes use screen coordinates. Registering them as UILib children would
        // apply the panel offset again and route clicks through a second path.
    }

    void layoutNodes() {
        int row = 0;
        for (SnapshotNodeWidget node : nodes) {
            int indent = Math.min(node.depth() * COLUMN_WIDTH, Math.max(0, getWidth() - 128));
            node.setX(getTotalX() + MARGIN + indent);
            node.setWidth(Math.max(30, getWidth() - indent - 2 * MARGIN));
            node.setY(getTotalY() + MARGIN + row * ROW_HEIGHT - scroll);
            row++;
        }
        contentHeight = row * ROW_HEIGHT + MARGIN * 2;
    }

    void scroll(double delta) {
        int max = Math.max(0, contentHeight - getHeight());
        scroll = Math.max(0, Math.min(max, scroll + (int) Math.round(delta)));
        layoutNodes();
    }

    boolean contains(double mouseX, double mouseY) {
        return mouseX >= getTotalX() && mouseX < getTotalX() + getWidth()
                && mouseY >= getTotalY() && mouseY < getTotalY() + getHeight();
    }

    SnapshotNodeWidget nodeAt(double x, double y) {
        if (contains(x, y)) {
            for (SnapshotNodeWidget node : nodes) {
                if (node.isMouseOver(x, y)) {
                    return node;
                }
            }
        }
        return null;
    }

    void setSelected(String slot) {
        for (SnapshotNodeWidget node : nodes) {
            node.setSelected(node.snapshot().slot().equals(slot));
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick, int parentWidth, int parentHeight) {
        int x = getTotalX();
        int y = getTotalY();
        graphics.fill(x, y, x + getWidth(), y + getHeight(), 0xC0101010);
        border(graphics, x, y, getWidth(), getHeight(), 0xFF6A6A6A);

        graphics.enableScissor(x, y, x + getWidth(), y + getHeight());
        for (SnapshotNodeWidget node : nodes) {
            SnapshotNodeWidget parent = node.parent();
            if (parent == null) {
                continue;
            }
            int parentX = parent.getX() + 15;
            int parentY = parent.getY() + 15;
            int childX = node.getX() + 15;
            int childY = node.getY() + 15;
            graphics.horizontalLine(Math.min(parentX, childX), Math.max(parentX, childX),
                    parentY, 0xFF6A6A6A);
            graphics.verticalLine(childX, Math.min(parentY, childY), Math.max(parentY, childY),
                    0xFF6A6A6A);
        }

        for (SnapshotNodeWidget node : nodes) {
            if (node.getY() < y + getHeight() && node.getY() + node.getHeight() > y) {
                node.extractRenderState(graphics, mouseX, mouseY, partialTick);
            }
        }
        graphics.disableScissor();

        int maxScroll = Math.max(0, contentHeight - getHeight());
        if (maxScroll > 0) {
            int barHeight = Math.max(20, getHeight() * getHeight() / contentHeight);
            int barY = y + (getHeight() - barHeight) * scroll / maxScroll;
            graphics.fill(x + getWidth() - 4, barY, x + getWidth() - 1, barY + barHeight,
                    0xFFAAAAAA);
        }
    }

    @Override
    public void extractRenderStateBase(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
            float partialTick, int parentWidth, int parentHeight) {
        super.extractRenderStateBase(graphics, mouseX, mouseY, partialTick, parentWidth,
                parentHeight);
        SnapshotNodeWidget hovered = nodeAt(mouseX, mouseY);
        if (hovered != null && !screen.hasDialog()) {
            SnapshotTooltip.draw(graphics, hovered.snapshot(), mouseX, mouseY, screen.height - 48);
        }
    }

    private static void border(GuiGraphicsExtractor graphics, int x, int y, int width, int height,
            int color) {
        graphics.fill(x, y, x + width, y + 1, color);
        graphics.fill(x, y + height - 1, x + width, y + height, color);
        graphics.fill(x, y, x + 1, y + height, color);
        graphics.fill(x + width - 1, y, x + width, y + height, color);
    }
}
