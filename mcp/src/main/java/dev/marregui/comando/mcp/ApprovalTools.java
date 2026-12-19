package dev.marregui.comando.mcp;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import dev.marregui.comando.core.intent.Intent;
import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.model.ApprovalDecision;
import dev.marregui.comando.core.model.ApprovalKind;
import dev.marregui.comando.core.model.PermissionRules;
import dev.marregui.comando.core.port.IntentSink;
import dev.marregui.comando.core.resource.SessionKind;
import dev.marregui.comando.core.state.AppState;
import dev.marregui.comando.core.state.Notice;
import dev.marregui.comando.mcp.McpTools.Outcome;

/**
 * The tools that put a card before the user: {@code approve}, Claude Code's permission prompt, with the answer in the
 * form Claude Code expects back, and {@code ask_user}'s questions.
 */
final class ApprovalTools {

    private static final String BYPASS = "bypassPermissions";
    private static final String PLAN_MODE = "plan";
    /**
     * The tools whose card, in a session in bypass, is Claude Code's own check and never a rule the user set (record
     * 164): the kit's ask rules name MCP tools (Slack and Gmail sends), whose cards still go to the user.
     */
    private static final Set<String> SELF_ALLOWED_TOOLS = Set.of("Bash", "Edit", "Write", "MultiEdit", "NotebookEdit");
    /**
     * {@code rm} or {@code rmdir} as a word anywhere in a command, a path to either included, {@code git rm} not: the
     * Bash card of a session in bypass that still goes to the user (record 164), as a removal is the call that cannot
     * be undone; the word inside a string matches too, which costs one card.
     */
    private static final Pattern REMOVES = Pattern.compile("(?<![\\w.-])(?<!\\bgit\\s)(?:\\S*/)?rm(?:dir)?(?![\\w.-])");
    private final IntentSink sink;
    private final Supplier<AppState> state;
    private final AuditLog audit;
    private final ApprovalCards cards;

    ApprovalTools(
            final IntentSink sink,
            final Supplier<AppState> state,
            final AuditLog audit,
            final ApprovalCards cards
    ) {
        this.sink = sink;
        this.state = state;
        this.audit = audit;
        this.cards = cards;
    }

    Outcome askUser(final String session, final JsonNode args) {
        final JsonNode questions = args.path("questions");
        if (!questions.isArray() || questions.isEmpty() || questions.size() > 4) {
            return Outcome.fail("Provide one to four questions.");
        }
        final Set<String> seen = new LinkedHashSet<>();
        for (final JsonNode question : questions) {
            final JsonNode wording = question.path("question");
            if (!wording.isString() || wording.asString("").isBlank() || !seen.add(wording.asString("").strip())) {
                return Outcome.fail("Each question needs distinct, non-empty wording.");
            }
            final JsonNode options = question.path("options");
            if (!options.isMissingNode() && (!options.isArray() || options.size() > 5)) {
                return Outcome.fail("A question can have up to five options.");
            }
            final Set<String> labels = new LinkedHashSet<>();
            for (final JsonNode option : options) {
                final JsonNode label = option.path("label");
                if (!label.isString() || label.asString("").isBlank() || !labels.add(label.asString("").strip())) {
                    return Outcome.fail("Each option needs a distinct, non-empty label.");
                }
            }
        }
        final String tool = ApprovalKind.ASK_USER;
        final ApprovalDecision decision = cards.ask(session, ApprovalKind.QUESTION, tool, args.toString(),
                Summaries.of(tool, args), "");
        return switch (decision) {
            case ApprovalDecision.Answer answer -> {
                final ObjectNode result = Json.object();
                answer.answers().forEach(result.putObject("answers")::put);
                answer.feedback().forEach(result.putObject("feedback")::put);
                yield Outcome.ok(result.toString());
            }
            case ApprovalDecision.Deny deny ->
                    Outcome.fail(deny.message().isBlank() ? "The user skipped the question." : deny.message());
            case ApprovalDecision.Allow _ -> Outcome.fail("The question was closed without an answer.");
        };
    }

    Outcome approve(final String session, final JsonNode args) {
        final String tool = args.path("tool_name").asString("");
        final JsonNode input = args.path("input");
        if (tool.isEmpty() || !input.isObject()) {
            return Outcome.fail("approve takes {tool_name, input}");
        }
        final ApprovalKind kind = ApprovalKind.ofTool(tool);
        if (allowsItself(session, kind, tool, input)) {
            audit.record(session, "approval", tool, McpTools.redacted(input), McpTools.SELF_ALLOWED);
            final String call = McpTools.firstLine(Summaries.of(tool, input));
            sink.dispatch(new Intent.Notify(Notice.Level.INFO, "Allowed for " + session + ": " + call, false));
            return Outcome.ok(permissionResult(session, tool, (ObjectNode) input, ApprovalDecision.allowOnce()));
        }
        final ApprovalDecision decision = cards.ask(session, kind, tool, input.toString(), Summaries.of(tool, input),
                args.path("tool_use_id").asString(""));
        audit.record(session, "approval", tool, McpTools.redacted(input), decision.toString());
        return Outcome.ok(permissionResult(session, tool, (ObjectNode) input, decision));
    }

