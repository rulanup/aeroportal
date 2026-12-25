package com.aeroportal.client.manager;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** Keep vanilla focus, narration, scrolling labels and activation for the two manager screens. */
final class PortalButton extends Button {
    private boolean selected;
    private int edge = 0xFF645184;
    private int fill = 0xFF32264A;
    private int text = 0xFFE7D4FF;

    PortalButton(int x, int y, int width, int height, Component label, Runnable action) {
        this(x, y, width, height, label, b -> action.run());
    }

    PortalButton(int x, int y, int width, int height, Component label, Button.OnPress action) {
        super(x, y, width, height, label, action, DEFAULT_NARRATION);
    }

    PortalButton accent() {
        edge = 0xFFB787FF;
        fill = 0xFF6536AF;
        text = 0xFFFFFFFF;
        return this;
    }

    void select() {
        selected = true;
        active = false;
        accent();
    }

    PortalButton danger() {
        edge = 0xFFA85571;
        fill = 0xFF50223E;
        text = 0xFFFFC2CE;
        return this;
    }

    @Override
    protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partial) {
        int x = getX(), y = getY();
        boolean lit = active || selected;
        boolean highlighted = active && isHoveredOrFocused();
        graphics.fill(x, y, getRight(), getBottom(), lit ? fill : 0xCC211D32);
        if (highlighted) graphics.fill(x, y, getRight(), getBottom(), 0x30EDCAFF);
        graphics.renderOutline(x, y, getWidth(), getHeight(), highlighted ? 0xFFF1E6FF : lit ? edge : 0xFF39304F);
        renderString(graphics, Minecraft.getInstance().font, lit ? text : 0xFF9187A7);
    }
}
