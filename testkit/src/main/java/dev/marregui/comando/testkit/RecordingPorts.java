package dev.marregui.comando.testkit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.model.Approval;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ChangeAsk;
import dev.marregui.comando.core.model.ChangeTexts;
import dev.marregui.comando.core.model.ConnectionSpec;
import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.model.PlanUsage;
import dev.marregui.comando.core.model.RepoStatus;
import dev.marregui.comando.core.model.SessionSpec;
import dev.marregui.comando.core.port.ApprovalPort;
import dev.marregui.comando.core.port.ClaudePort;
import dev.marregui.comando.core.port.DatabasePort;
import dev.marregui.comando.core.port.PersistencePort;
import dev.marregui.comando.core.port.ToolPort;
import dev.marregui.comando.core.port.UiPort;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.Layout;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * One fake for each of the six effect ports; each call is recorded with every argument it was given, as {@link Call}
 * says. A call to a shorter overload is recorded as the widest one, with the arguments it leaves out at their defaults.
 */
public final class RecordingPorts implements DatabasePort, ClaudePort, ApprovalPort, UiPort, PersistencePort, ToolPort {

    private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());

    /** The calls so far, in order. */
    public List<Call> calls() {
        synchronized (calls) {
            return List.copyOf(calls);
        }
    }

    public void clear() {
        calls.clear();
    }

    // ---- DatabasePort

    @Override
    public void open(final ConnectionSpec spec) {
        record("db.open", spec);
    }

    @Override
    public void close(final String name) {
        record("db.close", name);
    }

    @Override
    public void forgetSchema(final String name) {
        record("db.forgetSchema", name);
    }

    @Override
    public void test(final ConnectionSpec spec) {
        record("db.test", spec);
    }

    @Override
    public void execute(final long requestId, final ConnectionSpec spec, final String sql) {
        record("db.execute", requestId, spec, sql);
    }

    @Override
    public void cancel(final long requestId) {
        record("db.cancel", requestId);
    }

    @Override
    public void release(final long requestId) {
        record("db.release", requestId);
    }

    @Override
    public void loadSchema(final ConnectionSpec spec, final boolean show) {
        record("db.loadSchema", spec, show);
    }

    // ---- ClaudePort

    @Override
    public void start(final SessionSpec spec) {
        record("claude.start", spec);
    }

    @Override
    public void stop(final String name) {
        record("claude.stop", name);
    }

    @Override
    public void send(final String name, final String text, final String origin, final String preface) {
        send(name, text, origin, preface, false);
    }

    @Override
    public void send(final String name, final String text, final String origin, final String preface,
            final boolean delivered) {
        record("claude.send", name, text, origin, preface, delivered);
    }

    @Override
    public void interrupt(final String name) {
        record("claude.interrupt", name);
    }

    @Override
    public void clearTranscript(final String name) {
        record("claude.clearTranscript", name);
    }

    @Override
    public void loadHistory(final SessionSpec spec) {
        record("claude.loadHistory", spec);
    }

    @Override
    public void forget(final String name) {
        record("claude.forget", name);
    }

    @Override
    public void showSubagent(final String name, final String claudeSessionId, final String toolUseId) {
        record("claude.showSubagent", name, claudeSessionId, toolUseId);
    }

    // ---- ApprovalPort

    @Override
    public void resolve(final Approval approval, final ApprovalDecision decision) {
        record("approval.resolve", approval, decision);
    }

    // ---- UiPort

    @Override
    public void editPanel(final PanelId panel, final String text, final EditMode mode) {
        record("ui.editPanel", panel, text, mode);
    }

    @Override
    public void notifyDesktop(final String title, final String text) {
        record("ui.notifyDesktop", title, text);
    }

    @Override
    public void forgetPanel(final PanelId panel) {
        record("ui.forgetPanel", panel);
    }

    @Override
    public void deletePanel(final PanelId panel) {
        record("ui.deletePanel", panel);
    }

    @Override
    public void showFile(final String session, final String path, final String baseDir, final int line) {
        record("ui.showFile", session, path, baseDir, line);
    }

    @Override
    public void arrange(final Layout layout) {
        record("ui.arrange", layout);
    }

    @Override
    public void showFolder(final FolderRoot folder, final ViewSpec.TreeNode tree) {
        record("ui.showFolder", folder, tree);
    }

    @Override
    public void showRepos(final List<RepoStatus> repos) {
        record("ui.showRepos", repos);
    }

    @Override
    public void showChange(final ChangeTexts texts, final ChangeAsk ask) {
        record("ui.showChange", texts, ask);
    }

    @Override
    public void showPlanUsage(final PlanUsage usage) {
        record("ui.showPlanUsage", usage);
    }

    // ---- ToolPort

    @Override
    public void runGradle(final long runId, final String workDir, final String tasks) {
        record("tools.runGradle", runId, workDir, tasks);
    }

    @Override
    public void cancelRun(final long runId) {
        record("tools.cancelRun", runId);
    }

    @Override
    public void forgetRun(final long runId) {
        record("tools.forgetRun", runId);
    }

    @Override
    public void readFolders(final List<FolderRoot> folders) {
        record("tools.readFolders", folders);
    }

    @Override
    public void watchFolders(final List<FolderRoot> folders) {
        watchFolders(folders, Map.of());
    }

    @Override
    public void watchFolders(final List<FolderRoot> folders, final Map<String, List<String>> open) {
        record("tools.watchFolders", folders, open);
    }

    @Override
    public void watchRepos(final List<FolderRoot> folders, final boolean changesShown) {
        record("tools.watchRepos", folders, changesShown);
    }

    @Override
    public void readChange(final String root, final RepoStatus.FileChange change, final ChangeAsk ask) {
        record("tools.readChange", root, change, ask);
    }

    @Override
    public void deleteFiles(final FolderRoot folder, final List<String> paths) {
        record("tools.deleteFiles", folder, paths);
    }

    @Override
    public void rollBack(final String root, final List<RepoStatus.FileChange> changes) {
        record("tools.rollBack", root, changes);
    }

    @Override
    public void removeFiles(final String root, final List<String> paths) {
        record("tools.removeFiles", root, paths);
    }

    @Override
    public void unstage(final String root, final List<String> paths) {
        record("tools.unstage", root, paths);
    }

    // ---- PersistencePort

    @Override
    public void saveConnections(final List<ConnectionSpec> specs) {
        record("persistence.saveConnections", specs);
    }

    @Override
    public void saveSessions(final List<SessionSpec> specs) {
        record("persistence.saveSessions", specs);
    }

    @Override
    public void saveFolders(final List<FolderRoot> folders) {
        record("persistence.saveFolders", folders);
    }

    @Override
    public void savePanels(final List<PanelState> panels, final List<PanelState> closed) {
        record("persistence.savePanels", panels, closed);
    }

    private void record(final String method, final Object... args) {
        calls.add(Call.of(method, args));
    }

    /** One call: the port and its method, as {@code db.open}, and the arguments in the method's order. */
    public record Call(String method, List<Object> args) {

        public static Call of(final String method, final Object... args) {
            return new Call(method, Collections.unmodifiableList(new ArrayList<>(Arrays.asList(args))));
        }
    }
}
