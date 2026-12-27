package dev.marregui.comando.core.state;

import java.util.Map;
import java.util.Objects;

/**
 * The lower tab of every open panel.
 *
 * @param selected the lower tab selected for the focused panel
 * @param kept     the lower tab each other open panel had when it was last focused, by panel id: a panel focused again
 *                 selects its own, the Session tab when it has none, or when its own is gone (Approvals with nothing
 *                 waiting, a view closed)
 */
public record PanelTabs(LowerTab selected, Map<String, LowerTab> kept) {

    /** Session selected, and no other panel focused yet. */
    public static final PanelTabs FRESH = new PanelTabs(LowerTab.SESSION, Map.of());

    public PanelTabs {
        Objects.requireNonNull(selected, "lowerTab");
        kept = kept == null ? Map.of() : Map.copyOf(kept);
    }

    public PanelTabs withSelected(final LowerTab newSelected) {
        return new PanelTabs(newSelected, kept);
    }

    public PanelTabs withKept(final Map<String, LowerTab> newKept) {
        return new PanelTabs(selected, newKept);
    }
}
