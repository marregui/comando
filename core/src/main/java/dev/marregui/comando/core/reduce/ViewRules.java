package dev.marregui.comando.core.reduce;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.LongFunction;

import dev.marregui.comando.core.effect.Effect;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.model.HomeDir;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.port.Clock;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.LowerTab;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.state.ViewState;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

import static dev.marregui.comando.core.reduce.Shared.LONG_RUN_MILLIS;
import static dev.marregui.comando.core.reduce.Shared.notice;

/**
 * The window's rules: views, the lower tab, a session's layout requests, console commands and notices.
 */
final class ViewRules {

    /** Longest view title kept; a session's title past it is clipped, so a tab never fills the window. */
    static final int VIEW_TITLE_CHARS = 80;

    private ViewRules() {
    }

    /** Where {@code shown} lands: where the view it replaces is now, else where it asks (record 141). */
    static Placement shownAt(final AppState s, final Intent.ShowView shown) {
        return replaced(s, clipped(shown)).map(ViewState::placement).orElse(shown.placement());
    }

    /**
     * Shows a view: one shown before under the title, by the same session and placed there first, is replaced where it
     * is now, wherever the user moved it since (record 141); else a new one opens.
     */
    static Transition showView(final Clock clock, final AppState s, final Intent.ShowView shown) {
        final Intent.ShowView i = clipped(shown);
        final Optional<ViewState> before = replaced(s, i);
        if (before.isPresent()) {
            final ViewState v = before.get();
            // the user's own command (session "") shows its view again; a session's update in place stays put
            final AppState next = s.withViews(replaceView(s.views(), v.replaced(i.spec())));
            final boolean lower = i.session().isEmpty() && v.placement() == Placement.LOWER;
            return Transition.of(lower ? next.withLowerTab(LowerTab.view(v.id())) : next);
        }
        final long id = s.nextId();
        final List<ViewState> views = new ArrayList<>(s.views());
        views.add(new ViewState(id, i.title(), i.spec(), i.placement(), false, i.session(), 1L));
        final AppState next = s.withIdTaken().withViews(views);
        // a new view takes the lower panel for the user's own command or the session the user is looking at; a
        // session working in another panel, or in a floating window, which shows no view, adds its tab without moving
        // the user
        final boolean lookingAt = i.session().isEmpty() || i.session().equals(s.focusedPanel().session())
                && s.focusedPanel().window().isEmpty();
        if (i.placement() == Placement.LOWER && lookingAt) {
            return Transition.of(next.withLowerTab(LowerTab.view(id)));
        }
        return Transition.of(lookingAt ? next : notice(clock, next, Notice.Level.INFO, i.session() + " opened "
                + i.title()));
    }

    /**
     * What a session may change in the window, so it never moves the user away from another session's panel. Focus
     * is not changed here: the panel to focus rides on the {@link Effect.Arrange} effect, which the shell applies once
     * the user pauses typing, so keystrokes never land in a panel the user did not pick.
     */
    static Transition sessionLayout(final Clock clock, final AppState s, final Intent.SessionLayout i) {
        AppState next = s;
        final List<String> done = new ArrayList<>();
        PanelId focus = null;
        if (i.panel() != null) {
            final Optional<PanelState> target = s.panel(i.panel());
            if (target.isPresent() && target.get().session().equals(i.session()) && !s.focused().equals(i.panel())) {
                focus = i.panel();
                done.add("will focus " + target.get().title() + " once you pause typing");
            }
        }
        LowerTab laterTab = null;
        if (i.tab() != null && focus != null) {
            laterTab = i.tab(); // selected with the focus, once it is the session's panel the user looks at
        } else if (i.tab() != null && s.focusedPanel().session().equals(i.session()) && !s.lowerTab().equals(i.tab())) {
            next = next.withLowerTab(i.tab());
            done.add("selected a tab");
        }
        final boolean panes = i.layout() != null && !i.layout().changesNothing();
        if (panes) {
            done.add("arranged the panes");
        }
        final List<Effect> effects = new ArrayList<>();
        if (panes || focus != null) {
            final Layout base = panes ? i.layout() : Layout.KEEP;
            effects.add(new Effect.Arrange(new Layout(
                    base.sidebar(),
                    base.sidePane(),
                    base.lowerShare(),
                    focus,
                    laterTab,
                    focus == null ? "" : i.session(),
                    base.transcript())));
        }
        if (done.isEmpty()) {
            return Transition.of(s);
        }
        final String undo = panes ? " (Restore layout in the palette undoes it)" : "";
        return new Transition(notice(clock, next, Notice.Level.INFO, i.session() + " " + String.join(", ", done)
                + undo), effects);
    }

