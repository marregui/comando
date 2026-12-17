# 44. Sessions prompt each other without asking

| Date | Status | Decided by |
|---|---|---|
| 2026-10-15 | accepted; amended (see Amendments); changed in part by [record 121](0121-an-agent-has-every-action-the-user-has.md) | Miguel and Claude |

Status history: accepted; amended by [record 121](0121-an-agent-has-every-action-the-user-has.md), 2026-11-01 and 2026-12-03 (see Amendments).

## 1. Context

[Record 41](0041-a-session-can-prompt-another.md) let a session prompt another through `session_send`, with a
session-prompt card for every prompt: Send or Deny, no scope. In use every card was answered Send; the card delayed
the work and asked for an answer that was never withheld. This record replaces that consent rule.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| consent | `session_send` asks nothing: the prompt is added to the receiving session's panel and run at once | the sessions are trusted with each other |
| what stays | the prompt is headed `[from session <sender>]` in the panel and in what the receiving session reads; it runs in the receiving panel, where the user sees it; the audit log records every call; prompting itself, an unknown session and a session with no open panel are still refused; a busy receiver takes it after its current turn | the user follows every prompt without being asked |
| the tool's guidance | the tool still says to hand work to another session only when the user asked | no session starts a conversation the user did not want |
| the card kind | `ApprovalKind.SESSION_PROMPT` and its card are removed | no code for a question nobody is asked |
| a stopped session | `session_send` refuses a session that is not running; only the user starts it | stopping a session is the circuit breaker for sessions that keep prompting each other: a prompt run in a panel starts a stopped session, so without this refusal the other session would start it again |

Miguel decided that the sessions are a trusted community and that approval between them is always granted; Claude
decided how.

## 3. Consequences

The consent row of record 41 is replaced; the rest of record 41 stands. Nothing limits two sessions prompting each
other back and forth (each prompt a turn, each turn tokens). Miguel accepted that risk on 2026-10-15; the breaker is to
stop either session, which ends the loop because the other cannot start it again. The only approval a session can
still leave behind when a turn ends is a statement card
([record 43](0043-a-session-waiting-on-background-work-shows-it.md)).

## Amendments

2026-10-29, by [record 121](0121-an-agent-has-every-action-the-user-has.md): sessions have every action the user has,
`session_start` and `session_fresh` among them. The circuit breaker holds in a narrower form: a stopped session is
started again only by the user or by a session that created it, directly or through others; stopping either side of a
loop still ends it.

2026-11-01, first-release review, with [record 121](0121-an-agent-has-every-action-the-user-has.md)'s amendment of the
same day: the breaker holds on every route that would start a stopped session, not on `session_start` and
`session_fresh` alone. `panel_run` into the session's panel, `session_command`, `session_checkpoint` and
`decision_settle` start a stopped session only for the user or one of its creators; the reducer refuses the start
(`TurnRules.runPrompt`) and the tool answers the refusal. Tested in `ReducerTest` and `ActionToolsTest`.

2026-12-03, Miguel: the breaker holds for a session someone stopped, not for every session that is not running. A
session closed because comando quit, or whose process ended on its own, was not stopped: any session starts it, so
after a restart the sessions start each other again. `SessionState.stopped` is set by a stop and cleared by the next
start; it is not saved, so a restart clears it. Every route follows it, `session_send` included: the table's "a
stopped session" row now reads "a session someone stopped". The refusal names the stop ("which was stopped"). Tested
in `ReducerTest`, `ActionToolsTest` and `PeersTest`.
