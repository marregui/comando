package dev.marregui.comando.ui.dialogs.resource;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.resource.ConnectionKind;
import dev.marregui.comando.core.resource.FolderKind;
import dev.marregui.comando.core.resource.SessionKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/// [Hooks] words the resource dialog for a kind.
/// - a session and a connection each have their own words
/// - a kind without words is refused, never shown with another kind's
class HooksTest {

    /// The two kinds the resource dialog opens on get their own hooks; a folder, which has its own window, has none
    /// and is refused.
    @Test
    void aKindWithoutWordsIsRefused() {
        assertThat(Hooks.of(SessionKind.INSTANCE)).isSameAs(Hooks.SESSION);
        assertThat(Hooks.of(ConnectionKind.INSTANCE)).isSameAs(Hooks.CONNECTION);
        assertThatIllegalArgumentException().isThrownBy(() -> Hooks.of(FolderKind.INSTANCE));
    }
}
