package dev.marregui.comando.ui.widgets.transcript.render;

import dev.marregui.comando.core.transcript.Block;

final class ToolItem extends ToolCallItem {

    ToolItem(final Block.ToolCall b) {
        super(b);
    }

    ToolItem(final Block.ToolCall b, final long order, final long[] times) {
        super(b, order, times);
    }
}
