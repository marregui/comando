package dev.marregui.comando.ui.widgets.changes;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// [ChangeEditor], a heading's link followed by key after a page down, tried after every event
/// in which the rendered sides of a file read again level: both sides end with the heading at the top.
class ChangeEditorLinkPagedTest extends ChangeEditorFixture {

    /// As [#linkFollowed], the link followed by key right after a page down.
    @ParameterizedTest
    @CsvSource({"0,5,0", "0,5,5", "1,0,3"})
    void aHeadingsLinkFollowedByKeyAfterAPageDownEndsAtTheHeading(final int linked, final int added,
                                                                  final int resized) throws Exception {
        linkFollowed(linked, added, resized, FollowedBy.KEY_AFTER_PAGE_DOWN);
    }
}
