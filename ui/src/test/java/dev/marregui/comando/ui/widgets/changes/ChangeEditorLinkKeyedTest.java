package dev.marregui.comando.ui.widgets.changes;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// [ChangeEditor], a heading's link followed by key, tried after every event
/// in which the rendered sides of a file read again level: both sides end with the heading at the top.
class ChangeEditorLinkKeyedTest extends ChangeEditorFixture {

    /// As [#linkFollowed], the link followed by key, by itself or right after the caret's step down.
    @ParameterizedTest
    @CsvSource({"0,5,0,KEY", "0,5,5,KEY", "0,0,3,KEY", "0,5,0,KEY_AFTER_DOWN", "0,5,5,KEY_AFTER_DOWN"})
    void aHeadingsLinkFollowedByKeyEndsAtTheHeading(final int linked, final int added, final int resized,
                                                    final FollowedBy by) throws Exception {
        linkFollowed(linked, added, resized, by);
    }
}
