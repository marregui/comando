package dev.marregui.comando.ui.panels.files;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

import dev.marregui.comando.core.model.KitJobs;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.kit.text.Plain;



/** The words of the kit jobs' row in the Kit tab: its detail and its hover text, from the jobs as read. */
final class KitJobsText {

    private KitJobsText() {
    }

    /** The jobs' row's detail: how many, then what runs now, or how many are paused and what runs next; or unread. */
    static String detail(final KitJobs j) {
        if (!j.error().isEmpty()) {
            return "cannot be read";
        }
        if (j.jobs().isEmpty()) {
            return "none";
        }
        final String count = j.jobs().size() == 1 ? "1 job" : j.jobs().size() + " jobs";
        if (!j.running().isEmpty()) {
            return count + " · running " + String.join(", ", j.running());
        }
        final String paused = j.paused().isEmpty() ? "" : " · " + j.paused().size() + " paused";
        return j.nextUp().map(e -> count + paused + " · next " + day(e.next())).orElse(count + paused);
    }

    /** One line on the jobs' row, most pressing first: unreadable, running, failed, pending, then what runs next. */
    static String tip(final KitJobs j) {
        String tip;
        if (!j.error().isEmpty()) {
            tip = "Kit jobs cannot be read: " + j.error();
        } else if (!j.running().isEmpty()) {
            tip = "Running now: " + String.join(", ", j.running());
        } else if (!j.failed().isEmpty()) {
            tip = "Last run failed: " + String.join(", ", j.failed()) + "; double-click to see the jobs";
        } else if (j.pending()) {
            tip = "The scheduler lags the manifest; right-click to apply pending changes";
        } else if (j.jobs().isEmpty()) {
            tip = "No scheduled jobs in comando-kit.json; double-click to add one";
        } else {
            tip = j.nextUp()
                    .map(e -> "Next: " + e.job().name() + " " + day(e.next()) + "; double-click to configure the jobs")
                    .orElse("Double-click to configure the kit's scheduled jobs");
        }
        return Plain.text(Clip.keepStart(tip, 80));
    }

    /** {@code 2026-11-02T07:30+01:00} as {@code Mon 07:30}; as given when it is no such time. */
    static String day(final String iso) {
        try {
            final OffsetDateTime t = OffsetDateTime.parse(iso);
            final String d = t.getDayOfWeek().name();
            return d.charAt(0) + d.substring(1, 3).toLowerCase(Locale.ROOT)
                    + String.format(Locale.ROOT, " %02d:%02d", t.getHour(), t.getMinute());
        } catch (final DateTimeParseException e) {
            return iso;
        }
    }
}
