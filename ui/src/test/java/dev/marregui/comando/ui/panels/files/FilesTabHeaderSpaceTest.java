package dev.marregui.comando.ui.panels.files;

import java.util.List;
import java.util.stream.IntStream;
import javax.swing.JTree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.model.PanelId;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.PanelState;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.async.OnEdt;

import static org.assertj.core.api.Assertions.assertThat;

/// [FilesTab]'s separators after the folders' groups change: every row is as high as in a tab opened with the folders
/// as they are now.
/// - a row whose own node stayed equal gains the space of the separator the change put above it
/// - so do the rows of folders not read yet, whose tree stays equal as a whole
@ExtendWith(OnEdt.class)
class FilesTabHeaderSpaceTest {

    /// Three read folders in no group; the first two then join a group and share no parent folder, so every row keeps
    /// its name and the third gets a separator above it: its row is as high as in a tab opened with these folders. The
    /// timeout, far above the test's run time, bounds the wait for the event thread.
    @Test
    @Timeout(60)
    void aRowBelowARegroupedOneTakesTheSpaceOfItsSeparator() {
        final FolderRoot three = folder("Three", "/c/three", "");
        final List<FolderRoot> before = List.of(folder("One", "/a/one", ""), folder("Two", "/b/two", ""), three);
        final List<FolderRoot> after = List.of(folder("One", "/a/one", "Docs"), folder("Two", "/b/two", "Docs"),
                three);
        final FilesTab changed = read(before);
        assertThat(rowHeights(changed)).as("laid out before the change").hasSize(3).allMatch(h -> h > 0);
        changed.render(state(after));

        assertThat(rowHeights(changed)).as("the third row, with its separator").isEqualTo(rowHeights(read(after)));
    }

    /// Three folders not read yet, in one group and with no parent folder in common; the first then leaves the group,
    /// which changes no row's name or files. The timeout, far above the test's run time, bounds the wait for the event
    /// thread.
    @Test
    @Timeout(60)
    void theRowsOfUnreadFoldersTakeTheSpaceOfTheirSeparators() {
        final FolderRoot two = folder("Two", "/b/two", "Docs");
        final FolderRoot three = folder("Three", "/c/three", "Docs");
        final List<FolderRoot> after = List.of(folder("One", "/a/one", ""), two, three);
        final FilesTab changed = unread(List.of(folder("One", "/a/one", "Docs"), two, three));
        final List<Integer> before = rowHeights(changed);
        changed.render(state(after));

        final List<Integer> fresh = rowHeights(unread(after));
        assertThat(fresh).as("the change moves a separator").isNotEqualTo(before);
        assertThat(rowHeights(changed)).isEqualTo(fresh);
    }

    private static FolderRoot folder(final String name, final String path, final String group) {
        return new FolderRoot(name, path, "", List.of(), FolderRoot.FOLDER, false, "", group);
    }

    private static List<Integer> rowHeights(final FilesTab tab) {
        final JTree tree = tab.tree().tree();
        return IntStream.range(0, tree.getRowCount()).mapToObj(row -> tree.getRowBounds(row).height).toList();
    }

    private static AppState state(final List<FolderRoot> folders) {
        return AppState.initial(List.of(new PanelState(new PanelId("p"), "scratch", "", "")), List.of(), List.of(),
                folders);
    }

    private static FilesTab read(final List<FolderRoot> folders) {
        final FilesTab tab = unread(folders);
        for (final FolderRoot f : folders) {
            tab.show(f, new ViewSpec.TreeNode(f.name(), "", List.of(new ViewSpec.TreeNode("a.md", "", List.of()))));
        }
        return tab;
    }

    private static FilesTab unread(final List<FolderRoot> folders) {
        final FilesTab tab = new FilesTab(_ -> { }, _ -> { }, _ -> { }, (_, _, _, _) -> 1);
        tab.render(state(folders));
        tab.showing();
        tab.tree().component().setSize(260, 400);
        return tab;
    }
}
