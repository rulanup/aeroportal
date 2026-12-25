package com.aeroportal.manager;

/** Names are plain text, shared by the editor, the server and the save loader. */
public final class PortalNames {
    public static final int LIMIT = 32;

    private PortalNames() {}

    public static boolean valid(String value) {
        return value != null && value.length() <= LIMIT && !value.isBlank() && value.equals(value.strip())
                && value.codePoints().anyMatch(c -> !Character.isSpaceChar(c))
                && value.codePoints().noneMatch(c -> c == '§' || Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR);
    }
}
