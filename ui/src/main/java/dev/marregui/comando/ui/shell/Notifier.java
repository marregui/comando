package dev.marregui.comando.ui.shell;

import java.awt.AWTException;
import java.awt.Frame;
import java.awt.KeyboardFocusManager;
import java.awt.SystemTray;
import java.awt.Taskbar;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.util.List;

import dev.marregui.comando.core.loop.Processes;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.ui.kit.async.UiErrands;
import dev.marregui.comando.ui.kit.desktop.Platform;

/**
 * Desktop notifications for work that finished while the user looked elsewhere, shown only while neither the main
 * window nor a floating one is active: Notification Center on macOS (through {@code osascript}, on the window's
 * {@code notify} errand), a tray balloon where the desktop has a tray. And the desktop's attention when a session needs
 * the user: the Dock icon bounces until comando is in front.
 */
final class Notifier {

    /** How long {@code osascript} may take to post a notification before it is stopped. */
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final System.Logger LOG = System.getLogger(Notifier.class.getName());
    /** Where a notification's text is cut; a judgement, not a measurement. */
    private static final int MAX_CHARS = 200;

    private TrayIcon trayIcon;

    void notify(final String title, final String text) {
        if (inFront()) {
            return;
        }
        if (!Platform.isMac()) {
            tray(title, text);
            return;
        }
        final String script = "display notification \"" + escape(text) + "\" with title \"comando\" subtitle \""
                + escape(title) + "\"";
        UiErrands.start("notify", () -> run(List.of("osascript", "-e", script), TIMEOUT));
    }

    /**
     * Runs {@code command} with no input and its output dropped, for at most {@code bound}, then stops it and every
     * process it started; true when it ended within the bound.
     */
    static boolean run(final List<String> command, final Duration bound) {
        try {
            if (Processes.run(command, bound, 0).timedOut()) {
                LOG.log(System.Logger.Level.DEBUG,
                        "notification not posted in time [seconds=" + bound.toSeconds() + ']');
                return false;
            }
            return true;
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "notification failed [cause=" + e.getMessage() + ']');
            return false;
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Asks for the desktop's attention while the user is not in comando: the Dock icon bounces until comando is in
     * front.
     */
    void attention() {
        if (inFront() || !Taskbar.isTaskbarSupported()) {
            return;
        }
        final Taskbar taskbar = Taskbar.getTaskbar();
        if (taskbar.isSupported(Taskbar.Feature.USER_ATTENTION)) {
            try {
                taskbar.requestUserAttention(true, true);
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "attention request failed [cause=" + e.getMessage() + ']');
            }
        }
    }

    /** {@code s} cut to its first 200 characters and escaped for an AppleScript string, on one line. */
    static String escape(final String s) {
        return Clip.keepStart(s, MAX_CHARS).replace("\\", "\\\\").replace("\"", "\\\"").replace('\n', ' ');
    }

    /** Whether the user is in one of comando's frames, the main one or a floating one. */
    private static boolean inFront() {
        return KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow() instanceof Frame;
    }

    /** Elsewhere: a tray balloon, where the desktop has a tray; nothing otherwise. */
    private void tray(final String title, final String text) {
        if (!SystemTray.isSupported()) {
            return;
        }
        try {
            if (trayIcon == null) {
                final BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
                trayIcon = new TrayIcon(image, "comando");
                trayIcon.setImageAutoSize(true);
                SystemTray.getSystemTray().add(trayIcon);
            }
            trayIcon.displayMessage(title, Clip.keepStart(text, MAX_CHARS), TrayIcon.MessageType.INFO);
        } catch (final AWTException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "notification failed [cause=" + e.getMessage() + ']');
        }
    }
}
