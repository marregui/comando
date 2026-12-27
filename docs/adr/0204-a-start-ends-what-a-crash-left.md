# 204. A session's start ends the process a crash left

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted; built; adds to [record 4](0004-a-session-open-in-another-terminal.md) | Miguel |

## 1. Context

A session's process ends when comando quits. When comando crashes, a process in the middle of a turn works on. On
2026-12-25 the next comando resumed the same conversation beside it, and two processes worked on one task for about two
minutes. comando could not tell: nothing recorded the processes it started.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| what is kept | a file per running process in `run/`, `<pid>-<start>.process.json`: session, conversation (rewritten when it changes), pid, start time, comando's pid; deleted when the process has ended | a comando that crashes leaves the files of what still runs |
| when it is used | at a session's start, for the processes a former comando kept under the session's name or its conversation | a session renamed since is found by its conversation |
| what happens | the process and what it started get SIGTERM, after 3 s SIGKILL; the session starts once they have ended, and its transcript names the pid | nobody reads the process's output or answers its approvals, and waiting for its turn could hold the session for hours |
| when it does not end, or comando itself runs inside it | the session does not start, and says why | two processes never write one conversation |
| when only a child of it does not end | the session starts, and the note names the child | the child does not write the conversation |
| which process is never ended | one whose start time differs, as its pid is another's by now; one whose own comando still runs | a signal reaches only what a crashed comando started |

## 3. Consequences

- The command the former process was running is cut off; the files it changed stay as they are.
- What it wrote to the conversation after the crash is in the conversation the session resumes, and may be missing from
  the transcript shown, which the note says.
- A session nobody starts again leaves its former process to end by itself.
- A conversation open in a terminal is still not seen: record 4 holds for it.

2026-12-27: a start also waits for a process this comando is still ending on the same conversation, after a stop or a
removal: up to 11 s for Claude Code, 12 s for Codex. Past that the session does not start, and says why.
What the old process started and no signal ends, another user's process for one, is not waited for
once the old process has ended and its stop has run: it does not write the conversation. It is logged once with its pid.
