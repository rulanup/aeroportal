package com.aeroportal.client;

import com.aeroportal.config.AeroPortalsConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 渲染诊断日志的落盘与限频。
 *
 * <p><b>为什么必须限频：</b>快照是"单帧全量"，而渲染是每秒几十上百帧。无脑写会把
 * {@code logs/aeroportal-render-debug.log} 在一分钟内撑到几十 MB，既拖慢主线程，
 * 也让真正想看的那个时刻淹没在噪声里。所以只有两种写入时机：
 * <ul>
 *   <li>玩家显式执行 {@code /aeroportal debug dump} —— 只写下一帧，写完即止；</li>
 *   <li>配置 {@code aeroportal.debugRenderLog=true} —— 自动写，但最多 {@value #AUTO_INTERVAL_MS} 毫秒一次。</li>
 * </ul>
 *
 * <p><b>为什么在帧末写而不是在离屏渲染里写：</b>离屏通道是重入的，一帧内可能走多次；
 * 而快照要描述的是"这一帧最终生效的那次"。所以 {@link PortalRenderHook} 在帧末把快照
 * 交给 {@link #publish(PortalRenderDebug)}，由这里统一决定写不写。
 *
 * <p><b>文件位置</b>：{@code logs/aeroportal-render-debug.log}（游戏目录下的 logs/，
 * 与 latest.log 同级），追加写入，每次用一行 {@code ===== 时间戳 =====} 分隔，
 * 便于连续 dump 多帧后按段阅读。
 */
public final class PortalRenderDebugLogger {

    private static final Logger LOGGER = LoggerFactory.getLogger("aeroportal-debug");

    /** 自动写入的最小间隔（毫秒）。 */
    public static final long AUTO_INTERVAL_MS = 1000L;

    /** 相对游戏目录的日志路径。 */
    public static final String LOG_FILE_NAME = "aeroportal-render-debug.log";

    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private static volatile boolean dumpRequested;
    private static volatile long lastAutoWriteMs = Long.MIN_VALUE;
    private static volatile boolean writeFailureLogged;

    private PortalRenderDebugLogger() {
    }

    /** 请求"下一帧写一份快照"，由 {@code /aeroportal debug dump} 调用。 */
    public static void requestDump() {
        dumpRequested = true;
    }

    /** 是否有一个待写的 dump 请求（诊断与单测用）。 */
    public static boolean isDumpPending() {
        return dumpRequested;
    }

    /**
     * 这一帧有没有必要组装快照。
     *
     * <p>组装快照要遍历整张 ViewArea（1.5 万个区段）判网格覆盖，不是零成本。
     * 没有 dump 请求、也没开自动日志时直接跳过，让探针在正常游戏里是**零开销**的。
     */
    public static boolean wantsSnapshot() {
        return dumpRequested || autoLogEnabled();
    }

    /** 配置未加载时回落到关：诊断日志绝不能因为读不到配置就默认打开。 */
    public static boolean autoLogEnabled() {
        try {
            return AeroPortalsConfig.DEBUG_RENDER_LOG.get();
        } catch (IllegalStateException notLoadedYet) {
            return false;
        }
    }

    /**
     * 决定这一帧要不要写，并执行写入。
     *
     * @param snapshot 本帧快照；{@code null} 表示本帧没有门，直接跳过
     * @return true 表示确实写了一行（调用方据此决定是否提示聊天栏）
     */
    public static boolean publish(PortalRenderDebug snapshot) {
        if (snapshot == null) {
            return false;
        }
        boolean explicit = dumpRequested;
        long now = System.currentTimeMillis();
        boolean auto = !explicit && autoLogEnabled() && now - lastAutoWriteMs >= AUTO_INTERVAL_MS;
        if (!explicit && !auto) {
            return false;
        }
        // 先清标志再写：写失败也不该让 dump 请求永久挂起，否则每次 dump 都会重复触发
        dumpRequested = false;
        lastAutoWriteMs = now;
        write(snapshot);
        if (explicit) {
            announce(snapshot);
        }
        return true;
    }

    /** 纯副作用：追加一段带时间戳分隔的快照。写失败只记一次，绝不抛到渲染线程。 */
    static void write(PortalRenderDebug snapshot) {
        Path path = resolvePath();
        String text = "===== " + LocalDateTime.now().format(TIMESTAMP) + " =====\n" + snapshot.format();
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException failure) {
            if (!writeFailureLogged) {
                writeFailureLogged = true;
                LOGGER.warn("cannot write render debug log to {}", path, failure);
            }
        }
    }

    /** 解析日志路径；解析不到时退回相对路径（游戏目录就是进程工作目录）。 */
    static Path resolvePath() {
        try {
            return Minecraft.getInstance().gameDirectory.toPath().resolve("logs").resolve(LOG_FILE_NAME);
        } catch (Throwable notRunning) {
            return Path.of("logs", LOG_FILE_NAME);
        }
    }

    /** 聊天栏一行摘要：告诉玩家"写完了、写在哪、核心状态是什么"。 */
    static void announce(PortalRenderDebug snapshot) {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.gui == null) {
                return;
            }
            minecraft.gui.getChat().addMessage(Component.literal(
                    "[AeroPortals] render dump -> logs/" + LOG_FILE_NAME + " | " + snapshot.summary()));
        } catch (Throwable ignored) {
            // 聊天栏不可用（早期 tick / 数据生成）时忽略，文件已经写好了
        }
    }

    /** 单测用：重置静态状态，避免用例之间互相污染。 */
    static void resetForTest() {
        dumpRequested = false;
        lastAutoWriteMs = Long.MIN_VALUE;
        writeFailureLogged = false;
    }
}
