# 199. Comando instances run in isolation

| Date | Status | Decided by |
|---|---|---|
| 2026-12-09 | accepted; supersedes the MQTT integration and communication between instances | Miguel |

## 1. Context

[Record 122](0122-instances-name-kit-brain-data-root-edge.md) gave each instance its own roots and a network.
[Records 123](0123-instances-consult-each-other.md) and [124](0124-the-sidebar-shows-the-instances.md)
added consultations and a sidebar tab, and [record 132](0132-instances-working-together-follow-seven-rules.md)
set rules for working together. The network gained a corner button under [record 114](0114-help-menu-and-corner-buttons.md).
Outside clients and their access were covered by [record 121](0121-an-agent-has-every-action-the-user-has.md).

[Record 157](0157-comando-owns-its-json-mqtt-diff-completion-and-icons.md) gave comando its own MQTT client.
[Records 184](0184-frontear-comandos-own-mqtt-octopus-network.md) and [185](0185-frontear-is-the-only-octopus-network.md)
introduced Frontear as its network. [Record 186](0186-instances-trust-the-overseer.md) set the trust rules.
[Record 187](0187-frontear-lab-node-per-instance.md) gave each instance a node and a monitoring tab.
[Record 189](0189-frontear-across-machines.md) extended communication to paired machines, and
[record 192](0192-presence-schema-2-and-a-sessions-topic.md) revised the presence format.

## 2. Decision

Each comando instance runs on its own. The Java Frontear engine lives in a separate private repository.
comando no longer builds the engine, starts an MQTT listener, tracks other instances, pairs machines or
relays prompts across instances. Sessions within one instance can still use `session_send` and `session_read`.
The machine's cdb remains available as a database service.

## 3. Consequences

The Instances sidebar tab, Frontear lower tab, server toggle and associated MCP tools are removed. A saved
layout that selects either retired tab opens on Sessions in the sidebar or Session in the lower panel. Replay
ignores recorded presence changes and maps references to the retired lower tab to Session. Stored conversations
can still show the origin of previously delivered prompts. Existing network files and cdb data stay on disk.

`ui_set_layout` refuses the retired `frontear` selector. A view with that title can still be selected by its ID.
When a view ID and a title match the same selector, the ID takes precedence.

The kit preserves separate roots and its instance guard refuses file and shell command paths under another
instance's default home-directory prefixes.
