package com.aeroportal.client;

import java.util.Locale;

/**
 * 按<b>递归深度</b>隔离的区段探针。
 *
 * <h2>为什么必须分层</h2>
 * <p>一次主画面帧里，离屏通道会被跑<b>多次</b>（每个可见门一次，嵌套门再各一次）。原来的探针是
 * 六个静态字段，每跑一个通道就覆盖一次，最后留下的是<b>最深那一层</b>的数；而快照里的
 * {@code inFrustum} 却来自最外层。两者并排印出来就成了"857 → 13"这种假读数，
 * 一度被误读成"visibleSections 在绘制前被清空了"。
 *
 * <p>所以每个深度各占一个槽位：{@code depth=1} 是最外层离屏通道（也就是"透过门看进去"那一层），
 * 快照默认读它；更深层的数字单独汇总，用来判断嵌套门是否另有问题。
 *
 * <p><b>为什么深度从 1 开始：</b>{@code PortalRenderHook#renderPortalView} 进入离屏通道前
 * 先自增 {@code renderDepth}，所以主画面是 0、第一层门内是 1。深度 0 不收集区段（主画面走原版），
 * 因此槽位 0 永远为空，只作为越界夹取的落点。
 *
 * <p>纯数据 + 纯函数，可在 JUnit 里直接断言"不同深度互不覆盖"与"越界夹取"。
 */
public final class PortalSectionProbe {

    /** 与 {@code nestedRenderDepth} 的配置上限 4 对齐，多留一格。 */
    public static final int MAX_DEPTH = 5;

    /** 一个深度的区段读数。{@code -1} 表示该深度还没写过。 */
    public record Slot(int inFrustum, int compiled, int drawableSolid, int drawableAny,
                       int visibleAtDraw, int drawn, String center) {

        public static final Slot EMPTY = new Slot(-1, -1, -1, -1, -1, -1, "none");

        public boolean recorded() {
            return inFrustum >= 0 || visibleAtDraw >= 0;
        }

        /** 一行摘要，供快照的 note 段拼装。 */
        public String summary() {
            return String.format(Locale.ROOT, "in=%d/%d/%d/%d draw=%d/%d center=%s",
                    inFrustum, compiled, drawableSolid, drawableAny, visibleAtDraw, drawn, center);
        }
    }

    private static final Slot[] SLOTS = new Slot[MAX_DEPTH];
    private static final Object LOCK = new Object();

    static {
        reset();
    }

    private PortalSectionProbe() {
    }

    /** 深度 → 槽位下标；越界一律夹到合法区间，绝不在渲染线程里抛异常或扩容。 */
    public static int indexOf(int depth) {
        if (depth < 0) {
            return 0;
        }
        return Math.min(MAX_DEPTH - 1, depth);
    }

    /** 收集期写入：进视锥 / 已编译 / solid 可画 / 任一层可画。 */
    public static void recordCollection(int depth, int inFrustum, int compiled,
                                        int drawableSolid, int drawableAny) {
        int i = indexOf(depth);
        synchronized (LOCK) {
            Slot old = SLOTS[i];
            SLOTS[i] = new Slot(inFrustum, compiled, drawableSolid, drawableAny,
                    old.visibleAtDraw(), old.drawn(), old.center());
        }
    }

    /** 绘制期写入：{@code renderSectionLayer} 那一刻的列表长度与真正可提交数。 */
    public static void recordDraw(int depth, int visibleAtDraw, int drawn, String center) {
        int i = indexOf(depth);
        synchronized (LOCK) {
            Slot old = SLOTS[i];
            SLOTS[i] = new Slot(old.inFrustum(), old.compiled(), old.drawableSolid(), old.drawableAny(),
                    visibleAtDraw, drawn, center == null ? "none" : center);
        }
    }

    /** 读取某个深度的读数（未写过返回 {@link Slot#EMPTY}）。 */
    public static Slot slot(int depth) {
        synchronized (LOCK) {
            Slot s = SLOTS[indexOf(depth)];
            return s == null ? Slot.EMPTY : s;
        }
    }

    /** 已记录过的最大深度（-1 表示本帧还没有任何离屏通道写过）。 */
    public static int deepestRecorded() {
        synchronized (LOCK) {
            for (int i = MAX_DEPTH - 1; i >= 0; i--) {
                if (SLOTS[i] != null && SLOTS[i].recorded()) {
                    return i;
                }
            }
            return -1;
        }
    }

    /**
     * 把所有深度里除 {@code outermost} 之外的读数汇总成一行，供快照的 note 段。
     *
     * <p>只列"写过且不是最外层"的深度：没写过的深度列出来只会让 note 变长而没有信息。
     */
    public static String describeInner(int outermost) {
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            for (int i = 0; i < MAX_DEPTH; i++) {
                if (i == indexOf(outermost) || SLOTS[i] == null || !SLOTS[i].recorded()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append('d').append(i).append('[').append(SLOTS[i].summary()).append(']');
            }
        }
        return sb.toString();
    }

    /** 每帧开始（主画面通道发布快照前）清空，避免上一帧的读数冒充本帧。 */
    public static void reset() {
        synchronized (LOCK) {
            for (int i = 0; i < MAX_DEPTH; i++) {
                SLOTS[i] = Slot.EMPTY;
            }
        }
    }
}
