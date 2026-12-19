package me.server.phone;

import java.util.Locale;

/** Which layout a phone item opens. AUTO picks by who is holding it: Bedrock players get the text layout, Java players the 3D phone. */
public enum PhoneEdition {
    AUTO("auto"),
    JAVA("java"),
    BEDROCK("bedrock");

    private final String id;

    PhoneEdition(String id) { this.id = id; }

    public String id() { return id; }

    /** Returns null when the id is not an edition. */
    public static PhoneEdition fromId(String id) {
        if (id == null) return null;
        String s = id.toLowerCase(Locale.ROOT);
        for (PhoneEdition e : values()) if (e.id.equals(s)) return e;
        return null;
    }

    public static String idList() {
        StringBuilder sb = new StringBuilder();
        for (PhoneEdition e : values()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.id);
        }
        return sb.toString();
    }
}
