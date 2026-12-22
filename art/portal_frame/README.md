# AeroPortal · 紫晶门框

在 Blockbench 的通用模型模式打开 .bbmodel，纹理已内嵌。Standalone 为六面晶座，Hub 为物品展示，Rail 为横向直段，Elbow 为朝上与朝右的转角。Standalone 含 138 个 Cube，其他三个各 58 个，无隐藏 Cube。每个工程包括 Frame、Armor、Brass、Energy、Crystal、Vent、Connector、Corner 组。部件的背面及内部面按用途留空。不要将每个组独立导出为完整方块。

## 纹理和连接

frame.png 是 256 × 256 的不透明像素图集，每面 32 × 32。左上 128 × 128 按行放置 16 个方向掩码，右侧首个 10 × 10 色块供 45° 晶体单独采样。银色取自锚定器的 d7cde8、d7dde5、abb7ca、818d9f，枪灰取 323442、515569，铜金取 624224、d7a65e、e3b36a，紫晶取 360b98、552ab7、7641ba、8852e4、c89bff、f3e3ff。

每个面按纹理上右下左赋权 1、2、4、8。模型 portal_frame 对应 0，frame_1 至 frame_15 对应其余掩码，frame_display 供物品使用。烘焙时加载 16 套面，六向邻接组合共用它们。连接面由方块遮挡和渲染选择共同剔除。四向密铺时使用纹理表现晶座。开口方向由实际端点提供，亮带单独画在开口外圈。未连接状态保留中央暗管。

## 复现

从仓库根目录运行 py art/portal_frame/generate.py 会重新生成工程和运行时资源，手工修改前请另存副本。依赖 Pillow。py art/portal_frame/check.py 另需 NumPy，会读回工程、检查面 UV、透明度和变换后范围并生成三张正交投影图。angles.png 是三个斜视方向，ortho.png 依次为下、上、北、南、西、东，solo.png 为独立块。它们来自工程数据的离线投影，未使用 Blockbench 截屏。视图无环境遮蔽，游戏效果以交付包 media 为准。
