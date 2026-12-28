# 80. The kit is a Claude Code setup in a repository of its own, and comando runs its sessions on it

| Date | Status | Decided by |
|---|---|---|
| 2026-10-26 | accepted; amended 2026-10-27 and 2026-11-01 (see Amendments: D8 and D10, kit and brain locations) | Miguel and Claude |

## 1. Context

[Record 50](0050-comando-ships-a-claude-code-kit.md) shipped a kit inside comando: the repository's `kit/` folder, a
Claude Code plugin with two skills, a few scripts and a skeleton, bundled into the build, copied to `~/.comando/kit` at
every start, and installed through Claude Code's plugin commands from **Actions ▸ Claude Code kit**
([record 75](0075-the-menu-bar-is-edit-and-actions-flat.md)), or from an offer at start.
[Record 61](0061-the-kit-overrides-a-setup-of-the-users-own-with-consent.md) had the kit override a user's own `reflect`
and `deep-review`, with consent; it was not built. A Gradle run ([record 62](0062-gradle-runs-by-convention.md)) used
the kit's `gradle-serial` by default. A first version of this record (proposed 2026-10-20) planned a
manifest, an install record kept by comando, uninstall, and revert to an earlier version.

The author's working setup is his Claude Code folder itself: `CLAUDE.md`, `settings.json`, user skills, and a plugin
with agents, scripts, hooks, Semgrep rules and scheduled jobs. comando's kit carried a small part of it, and its scripts
existed in both places, kept equal by a test.

Claude Code 2.1.310, checked on 2026-10-26: `CLAUDE_CONFIG_DIR=<folder>` makes a session use that folder for
everything (settings, `CLAUDE.md`, skills, plugins, transcripts in `<folder>/projects`); a new folder answers "Not
logged in" until `CLAUDE_CONFIG_DIR=<folder> claude auth login`; `--settings '<json>'` adds a settings layer above the
user's and accepts `autoMemoryDirectory` as an absolute path.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| what the kit is | the setup files of a Claude Code folder, in a repository of their own, versioned by tags `vMAJOR.MINOR.PATCH`: `CLAUDE.md`, `settings.json`, `skills/`, the plugin, `comando-kit.json`, `INSTALL.md` and its installer `install/`; the author's work tools included | one copy: the author's `~/.claude` is a checkout of the kit, so a release has run on his setup before anyone else's |
| `comando-kit.json` | the kit's name, its brain folder, the Files tab's folders, the tools it needs, the credentials it names, the scheduled jobs; owned by the kit, read by comando | what comando needs from a kit is declared, not inferred from one user's folder |
| the root | the folder comando's sessions run on: `CLAUDE_CONFIG_DIR` when comando is started with it; else `~/.claude` when it holds `comando-kit.json`; else `~/.claude/comando-kit` when that holds `comando-kit.json`; else `~/.claude`, without a kit; a `comando-kit.json` that does not parse counts as none | the author's folder is the kit; another user's kit is a clone beside their own setup |
| sessions on the root | every `claude` comando starts gets `CLAUDE_CONFIG_DIR=<root>` when the root is not `~/.claude`, and, with a kit, `--settings` with `autoMemoryDirectory` set to `<root>/<brain>/MEMORY`; stored conversations are read from `<root>/projects` | Claude Code's documented switch of folder; a session on another root never reads or writes the user's own `~/.claude` |
| the brain | `<root>/BRAIN/`: `MEMORY/`, `KB/`, `SCRATCHPAD/`; never part of the kit, whose repository ignores it; a repository of its own when the user makes one | the setup is shared and versioned, what a user's sessions learn is theirs |
| installing comando | a GitHub release, made when a version tag `v*` is pushed: a macOS disk image, a Linux `tar.gz` and a Windows `zip`, each with its own Java runtime, unsigned; a Claude Code agent installs it by `INSTALL.md` at the repository's top, and on macOS clears the quarantine flag | the user asks Claude Code, which has the shell; [record 16](0016-unsigned-macos-build.md) stands: no Developer ID while the repository is private |
| installing the kit | not comando's: after installing comando, the agent asks whether to install the kit and, on a yes, follows the kit's `INSTALL.md` (a clone into `~/.claude/comando-kit` at a tag, the plan shown, one consent for tools, jobs and credentials, each recorded in `<root>/.comando-kit-install.json` for its uninstall) | consent and the install happen in one conversation; comando's code carries no installer |
| the Files tab | when `folders.json` holds none of the kit's folders, they are added at the top, once; an entry with the same real path counts as the kit's; **Use the kit's folders** adds them again | the kit's skills, plugin and brain are one click away for the user who improves them |
| upgrade | comando shows the kit's version and a newer tag; on the user's word, **Upgrade the kit…** sends a session named `kit`, on the user's own setup, to follow the kit's `INSTALL.md` section Upgrade; the user's changes are commits on a local branch, merged with the new tag | the user decides when there is time; a merge keeps their changes |
| the brain's backup | **Back up the brain**: `git add -A`, a commit, `git push` in `<root>/BRAIN`, only on the user's click | a commit and a push of what the sessions learnt are the user's act; nothing sends it unseen |
| platforms | macOS, Linux and Windows, for comando's packages and for the kit's installer (Python 3, standard library only) | the users of comando and of the kit work on all three |

Miguel decided: the user installs Claude Code and asks it to install comando from a release; that agent installs comando
and asks whether to install the kit, which it installs on a yes from the kit's own `INSTALL.md`; a release is made when
he pushes a version tag; comando, when it starts, notices that `~/.claude` has the kit and runs its sessions on it; the
user decides when there is time to upgrade, and comando then tells the agent to proceed; the Files tab is laid out for
improving skills and the brain; the brain is backed up only from comando, by hand; macOS, Linux and Windows. Claude
decided the root's resolution, the session environment, the Files tab's merge, the release workflow and the install
recipe.