    /**
     * Moves a view to the lower panel, whose tab it becomes, or to the right-hand partition; a lower tab moved away
     * gives the lower panel back to the session's tab. Its home stays (record 141).
     */
    static Transition placeView(final AppState s, final Intent.PlaceView i) {
        final Optional<ViewState> view = s.view(i.id());
        if (view.isEmpty() || view.get().placement() == i.placement()) {
            return Transition.of(s);
        }
        final AppState next = s.withViews(replaceView(s.views(), view.get().placed(i.placement())));
        return Transition.of(switch (i.placement()) {
            case LOWER -> next.withLowerTab(LowerTab.view(i.id()));
            case SIDE -> isLowerTab(s, i.id()) ? next.withLowerTab(LowerTab.SESSION) : next;
        });
    }

    static Transition closeView(final AppState s, final long id) {
        final Optional<ViewState> view = s.view(id);
        if (view.isEmpty()) {
            return Transition.of(s);
        }
        AppState next = s.withViews(s.views().stream().filter(v -> v.id() != id).toList());
        if (isLowerTab(s, id)) {
            next = next.withLowerTab(LowerTab.SESSION); // the first tab
        }
        final List<Effect> effects = new ArrayList<>();
        if (view.get().spec() instanceof ViewSpec.Console c) {
            if (c.state() == ViewSpec.RunState.RUNNING) {
                effects.add(new Effect.CancelCommand(c.runId()));
            }
            effects.add(new Effect.ForgetCommand(c.runId()));
        }
        return new Transition(next, effects);
    }

    static Transition sessionFocus(final AppState s, final Intent.SessionFocus i) {
        return Transition.of(s.panel(i.panel())
                .filter(p -> p.session().equals(i.session()))
                .map(_ -> i.tab() == null ? s.withFocused(i.panel()) : s.withFocused(i.panel()).withLowerTab(i.tab()))
                .orElse(s)); // rebound or closed while the user typed: the request no longer holds
    }

    static Transition refreshView(final AppState s, final Intent.RefreshView i) {
        return Transition.of(s.views().stream()
                .filter(v -> !v.pinned() && v.session().isEmpty() && v.title().equals(i.title())
                        && v.home() == Placement.LOWER)
                .findFirst().map(v -> s.withViews(replaceView(s.views(), v.replaced(i.spec())))).orElse(s));
    }

    static Transition reloadView(final AppState s, final Intent.ReloadView i) {
        return Transition.of(s.view(i.id()).filter(v -> v.spec().equals(i.before()))
                .map(v -> s.withViews(replaceView(s.views(), v.replaced(i.after())))).orElse(s));
    }

    static Transition pinView(final AppState s, final Intent.PinView i) {
        return Transition.of(s.view(i.id())
                .map(v -> s.withViews(replaceView(s.views(), v.withPinned(i.pinned())))).orElse(s));
    }

    static Transition selectLowerTab(final AppState s, final Intent.SelectLowerTab i) {
        return Transition.of(s.withLowerTab(i.tab()));
    }

    static Transition arrange(final AppState s, final Intent.Arrange i) {
        return new Transition(s, i.layout().changesNothing() ? List.of() : List.of(new Effect.Arrange(i.layout())));
    }

    static Transition planUsageRead(final AppState s, final Intent.PlanUsageRead i) {
        return new Transition(s, List.of(new Effect.ShowPlanUsage(i.usage())));
    }

    static Transition runGradle(final Clock clock, final AppState s, final Intent.RunGradle i) {
        final PanelId panel = i.panel() != null ? i.panel() : s.focused();
        final String tasks = i.tasks().strip();
        if (tasks.isEmpty()) {
            return Transition.of(notice(clock, s, Notice.Level.WARN, "No Gradle tasks given"));
        }
        final String dir = s.panel(panel).flatMap(p -> s.session(p.session())).map(x -> x.spec().workDir())
                .orElse(HomeDir.home());
        return runCommand(clock, s, "gradle " + tasks, panel == null ? "" : panel.value(),
                id -> new Effect.RunGradle(id, dir, tasks));
    }

