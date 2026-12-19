package me.server.phone;

import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;

import java.util.Locale;

/** The phone models. Each one changes the look and size of the floating phone; the apps are the same on all of them. */
public enum PhoneModel {
    //     id       name shown on the item          name colour               size  body colour                  hinge         punch-hole  S-Pen
    S    ("s",     "Samsing Galaxy S",              NamedTextColor.AQUA,        1.00, Material.BLACK_CONCRETE,      Hinge.NONE,       false, false),
    A    ("a",     "Samsing Galaxy A",              NamedTextColor.BLUE,        0.90, Material.BLUE_CONCRETE,       Hinge.NONE,       true,  false),
    ULTRA("ultra", "Samsing Galaxy S Ultra",        NamedTextColor.GRAY,        1.15, Material.LIGHT_GRAY_CONCRETE, Hinge.NONE,       true,  true),
    FLIP ("flip",  "Samsing Galaxy Z Flip",         NamedTextColor.LIGHT_PURPLE, 0.85, Material.PURPLE_CONCRETE,    Hinge.HORIZONTAL, true,  false),
    FOLD ("fold",  "Samsing Galaxy Z Fold",         NamedTextColor.GREEN,       1.10, Material.GREEN_CONCRETE,      Hinge.VERTICAL,   true,  false);

    public enum Hinge { NONE, HORIZONTAL, VERTICAL }

    public static final PhoneModel DEFAULT = S;

    private final String id;
    private final String displayName;
    private final NamedTextColor color;
    private final double scale;
    private final Material body;
    private final Hinge hinge;
    private final boolean punchHole;
    private final boolean pen;

    PhoneModel(String id, String displayName, NamedTextColor color, double scale, Material body,
               Hinge hinge, boolean punchHole, boolean pen) {
        this.id = id;
        this.displayName = displayName;
        this.color = color;
        this.scale = scale;
        this.body = body;
        this.hinge = hinge;
        this.punchHole = punchHole;
        this.pen = pen;
    }

    public String id() { return id; }
    public String displayName() { return displayName; }
    public NamedTextColor color() { return color; }
    /** Multiplier on the configured phone scale. */
    public double scale() { return scale; }
    public Material body() { return body; }
    public Hinge hinge() { return hinge; }
    public boolean punchHole() { return punchHole; }
    public boolean pen() { return pen; }

    /** Returns null when the id is not a model. */
    public static PhoneModel fromId(String id) {
        if (id == null) return null;
        String s = id.toLowerCase(Locale.ROOT);
        for (PhoneModel m : values()) if (m.id.equals(s)) return m;
        return null;
    }

    public static String idList() {
        StringBuilder sb = new StringBuilder();
        for (PhoneModel m : values()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(m.id);
        }
        return sb.toString();
    }
}
