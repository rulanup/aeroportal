package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Opt-in observations of real call boundaries. Wall time includes waits; thread CPU
 * time is reported separately when already available from the JVM. No GPU timers,
 * chunk requests, traversal decisions or rendering state changes are made here.
 * Counts/total/max cover the process; percentiles cover the latest 256 samples.
 */
public final class PortalPerformanceDiagnostics {
    public static final String CLIENT_FRAME = "client.frame.wall";
    public static final String CLIENT_RENDER = "client.render.wall";
    public static final String CLIENT_SET_POS = "client.setPos";
    public static final String SERVER_TICK = "server.tick.wall";
    public static final String SERVER_SET_POS = "server.setPos";
    public static final String TARGET_GET_CHUNK = "server.chunk.getChunk.other";
    public static final String VISIBLE_COLLECT = "portal.visible.collect";
    public static final String VISIBLE_SORT = "portal.visible.sort";
    public static final String SECTION_COMPILE_SYNC = "section.compileSync";
    public static final String SECTION_UPLOAD_PENDING = "section.uploadPending";
    public static final String SECTION_UPLOAD = "section.upload";
    public static final String SUBSCRIBE_TOTAL = "subscribe.total";
    public static final String SUBSCRIBE_GET_CHUNK = "subscribe.getChunk";
    public static final String SUBSCRIBE_SERIALIZE = "subscribe.serialize";

    private static final int MAX_SAMPLES = 256;
    private static final int MAX_TIMER_DEPTH = 32;
    private static final int MAX_REPORTS = 12;
    private static final long REPORT_INTERVAL_NANOS = 5_000_000_000L;
    private static final boolean ENV_ENABLED = "1".equals(System.getenv("AEROPORTAL_TRAVERSAL"));
    private static final String TRAVERSAL_PROPERTY = "aeroportal.traversalDiagnostics";
    /** 仅缓存与当前系统属性 String 实例引用配对的解析结果；每次 enabled() 仍读取属性。 */
    private static volatile CachedProperty cachedProperty = new CachedProperty(null, false);
    private static final List<String> PHASES = List.of(
            CLIENT_FRAME, CLIENT_RENDER, CLIENT_SET_POS, SERVER_TICK, SERVER_SET_POS,
            TARGET_GET_CHUNK, VISIBLE_COLLECT, VISIBLE_SORT, SECTION_COMPILE_SYNC,
            SECTION_UPLOAD_PENDING, SECTION_UPLOAD, SUBSCRIBE_TOTAL,
            SUBSCRIBE_GET_CHUNK, SUBSCRIBE_SERIALIZE);
    private static final Map<String, Stats> STATS = createStats();
    private static final ThreadLocal<Timers> TIMERS = ThreadLocal.withInitial(Timers::new);
    private static final AtomicLong DROPPED_TIMERS = new AtomicLong();
    private static final Scope DISABLED_SCOPE = new Scope(null, 0L);
    private static int reports;
    private static long nextReportNanos;

    private PortalPerformanceDiagnostics() {
    }

    /**
     * Same launch switches as PortalTraversalDiagnostics. Disabled calls do not access ThreadLocal or clocks.
     *
     * <p>保留每次动态读取 {@code System.getProperty}（运行时 {@code setProperty}/{@code clearProperty}
     * 立即生效，兼容测试）；仅在属性值返回同一 String 实例时跳过重复的忽略大小写解析。缓存记录与
     * 解析结果打包为单个不可变引用原子替换，避免并发写属性时两个字段短暂错配后长期粘住旧结果。
     */
    public static boolean enabled() {
        if (ENV_ENABLED) return true;
        String value = System.getProperty(TRAVERSAL_PROPERTY);
        CachedProperty cached = cachedProperty;
        if (value == cached.ref()) {
            return cached.parsed();
        }
        CachedProperty next = new CachedProperty(value, Boolean.parseBoolean(value));
        cachedProperty = next;
        return next.parsed();
    }

    private record CachedProperty(String ref, boolean parsed) {}

