package com.aeroportal.portal;

import java.util.UUID;

/** 端点所在坐标系：世界，或某个 Sable 子层级（飞船）。 */
public sealed interface FrameSpace {

    record World() implements FrameSpace {
        public static final World INSTANCE = new World();
    }

    record SubLevel(UUID id) implements FrameSpace {
    }
}
