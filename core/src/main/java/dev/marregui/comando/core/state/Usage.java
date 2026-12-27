package dev.marregui.comando.core.state;

/**
 * What a session has spent and how full its context is.
 *
 * @param costUsd       spend Claude Code reports for this process
 * @param contextTokens the context size: input tokens, cache included, of the latest model call or turn
 * @param contextWindow the model's context window as last reported, 0 when unknown
 */
public record Usage(double costUsd, long contextTokens, long contextWindow) {

    /** Nothing spent and nothing reported. */
    public static final Usage NONE = new Usage(0.0, 0L, 0L);

    /** The context as reported, the spend as it was; a value at 0 or below keeps the one known. */
    public Usage withContext(final long tokens, final long window) {
        return new Usage(costUsd, tokens > 0 ? tokens : contextTokens, window > 0 ? window : contextWindow);
    }
}
