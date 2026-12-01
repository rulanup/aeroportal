package com.aeroportal.compat;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 这组测试的价值是"没有 Sable 时不能崩"，而不是"能连上 Sable"。
 *
 * <p>单测 classpath 里没有 Sable（build.gradle 也不允许为它加依赖），所以这里
 * 断言的全是降级路径：探测失败要安静地返回 false / empty，而不是抛异常把
 * 传送与渲染路径带崩。真正的连通性验证只能等有 Sable 的整合包环境做手动验证。
 */
class SableCompatTest {

    @Test
    void testIsAvailableIsFalseWithoutSable() {
        // 描述的是"当前测试环境没有 Sable"这一事实。若将来真的把 Sable 加进
        // test 依赖，这条断言要跟着改——它不是"Sable 永远不存在"的断言。
        // 分开写两行而不是把返回值直接接进 assertFalse：
        // 避免依赖 assertDoesNotThrow 的泛型推断 + 自动拆箱，读起来也更直白。
        assertDoesNotThrow(() -> SableCompat.isAvailable(),
                "探测不到 Sable 时必须返回 false，不能抛异常");
        assertFalse(SableCompat.isAvailable(), "测试环境没有 Sable，isAvailable() 应为 false");
    }

    @Test
    void testDescribeIsNeverEmpty() {
        String described = assertDoesNotThrow(SableCompat::describe,
                "describe() 是日志与调试叠加层的输入，不允许抛异常");
        assertNotNull(described);
        assertFalse(described.isBlank(), "describe() 至少要给出 absent，不能是空串");
        // 不用 assertEquals("absent")：只装了 Veil 而没装 Sable 时，实现会返回
        // "absent (veil=...)"，那同样是合法的降级状态。
        assertTrue(described.startsWith("absent"), "没有 Sable 时描述应以 absent 开头，实际：" + described);
    }

    @Test
    void testPoseOfUnknownSubLevelIsEmpty() {
        Optional<?> pose = assertDoesNotThrow(() -> SableCompat.poseOfSubLevel(UUID.randomUUID()),
                "占位实现必须返回 empty，不能抛异常");
        assertTrue(pose.isEmpty(), "未知子层级没有姿态，应返回 empty 让上层按恒等姿态降级");
    }

    @Test
    void testPoseOfNullSubLevelIsEmpty() {
        // 端点 id 可能来自损坏的存档；空 id 也不能把渲染/传送路径炸掉
        Optional<?> pose = assertDoesNotThrow(() -> SableCompat.poseOfSubLevel(null),
                "null id 必须安全返回 empty");
        assertTrue(pose.isEmpty());
    }

    @Test
    void clearPlotPositionIsSilentWhenSableIsAbsent() {
        // 契约：没有 Sable 时它必须什么都不做、也不抛。
        // 为什么值得单独钉：这个方法在**每条传送路径**上被调两次，
        // 一旦它在降级环境里抛异常，整个传送就崩了——而单测环境正好没有 Sable，
        // 正好就是"降级环境"本身。
        assertDoesNotThrow(() -> SableCompat.clearPlotPosition(null),
                "null 实体必须安全返回");
    }
}