    static Transition commandFinished(final AppState s, final Intent.CommandFinished i) {
        for (final ViewState v : s.views()) {
            if (v.spec() instanceof ViewSpec.Console c && c.runId() == i.runId()) {
                final ViewSpec.RunState state = i.cancelled() ? ViewSpec.RunState.CANCELLED
                        : i.exitCode() == 0 ? ViewSpec.RunState.PASSED : ViewSpec.RunState.FAILED;
                final ViewSpec.Console done = new ViewSpec.Console(c.runId(), c.command(), state, i.exitCode(),
                        i.millis(), i.tests(), i.failures(), c.panel());
                final AppState next = s.withViews(replaceView(s.views(), v.replaced(done)));
                final List<Effect> effects = i.millis() >= LONG_RUN_MILLIS && !i.cancelled()
                        ? List.of(new Effect.DesktopNotify(c.command(), (state == ViewSpec.RunState.PASSED ? "passed"
                                : "failed")
                        + " in " + i.millis() / 1000 + " s")) : List.of();
                return new Transition(next, effects);
            }
        }
        return Transition.of(s); // the view was closed; nothing shows the result
    }

    static Transition cancelCommand(final AppState s, final Intent.CancelCommand i) {
        return new Transition(s, List.of(new Effect.CancelCommand(i.runId())));
    }

    static Transition showNotice(final Clock clock, final AppState s, final Intent.Notify i) {
        return new Transition(notice(clock, s, i.level(), i.text(), i.subject()),
                i.desktop() ? List.of(new Effect.DesktopNotify("comando", i.text())) : List.of());
    }

    static Transition dismissNotice(final AppState s, final Intent.DismissNotice i) {
        return Transition.of(s.withNotice(Notice.NONE));
    }

    /** {@code shown} with its title clipped to {@link #VIEW_TITLE_CHARS}. */
    private static Intent.ShowView clipped(final Intent.ShowView shown) {
        return shown.title().length() <= VIEW_TITLE_CHARS ? shown
                : new Intent.ShowView(shown.session(), Clip.keepStart(shown.title(), VIEW_TITLE_CHARS), shown.spec(),
                        shown.placement());
    }

    /** The view {@code i}, its title clipped, replaces: unpinned, same title and session, placed there first. */
    private static Optional<ViewState> replaced(final AppState s, final Intent.ShowView i) {
        for (final ViewState v : s.views()) {
            if (!v.pinned() && v.title().equals(i.title()) && v.session().equals(i.session())
                    && v.home() == i.placement()) {
                return Optional.of(v);
            }
        }
        return Optional.empty();
    }

    private static boolean isLowerTab(final AppState s, final long id) {
        return s.lowerTab().kind() == LowerTab.Kind.VIEW && s.lowerTab().viewId() == id;
    }

    private static List<ViewState> replaceView(final List<ViewState> views, final ViewState view) {
        final List<ViewState> next = new ArrayList<>(views.size());
        for (final ViewState v : views) {
            next.add(v.id() == view.id() ? view : v);
        }
        return next;
    }

    /**
     * Opens a console view for a new run and starts it. Running the same command again replaces the
     * previous run's view, unless it is pinned, and stops that run when it still runs.
     */
    private static Transition runCommand(final Clock clock, final AppState s, final String title, final String panel,
            final LongFunction<Effect> start) {
        final long runId = s.nextId();
        final List<Effect> effects = new ArrayList<>();
        for (final ViewState v : s.views()) {
            if (!v.pinned() && v.title().equals(title) && v.home() == Placement.LOWER
                    && v.spec() instanceof ViewSpec.Console c) {
                if (c.state() == ViewSpec.RunState.RUNNING) {
                    effects.add(new Effect.CancelCommand(c.runId()));
                }
                effects.add(new Effect.ForgetCommand(c.runId()));
            }
        }
        Transition shown = showView(clock, s.withIdTaken(),
                new Intent.ShowView("", title, ViewSpec.Console.running(runId, title, panel), Placement.LOWER));
        // a re-run replaces its view in place, which keeps the tab; the user asked for this run, so show it, in the
        // lower panel unless the user moved the view to the side
        final AppState placed = shown.state();
        final AppState withTab = placed.views().stream()
                .filter(v -> v.spec() instanceof ViewSpec.Console c && c.runId() == runId
                        && v.placement() == Placement.LOWER)
                .findFirst()
                .map(v -> placed.withLowerTab(LowerTab.view(v.id()))).orElse(placed);
        shown = new Transition(withTab, shown.effects());
        effects.add(start.apply(runId));
        return new Transition(shown.state(), effects);
    }
}
