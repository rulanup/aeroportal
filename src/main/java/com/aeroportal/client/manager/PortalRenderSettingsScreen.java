package com.aeroportal.client.manager;

import com.aeroportal.AeroPortals;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import static com.aeroportal.config.AeroPortalsConfig.*;

/** Edit only graphics options of the common spec. No config mutation until Save. */
public final class PortalRenderSettingsScreen extends Screen {
    private static final String PREFIX = "manager.aeroportal.render.";
    private final Screen parent;
    private int visible, depth, fps;
    private boolean particles, roll, failed, loaded;
    private int left, top, panelWidth;

    public PortalRenderSettingsScreen(Screen parent) {
        super(text("title"));
        this.parent = parent;
    }

    private static Component text(String key, Object... args) {
        return Component.translatable(PREFIX + key, args);
    }

    @Override
    protected void init() {
        panelWidth = Math.min(374, width - 12);
        left = (width - panelWidth) / 2;
        top = (height - 212) / 2;
        int x = left + 12, y = top + 36, w = panelWidth - 24;
        if (!SPEC.isLoaded()) {
            addRenderableWidget(new PortalButton(x, top + 180, w, 20, Component.translatable("gui.back"), this::onClose));
            return;
        }
        if (!loaded) {
            visible = MAX_VISIBLE_PORTALS.get();
            depth = migrateLegacyNestedRenderDepth(NESTED_RENDER_DEPTH.get());
            fps = migrateLegacyAdaptiveMinFps(ADAPTIVE_RECURSION_MIN_FPS.get());
            particles = PORTAL_FACE_PARTICLES.get();
            roll = ENABLE_CAMERA_ROLL.get();
            loaded = true;
        }
        addRenderableWidget(new SettingSlider(x, y, w, "visible", 1, 32, visible, v -> visible = v));
        // Depth 0/1 and FPS 45 are legacy values that the renderer silently migrates.
        addRenderableWidget(new SettingSlider(x, y + 28, w, "depth", 2, 5, depth, v -> depth = v));
        addRenderableWidget(new SettingSlider(x, y + 56, w, "fps", 0, 239, fpsIndex(fps), v -> fps = fpsValue(v)));
        int half = (w - 6) / 2;
        toggle(x, y + 85, half, "particles", particles, () -> particles = !particles);
        toggle(x + half + 6, y + 85, w - half - 6, "roll", roll, () -> roll = !roll);
        int third = (w - 12) / 3;
        addRenderableWidget(new PortalButton(x, top + 180, third, 20, text("defaults"), this::defaults));
        addRenderableWidget(new PortalButton(x + third + 6, top + 180, third, 20,
                Component.translatable("gui.cancel"), this::onClose));
        addRenderableWidget(new PortalButton(x + 2 * third + 12, top + 180, w - 2 * third - 12, 20,
                text("apply"), this::save).accent());
    }

    private void toggle(int x, int y, int w, String key, boolean state, BooleanSupplier change) {
        var button = new PortalButton(x, y, w, 22, toggleText(key, state),
                b -> b.setMessage(toggleText(key, change.getAsBoolean())));
        button.setTooltip(Tooltip.create(text(key + ".tip")));
        addRenderableWidget(button);
    }

    private static Component toggleText(String key, boolean state) {
        return text(key, Component.translatable(state ? "options.on" : "options.off"));
    }

    private void defaults() {
        visible = MAX_VISIBLE_PORTALS.getDefault();
        depth = NESTED_RENDER_DEPTH.getDefault();
        fps = ADAPTIVE_RECURSION_MIN_FPS.getDefault();
        particles = PORTAL_FACE_PARTICLES.getDefault();
        roll = ENABLE_CAMERA_ROLL.getDefault();
        rebuildWidgets();
    }

