package com.aeroportal.teleport;

import com.aeroportal.AeroPortals;
import java.util.*;

/**
 * Opt-in, process-bounded event timeline. Timing categories remain separate from corrections.
 *
 * <p><b>预算必须按相分配，不能共用一个全局额度。</b>{@code client.v3_sample} 每 tick、每扇门都打一条，
 * 实测 4.3 秒就吃满 512 条全局额度（2026-12-07 实机日志：13:29:41.626–13:29:45.903 共 512 条，
 * 之后 100 秒里一条都没有），于是<b>真正需要取证的服务端事件（witness / received / rejected /
 * placement_failed / fallback）永远不落盘</b>——每一轮实机复现都因此无法归因。
 * 现在逐 tick 采样相有自己的上限，服务端相位不再被客户端采样饿死；额度耗尽时也会明说一次。
 */
public final class PortalTraversalDiagnostics {
    /** 全局打印上限（含所有相位）。 */
    private static final int LIMIT=8192;
    /** 逐 tick 采样相的独立上限：它每 tick 每扇门一条，必须单独限流。 */
    private static final int SAMPLE_LIMIT=600;
    /** 高频采样相：只用于"看采样长什么样"，不需要整段轨迹。 */
    private static final Set<String> SAMPLE_PHASES=Set.of("client.v3_sample");
    /** 相位种类上限：防御性，避免异常相位名把表撑爆。 */
    private static final int PHASE_KINDS=64;
    private static final Map<String,Long> counts=new LinkedHashMap<>(),latest=new LinkedHashMap<>();
    private static int emitted;
    private static boolean exhaustedReported;
    /** 环境变量在进程内不可变，缓存一次避免每次 enabled() 的 System.getenv key 包装分配。 */
    private static final boolean ENV_TRAVERSAL = "1".equals(System.getenv("AEROPORTAL_TRAVERSAL"));
    private PortalTraversalDiagnostics() { }
    public static boolean enabled() {
        // system property 保留动态读取；关闭时 event() 第一行就返回，不做格式化或装箱。
        return Boolean.getBoolean("aeroportal.traversalDiagnostics") || ENV_TRAVERSAL;
    }
    public static synchronized void event(String phase,long sequence,Object... detail) {
        if(!enabled())return;
        if(!counts.containsKey(phase)&&counts.size()>=PHASE_KINDS)return;
        long seen=counts.merge(phase,1L,Long::sum);latest.put(phase,sequence);
        // 采样相单独限流：计数照记，打印到此为止，把额度留给服务端相位。
        if(SAMPLE_PHASES.contains(phase)&&seen>SAMPLE_LIMIT)return;
        if(emitted>=LIMIT) {
            if(!exhaustedReported) {
                exhaustedReported=true;
                AeroPortals.LOGGER.warn("[portal-traversal] diagnostic budget exhausted after {} events; "
                        + "further events are counted but not printed",LIMIT);
            }
            return;
        }
        emitted++;
        AeroPortals.LOGGER.info("[portal-traversal] phase={} sequence={} {}",phase,sequence,Arrays.toString(detail));
    }
    public static synchronized long count(String phase) { return counts.getOrDefault(phase,0L); }
    public static synchronized long latest(String phase) { return latest.getOrDefault(phase,0L); }
    public static synchronized Map<String,Long> snapshot() { return Map.copyOf(counts); }
    /** 已打印条数（诊断与测试用）。 */
    public static synchronized int emitted() { return emitted; }
}
