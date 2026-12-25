package com.aeroportal.compat.iris;

final class IrisVersion {
    static boolean installed, supported;

    private IrisVersion() {}

    static boolean matches(String version) {
        return "1.8.14-beta.1+mc1.21.1".equals(version) || "1.8.14-beta.1".equals(version);
    }
}
