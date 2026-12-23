# 0.1.3 跨门驾驶专项验收

本目录的 DriveProbe 是单独的客户端测试模组。只在本地空白世界中使用。它会放置方块、改变测试玩家的位置和物品，并在结束后请求退出游戏。

1. 在项目根目录使用 Java 21 和已准备好编译依赖的工作树，执行 `./gradlew -I scripts/acceptance/build-drive.gradle driveProbeJar`。
2. 准备一个独立游戏目录，路径末尾为 `build/verification/<场景名>/client`，其中 `saves/lab` 是新建的 1.21.1 超平坦创造世界，地表在 Y=-60，启用地狱。每个场景使用新的世界。设置 `pauseOnLostFocus:false`。
3. 放入 `build/acceptance/driver/trainprobe.jar`、待验 AeroPortal 和 Create 6.0.10。建议复用验证环境的 Sodium 0.6.13、Sable 1.2.2、Aeronautics 1.2.1 和 Mekanism 10.7.19.85。启动参数为 `--quickPlaySingleplayer lab`，JVM 设置 `-Dtrainprobe=drive013`。使用不同的全新目录，分别加 `-Ddrive.same=true` 验证同维双车厢，或加 `-Ddrive.curve=true` 验证同维单车厢斜穿弯轨。
4. 查看 `DRIVE013` 行。必须有实际铺轨后的成对轨道图、车站组装、控制器接续、双端下车和步行穿门。跨维场景最后才注入拒绝注册和无效载具，预期各通过一次。以 PASS 行和客户端退出状态判定，单看进程退出码不够。

探针直接布置地基、门框、车站、车体和胶水，通过门管理器配对。铁轨走玩家 useItemOn，组装走 StationBlockEntity.assemble，启动后从客户端发送 Create ControlsInputPacket，行驶由原生轨道图与列车逻辑驱动。下车使用客户端潜行输入。入座、车体布置、铺轨时换边与步行前就位由脚本安排。没有用手工指定车厢位姿或直接跨维迁移来代替驾驶。

成品首轮验证使用同一探针源码单独 javac 编译打包。探针仅用于开发，不应装入正式实例。

弯轨场景先用轨道物品建立端点和直线段，然后通过 Create 原生 TrackBlockEntity.addConnection 写入未切分的贝塞尔连接。新建门对后检查切分点误差小于 1e-6、跨门图边长度为零，再交由车站组装及驾驶。
