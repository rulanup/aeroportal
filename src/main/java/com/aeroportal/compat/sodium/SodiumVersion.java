package com.aeroportal.compat.sodium;

/** No client, loader or optional types. Only the exact NeoForge builds audited here may use internals. */
public enum SodiumVersion {
    ABSENT, LEGACY, MODERN, UNKNOWN;

    public static SodiumVersion detect(String version) {
        if (version == null) return ABSENT;
        return switch (version) {
            case "0.6.13+mc1.21.1", "0.6.13" -> LEGACY;
            case "0.8.12+mc1.21.1", "0.8.12" -> MODERN;
            default -> UNKNOWN;
        };
    }

    public boolean supported() {
        return this == LEGACY || this == MODERN;
    }

    boolean applies(String mixin) {
        return applies(mixin, null);
    }

    boolean applies(String mixin, String entityCullingVersion) {
        if (!supported()) return false;
        if (mixin.equals("EntityCullingViewMixin")) return "1.10.5".equals(entityCullingVersion);
        return this == MODERN || !mixin.startsWith("Modern");
    }
}