    private void save() {
        if (!SPEC.isLoaded()) {
            rebuildWidgets();
            return;
        }
        int oldVisible = MAX_VISIBLE_PORTALS.get(), oldDepth = NESTED_RENDER_DEPTH.get();
        int oldFps = ADAPTIVE_RECURSION_MIN_FPS.get();
        boolean oldParticles = PORTAL_FACE_PARTICLES.get(), oldRoll = ENABLE_CAMERA_ROLL.get();
        try {
            apply(visible, depth, fps, particles, roll);
            SPEC.save();
        } catch (RuntimeException error) {
            AeroPortals.LOGGER.warn("Could not save portal rendering options", error);
            if (SPEC.isLoaded()) apply(oldVisible, oldDepth, oldFps, oldParticles, oldRoll);
            failed = true;
            return;
        }
        onClose();
    }

    private static void apply(int visible, int depth, int fps, boolean particles, boolean roll) {
        MAX_VISIBLE_PORTALS.set(visible);
        NESTED_RENDER_DEPTH.set(depth);
        ADAPTIVE_RECURSION_MIN_FPS.set(fps);
        PORTAL_FACE_PARTICLES.set(particles);
        ENABLE_CAMERA_ROLL.set(roll);
    }

    @Override public void onClose() { minecraft.setScreen(parent); }
    @Override public boolean isPauseScreen() { return false; }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        g.fillGradient(0, 0, width, height, 0x98120B27, 0xAC070912);
        g.fill(left, top, left + panelWidth, top + 212, 0xE9121023);
        g.fillGradient(left, top, left + panelWidth, top + 30, 0xBD48286F, 0x00220E39);
        g.fill(left, top, left + panelWidth, top + 2, 0xFFAC75FF);
        g.drawCenteredString(font, title, width / 2, top + 13, 0xFFE7D4FF);
        Component status = text(!SPEC.isLoaded() ? "unavailable" : failed ? "failed" : "local");
        g.drawCenteredString(font, status, width / 2, top + 154,
                failed || !SPEC.isLoaded() ? 0xFFFF96AF : 0xFFB4AACC);
    }

    static int fpsIndex(int fps) { return fps > 45 ? fps - 1 : fps; }
    static int fpsValue(int index) { return index >= 45 ? index + 1 : index; }

    private final class SettingSlider extends AbstractSliderButton {
        private final String key;
        private final int min, max;
        private final IntConsumer change;

        SettingSlider(int x, int y, int w, String key, int min, int max, int current, IntConsumer change) {
            super(x, y, w, 22, Component.empty(), (double) (current - min) / (max - min));
            this.key = key;
            this.min = min;
            this.max = max;
            this.change = change;
            setTooltip(Tooltip.create(text(key + ".tip")));
            updateMessage();
        }

        private int index() { return min + (int) Math.round(value * (max - min)); }
        @Override protected void applyValue() { change.accept(index()); }

        // Keyboard steps should advance one setting, not a single pixel of a 300-pixel track.
        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (keyCode != GLFW.GLFW_KEY_LEFT && keyCode != GLFW.GLFW_KEY_RIGHT)
                return super.keyPressed(keyCode, scanCode, modifiers);
            int next = Math.clamp(index() + (keyCode == GLFW.GLFW_KEY_LEFT ? -1 : 1), min, max);
            value = (double) (next - min) / (max - min);
            applyValue();
            updateMessage();
            return true;
        }

        @Override
        protected void updateMessage() {
            int index = index();
            if (key.equals("fps")) index = fpsValue(index);
            setMessage(text(key, index == 0 ? Component.translatable("options.off") : index));
        }

        @Override
        public void renderWidget(GuiGraphics g, int mx, int my, float partialTick) {
            int x = getX(), y = getY(), w = getWidth();
            int mark = x + 4 + (int) Math.round((w - 8) * value);
            g.fill(x, y, x + w, y + getHeight(), isHoveredOrFocused() ? 0xFF493263 : 0xFF282039);
            g.fill(x + 4, y + 18, x + w - 4, y + 20, 0xFF564868);
            g.fill(x + 4, y + 18, mark, y + 20, 0xFFAC75FF);
            g.fill(mark - 2, y + 16, mark + 2, y + 22, 0xFFE7D4FF);
            g.drawCenteredString(font, getMessage(), x + w / 2, y + 4, 0xFFF4EEFF);
        }
    }
}
