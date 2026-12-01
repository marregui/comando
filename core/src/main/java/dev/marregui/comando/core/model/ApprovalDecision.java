package dev.marregui.comando.core.model;

import java.util.Map;
import java.util.Objects;

/** The user's answer to an approval card. */
public sealed interface ApprovalDecision {

    /**
     * Scope of an allow: this call only, the rest of the session, or a rule saved in local settings; the rule is the
     * one {@link PermissionRules} derives. On {@code ExitPlanMode}, SESSION or ALWAYS means "approve the plan and
     * switch the session to accept edits", unless the session stays in bypass, which asks for less.
     */
    enum Scope { ONCE, SESSION, ALWAYS }

    record Allow(Scope scope) implements ApprovalDecision {
        public Allow {
            Objects.requireNonNull(scope, "scope");
        }
    }

    record Deny(String message) implements ApprovalDecision {
        public Deny {
            Objects.requireNonNull(message, "message");
        }
    }

    /** Answers keyed by question text, with optional feedback alongside a chosen option. */
    record Answer(Map<String, String> answers, Map<String, String> feedback) implements ApprovalDecision {
        public Answer {
            answers = Map.copyOf(answers);
            feedback = feedback == null ? Map.of() : Map.copyOf(feedback);
        }

        public Answer(final Map<String, String> answers) {
            this(answers, Map.of());
        }
    }

    static ApprovalDecision allowOnce() {
        return new Allow(Scope.ONCE);
    }
}
