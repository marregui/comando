package dev.marregui.comando.app;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Secrets.Keychain] when its tool does not run, driven with a tool that is not there: the user's keychain is never
/// asked. The passwords it parses are in [StoreTest].
class SecretsTest {

    @TempDir
    private Path home;

    /// A read whose tool cannot start says so, and carries why: the failure of the start is its cause.
    @Test
    void aReadWhoseToolCannotStartCarriesTheCause() {
        final Secrets keychain = new Secrets.Keychain(home.resolve("missing"), "comando-test");
        assertThatThrownBy(() -> keychain.read("local"))
                .isInstanceOf(Secrets.Unreadable.class)
                .hasCauseInstanceOf(IOException.class);
    }

    /// A write whose tool cannot start is refused, and a delete returns: neither throws at the store.
    @Test
    void aWriteOrDeleteWhoseToolCannotStartDoesNotThrow() {
        final Secrets keychain = new Secrets.Keychain(home.resolve("missing"), "comando-test");
        assertThat(keychain.write("local", "secret")).isFalse();
        keychain.delete("local");
    }
}
