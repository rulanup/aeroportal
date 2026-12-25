# 指令、配置与故障排查

[玩家指南](README.md) · [空间锚定器](portals.md) · [机械教程](machines.md) · [模组兼容](compatibility.md) · [English](../en-US/reference.md)

[查故障](#常见故障) · [管理指令](#管理指令) · [配置表](#配置文件) · [收集画面诊断](#收集画面诊断)

## 常见故障

| 现象 | 先这样做 |
| --- | --- |
| 创造栏搜不到「空间锚定器」 | 搜「传送门连接器」，确认模组列表有 Aero Portals。没有时核对 [实例和依赖](README.md#安装与依赖)，检查是否装到了其他实例 |
| 启动报错或无法加入服务器 | 对照两端 `mods/` 中的 AeroPortal 版本和玩法模组，检查实例是否为 NeoForge 1.21.1。查看 `logs/latest.log` 最先出现的缺失依赖或版本冲突。Sodium 只放客户端 |
| 打火石只提示框不完整或门洞被挡 | 对照 [点火图](README.md#用打火石打开第一对门)，补齐四角，清空每一格，点底边朝门洞的面。两端要由同一玩家点燃 |
| 右键没落点、草稿卡住 | 用主手持同一把工具，等服务器确认。半途换了维度就回原维度，换了模式就切回。左键退一步，潜行左键可进设置清空草稿 |
| 只有一边能进入 | 检查是否为单向副本或刚删了一侧。管理员用 `list` 核对是否有相反的两条记录。误删后尽快按 [撤销步骤](portals.md#拆除入口与撤销) 处理 |
| 能看见对面却没有穿越 | 从开口中央走过门面，离开出口再返回。检查落脚处、对侧结构是否可用、两端版本和服务器 `enableCrossDimension`。画面和传送分开控制 |
| 无法编辑老存档里的门 | 检查归属和领地权限。没有所有者的旧门可由管理员用 `assignlegacy` 指定。移动、复制要选固定入口 |
| 装了 Immersive Portals 后点火和编辑失效 | 先核对两端的 `delegateToImmersivePortals` 和 [让位机制](compatibility.md)。旧门不会自动转换成另一模组的门 |
| 内层门发黑，或只画部分门 | 靠近入口等区块补齐。检查 `nestedRenderDepth`、`maxVisiblePortals` 和低帧率降级。只有内层黑时先看帧率，别急着拆门 |
| 门后地形、箱子或船体缺失 | 在入口附近约 24 格内等候，再到目标处查看。远端只同步部分数据。先排除光影，再按 [Sodium 与 Sable 教程](compatibility.md) 检查版本 |
| 过门后方向感不适 | 把本机 `enableCameraRoll` 设为 `false`。它只影响穿门时的画面横滚 |
| 铁轨断开、叫梯失败、机器停转或管线空转 | 分别查 [铁路](machines.md#trains)、[升降机](machines.md#lifts)、[动能](machines.md#kinetics)、[Create 管道](machines.md#pipes) 和 [Mekanism](machines.md#mekanism) 的位置图 |

## 管理指令

服务端 `/aeroportal` 管理指令需要**权限等级 2 或更高**。本机诊断命令 `/aeroportal debug dump` 单独在客户端注册。下文 `<…>` 表示要替换的必填参数，`[…]` 表示可省略的部分，输入时都不要带括号。

### 先找对入口

执行 `/aeroportal list`。每行对应一个**有方向的入口**，依次给出短码、起点维度与坐标、目标维度与坐标、尺寸、可选的 `*cross*` 跨维标记和方括号内的完整入口 UUID。船上坐标可能是结构局部坐标。先看箭头左边是不是你要操作的入口。

```text
示意，实际短码每次生成
1a2b3c4d    A → B    在 A 进入
9abc0123    B → A    在 B 进入
```

- `remove` 和 `settarget` 使用入口 ID。可用唯一的十六进制前缀，通常复制前 8 位即可。忽略大小写和连字符，去掉连字符后允许 1–32 位。提示 `ambiguous id` 时多抄几位，最好用完整 UUID。
- `create` 回显中的 `pair=` 是整组编号。删除时优先用 `list` 的入口 ID。`assignlegacy` 只收完整入口 UUID，不能用短码或组编号。

### 建门、改目标和归属

| 指令 | 用途及影响 |
| --- | --- |
| `/aeroportal create <x1> <y1> <z1> <x2> <y2> <z2> [facing] [dimA] [dimB]` | 生成两扇同向的竖直 2 × 3 固定门，自动双向配对。两组三维坐标分别指定两个门面起始角所在的方块，取各方块中心作为起始角 |
| `/aeroportal settarget <id> <dimension> [x y z]` | 保留选中记录的起点、朝向和尺寸，更改箭头右侧目的地。省略坐标就保留原坐标，给坐标必须给齐三个整数。会删除旧组并重建双向门，单向入口也会变成双向 |
| `/aeroportal assignlegacy <link> <owner>` | 把整组无主记录分配给一名在线玩家。`<link>` 用 `list` 行末完整 UUID，`<owner>` 用玩家名或只匹配一人的选择器。组内任一记录已有主人时拒绝覆盖 |

`create` 和 `settarget` 只接受绝对整数坐标，不接受 `~`、`^` 或小数。`facing` 可填 `north`（默认）、`south`、`east` 或 `west`。省略的维度各自取执行者所在维度，**只写一个维度会指定 A**。用小写维度 ID，例如 `minecraft:overworld`、`minecraft:the_nether`、`minecraft:the_end`。命令按给定位置建门，请先到两处确认安全。

在测试世界中用下面的例子建立主世界与下界的门，并检查两个方向。请按实际地形改坐标。

```mcfunction
/aeroportal create 10 70 10 40 75 30 north minecraft:overworld minecraft:the_nether
/aeroportal list
```

**改目标前先停机、取回门洞设备。** `settarget` 重建后编号会变，原归属也不会自动带到新记录。用 `list` 查新 UUID，按需分配归属。命令 `create` 同样不会自动指定创建者。船载目标保留原坐标系，不建议用世界坐标直接改船载门。

例如要把示意图中的 `A → B` 改为通往末地，可使用 `/aeroportal settarget 1a2b3c4d minecraft:the_end 20 80 20`。先确认末地落点安全，替换成自己的入口 ID。需要把无主记录交给自己时，以玩家身份执行 `/aeroportal assignlegacy <full-link-UUID> @s`。

### 删除指令

> **注意默认范围。** `/aeroportal remove` 默认只删一侧，`/aeroportal remove <id>` 默认删除整组。以下命令没有锚定器的 5 分钟撤销。先停机，取回两侧门洞内的设备和物品。批量清理前请确认存档可恢复。

| 指令 | 影响范围 |
| --- | --- |
| `/aeroportal remove` | 玩家执行。先找准星 8 格内的入口，没命中再找距脚下 6 格内中心最近的入口。只删选中的方向 |
| `/aeroportal remove cascade` | 同样瞄准并连同配对方向一起删除 |
| `/aeroportal remove <id>` 或 `/aeroportal remove <id> cascade` | 按入口 ID 删除整组，包括另一维度的配对方向 |
| `/aeroportal remove <id> unbind` | 只删指定方向。删 `A → B` 后，`B → A` 仍会送人到 A 原位置 |
| `/aeroportal clear <radius>` | 玩家执行。以自身为中心，按三维直线距离选当前维度中门面中心落在半径内的入口，连同各自的配对方向一起删除。半径 0–1024 格，允许小数 |
| `/aeroportal clear` | 玩家执行。选当前维度所有可定位的入口，并删除每个入口的整组。另一端即使在其他维度也会被删 |

## 配置文件

首次启动后，到对应实例的 `config/` 下查找文件。退出客户端或停服再改，保存后重启对应端。联机时，服务端负责通行规则，每名玩家自行设置本机画面。名字含 `common` 的文件在两端各有一份，编辑本机文件不会修改独立服务器的规则。

### 通用配置

`config/aeroportal-common.toml` 的以下键都在 `[aeroportal]` 节内。布尔值用 `true` 或 `false`。

| 键 | 默认值 | 范围及读取端 | 效果 |
| --- | --- | --- | --- |
| `enableCrossDimension` | `true` | 布尔，服务端 | 控制跨维实体传送，跨维管线也检查此项。关闭后同维通行仍可用，已有连接不会因此删除。此项不能用来统一禁用所有跨维机械 |
| `viewRadiusChunks` | `8` | 1–32，客户端 | 参与清理旧视图区块。当前常规远端推送由服务端固定为出口周围 4 区块半径，调大此值不会扩大推送范围 |
| `maxVisiblePortals` | `4` | 1–32，客户端 | 限制一次绘制中透视的门数。降低后同时看多扇门时可能少画一部分 |
| `nestedRenderDepth` | `4` | 0–5，客户端 | 门中门的层数上限。旧配置迁移会把 `0` 和 `1` 修正为 `4`。想减轻绘制负担可先试 `2` |
| `adaptiveRecursionMinFps` | `8` | 0–240，客户端 | 帧率过低时逐步减少嵌套，最低保留外层，回升后恢复。`0` 关闭自适应。旧值 `45` 运行时修正为 `8` |
| `teleportCooldownTicks` | `10` | 1–200，服务端 | 同一实体穿越后的基础冷却，另有出口防反弹判定。走离出口后再返回 |
| `portalFaceParticles` | `false` | 布尔，客户端 | 持续在门面显示紫色粒子 |
| `debugRenderLog` | `false` | 布尔，客户端 | 开启后持续写渲染诊断，每秒至多一次。排查完关闭 |
| `playTeleportSound` | `false` | 布尔，服务端 | 穿越时播放传送音效 |
| `enableCameraRoll` | `true` | 布尔，客户端 | 控制穿越时的镜头横滚和回正 |
| `delegateToImmersivePortals` | `true` | 布尔，两端 | 检出 Immersive Portals 相关模组时让位。两端保持一致。关闭让位也不能保证两套渲染兼容 |

### 锚定器配置

`config/aeroportal-client.toml` 的两个键直接写在文件顶层。也可持锚定器潜行左键调整。

| 键 | 默认值 | 范围 | 效果 |
| --- | --- | --- | --- |
| `anchorGrid` | `2` | 0–64 | 每格等分数。`2` 表示半格，`0` 关闭网格和边缘吸附 |
| `anchorAirDistance` | `5` | 2–32 | 未瞄到方块时的选点距离，单位为格 |

## 收集画面诊断

1. 站在出问题的位置，按 `F3`，记录 `AeroPortal … synced`、Sodium 标记、两端维度及问题出现的方向。
2. 在客户端输入 `/aeroportal debug dump`，让游戏再绘制一帧，然后查看本机 `logs/aeroportal-render-debug.log`。只抓一次无需打开 `debugRenderLog`。
3. 反馈时附上模组版本、复现步骤、截图和相关日志片段。先遮去个人信息、服务器地址和不想公开的坐标。**Iris 仍在开发中**，请说明关闭光影或移除 Iris 后是否还能复现。
