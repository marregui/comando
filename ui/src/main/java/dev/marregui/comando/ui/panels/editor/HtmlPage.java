package dev.marregui.comando.ui.panels.editor;

import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.swing.JPanel;

import dev.marregui.comando.ui.kit.async.Edt;
import dev.marregui.comando.ui.kit.web.PageView;

/**
 * Holds the view a panel's HTML file renders in: made the first time the file shows rendered, loaded with its scripts
 * on only where the file is trusted (record 190), loaded again once an edit is saved, and released when the panel
 * lets it go. EDT only.
 */
final class HtmlPage {

    /** The card of the panel's center the page shows in. */
    static final String CARD = "page";

    /** Makes the view an HTML file renders in, the first time the panel shows it rendered. */
    private final Supplier<PageView> pageViews;
    /** The panel's cards, which the view joins once made. */
    private final JPanel center;
    /** The panel's file now. */
    private final Supplier<Path> file;
    /** Whether the panel shows rendered now. */
    private final BooleanSupplier previewing;
    /** Whether a file may run its scripts. */
    private final Predicate<Path> trusted;
    /** Where a link followed on the page goes. */
    private final Consumer<URI> onLink;
    /** Hears that no view can be made here, once, with the reason. */
    private final Consumer<UnsupportedOperationException> noView;
    /**
     * The view the HTML file renders in; null before it first shows rendered, once the file is no longer HTML, and
     * once the panel is closed.
     */
    private PageView page;
    /** The file {@link #page} loaded last; null before it loads one. */
    private Path pageFile;
    /** Whether {@link #pageFile} was loaded with its scripts on. */
    private boolean pageScripts;
    /** No view could be made for this panel: its HTML file shows as text, with no switch. */
    private boolean noRenderer;
    /** The text was edited since the page loaded the file: the page loads it once the edit is saved. */
    private boolean pageBehind;
    /** Writes the panels' text to their files now; completes with null, or with the reason it was not written. */
    private Supplier<CompletableFuture<String>> saveNow = () -> CompletableFuture.completedFuture(null);

    HtmlPage(
            final Supplier<PageView> pageViews,
            final JPanel center,
            final Supplier<Path> file,
            final BooleanSupplier previewing,
            final Predicate<Path> trusted,
            final Consumer<URI> onLink,
            final Consumer<UnsupportedOperationException> noView
    ) {
        this.pageViews = pageViews;
        this.center = center;
        this.file = file;
        this.previewing = previewing;
        this.trusted = trusted;
        this.onLink = onLink;
        this.noView = noView;
    }

    /** The view while it is made; null before the file first shows rendered and once it is released. */
    PageView view() {
        return page;
    }

    /** Whether no view can be made here: HTML files show as their text. */
    boolean noRenderer() {
        return noRenderer;
    }

    /** Whether the text was edited since the page loaded the file. */
    void behind(final boolean edited) {
        pageBehind = edited;
    }

    /** How the panel's text is written to its file now. */
    void onSaveNow(final Supplier<CompletableFuture<String>> save) {
        saveNow = save;
    }

    /**
     * The page view, made the first time an HTML file renders; false when none can be made here, which leaves HTML
     * files as their text, the switch hidden.
     */
    boolean ready() {
        if (page != null) {
            return true;
        }
        if (noRenderer) {
            return false;
        }
        final PageView made;
        try {
            made = pageViews.get();
        } catch (final UnsupportedOperationException e) {
            noRenderer = true;
            noView.accept(e);
            return false;
        }
        page = made;
        made.onLink(onLink);
        center.add(made.component(), CARD);
        return true;
    }

    /**
     * Shows the panel's HTML file in the page view. Text edited since the page loaded is written to the file first;
     * the page loads it once written, unless the panel moved on meanwhile.
     */
    void show() {
        if (!pageBehind) {
            load();
            return;
        }
        pageBehind = false;
        final PageView shown = page;
        final Path at = file.get();
        saveNow.get().whenComplete((_, _) -> Edt.later(() -> {
            if (page == shown && previewing.getAsBoolean() && at.equals(file.get())) {
                load();
            }
        }));
    }

    /** The page loads the panel's file, or reads it again when it has it already. */
    void load() {
        final Path now = file.get();
        final boolean scripts = trusted.test(now);
        if (now.equals(pageFile) && scripts == pageScripts) {
            page.reload();
        } else {
            pageFile = now;
            pageScripts = scripts;
            page.load(now, scripts);
        }
    }

    /**
     * Loads the page again when whether it may run its scripts changed since it loaded: a panel opened on a page is
     * given its file before its first state, which has no folders yet, so the page first loads with its scripts off.
     */
    void reloadWhenTrustChanged() {
        if (page != null && pageFile != null && trusted.test(pageFile) != pageScripts) {
            pageScripts = !pageScripts;
            page.load(pageFile, pageScripts);
        }
    }

    /** Takes the page view out of the panel, then closes it; nothing when there is none. */
    void close() {
        final PageView v = page;
        if (v == null) {
            return;
        }
        page = null;
        pageFile = null;
        pageScripts = false;
        center.remove(v.component());
        v.close();
    }
}
