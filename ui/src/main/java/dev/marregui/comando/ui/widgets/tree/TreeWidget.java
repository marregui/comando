package dev.marregui.comando.ui.widgets.tree;

import javax.swing.JComponent;
import javax.swing.JPopupMenu;

import dev.marregui.comando.core.intent.EditMode;
import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.contract.Widget;
import dev.marregui.comando.ui.contract.WidgetContext;
import dev.marregui.comando.ui.contract.capability.Capabilities;
import dev.marregui.comando.ui.contract.capability.Copyable;
import dev.marregui.comando.ui.kit.icon.IconMenus;
import dev.marregui.comando.ui.kit.text.SourceLinks;
import dev.marregui.comando.ui.kit.tree.TreeView;

/** A labelled tree: test results, a schema, a folder. A node with a file link opens the file. */
public final class TreeWidget implements Widget<ViewSpec.Tree>, Copyable {

    /**
     * Links: {@code comando-file:} opens the file at the line; {@code comando-insert:} puts the text at the editor's
     * caret.
     */
    static final String INSERT = "comando-insert:";

    private final TreeView tree = new TreeView();

    private boolean rendered;

    public TreeWidget(final WidgetContext context) {
        tree.onActivate(n -> open(context, n));
        tree.onMenu((n, e) -> {
            if (!n.link().isEmpty()) {
                final JPopupMenu menu = new JPopupMenu();
                final boolean insert = n.link().startsWith(INSERT);
                menu.add(IconMenus.item(insert ? "Insert into the editor" : "Open",
                        insert ? "insert-text" : "open-file", () -> open(context, n)));
                menu.show(e.getComponent(), e.getX(), e.getY());
            }
        });
        Capabilities.mark(tree.component(), this);
    }

    @Override
    public JComponent component() {
        return tree.component();
    }

    /** The first view opens two levels; a refresh keeps what the user opened and selected. */
    @Override
    public void render(final ViewSpec.Tree view) {
        if (rendered) {
            tree.update(view.root());
        } else {
            rendered = true;
            tree.setRoot(view.root(), 2);
        }
    }

    @Override
    public String copyText() {
        return tree.copyText();
    }

    /** True once a tree is shown: its root is a node, so the copy holds at least its label. */
    @Override
    public boolean canCopy() {
        return rendered;
    }

    private static void open(final WidgetContext context, final ViewSpec.TreeNode n) {
        if (n.link().startsWith(SourceLinks.SCHEME)) {
            context.intents().dispatch(new Intent.OpenFile("", SourceLinks.path(n.link()), SourceLinks.line(n.link())));
        } else if (n.link().startsWith(INSERT)) {
            context.intents().dispatch(new Intent.EditPanel(null, n.link().substring(INSERT.length()), EditMode.CARET));
        }
    }
}
