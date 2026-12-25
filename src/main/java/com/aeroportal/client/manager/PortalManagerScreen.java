package com.aeroportal.client.manager;

import com.aeroportal.manager.ManagerProtocol;
import com.aeroportal.manager.ManagerProtocol.Action;
import com.aeroportal.manager.ManagerProtocol.End;
import com.aeroportal.manager.ManagerProtocol.Entry;
import com.aeroportal.manager.ManagerProtocol.Filter;
import com.aeroportal.manager.ManagerProtocol.Reply;
import com.aeroportal.manager.PortalNames;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/** A single server-filtered page. Never read the world renderer's portal cache for management. */
public final class PortalManagerScreen extends Screen {
    private static final int TEXT = 0xFFF4ECFF, MUTED = 0xFFC1B3D9, VIOLET = 0xFFCC9CFF;
    private static final int AQUA = 0xFF89E9E0, WARN = 0xFFFFBDAD;
    private ManagerLayout layout;
    private String query = "", draft = "";
    private Filter filter = Filter.ALL;
    private int page, total, serial = -1, timeout, debounce = -1;
    private Action pending;
    private String notice = "";
    private List<Entry> entries = List.of();
    private Entry selected, dialog;
    private UUID token; // Non-null only inside a server-issued deletion preview.
    private boolean canUndo, both;
    private ManagerProtocol.Cavities cavities;
    private int reviewTicks;
    private final List<Row> rows = new ArrayList<>();
    private EditBox search, name;
    private PortalButton undo, refresh, settings, filterButton, previous, next, rename, locate, delete, save, confirm;

    public PortalManagerScreen() {
        super(ui("title"));
    }

    private static Component ui(String key, Object... args) {
        return Component.translatable("manager.aeroportal.ui." + key, args);
    }

    private Component filterLabel() {
        return ui("filter." + filter.name().toLowerCase(Locale.ROOT));
    }

    @Override
    protected void init() {
        ManagerLayout old = layout;
        layout = ManagerLayout.center(width, height);
        if (old != null && old.pageSize() != layout.pageSize()) {
            page = layout.resizedPage(page, old);
            debounce = 0;
        }
        if (dialog != null) {
            initDialog();
            return;
        }
        int x = layout.left(), right = layout.right(), y = layout.y() + 5;
        settings = button(right - 146, y, 72, ui("render"), () -> {
            debounce = 0; // Refresh ownership and the undo window when the player returns.
            minecraft.setScreen(new PortalRenderSettingsScreen(this));
        });
        undo = button(right - 70, y, 48, ui("undo"), () -> send(Action.UNDO, null));
        undo.setTooltip(Tooltip.create(ui("undo_hint")));
        button(right - 18, y, 18, Component.literal("×"), this::onClose).setTooltip(Tooltip.create(Component.translatable("gui.done")));

        y += 24;
        int filterWidth = layout.filterWidth();
        int filterX = right - 60 - filterWidth;
        search = addRenderableWidget(new EditBox(font, x, y, layout.searchWidth(), 18, ui("search")));
        search.setMaxLength(ManagerProtocol.MAX_SEARCH);
        search.setHint(ui("search").copy().withColor(MUTED & 0xFFFFFF));
        search.setValue(query);
        search.setResponder(value -> {
            if (query.equals(value)) return; // EditBox also notifies on cursor movement.
            query = value;
            page = 0;
            debounce = 5;
            updateActions();
        });
        filterButton = button(filterX, y, filterWidth, filterLabel(), () -> {
            Filter[] values = Filter.values();
            filter = values[(filter.ordinal() + 1) % values.length];
            filterButton.setMessage(filterLabel());
            load(0);
        });
        filterButton.setTooltip(Tooltip.create(ui("filter_hint")));
        refresh = button(right - 56, y, 56, ui("refresh"), () -> load(page));

        rows.clear();
        for (int i = 0; i < layout.pageSize(); i++) rows.add(addRenderableWidget(new Row(layout, i)));
        y = layout.bottom() - 18;
        previous = button(x, y, 20, Component.literal("<"), () -> load(page - 1));
        next = button(x + layout.listWidth() - 20, y, 20, Component.literal(">"), () -> load(page + 1));
        previous.setTooltip(Tooltip.create(ui("previous")));
        next.setTooltip(Tooltip.create(ui("next")));
        x = layout.details();
        int step = layout.actionStep();
        rename = button(x, y, step - 3, ui("rename"), () -> {
            draft = selected.name();
            dialog = selected;
            rebuildWidgets();
        });
        locate = button(x + step, y, step - 3, ui("locate"), () -> send(Action.LOCATE, selected.id())).accent();
        locate.setTooltip(Tooltip.create(ui("locate_hint")));
        delete = button(x + 2 * step, y, right - x - 2 * step, ui("delete"), () -> send(Action.PREVIEW_ONE, selected.id())).danger();
        bindRows();
        if (old == null) load(0);
    }

