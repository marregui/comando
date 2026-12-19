package dev.marregui.comando.ui.panels.files;

import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

import dev.marregui.comando.core.model.FolderRoot;

/**
 * The sidebar's two folder tabs and which configured folders each holds (records 152, 200): Brain the folders of the
 * group {@code Brain} and those with the scratchpad's icon, Kit every other folder. The Brain tab shows a scratchpad's
 * folder in a group of its own, {@link #SCRATCHPAD_GROUP}, after the brain's, so its row reads SCRATCHPAD as the
 * brain's reads BRAIN.
 */
public enum FilesShelf implements Function<List<FolderRoot>, List<FolderRoot>> {
    KIT("Kit", "files-kit", "the kit's folders and their git changes; double-click a file to open it"),
    BRAIN("Brain", "files-brain", "the brain's folders and their git changes; double-click a file to open it");

    /** The group whose folders the Brain tab holds. */
    static final String BRAIN_GROUP = "Brain";
    /** The icon of a scratchpad's folder ({@link FolderRoot#ICONS}). */
    static final String SCRATCHPAD_ICON = "scratchpad";
    /** The group the Brain tab shows a scratchpad's folder in. */
    static final String SCRATCHPAD_GROUP = "Scratchpad";

    private final String icon;
    private final String tip;
    private final String title;

    FilesShelf(final String title, final String icon, final String tip) {
        this.title = title;
        this.icon = icon;
        this.tip = tip;
    }

    /** The folders of {@code all} this tab holds, as it shows them and in its order: a scratchpad's last. */
    @Override
    public List<FolderRoot> apply(final List<FolderRoot> all) {
        return all.stream().filter(f -> of(f) == this).map(FilesShelf::shown)
                .sorted(Comparator.comparing(f -> f.icon().equals(SCRATCHPAD_ICON))).toList();
    }

    /** The tab's name. */
    public String title() {
        return title;
    }

    public String icon() {
        return icon;
    }

    public String tip() {
        return tip;
    }

    /** The shelf that holds {@code f}. */
    static FilesShelf of(final FolderRoot f) {
        return f.icon().equals(SCRATCHPAD_ICON) || f.group().equalsIgnoreCase(BRAIN_GROUP) ? BRAIN : KIT;
    }

    /** {@code f} as its tab shows it: a scratchpad's folder in the scratchpad's group. */
    private static FolderRoot shown(final FolderRoot f) {
        return f.icon().equals(SCRATCHPAD_ICON)
                ? new FolderRoot(f.name(), f.path(), f.index(), f.excludes(), f.icon(), f.deletable(), f.listedIn(),
                        SCRATCHPAD_GROUP)
                : f;
    }
}