## 3. Consequences

This record replaces records 50 and 61 in what they say of installing the kit and of a setup of the user's own; record
50's one memory for every project stands, now set per session through `autoMemoryDirectory`. The kit inside comando is
gone: the `kit/` folder and its bundling, `Kit`, `KitSetup`, the offer at start and the system property that switched
it, **Actions ▸ Claude Code kit** (record 75's item), and the tests `KitTest`, `KitLiveTest` and `KitAtStartTest`. Of
the proposal of 2026-10-20, the manifest is `comando-kit.json` and the install record is the kit's
`.comando-kit-install.json`; revert to an earlier version is an upgrade to an earlier tag. A Gradle run
([record 62](0062-gradle-runs-by-convention.md)) goes through the first `gradle-serial` on comando's `PATH`, the kit's
copy in comando's folder being gone, else the checkout's `./gradlew`.

`KitRoot` (core) resolves the root; `KitJson` (claude) reads `comando-kit.json` into it. `./gradlew :app:package` builds
the running system's release file in `app/build/package`; `.github/workflows/release.yml` builds it on the three
systems on a tag, and makes the release with the commits since the previous tag as its notes; run by hand, it builds
the three files as the run's artifacts without a release. [Kit and brain §3](../kit.md#4-how-comando-hosts-a-kit) describes the root,
the brain, the Files tab, the upgrade and the backup.

## Amendments

2026-10-27: the repository is public; the packages stay unsigned, as record 16's amendment of the same day decides.

2026-10-27: the kit carries no plugin. Its agents, skills, workflows, hooks (in `settings.json`), scripts (`bin/`, put
on the Bash tool's `PATH` by a hook at every session start) and tools sit where Claude Code loads them from a config
folder, so the row "what the kit is" reads "the plugin" as those parts. The author's kit is the reference: a kit
conforms when it has its layout ([Kit and brain §3](../kit.md#4-how-comando-hosts-a-kit)). Conformance is documented, not checked;
comando's code still reads only `comando-kit.json`. The agent that installs comando offers the reference kit or one the
user names ([INSTALL.md §5](../../INSTALL.md#5-the-kit)). Miguel decided all three.

2026-11-01, Miguel's decision D8 of the first-release review: no kit is published and none is offered. A kit conforms
when it has the layout and the contract [Kit and brain](../kit-and-brain.md) describes (§2 the kit's parts, §3 what
comando does with it), not when it has the author's layout; that document holds everything an agent needs to create a
default kit and brain ([§8](../kit.md#9-make-a-minimal-kit)) and to check a kit or a brain the user
brings. The row "installing the kit" reads: after installing comando, the agent asks whether to create a kit and a
brain and, on a yes, creates them from that document of the release just installed, or checks the ones the user names
([INSTALL.md §5](../../INSTALL.md#5-the-kit)). The row "what the kit is" describes the author's kit, one kit among any
that conform. This replaces the amendment of 2026-10-27 in "the author's kit is the reference" and "offers the reference
kit or one the user names". Conformance stays documented; comando's code checks only `comando-kit.json`, against its
schema ([record 133](0133-every-stored-file-has-a-schema-and-a-version.md)).

2026-11-01, Miguel's decision D10 of the first-release review: the kit and the brain are two folders of their own,
anywhere, and a new install never touches `~/.claude`. The kit is found by `CLAUDE_CONFIG_DIR`, else `~/.claude` when it
holds `comando-kit.json`, else `~/comando-kit` (where a new install creates it), else `~/.claude/comando-kit` (kits made
before). The brain is found by `COMANDO_BRAIN`, else the manifest's optional `brain` (absolute, `~/…` or relative to the
kit), else the kit's `BRAIN`; a new install creates `~/comando-brain` and names it in the manifest. A Files-tab folder of
the manifest names its `root`, `kit` (the default) or `brain`, so a brain `COMANDO_BRAIN` moves takes its folders with it.
Every `claude` comando starts gets `COMANDO_BRAIN` beside `COMANDO_HOME`, and `autoMemoryDirectory` is the resolved
brain's `MEMORY`. Built in `KitRoot.resolve` and `KitRoot.brain`/`folders`, `KitJson` and `RootLaunch`; tested in
`KitRootTest`, `KitJsonTest` and `RootLaunchTest`.

2026-11-01, the first-release review's last round, Miguel's decisions: there is no fall-through between kit
folders, and a brain needs a kit. The first folder of the lookup that holds a `comando-kit.json` is the kit; when its
manifest does not read, comando runs with no kit, on `~/.claude`, and a notice names the file and why, ending "Correct
the file, then restart comando to run on the kit"; it never goes on to the next folder. With no kit there is no brain:
`COMANDO_BRAIN` names nothing, and sessions get neither it nor `autoMemoryDirectory`. The brain's Files-tab folders
follow the kit and the brain at every start, not only the first: `kit-folders` (version 2,
[record 133](0133-every-stored-file-has-a-schema-and-a-version.md)) records where comando put each kit folder last, a
folder still there moves with them, and one the user pointed elsewhere stays. Tested in `KitRootTest`, `KitJsonTest`,
`RootLaunchTest` and `StoreTest`.

2026-12-28: comando has no Windows package. A release holds the macOS disk image (Apple silicon) and the Linux
`tar.gz` (x64), so the Windows `zip` of the table in §2 is not made. The release workflow builds the two files,
installs and starts each, and publishes `docs/releases/<tag>.md` as the release's notes, no longer the commits.
