package dev.marregui.comando.ui.widgets.changes;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// [ChangeEditor], a heading's link clicked as the window's size changes, tried after every event
/// in which the rendered sides of a file read again level: both sides end with the heading at the top.
class ChangeEditorLinkSizedTest extends ChangeEditorFixture {

    /// As [#linkFollowed], the link clicked, and the sides levelled again for a change of size right after it.
    @ParameterizedTest
    @CsvSource({"0,5,0", "0,5,5", "0,0,3", "1,0,3"})
    void aHeadingsLinkClickedAsTheSizeChangesEndsAtTheHeading(final int linked, final int added, final int resized)
            throws Exception {
        linkFollowed(linked, added, resized, FollowedBy.CLICK);
    }
}