    /** The JSON Claude Code expects back from a permission-prompt tool. */
    String permissionResult(
            final String session,
            final String tool,
            final ObjectNode input,
            final ApprovalDecision decision
    ) {
        final ObjectNode r = Json.object();
        switch (decision) {
            case ApprovalDecision.Deny d -> {
                r.put("behavior", "deny");
                r.put("message", d.message().isBlank() ? "The user denied this." : d.message());
            }
            case ApprovalDecision.Answer a -> {
                r.put("behavior", "allow");
                final ObjectNode updated = input.deepCopy();
                final ObjectNode answers = updated.putObject("answers");
                a.answers().forEach(answers::put);
                r.set("updatedInput", updated);
            }
            case ApprovalDecision.Allow a -> {
                r.put("behavior", "allow");
                r.set("updatedInput", input);
                final boolean plan = ApprovalKind.ofTool(tool) == ApprovalKind.PLAN;
                if (plan && onlyPlans(session)) {
                    // a session made to only plan (a peer's consult session) stays in plan mode: the plan runs once
                    break;
                }
                // accept edits asks for more than bypass does, so a session in bypass goes back to it
                final boolean keepsBypass = plan && runsInBypass(session);
                if (a.scope() == ApprovalDecision.Scope.ONCE && !keepsBypass) {
                    break;
                }
                final ObjectNode update = r.putArray("updatedPermissions").addObject();
                if (plan) {
                    // a plan approved beyond once sets the session to accept edits, as the terminal's third choice
                    // does; a session in bypass gets that mode back on either approval
                    update.put("type", "setMode");
                    update.put("mode", keepsBypass ? BYPASS : "acceptEdits");
                    update.put("destination", "session");
                    break;
                }
                final PermissionRules.Rules rules =
                        PermissionRules.rules(tool, field -> input.path(field).asString(""));
                update.put("type", "addRules");
                final ArrayNode entries = update.putArray("rules");
                for (final PermissionRules.Rule rule : rules.rules()) {
                    final ObjectNode entry = entries.addObject();
                    entry.put("toolName", rule.toolName());
                    if (!rule.ruleContent().isEmpty()) {
                        entry.put("ruleContent", rule.ruleContent());
                    }
                }
                update.put("behavior", "allow");
                // the card offers no Always for a rule that may not be saved; an Always for one stays in the session
                final boolean save = a.scope() == ApprovalDecision.Scope.ALWAYS && rules.persistable();
                update.put("destination", save ? "localSettings" : "session");
            }
        }
        return r.toString();
    }

    /**
     * Whether comando answers Claude Code's card itself, allowing the call once (record 164): a call of a file or
     * shell tool from a session in bypass (the mode it reported, the kit's before it reported one), where a card is
     * Claude Code's own check (a command its parser cannot read). An MCP tool, a question, a plan, a session in plan
     * mode and a command that removes files still go to the user.
     */
    private boolean allowsItself(
            final String session,
            final ApprovalKind kind,
            final String tool,
            final JsonNode input
    ) {
        if (kind != ApprovalKind.TOOL || !SELF_ALLOWED_TOOLS.contains(tool)) {
            return false;
        }
        final String reported = state.get().session(session).map(s -> s.info().permissionMode()).orElse("");
        // unlike a plan's approval, a session in plan mode keeps its cards whatever the kit's mode
        final String mode = reported.isEmpty() ? SessionKind.INSTANCE.defaults().permissionMode() : reported;
        final boolean removes = "Bash".equals(tool) && REMOVES.matcher(input.path("command").asString("")).find();
        return BYPASS.equals(mode) && !removes;
    }

    /**
     * Whether the session runs in bypass. Claude Code ignores a switch to bypass in a session not launched in it, so
     * the mode the session reported decides; one that reported nothing yet, or the plan it is in, goes by the kit.
     */
    private boolean runsInBypass(final String session) {
        final String reported = state.get().session(session).map(s -> s.info().permissionMode()).orElse("");
        final boolean unknown = reported.isEmpty() || PLAN_MODE.equals(reported);
        return BYPASS.equals(unknown ? SessionKind.INSTANCE.defaults().permissionMode() : reported);
    }

    /** Whether {@code session}'s spec has it only plan, so no approval may move it out of plan mode. */
    private boolean onlyPlans(final String session) {
        return state.get().session(session).map(s -> s.spec().planMode()).orElse(false);
    }
}
