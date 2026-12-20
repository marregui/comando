# 203. Restarting comando moves the machine's server to its cdb

| Date | Status | Decided by |
|---|---|---|
| 2026-12-20 | accepted; built; amends the "launch" row of [record 202](0202-cdb-is-a-library-of-its-own.md) | Miguel and Claude |

## 1. Context

The machine's cdb outlives comando (record 146), so a comando built with a new cdb found the old one live and used it:
an upgrade took a stop of cdb, then a restart of comando. Miguel, 2026-12-20: "done means I can restart comando and the
new version will take effect".

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| when | at the watchdog's first look at a live server; a refused try again after a minute, until a move ended | neither jar changes while both run |
| which server | only this instance's, when `server.json` names another copy (`cdb-<hash>.jar`) than comando's own jar | only its owner stops it (record 146) |
| how | the stop and the start under one hold of `start.lock` | no other instance's watchdog starts its own cdb in between |
| direction | to comando's copy, newer or older | the version pinned in comando is the one asked for |
| when comando's cdb does not start | one that cannot be copied or launched, or exits before it is up, gives way to the former copy in `lib/`, with a warning; this comando's later restarts run that copy too, the next comando tries its own again | a cdb refuses a store format it does not know (record 202), and a server that worked is not traded for none |
| when comando quits during a start | the server it launched is stopped | no registry names it, and a later start would find its port held |

## 3. Consequences

- For the few seconds of the restart the server refuses connections; its clients connect again, as after any restart.
- A start waits up to 5 minutes for `start.lock`, not 90 s: past the slowest move that goes back.
- A cdb still coming up after 60 s is waited for again by the next start of the comando that launched it.
- A stop asked for during a move is answered "try again when that ends".
- A server started by the kit or another instance keeps its version until that owner restarts it.