    /** Returns an opaque same-thread token, or zero when disabled or the bounded stack is full. */
    public static long begin() {
        if (!enabled()) return 0L;
        Timers timers = TIMERS.get();
        if (timers.depth == MAX_TIMER_DEPTH) {
            DROPPED_TIMERS.incrementAndGet();
            return 0L;
        }
        int slot = timers.depth++;
        long token = ++timers.sequence;
        if (token == 0L) token = ++timers.sequence;
        timers.tokens[slot] = token;
        timers.wall[slot] = System.nanoTime();
        timers.cpu[slot] = CpuClock.read();
        timers.scopes[slot] = null;
        return token;
    }

    /** Ends the matching timer, including on exceptional native exits. Unknown phase names never become map keys. */
    public static void end(String phase, long started) {
        if (started == 0L) return;
        Timers timers = TIMERS.get();
        int slot = timers.find(started);
        if (slot < 0) return;
        long wall = System.nanoTime() - timers.wall[slot];
        long cpuNow = CpuClock.read();
        long cpu = timers.cpu[slot] >= 0L && cpuNow >= 0L ? cpuNow - timers.cpu[slot] : -1L;
        timers.clearFrom(slot);
        if (!enabled() || wall < 0L) return;
        synchronized (PortalPerformanceDiagnostics.class) {
            Stats stats = STATS.get(phase);
            if (stats == null) return;
            stats.record(wall, cpu);
        }
        if (CLIENT_FRAME.equals(phase) || SERVER_TICK.equals(phase)) report(phase);
    }

    /**
     * Same-thread scope for try-with-resources. Wrap only the actual portal setPos
     * with CLIENT_SET_POS or SERVER_SET_POS; generic begin/end cannot identify its
     * phase until exit. A scope records both clocks and is idempotently closeable.
     */
    public static Scope scope(String phase) {
        if (!enabled() || !STATS.containsKey(phase)) return DISABLED_SCOPE;
        long started = begin();
        if (started == 0L) return DISABLED_SCOPE;
        Timers timers = TIMERS.get();
        timers.scopes[timers.depth - 1] = phase;
        return new Scope(phase, started);
    }

    /** Read-only context test used by native hooks; disabled calls never access ThreadLocal. */
    public static boolean inScope(String phase) {
        if (!enabled()) return false;
        Timers timers = TIMERS.get();
        for (int i = timers.depth - 1; i >= 0; i--) {
            if (phase != null && phase.equals(timers.scopes[i])) return true;
        }
        return false;
    }

    /** At most twelve reports, at least five seconds apart, shared by client and server in this process. */
    public static void report(String tag) {
        if (!enabled()) return;
        Map<String, ?> values;
        int number;
        synchronized (PortalPerformanceDiagnostics.class) {
            if (reports >= MAX_REPORTS) return;
            long now = System.nanoTime();
            if (nextReportNanos == 0L) {
                nextReportNanos = now + REPORT_INTERVAL_NANOS;
                return;
            }
            if (now - nextReportNanos < 0L) return;
            nextReportNanos = now + REPORT_INTERVAL_NANOS;
            number = ++reports;
            values = snapshotLocked();
        }
        String label = tag == null ? "null" : tag.substring(0, Math.min(96, tag.length()));
        AeroPortals.LOGGER.info("[portal-performance] report={} tag={} {}", number, label, values);
    }

    /** Immutable fixed-key snapshot; cpuCount=0 and cpuTiming=unsupported/disabled mean no CPU measurement. */
    public static synchronized Map<String, ?> snapshot() {
        return snapshotLocked();
    }

