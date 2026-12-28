package dev.marregui.comando.ui.kit.format;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [Labels] says a clock time in UTC and names it.
/// - the time alone on the same UTC day, its day before it on another
/// - a tooltip's time has the date and the seconds
class LabelsTest {

    /// The day is UTC's: 23:59 and 00:01 are different days wherever the machine is, and a time says that it is UTC.
    @Test
    void aTimeIsInUtcAndSaysSo() {
        final long lateMillis = Instant.parse("2026-10-15T23:59:30Z").toEpochMilli();
        final long nextDayMillis = Instant.parse("2026-10-16T00:01:00Z").toEpochMilli();
        assertThat(Labels.startedAt(lateMillis, lateMillis)).isEqualTo("23:59 UTC");
        assertThat(Labels.startedAt(lateMillis, nextDayMillis)).isEqualTo("Oct 15 23:59 UTC");
        assertThat(Labels.startedAt(nextDayMillis, nextDayMillis)).isEqualTo("00:01 UTC");
        assertThat(Labels.fullAt(lateMillis)).isEqualTo("Thursday 15 October 2026, 23:59:30 UTC");
    }
}
