package dev.marregui.comando.core.intent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [Intent.FromAgent] is the set of intents an agent sends through an action tool: the checkpoint lock reads it,
/// with no list of every other intent to keep. An intent that says who sent it, a `String from` component, belongs
/// to it, so a new one cannot slip past the lock by implementing [Intent] alone.
class FromAgentTest {

    /// Every intent record with a `from` component is a [Intent.FromAgent], and every [Intent.FromAgent] has one.
    @Test
    void everyIntentThatNamesItsSenderIsFromAnAgent() {
        final List<Class<?>> records = new ArrayList<>();
        collect(Intent.class, records);
        assertThat(records).isNotEmpty();
        for (final Class<?> r : records) {
            final boolean named = Arrays.stream(r.getRecordComponents())
                    .anyMatch(c -> c.getName().equals("from") && c.getType() == String.class);
            assertThat(Intent.FromAgent.class.isAssignableFrom(r)).as(r.getSimpleName()).isEqualTo(named);
        }
    }

    private static void collect(final Class<?> type, final List<Class<?>> records) {
        if (type.isRecord()) {
            records.add(type);
            return;
        }
        for (final Class<?> sub : type.getPermittedSubclasses()) {
            collect(sub, records);
        }
    }
}
