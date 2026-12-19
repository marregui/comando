package dev.marregui.comando.ui.panels.files;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.swing.Icon;

import dev.marregui.comando.core.model.FolderRoot;
import dev.marregui.comando.core.view.ViewSpec;
import dev.marregui.comando.ui.kit.icon.Icons;
import dev.marregui.comando.ui.kit.text.SourceLinks;



/**
 * Which icon a node of the Files tab shows: a folder row's as configured, a folder's or a file's by its name and kind.
 */
final class FileIcons {

    private FileIcons() {
    }

    /**
     * The icon of a node: folders (work folders apart), then files by name and extension; a folder's index file has
     * the index icon. Empty for an entry that is neither, such as {@link FilesTab#READING}: the look's own leaf icon
     * then.
     */
    static String iconName(final ViewSpec.TreeNode n, final Set<String> indexNames) {
        final String name = n.label().toLowerCase(Locale.ROOT);
        if (!n.link().startsWith(SourceLinks.SCHEME)) {
            if (n.children().isEmpty() && n.detail().isEmpty() || n.label().equals(ViewSpec.TreeNode.MORE)) {
                return "";
            }
            return name.equals("work") ? "folder-work" : "folder";
        }
        if (indexNames.contains(name)) {
            return "index";
        }
        final String ext = name.lastIndexOf('.') < 0 ? "" : name.substring(name.lastIndexOf('.') + 1);
        if (name.contains("plan") && ext.equals("md")) {
            return "plan";
        }
        if (name.startsWith("read-")) {
            return "read";
        }
        return switch (ext) {
            case "md", "markdown" -> "markdown";
            case "java", "kt", "kts", "py", "js", "ts", "go", "clj", "rs", "c", "h", "cpp", "scala", "groovy" -> "code";
            case "json", "jsonl", "yaml", "yml", "toml", "xml", "properties", "conf" -> "json";
            case "sh", "zsh", "bash" -> "terminal";
            case "sql" -> "database";
            case "csv", "tsv", "parquet" -> "table";
            case "png", "jpg", "jpeg", "gif", "svg", "webp" -> "image";
            case "patch", "diff" -> "diff";
            case "txt", "log", "out" -> "text";
            default -> "file";
        };
    }

    /**
     * The icon called {@code name}: a folder's along the tint's ramp, from the sidebar's family (record 98); a file's
     * as its kind's colours have it.
     */
    static Icon icon(final String name) {
        return Icons.folder(name);
    }

    /** {@code folder} for the plain icon, else {@code folder-<icon>}. */
    static String rowIconName(final FolderRoot f) {
        return f.icon().equals(FolderRoot.FOLDER) ? "folder" : "folder-" + f.icon();
    }

    /** The folders' index file names, lower case, as each cell's icon asks. */
    static Set<String> indexNames(final List<FolderRoot> folders) {
        final Set<String> names = new HashSet<>();
        for (final FolderRoot f : folders) {
            if (!f.index().isEmpty()) {
                names.add(Path.of(f.index()).getFileName().toString().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }
}
