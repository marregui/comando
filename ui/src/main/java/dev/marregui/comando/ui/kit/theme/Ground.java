package dev.marregui.comando.ui.kit.theme;

import java.awt.Color;
import java.util.Arrays;
import java.util.Optional;

/**
 * The ground of every panel of the window (record 99): near-black, each a little toward a hue the tints sit well on,
 * the golds on the warm ones, silver and electric blue on the cool, tropical forest on the green. On each, the
 * transcript's ivory reads above 12:1, every tint's body above 7.5:1 and its shade above 4:1; and six pale ones, the
 * light themes', under the transcript's dark ink (records 127, 128). {@link Theme#ground()} is the one chosen. The
 * twelve named here, six dark and six light, are the built-in themes' of the plain style (record 126), read from
 * their files; a theme file of the user's brings its own.
 */
public final class Ground {

    public static final Ground GRAPHITE = builtIn("GRAPHITE", "graphite_gold");
    public static final Ground ESPRESSO = builtIn("ESPRESSO", "espresso_champagne");
    public static final Ground MIDNIGHT = builtIn("MIDNIGHT", "midnight_blue");
    public static final Ground EVERGREEN = builtIn("EVERGREEN", "evergreen_forest");
    public static final Ground AUBERGINE = builtIn("AUBERGINE", "aubergine_gold");
    public static final Ground SLATE = builtIn("SLATE", "slate_silver");

    public static final Ground PAPER = builtIn("PAPER", "paper_ochre");
    public static final Ground CREAM = builtIn("CREAM", "cream_bronze");
    public static final Ground LILAC = builtIn("LILAC", "lilac_gold");
    public static final Ground ICE = builtIn("ICE", "ice_navy");
    public static final Ground MINT = builtIn("MINT", "mint_forest");
    public static final Ground FOG = builtIn("FOG", "fog_slate");
    private static final Ground[] BUILT_IN = {GRAPHITE, ESPRESSO, MIDNIGHT, EVERGREEN, AUBERGINE, SLATE, PAPER,
            CREAM, LILAC, ICE, MINT, FOG};

    public final String label;
    public final Color color;
    /** Whether the ground is pale, under dark text: a light theme's (record 127). */
    public final boolean light;
    private final String name;

    Ground(final String name, final String label, final Color color, final boolean light) {
        this.name = name;
        this.label = label;
        this.color = color;
        this.light = light;
    }

    Ground(final String name, final String label, final Color color) {
        this(name, label, color, false);
    }

    /** The built-in grounds, in their fixed order. */
    public static Ground[] values() {
        return BUILT_IN.clone();
    }

    /** The ground named {@code name}: a built-in one, else one of the themes offered. */
    public static Optional<Ground> find(final String name) {
        return Arrays.stream(BUILT_IN).filter(g -> g.name.equals(name)).findFirst()
                .or(() -> Arrays.stream(NamedTheme.values()).map(t -> t.ground).filter(g -> g.name.equals(name))
                        .findFirst());
    }

    /** The ground named {@code name}; {@link #GRAPHITE} for a name no ground has. */
    public static Ground named(final String name) {
        return find(name).orElse(GRAPHITE);
    }

    /** The ground's name, kept in the preferences: {@code GRAPHITE}, or a theme file's id in capitals. */
    public String name() {
        return name;
    }

    @Override
    public String toString() {
        return name;
    }

    private static Ground builtIn(final String name, final String theme) {
        final ThemeSpec s = BuiltInThemes.spec(theme);
        return new Ground(name, s.groundLabel(), s.ground(), s.light());
    }
}
