package dev.marregui.comando.ui.dialogs.resource;

import java.util.function.BiFunction;
import java.util.function.Function;

import dev.marregui.comando.core.resource.ConnectionKind;
import dev.marregui.comando.core.resource.ResourceKind;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.ui.kit.format.KeyText;

/**
 * What the {@link ResourceDialog} says and shows for one kind of resource where the kinds differ.
 *
 * @param open         the button that opens the resource
 * @param close        the same button while the resource is open
 * @param opened       the verb of the message once it is open: "Connected"
 * @param openTip      what opening does, in the button's tooltip after "Save if changed, then"
 * @param assign       the Assign button's text
 * @param assignTip    the Assign button's tooltip, its keys as this desktop names them
 * @param assigned     what assigning the named resource did, starting with a lower-case verb
 * @param renamedInUse whether a resource in use can be renamed
 * @param folderNote   the line under the context line, null for a kind without one
 */
public record Hooks(
        Step open,
        Step close,
        String opened,
        String openTip,
        String assign,
        String assignTip,
        BiFunction<AppState, String, String> assigned,
        boolean renamedInUse,
        FolderNote folderNote) {

    static final Hooks CONNECTION = new Hooks(
            new Step("Connect", "plug", "connecting"),
            new Step("Disconnect", "unplug", "disconnecting"),
            "Connected",
            "connect",
            "Assign to panel",
            KeyText.of("Save if changed, then bind it to the focused panel (⌘⏎)"),
            (s, name) -> "assigned " + name + " to panel " + s.focusedPanel().title(),
            true,
            null);

    /** A session has its own panel, titled with its name: assigning brings it forward, never another one. */
    static final Hooks SESSION = new Hooks(
            new Step("Start", "play", "starting"),
            new Step("Stop", "stop", "stopping"),
            "Started",
            "start the session",
            "Open its panel",
            KeyText.of("Save if changed, then bring the session's own panel forward (⌘⏎)"),
            (_, name) -> "opened " + name + " in its own panel",
            false,
            new FolderNote("workDir", ProjectSettings::line));

    /**
     * The hooks of {@code kind}, for a {@link ResourceDialog.Config} that names none; a kind without hooks here is
     * refused.
     */
    static Hooks of(final ResourceKind<?> kind) {
        return switch (kind) {
            case SessionKind _ -> SESSION;
            case ConnectionKind _ -> CONNECTION;
            default -> throw new IllegalArgumentException("no hooks for this kind [kind=" + kind.noun() + ']');
        };
    }

    /** A button's text and icon, and the lower-case verb of the message while what it started runs. */
    public record Step(String label, String icon, String doing) {
    }

    /** What {@code line} reads from the folder in the field {@code key}; it touches files, so never on the EDT. */
    public record FolderNote(String key, Function<String, String> line) {
    }
}