    private static Map<String, Stats> createStats() {
        Map<String, Stats> result = new LinkedHashMap<>();
        for (String phase : PHASES) result.put(phase, new Stats());
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, ?> snapshotLocked() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String phase : PHASES) result.put(phase, STATS.get(phase).snapshot());
        result.put("_meta", Map.of(
                "enabled", enabled(),
                "cpuTiming", enabled() ? CpuClock.status() : "diagnostics-disabled",
                "sampleLimit", MAX_SAMPLES,
                "timerDepthLimit", MAX_TIMER_DEPTH,
                "droppedTimers", DROPPED_TIMERS.get(),
                "reports", reports,
                "reportLimit", MAX_REPORTS,
                "percentiles", "latest-256; totals-and-max-process-lifetime"));
        return Collections.unmodifiableMap(result);
    }

    /** Holds one row per retained invocation: wall duration and its optional thread CPU duration. */
    private static final class Stats {
        private final long[] wallSamples = new long[MAX_SAMPLES];
        private final long[] cpuSamples = new long[MAX_SAMPLES];
        private int size;
        private int cursor;
        private long count;
        private long total;
        private long max;
        private long cpuCount;
        private long cpuTotal;
        private long cpuMax;

        private void record(long wall, long cpu) {
            count = add(count, 1L);
            total = add(total, wall);
            max = Math.max(max, wall);
            wallSamples[cursor] = wall;
            cpuSamples[cursor] = cpu;
            if (cpu >= 0L) {
                cpuCount = add(cpuCount, 1L);
                cpuTotal = add(cpuTotal, cpu);
                cpuMax = Math.max(cpuMax, cpu);
            }
            cursor = (cursor + 1) % MAX_SAMPLES;
            size = Math.min(MAX_SAMPLES, size + 1);
        }

        private Map<String, Long> snapshot() {
            long[] wall = Arrays.copyOf(wallSamples, size);
            long[] cpu = new long[size];
            int cpuSize = 0;
            for (int i = 0; i < size; i++) if (cpuSamples[i] >= 0L) cpu[cpuSize++] = cpuSamples[i];
            Arrays.sort(wall);
            Arrays.sort(cpu, 0, cpuSize);
            Map<String, Long> result = new LinkedHashMap<>();
            result.put("count", count);
            result.put("sampleCount", (long) size);
            result.put("totalNanos", total);
            result.put("maxNanos", max);
            result.put("p50Nanos", percentile(wall, size, 50));
            result.put("p95Nanos", percentile(wall, size, 95));
            result.put("cpuCount", cpuCount);
            result.put("cpuSampleCount", (long) cpuSize);
            result.put("cpuTotalNanos", cpuTotal);
            result.put("cpuMaxNanos", cpuMax);
            result.put("cpuP50Nanos", percentile(cpu, cpuSize, 50));
            result.put("cpuP95Nanos", percentile(cpu, cpuSize, 95));
            return Collections.unmodifiableMap(result);
        }

        private static long percentile(long[] sorted, int size, int percentile) {
            return size == 0 ? 0L : sorted[(size * percentile + 99) / 100 - 1];
        }

        private static long add(long value, long delta) {
            return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
        }
    }

    private static final class Timers {
        private final long[] tokens = new long[MAX_TIMER_DEPTH];
        private final long[] wall = new long[MAX_TIMER_DEPTH];
        private final long[] cpu = new long[MAX_TIMER_DEPTH];
        private final String[] scopes = new String[MAX_TIMER_DEPTH];
        private int depth;
        private long sequence;

        private int find(long token) {
            for (int i = depth - 1; i >= 0; i--) if (tokens[i] == token) return i;
            return -1;
        }

        private void clearFrom(int slot) {
            // An enclosing finally also discards unclosed child samples, never a later fake duration.
            Arrays.fill(scopes, slot, depth, null);
            Arrays.fill(tokens, slot, depth, 0L);
            depth = slot;
        }
    }

    /** Lazy: no JVM management calls or global CPU-timing changes while diagnostics are disabled. */
    private static final class CpuClock {
        private static final ThreadMXBean BEAN = bean();

        private static ThreadMXBean bean() {
            try {
                return ManagementFactory.getThreadMXBean();
            } catch (RuntimeException unavailable) {
                return null;
            }
        }

        private static String status() {
            try {
                if (BEAN == null || !BEAN.isCurrentThreadCpuTimeSupported()) return "unsupported";
                return BEAN.isThreadCpuTimeEnabled() ? "available" : "disabled-by-jvm";
            } catch (RuntimeException unavailable) {
                return "unsupported";
            }
        }

        private static long read() {
            try {
                return BEAN != null && BEAN.isCurrentThreadCpuTimeSupported() && BEAN.isThreadCpuTimeEnabled()
                        ? BEAN.getCurrentThreadCpuTime() : -1L;
            } catch (RuntimeException unavailable) {
                return -1L;
            }
        }
    }

    public static final class Scope implements AutoCloseable {
        private final String phase;
        private long started;

        private Scope(String phase, long started) {
            this.phase = phase;
            this.started = started;
        }

        @Override
        public void close() {
            long token = started;
            if (token == 0L) return;
            started = 0L;
            end(phase, token);
        }
    }
}
