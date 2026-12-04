package com.aeroportal.net;

/**
 * 跨门挖掘的四个阶段。
 *
 * <h2>为什么单独一个顶层枚举而不是塞进 {@link CrossPortalDigPayload}</h2>
 * <p>阶段是<b>语义</b>（开始/进度/中断/完成），而 {@code CrossPortalDiggingService} 的状态机
 * 与客户端预测都要按它分支；把枚举提到包级之后，服务端/客户端不必为了写一个 {@code switch}
 * 去引用一个网络包类型，也让"线上 ordinal"这件事有唯一一处可注解的地方。
 *
 * <h2>线上格式是 {@code ordinal()}，因此只能追加</h2>
 * <p>编码走单字节 ordinal（与 {@code PortalConnectorActionPayload.Action} 同一套约定）。
 * <b>绝不允许在中间插入新值或重排</b>：旧客户端的 {@code START} 会被新服务端读成别的阶段，
 * 表现为"挖了两下突然中断"这种极难复现的分歧。解码端对越界 ordinal 回退到
 * {@link #ABORT}——语义上是"最保守的那个"：任何可疑的阶段都当"停下来"，
 * 不会让服务端在错误阶段里持续扣耐久或继续发进度。
 */
public enum DigPhase {
    /** 按下左键开始挖，服务端在这里建挖掘进度表项并做一次距离/门归属校验。 */
    START,
    /** 挖掘进行中的心跳/进度上报，用于服务端校正速度与累计破坏量。 */
    PROGRESS,
    /** 松手、换手、离开门面或超距：服务端丢弃该次挖掘进度（不落任何方块变化）。 */
    ABORT,
    /** 累计进度达到阈值：由服务端真正落地方块破坏与掉落。 */
    FINISH
}
