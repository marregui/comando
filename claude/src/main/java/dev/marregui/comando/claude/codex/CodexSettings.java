package dev.marregui.comando.claude.codex;

import java.nio.file.Path;

/**
 * How comando runs a Codex session (ADR 0197).
 *
 * @param codexExecutable       the {@code codex} binary, run as {@code codex app-server}
 * @param kitRoot               the kit whose {@code skills/} a session lists and whose guard hooks its commands pass
 * @param dataRoot              the active instance's data root to expose to tools and hooks
 * @param developerInstructions text every thread starts with, beside Codex's own; empty for none
 */
public record CodexSettings(String codexExecutable, Path kitRoot, Path dataRoot, String developerInstructions) {

    public CodexSettings {
        developerInstructions = developerInstructions == null ? "" : developerInstructions;
    }
}
