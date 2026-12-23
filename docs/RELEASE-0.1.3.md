# AeroPortal 0.1.3 集成说明

## 构建

使用 Java 21、仓库 Gradle Wrapper、Minecraft 1.21.1 和 NeoForge 21.1.249。完整发行需要这些本地编译依赖，均不提交 Git。

- `libs/create-1.21.1-6.0.10.jar`
- `libs/create-jij/`，从同一 Create 包中取得配套 Flywheel 1.0.6、Ponder 1.0.82 和 Registrate 1.3.0+67。
- `libs/Mekanism-1.21.1-10.7.19.85.jar`
- Gradle 缓存或原项目配置的 Sodium 接口包及 Sable Companion 1.6.0。要使用指定的本地 Sodium 接口包，参照 [Sodium 说明](SODIUM.md)。

```powershell
.\gradlew.bat --offline --max-workers=2 build fullRelease
.\gradlew.bat --offline --max-workers=2 -I scripts/verify-pipes.gradle -PintegrationOnly -PpipeTestDir=build/verification/gt runGameTestServer
```

Linux 用 `./gradlew`。离线构建需要先准备好项目依赖缓存。验收脚本使用独立的世界目录和两个本地模组。不要把验收过滤参数传给正式打包任务。

默认产物为 `build/libs/aeroportal-0.1.3.jar`。发行检查在 `gradle/full-release.gradle`。checkReleaseInputs 缺少必需本地模组时失败，verifyReleaseJar 读取实际归档，核对 TOML、四份 Mixin 配置、注册引用、资源、访问转换器、测试类排除和嵌套依赖。参考实现保留 Sable Companion 接口库。玩家不需要同时安装所有兼容模组。

CI 的无本地模组开发构建需要显式使用 `-PdevelopmentJar=true`，产生带 `-dev` 分类的文件。完整发行任务拒绝开发构建。开发包不能作为完整发行投放。

## 整合边界

- 铁路与管线使用各自的门口索引。主服务端在 PortalLinkManager 就绪后调用 CreateCompat，再启动列车与升降机逻辑。门对变化会同时使管线缓存失效。
- 静态直轨由原生 TrackBlock 建立双端绑定。斜穿弯轨在原生轨道传播结束后也会触发识别，覆盖开门时尚未进入图中的曲线。门洞镜像和清空跳过轨道。RailPortalSavedData 保存跨维与同维双端位置，并在载入时核对归属。
- 同维分侧使用逻辑后半槽位，两端重新汇合时由 Create 生命周期回收。只有两个不同且均有归属的同维分侧实例才需要独立标识。普通冲突不会随机改 UUID。无效候选无法装载乘客。
- 跨维下车和换维仍由 Create 执行。AeroPortal 负责验证目标实例、站立接续、座位重同步和驾驶确认。通用传送与客户端预测排除由 Create 管理的载具和正在交接的玩家。失败或取消会清理待回挂的玩家记录。不会删除非玩家乘客记录。
- 升降机沿用新版 LiftPortalChunks、相机与传送带投影逻辑。原版、Sodium、Sable、YSM 和空间锚路径保留。不同版本的兼容范围见专项文档。

## 管理员迁移

使用 `/aeroportal list` 取得完整链接 UUID。旧版没有所有者的门继续保持管理员保护。权限等级 2 的管理员核实所有权后执行 `/aeroportal assignlegacy <链接UUID> <在线玩家名>`。同组已有任一所有者即拒绝操作。未添加无权限认领或自动推断所有人的路径。建议先在备份副本验证。

## 验收入口

- [列车驾驶探针](../scripts/acceptance/README.md)
- [升降机](CREATE-LIFT.md)
- [跨门管道](PORTAL-PIPES.md)
- [Sodium 兼容](SODIUM.md)

完整发行以同批交付的测试记录为准。旧文档中的测试数量和性能数据仅属于相应的历史版本。