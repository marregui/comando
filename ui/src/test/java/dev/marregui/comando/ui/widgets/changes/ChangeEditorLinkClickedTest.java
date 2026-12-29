package dev.marregui.comando.ui.widgets.changes;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// [ChangeEditor], a heading's link clicked, tried after every event
/// in which the rendered sides of a file read again level: both sides end with the heading at the top.
class ChangeEditorLinkClickedTest extends ChangeEditorFixture {

    /// As [#linkFollowed], the link clicked, one side's to the other's with a block added or none.
    @ParameterizedTest
    @CsvSource({"0,5,-1", "1,5,-1", "0,0,-1", "1,0,-1"})
    void aHeadingsLinkClickedWhileTheSidesLevelEndsAtTheHeading(final int linked, final int added, final int resized)
            throws Exception {
        linkFollowed(linked, added, resized, FollowedBy.CLICK);
    }
}