    private PortalButton button(int x, int y, int w, Component text, Runnable action) {
        return addRenderableWidget(new PortalButton(x, y, w, 18, text, action));
    }

    private void bindRows() {
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.visible = i < entries.size();
            if (row.visible) {
                row.entry = entries.get(i);
                row.setMessage(Component.literal(row.entry.label()));
                row.setTooltip(Tooltip.create(Component.literal(row.entry.label() + "\n" + row.entry.id())));
            }
        }
        updateActions();
    }

    private void updateActions() {
        boolean ready = pending == null && debounce < 0;
        search.setEditable(pending == null || pending == Action.LIST);
        settings.active = pending == null;
        filterButton.active = refresh.active = ready;
        undo.active = ready && canUndo;
        previous.active = ready && page > 0;
        next.active = ready && page + 1 < pages();
        rename.active = locate.active = delete.active = ready && selected != null;
        for (Row row : rows) row.active = ready && row.visible;
    }

    private int pages() {
        return Math.max(1, Math.ceilDiv(total, layout.pageSize()));
    }

    private void load(int targetPage) {
        page = targetPage;
        send(Action.LIST, null);
    }

    private void send(Action action, UUID id) {
        if (pending != null) return;
        pending = action;
        debounce = -1; // Every operation requests the current query and GUI page size as well.
        timeout = 200;
        serial = ManagerClient.request(action, id, action == Action.RENAME ? draft.strip() : "",
                action == Action.CONFIRM ? token : null, query, filter, page, layout.pageSize());
        if (dialog != null) dismiss();
        if (serial < 0) failed("unsupported");
        else updateActions();
    }

    private void failed(String reason) {
        pending = null;
        notice = "manager.aeroportal.ui." + reason;
        page = total = 0;
        canUndo = false;
        selected = null;
        entries = List.of();
        bindRows();
    }

    /** The search may have changed, or the screen may have been reopened, while a reply was in flight. */
    public void accept(Reply reply) {
        if (pending == null || reply.serial() != serial || reply.action() != pending) return;
        pending = null;
        if (reply.action() == Action.LOCATE && reply.target() != null) {
            ManagerClient.locate(reply.target());
            return;
        }
        if (debounce >= 0 && reply.action() == Action.LIST) return;
        entries = reply.entries();
        canUndo = reply.canUndo();
        if (debounce < 0) page = reply.page();
        total = reply.total();
        notice = reply.message();
        UUID old = selected == null ? null : selected.id();
        selected = entries.stream().filter(entry -> entry.id().equals(old)).findFirst()
                .orElse(entries.isEmpty() ? null : entries.getFirst());
        if ((reply.action() == Action.PREVIEW_ONE || reply.action() == Action.PREVIEW_PAIR)
                && reply.target() != null && reply.token() != null) {
            dialog = reply.target();
            token = reply.token();
            cavities = reply.cavities();
            both = reply.action() == Action.PREVIEW_PAIR;
            reviewTicks = 8; // A double-click on Delete must not also confirm the new preview.
            rebuildWidgets();
        } else {
            bindRows();
        }
    }

    @Override
    public void tick() {
        if (token != null && reviewTicks > 0 && --reviewTicks == 0) confirm.active = true;
        if (pending != null && --timeout <= 0) failed("timeout");
        if (dialog != null || pending != null) return;
        if (debounce > 0) debounce--;
        if (debounce == 0) load(page);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (dialog == null && x >= layout.left() && x < layout.left() + layout.listWidth()
                && y >= layout.top() && y < layout.bottom()) {
            if (vertical > 0 && previous.active) load(page - 1);
            if (vertical < 0 && next.active) load(page + 1);
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    private int dialogWidth() { return Math.min(width - 20, 368); }
    private int dialogHeight() { return token == null ? 116 : 196; }

    private void initDialog() {
        int x = (width - dialogWidth()) / 2 + 12, y = (height - dialogHeight()) / 2;
        int w = dialogWidth() - 24, half = w / 2 - 2, bottom = y + dialogHeight() - 29;
        button(x, bottom, half, Component.translatable("gui.cancel"), this::dismiss);
        if (token == null) {
            save = button(x + half + 4, bottom, half, ui("save"), () -> send(Action.RENAME, dialog.id())).accent();
            name = addRenderableWidget(new EditBox(font, x, y + 43, w, 19, ui("rename")));
            name.setMaxLength(PortalNames.LIMIT);
            name.setResponder(value -> {
                draft = value;
                save.active = PortalNames.valid(value.strip()) && !value.strip().equals(dialog.name());
            });
            name.setValue(draft);
            name.setHighlightPos(0);
        } else {
            if (dialog.peer() != null) {
                PortalButton one = button(x, y + 85, half, ui("scope_one"), () -> send(Action.PREVIEW_ONE, dialog.id()));
                PortalButton pair = button(x + half + 4, y + 85, half, ui("scope_pair"), () -> send(Action.PREVIEW_PAIR, dialog.id()));
                (both ? pair : one).select();
            }
            confirm = button(x + half + 4, bottom, half, ui(both ? "confirm_pair" : "confirm_one"),
                    () -> send(Action.CONFIRM, dialog.id())).danger();
            confirm.active = reviewTicks == 0;
        }
    }

    @Override
    protected void setInitialFocus() {
        if (dialog != null && token == null) setInitialFocus(name);
        else super.setInitialFocus();
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        boolean handled = super.mouseClicked(x, y, button);
        // Vanilla focuses the clicked widget *after* its callback. A dialog may have replaced it.
        if (handled && getFocused() != null && !children().contains(getFocused())) {
            clearFocus();
            setInitialFocus();
        }
        return handled;
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (dialog != null && token == null && name.isFocused() && save.active
                && (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER)) {
            save.onPress();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    private void dismiss() {
        dialog = null;
        token = null;
        rebuildWidgets();
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override
    public void onClose() {
        if (dialog != null) dismiss();
        else super.onClose();
    }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partial) {
        g.fillGradient(0, 0, width, height, 0x87110B20, 0xB5080712);
        if (dialog != null) {
            drawDialog(g, mouseX, mouseY);
            return;
        }
        int x = layout.left(), y = layout.y(), w = layout.right() - x;
        panel(g, layout.x(), y, layout.width(), layout.height());
        portalGlyph(g, x, y + 7);
        label(g, title, x + 19, y + 10, w - 168, TEXT, mouseX, mouseY);
        g.fill(x, layout.top(), x + layout.listWidth(), layout.bottom() - 21, 0x7A080613);
        g.fillGradient(layout.details(), layout.top(), layout.right(), layout.bottom() - 22, 0xB6281E3F, 0xA5181429);
        if (selected != null) {
            drawDetails(g, mouseX, mouseY);
        } else if (pending == null && debounce < 0) {
            centered(g, ui("empty"), x, layout.top() + 12, layout.listWidth(), MUTED);
            centered(g, ui("hint"), layout.details(), layout.top() + 12, layout.detailWidth(), MUTED);
        }
        centered(g, Component.literal((page + 1) + " / " + pages()), x + 20, layout.bottom() - 13, layout.listWidth() - 40, TEXT);
        boolean waiting = pending != null || debounce >= 0;
        Component status = waiting ? ui("waiting") : notice.isEmpty() ? ui("count", total) : Component.translatable(notice);
        int color = waiting || notice.isEmpty() ? MUTED : notice.contains(".result.") ? AQUA : WARN;
        label(g, status, x, layout.bottom() + 8, w, color, mouseX, mouseY);
    }

    private void drawDetails(GuiGraphics g, int mx, int my) {
        int x = layout.details() + 7, y = layout.top(), w = layout.detailWidth() - 14;
        label(g, Component.literal(selected.label()), x, y + 5, w, TEXT, mx, my);
        label(g, pairStatus(selected), x, y + 17, w, VIOLET, mx, my);
        drawEnd(g, selected.source(), x, y + 30, w, true, mx, my);
        drawEnd(g, selected.destination(), x, y + 30 + layout.endpointHeight(), w, false, mx, my);
    }

    private static Component pairStatus(Entry entry) {
        if (entry.peer() == null) return ui("one_way");
        String peer = entry.peerName().isEmpty() ? shortId(entry.peer()) : entry.peerName() + "  #" + shortId(entry.peer());
        return ui("paired", peer);
    }

    private void drawEnd(GuiGraphics g, End end, int x, int y, int w, boolean source, int mx, int my) {
        int h = layout.endpointHeight(), gap = Math.min(16, h / 4), top = y + h / 2 - 4 - gap;
        int color = source ? VIOLET : AQUA;
        g.fill(x, y, x + w, y + 1, 0x99564673);
        g.fill(x, top, x + 2, top + gap * 2 + 8, color);
        x += 7;
        w -= 7;
        String size = number(end.width()) + " × " + number(end.height());
        int sizeW = Math.min(font.width(size), w / 2);
        Component dim = ui(source ? "from" : "to", dimension(end));
        label(g, dim, x, top, w - sizeW - 4, color, mx, my);
        label(g, Component.literal(size), x + w - sizeW, top, sizeW, TEXT, mx, my);
        if (inside(mx, my, x, top, w - sizeW, 10)) setTooltipForNextRenderPass(Component.literal(end.dimension()));
        label(g, Component.literal(coords(end)), x, top + gap, w, TEXT, mx, my);
        Component frame = end.frame() == null ? ui("fixed") : ui(end.resolved() ? "moving" : "local", shortId(end.frame()));
        label(g, frame, x, top + gap * 2, w, end.resolved() ? MUTED : WARN, mx, my);
        if (end.frame() != null && inside(mx, my, x, top + gap * 2, w, 10)) {
            setTooltipForNextRenderPass(ui(end.resolved() ? "moving" : "local", end.frame().toString()));
        }
    }

    private void drawDialog(GuiGraphics g, int mx, int my) {
        int x = (width - dialogWidth()) / 2, y = (height - dialogHeight()) / 2, w = dialogWidth() - 24;
        panel(g, x, y, dialogWidth(), dialogHeight());
        x += 12;
        label(g, ui(token == null ? "rename" : "review"), x, y + 11, w, token == null ? VIOLET : WARN, mx, my);
        String title = dialog.name().isEmpty() ? dialog.label() : dialog.name() + "  #" + shortId(dialog.id());
        label(g, Component.literal(title), x, y + 28, w, TEXT, mx, my);
        if (token == null) {
            label(g, ui("name_hint", draft.length(), PortalNames.LIMIT), x, y + 69, w, MUTED, mx, my);
            return;
        }
        label(g, pairStatus(dialog), x, y + 40, w, MUTED, mx, my);
        label(g, ui("from", location(dialog.source())), x, y + 55, w, VIOLET, mx, my);
        label(g, ui("to", location(dialog.destination())), x, y + 68, w, AQUA, mx, my);
        Component scope = ui(both ? "impact_pair" : dialog.peer() == null ? "impact_last" : "impact_one");
        if (dialog.peer() == null) label(g, ui("scope_one"), x, y + 90, w, MUTED, mx, my);
        label(g, scope, x, y + 111, w, TEXT, mx, my);
        label(g, ui("cavity." + cavities.name().toLowerCase(Locale.ROOT)), x, y + 126, w,
                cavities == ManagerProtocol.Cavities.NONE ? MUTED : WARN, mx, my);
        label(g, ui("restore"), x, y + 141, w, MUTED, mx, my);
    }

    private static String shortId(UUID id) { return id.toString().substring(0, 8); }

    private static String dimension(End end) {
        return switch (end.dimension()) {
            case "minecraft:overworld" -> ui("overworld").getString();
            case "minecraft:the_nether" -> ui("nether").getString();
            case "minecraft:the_end" -> ui("end").getString();
            default -> end.dimension();
        };
    }

    private static String number(double value) {
        if (value == (long) value) return Long.toString((long) value);
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String coords(End end) {
        return number(end.x()) + "  " + number(end.y()) + "  " + number(end.z());
    }

    private static String location(End end) {
        String frame = end.frame() == null ? "" : "  " + ui(end.resolved() ? "moving" : "local", shortId(end.frame())).getString();
        return dimension(end) + "  " + coords(end) + frame;
    }

    private static void panel(GuiGraphics g, int x, int y, int w, int h) {
        g.fill(x + 2, y + 3, x + w + 2, y + h + 3, 0x6607000D);
        g.fillGradient(x, y, x + w, y + h, 0xF41D152E, 0xE9121023);
        g.fillGradient(x + 1, y + 1, x + w - 1, y + 30, 0x8848286F, 0x00220E39);
        g.renderOutline(x, y, w, h, 0xFF614681);
        g.fill(x + 1, y, x + 39, y + 1, 0xFFAC75FF);
        g.fill(x + w - 28, y + h - 1, x + w - 1, y + h, 0xFFAC75FF);
    }

    private static void portalGlyph(GuiGraphics g, int x, int y) {
        g.fill(x + 1, y + 1, x + 11, y + 13, 0xFF9958F4);
        g.fill(x + 3, y, x + 9, y + 14, VIOLET);
        g.fillGradient(x + 3, y + 2, x + 9, y + 12, 0xFF331762, 0xFF7F4AD8);
        g.fill(x + 6, y + 4, x + 7, y + 5, TEXT);
        g.fill(x + 4, y + 8, x + 5, y + 9, VIOLET);
        g.fill(x + 12, y + 1, x + 13, y + 6, AQUA);
        g.fill(x + 10, y + 3, x + 15, y + 4, AQUA);
    }

    private static boolean inside(int mx, int my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private String clip(String value, int width) {
        if (font.width(value) <= width) return value;
        return font.plainSubstrByWidth(value, Math.max(0, width - font.width("…"))) + "…";
    }

    private void label(GuiGraphics g, Component message, int x, int y, int w, int color, int mx, int my) {
        String full = message.getString(), text = clip(full, w);
        g.drawString(font, text, x, y, color, false);
        if (!text.equals(full) && inside(mx, my, x, y, w, 10)) setTooltipForNextRenderPass(message);
    }

    private void centered(GuiGraphics g, Component message, int x, int y, int w, int color) {
        String text = clip(message.getString(), w - 6);
        g.drawString(font, text, x + (w - font.width(text)) / 2, y, color, false);
    }

    private final class Row extends Button {
        private Entry entry;

        Row(ManagerLayout box, int index) {
            super(box.left(), box.row(index), box.listWidth(), box.row(index + 1) - box.row(index) - 2,
                    Component.empty(), b -> selected = entries.get(index), DEFAULT_NARRATION);
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float partial) {
            int x = getX(), y = getY(), center = y + getHeight() / 2;
            boolean current = selected == entry;
            g.fill(x, y, getRight(), getBottom(), current ? 0xEC4B3375 : 0xCB261E38);
            if (current) g.fill(x, y, x + 2, getBottom(), 0xFFC489FF);
            if (active && isHoveredOrFocused()) g.renderOutline(x, y, getWidth(), getHeight(), VIOLET);
            g.drawString(font, clip(entry.label(), getWidth() - 25), x + 7, center - 10, TEXT, false);
            g.drawString(font, clip(dimension(entry.source()), getWidth() - 14), x + 7, center + 2, MUTED, false);
            String direction = entry.peer() == null ? "→" : "↔";
            g.drawString(font, direction, getRight() - font.width(direction) - 5, center - 10, AQUA, false);
        }
    }
}
