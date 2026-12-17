package dev.marregui.comando.testkit;

import dev.marregui.comando.core.model.SessionSpec;

/** Session specs as tests set them up, through what comando itself never changes on a spec. */
public final class Specs {

    private Specs() {
    }

    /** {@code spec} with {@code checkpoint} as the prompt Reflect sends; empty hides Reflect. */
    public static SessionSpec withCheckpoint(final SessionSpec spec, final String checkpoint) {
        return new SessionSpec(spec.name(), spec.workDir(), spec.model(), spec.effort(), spec.budgetUsd(),
                spec.claudeSessionId(), spec.startMode(), checkpoint, spec.carried(), spec.createdBy(), spec.family(),
                spec.unreadMillis(), spec.planMode());
    }
}
