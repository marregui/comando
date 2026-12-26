package dev.marregui.comando.core.effect;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.testkit.RecordingPorts;

import static org.assertj.core.api.Assertions.assertThat;

/// [EffectRouter] hands each effect to its own port method with its own arguments, so two methods of one port
/// (Unstage and RemoveFiles, ForgetPanel and DeletePanel) are never confused.
///
/// - one row per effect, naming the one call it makes and each argument of it
/// - every effect the sealed interface permits has a row
class EffectRouterTest {

    private static final ConnectionSpec LOCAL = new ConnectionSpec("local", "localhost", 8812, "qdb", "admin", "",
            false);
    private static final SessionSpec WORK = SessionSpec.fresh("work", "/w");
    private static final PanelId PANEL = new PanelId("p1");
    private static final FolderRoot NOTES = new FolderRoot("Notes", "/n", "", List.of());
    private static final RepoStatus.FileChange CHANGE = new RepoStatus.FileChange("a.txt", "",
            RepoStatus.Kind.MODIFIED);
    private static final Approval APPROVAL = new Approval(3, "work", ApprovalKind.TOOL, "Bash", "{}", "ls", 0L);
    private static final ApprovalDecision ALLOW = new ApprovalDecision.Allow(ApprovalDecision.Scope.ONCE);
    private static final ViewSpec.TreeNode TREE = new ViewSpec.TreeNode("Notes", "/n", List.of());
    private static final PlanUsage USAGE = new PlanUsage(List.of(new PlanUsage.Window("Session", 4, "")), 0L, "");
    private static final RepoStatus REPO = new RepoStatus("/r", "main", List.of(), false, "");
    private static final ChangeTexts TEXTS = ChangeTexts.noted("/r", CHANGE, "binary");
    private static final Map<String, List<String>> OPEN = Map.of("Notes", List.of("/n/open"));
    private static final PanelState SHOWN = new PanelState(PANEL, "SQL", "local", "");
    private static final PanelState CLOSED = new PanelState(new PanelId("p2"), "Old", "local", "");

