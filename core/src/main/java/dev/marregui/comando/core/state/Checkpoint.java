package dev.marregui.comando.core.state;

/**
 * Where a session stands with its checkpoint: whether one runs, what follows it, and whether the next turn's end may
 * start one. {@link SessionState#isCheckpointing()} and {@link SessionState#awaitsCheckpoint()} read it together with
 * the session's turns.
 *
 * @param compacts  the session_checkpoint tool's command, or the automatic checkpoint's, runs: when its turn ends, the
 *                  conversation is compacted
 * @param armed     a model call has read the context below the checkpoint threshold since the last checkpoint command:
 *                  the next turn that ends at or above it runs the automatic checkpoint
 * @param turns     the turns still to end, the session's queue up to and including a checkpoint command or the
 *                  {@code /compact} that follows it; 0 when none is under way
 * @param continues the automatic checkpoint runs, its command or the {@code /compact} that follows it: when the
 *                  compaction's turn ends normally, the session is prompted to carry on with its work (record 129's
 *                  amendment); cleared on every way the checkpoint can end otherwise
 * @param carriedOn the automatic checkpoint's carry-on prompt was sent and neither a prompt of the user's or of another
 *                  session's has run since nor a model call has read the context below the threshold: a turn that ends
 *                  at or above it then runs no automatic checkpoint, so a compaction that cannot get below it does not
 *                  repeat the checkpoint and its carry-on
 */
public record Checkpoint(boolean compacts, boolean armed, int turns, boolean continues, boolean carriedOn) {

    /** No checkpoint under way, and the first crossing of the threshold runs one. */
    public static final Checkpoint FRESH = new Checkpoint(false, true, 0, false, false);

    public Checkpoint {
        if (turns < 0) {
            throw new IllegalArgumentException("turns is negative [turns=" + turns + ']');
        }
    }

    public Checkpoint withCompacts(final boolean newCompacts) {
        return new Checkpoint(newCompacts, armed, turns, continues, carriedOn);
    }

    public Checkpoint withArmed(final boolean newArmed) {
        return new Checkpoint(compacts, newArmed, turns, continues, carriedOn);
    }

    public Checkpoint withTurns(final int newTurns) {
        return new Checkpoint(compacts, armed, newTurns, continues, carriedOn);
    }

    public Checkpoint withContinues(final boolean newContinues) {
        return new Checkpoint(compacts, armed, turns, newContinues, carriedOn);
    }

    public Checkpoint withCarriedOn(final boolean newCarriedOn) {
        return new Checkpoint(compacts, armed, turns, continues, newCarriedOn);
    }
}
