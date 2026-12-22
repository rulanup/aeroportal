package com.aeroportal.client.anchor;

import com.aeroportal.anchor.AnchorOptions;
import com.aeroportal.net.AnchorRequest.Action;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class AnchorSettingsScreen extends Screen {
    private int grid = AnchorOptions.grid();
    private int distance = AnchorOptions.distance();
    private boolean clear;

    AnchorSettingsScreen() { super(Component.translatable("anchor.aeroportal.settings")); }

    @Override
    protected void init() {
        int x = width/2 - 139, y = height/2 - 65;
        int i = 0;
        for (int value : AnchorOptions.GRIDS) {
            Component text = value == 0 ? Component.translatable("anchor.aeroportal.free") : Component.literal("1/" + value);
            var button = Button.builder(text, b -> {
                grid = value;
                rebuildWidgets();
            }).bounds(x + i%7*40, y + i/7*23, 38, 20).build();
            button.active = grid != value;
            addRenderableWidget(button);
            i++;
        }
        addRenderableWidget(Button.builder(Component.literal("−"), b -> {
            distance = Math.max(2, distance - 1);
        }).bounds(x, y + 55, 36, 20).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            distance = Math.min(32, distance + 1);
        }).bounds(x + 242, y + 55, 36, 20).build());
        addRenderableWidget(Button.builder(Component.translatable(
                clear ? "anchor.aeroportal.clear_sure" : "anchor.aeroportal.clear"), b -> {
            if (!clear) {
                clear = true;
                rebuildWidgets();
            } else {
                onClose();
                AnchorInput.submit(Action.CLEAR);
            }
        }).bounds(x, y+95, 133, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> {
            AnchorOptions.set(grid, distance);
            AnchorInput.invalidate();
            onClose();
        }).bounds(x+145, y+95, 133, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        super.render(g, mouseX, mouseY, partial);
        g.drawCenteredString(font, title, width/2, height/2 - 88, 0xFFE0C3FF);
        g.drawCenteredString(font, Component.translatable("anchor.aeroportal.depth", distance),
                width/2, height/2 - 4, 0xFFFFDC82);
        g.drawCenteredString(font, Component.translatable("anchor.aeroportal.settings_hint"),
                width/2, height/2 + 18, 0xFFCCD5ED);
    }

    @Override public boolean isPauseScreen() { return false; }
}