    /// Each effect and the one call it makes on the recording ports, with values no default has.
    static Stream<Row> rows() {
        return Stream.of(
                row(new Effect.OpenDb(LOCAL), "db.open", LOCAL),
                row(new Effect.CloseDb("local"), "db.close", "local"),
                row(new Effect.ForgetSchema("local"), "db.forgetSchema", "local"),
                row(new Effect.TestDb(LOCAL), "db.test", LOCAL),
                row(new Effect.ExecuteSql(7, LOCAL, "SELECT 1"), "db.execute", 7L, LOCAL, "SELECT 1"),
                row(new Effect.CancelSql(7), "db.cancel", 7L),
                row(new Effect.ReleaseResult(7), "db.release", 7L),
                row(new Effect.LoadSchema(LOCAL, true), "db.loadSchema", LOCAL, true),
                row(new Effect.StartClaude(WORK), "claude.start", WORK),
                row(new Effect.StopClaude("work"), "claude.stop", "work"),
                row(new Effect.SendToClaude("work", "hi", "SQL 1", "before", true),
                        "claude.send", "work", "hi", "SQL 1", "before", true),
                row(new Effect.InterruptClaude("work"), "claude.interrupt", "work"),
                row(new Effect.ClearTranscript("work"), "claude.clearTranscript", "work"),
                row(new Effect.LoadHistory(WORK), "claude.loadHistory", WORK),
                row(new Effect.ForgetSession("work"), "claude.forget", "work"),
                row(new Effect.ShowSubagent("work", "conv", "toolu_1"),
                        "claude.showSubagent", "work", "conv", "toolu_1"),
                row(new Effect.ResolveApproval(APPROVAL, ALLOW), "approval.resolve", APPROVAL, ALLOW),
                row(new Effect.EditPanelText(PANEL, "text", EditMode.APPEND),
                        "ui.editPanel", PANEL, "text", EditMode.APPEND),
                row(new Effect.DesktopNotify("Title", "body"), "ui.notifyDesktop", "Title", "body"),
                row(new Effect.ForgetPanel(PANEL), "ui.forgetPanel", PANEL),
                row(new Effect.DeletePanel(PANEL), "ui.deletePanel", PANEL),
                row(new Effect.Arrange(Layout.KEEP), "ui.arrange", Layout.KEEP),
                row(new Effect.ShowFile("work", "a.txt", "/w", 4), "ui.showFile", "work", "a.txt", "/w", 4),
                row(new Effect.ShowFolder(NOTES, TREE), "ui.showFolder", NOTES, TREE),
                row(new Effect.ShowPlanUsage(USAGE), "ui.showPlanUsage", USAGE),
                row(new Effect.ShowRepos(List.of(REPO)), "ui.showRepos", List.of(REPO)),
                row(new Effect.ShowChange(TEXTS, ChangeAsk.OPEN), "ui.showChange", TEXTS, ChangeAsk.OPEN),
                row(new Effect.RunGradle(5, "/w", "build"), "tools.runGradle", 5L, "/w", "build"),
                row(new Effect.CancelCommand(5), "tools.cancelRun", 5L),
                row(new Effect.ForgetCommand(5), "tools.forgetRun", 5L),
                row(new Effect.ReadFolders(List.of(NOTES)), "tools.readFolders", List.of(NOTES)),
                row(new Effect.WatchFolders(List.of(NOTES), OPEN), "tools.watchFolders", List.of(NOTES), OPEN),
                row(new Effect.DeleteFiles(NOTES, List.of("x.md")), "tools.deleteFiles", NOTES, List.of("x.md")),
                row(new Effect.RollBack("/r", List.of(CHANGE)), "tools.rollBack", "/r", List.of(CHANGE)),
                row(new Effect.RemoveFiles("/r", List.of("a.txt")), "tools.removeFiles", "/r", List.of("a.txt")),
                row(new Effect.Unstage("/r", List.of("a.txt")), "tools.unstage", "/r", List.of("a.txt")),
                row(new Effect.WatchRepos(List.of(NOTES), true), "tools.watchRepos", List.of(NOTES), true),
                row(new Effect.ReadChange("/r", CHANGE, ChangeAsk.FOLLOW),
                        "tools.readChange", "/r", CHANGE, ChangeAsk.FOLLOW),
                row(new Effect.SaveConnections(List.of(LOCAL)), "persistence.saveConnections", List.of(LOCAL)),
                row(new Effect.SaveFolders(List.of(NOTES)), "persistence.saveFolders", List.of(NOTES)),
                row(new Effect.SaveSessions(List.of(WORK)), "persistence.saveSessions", List.of(WORK)),
                row(new Effect.SavePanels(List.of(SHOWN), List.of(CLOSED)),
                        "persistence.savePanels", List.of(SHOWN), List.of(CLOSED)));
    }

    /// The effect reaches its own port method, once, with its own arguments, and nothing else is called.
    @ParameterizedTest
    @MethodSource("rows")
    void eachEffectReachesItsOwnPortMethod(final Row row) {
        final RecordingPorts ports = new RecordingPorts();
        new EffectRouter(ports, ports, ports, ports, ports, ports).handle(row.effect());
        assertThat(ports.calls()).containsExactly(row.call());
    }

    /// Every record the sealed [Effect] permits has a row above, so an effect added later is routed under test too.
    @Test
    void everyEffectHasARow() {
        final Set<Class<?>> covered = rows().map(r -> r.effect().getClass()).collect(Collectors.toSet());
        assertThat(covered).containsExactlyInAnyOrderElementsOf(Arrays.asList(Effect.class.getPermittedSubclasses()));
    }

    private static Row row(final Effect effect, final String method, final Object... args) {
        return new Row(effect, RecordingPorts.Call.of(method, args));
    }

    /// An effect and the call it must make, named by the effect's type in the test report.
    record Row(Effect effect, RecordingPorts.Call call) {
        @Override
        public String toString() {
            return effect.getClass().getSimpleName();
        }
    }
}
