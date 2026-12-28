# Installing comando

comando is a desktop harness for working with AI agents: their sessions, approvals, measures, kit and brain in one
window. This page is the recipe a Claude Code agent follows when a user asks it to "install comando" (from a release
link, or with no link for the newest release): the window first, then the kit and the brain that make its sessions
improve over time. Run each step, report what it printed when it fails, and stop there; a failure in
[§5](#5-the-kit) is reported and the recipe goes on at [§6](#6-start-comando).

1. [Prerequisites](#1-prerequisites)
2. [Choose the release and the file](#2-choose-the-release-and-the-file)
3. [Install](#3-install)
4. [Check that it starts](#4-check-that-it-starts)
5. [The kit](#5-the-kit)
6. [Start comando](#6-start-comando)
7. [Upgrade](#7-upgrade)
8. [Uninstall](#8-uninstall)

## 1. Prerequisites

| Need | Check | When it is missing |
|---|---|---|
| Claude Code CLI | `claude --version` | the session running this recipe is Claude Code. The versions comando is tested with, and where it looks for `claude`, are in [Development, Prerequisites](docs/development.md#1-prerequisites); an older version: ask the user to update it (`claude update`) before going on |
| `curl` | `curl --version` | ships with macOS and most Linux desktops; on Debian and Ubuntu `sudo apt-get update && sudo apt-get install -y curl` |
| a desktop session | macOS 11 or later; Linux with X11 or Wayland (XWayland) | comando is a window application |

comando runs on macOS (Apple silicon) and Linux (x64) and has no Windows package.

No Java, GitHub CLI or Python is needed: each package carries its own runtime, and the release files are public
downloads. Python and `git` are needed only for the optional kit ([§5](#5-the-kit)). Trouble with a Claude Code
later than the tested range is reported as an issue on `marregui/comando`.

**Without an agent.** A person can do the same by hand: download this system's file from
<https://github.com/marregui/comando/releases/latest> in a browser
([§2](#2-choose-the-release-and-the-file)), or build it from a clone with JDK 25 as in
[Development](docs/development.md). Move the file into a new, empty folder, `comando-download` in your home
folder for example. In the terminal you use for the next steps, set `DL` to that folder (`DL=~/comando-download`).
Then follow [§3](#3-install).

## 2. Choose the release and the file

The tag is the last part of a release link (`https://github.com/marregui/comando/releases/tag/v1.0.0` is `v1.0.0`).
For a link ending in `/releases/latest`, or no link, take the newest release, where GitHub's `latest` link leads:

```sh
TAG=$(curl -fsSL -o /dev/null -w '%{url_effective}' https://github.com/marregui/comando/releases/latest)
TAG=${TAG##*/}
```

The later steps use `TAG` and `DL`, the folder that holds the downloaded file. When each of your commands runs in a new
shell, note their values and set them again at the top of each block.

A `TAG` of `releases` (the link led to the release list) means there is no release yet: tell the user, and stop. The
version in a file name is the tag without its `v` (`VERSION=${TAG#v}`).

Each release has one file per system:

| System | Architecture (`uname -m`) | File |
|---|---|---|
| macOS | `arm64` (Apple silicon) | `comando-<version>-macos-arm64.dmg` |
| Linux | `x86_64` | `comando-<version>-linux-x64.tar.gz` |

Another architecture has no package: tell the user so, and that comando builds from a clone with JDK 25 into the
same kind of file, which [§3](#3-install) then installs ([Development](docs/development.md)):

```sh
git clone --branch "$TAG" https://github.com/marregui/comando.git && cd comando
./gradlew :app:package -PreleaseVersion="${TAG#v}"   # the file is in app/build/package
DL=$(mktemp -d)
cp app/build/package/comando-* "$DL"/
```

Else download the file into a new, empty folder (`TAG` is the tag chosen above):

```sh
DL=$(mktemp -d)
BASE=https://github.com/marregui/comando/releases/download/$TAG
curl -fL -o "$DL/comando-${TAG#v}-macos-arm64.dmg" "$BASE/comando-${TAG#v}-macos-arm64.dmg"      # macOS
curl -fL -o "$DL/comando-${TAG#v}-linux-x64.tar.gz" "$BASE/comando-${TAG#v}-linux-x64.tar.gz"    # Linux
```

## 3. Install

comando is not signed. On macOS the install clears the quarantine flag, so that Gatekeeper does not refuse the app.
When `comando` is already installed, start at [§7](#7-upgrade): it removes the old application and then comes back here.

**macOS**: the application goes to `/Applications/comando.app`.

```sh
MNT=$(hdiutil attach -nobrowse -readonly "$DL"/comando-*.dmg | awk -F'\t' '/\/Volumes\// {print $NF}')
ditto "$MNT/comando.app" /Applications/comando.app
hdiutil detach "$MNT"
chmod -R u+w /Applications/comando.app
xattr -dr com.apple.quarantine /Applications/comando.app
```

The runtime's licence files are read-only, and `xattr` cannot change a read-only file: `chmod` first, or `xattr` exits
with "Permission denied". Neither changes the app's ad-hoc signature, which jpackage makes
(`codesign --verify --deep --strict /Applications/comando.app` exits 0). Newer macOS versions print that `hdiutil` is
deprecated; it still works.

**Linux**: the application goes to `~/.local/share/comando`, its launcher to `~/.local/bin/comando`.

```sh
mkdir -p ~/.local/share ~/.local/bin
tar -xzf "$DL"/comando-*.tar.gz -C ~/.local/share
printf '#!/bin/sh\nexec "$HOME/.local/share/comando/bin/comando" "$@"\n' > ~/.local/bin/comando
chmod +x ~/.local/bin/comando
```

When `~/.local/bin` is not on the user's `PATH` (`command -v comando` prints nothing in a new shell), tell the user to
add it to their shell profile.

Delete the download folder (`$DL`) afterwards, only when it was made for this install and holds nothing else.

## 4. Check that it starts

Start comando, wait ten seconds, check that its process runs and that its log says it is ready, and ask the user
whether the window opened:

| System | Start | Running |
|---|---|---|
| macOS | `open /Applications/comando.app` | `pgrep -x comando` prints a process id |
| Linux | `nohup ~/.local/bin/comando >/dev/null 2>&1 &` | `pgrep -x comando` prints a process id |

```sh
grep 'comando ready' "$(ls -t ~/.comando/logs/comando-*.log | head -1)"
```

The line starts with the time of this start, in UTC. A process without that line has not started: treat it as a
failure.

comando keeps its data and logs in `~/.comando`.
[The machine's cdb](docs/databases.md#5-the-machines-cdb), the server that holds the metrics, keeps its own in
`~/.comando-cdb`. When comando does not start, the newest file in `~/.comando/logs/` says why. A second start while
comando runs only says that it is already running.

**Linux libraries.** A desktop usually has them; a small installation may not. On Debian and Ubuntu run
`sudo apt-get update` first, then `sudo apt-get install -y` with the packages of the row (names as in Ubuntu 24.04;
other releases and distributions name some of them otherwise):

| For | Packages |
|---|---|
| the window: an error names a `libX…` or `libfreetype` library, or `Fontconfig head is null` | `libxext6 libxrender1 libxtst6 libxi6 libfreetype6 fontconfig` |
| HTML pages in a panel | `libgtk-3-0t64 libgl1 libxxf86vm1` |
| MP4 videos | those of the HTML pages, and `libasound2t64 libavcodec60 libavformat60` |

## 5. The kit

The kit is the Claude Code setup comando runs every session on: instructions, settings, hooks, tools, skills and the
manifest comando reads. The brain is what those sessions remember and know: memory, a knowledge base, a
scratchpad. They are two folders of their own, `~/comando-kit` and `~/comando-brain`; the user's own `~/.claude` is
never touched, so a user trying comando keeps their Claude Code setup as it was. No kit is published: you create both
for the user from [The kit](docs/kit.md) and [The brain](docs/brain.md) of the installed release, read at its tag
(`TAG` from [§2](#2-choose-the-release-and-the-file); later, `v` and the version **About comando** names):

```sh
curl -fsSL "https://raw.githubusercontent.com/marregui/comando/$TAG/docs/kit.md"
curl -fsSL "https://raw.githubusercontent.com/marregui/comando/$TAG/docs/brain.md"
```

A kit needs Python 3.9 or later (`python3 --version`): comando calls the kit's `install/kit.py` with it
([The kit](docs/kit.md#7-scheduled-jobs)), and a kit's hooks and tools may need it. It also needs `git`
(`git --version`), as the kit and the brain are git repositories. When one is missing, ask the user to install it
before creating the kit (on Debian and Ubuntu `sudo apt-get update && sudo apt-get install -y python3 git`); comando
itself runs without them.

Ask the user: "comando is installed. Create a kit and a brain for it now? They go in `~/comando-kit` and
`~/comando-brain` and leave your own `~/.claude` alone." When the user already has a kit (a folder with a
`comando-kit.json`), a brain, or both, ask where; check what they bring against
[The manifest](docs/kit.md#5-the-manifest) and
[How comando finds a kit](docs/kit.md#3-how-comando-finds-a-kit), and report each gap with its fix. On no, go to
[§6](#6-start-comando); the user can ask for a kit later, and this section applies then.

On yes, follow [Make a minimal kit](docs/kit.md#9-make-a-minimal-kit): show the plan as one table and ask once; create
the kit in `~/comando-kit` and the brain in `~/comando-brain`, each a git repository of its own, with the files that
section lists and the brain [The brain](docs/brain.md) describes; commit. Then ask the user to sign the kit's folder
in, once, in their own terminal, with the commands of
[How comando hosts a kit](docs/kit.md#4-how-comando-hosts-a-kit), *Signing in*. When comando runs, quit it and start it
again, so its sessions use the kit: the Kit and Brain tabs then show the folders the manifest lists, the KIT and the
BRAIN row with that section's manifest.

## 6. Start comando

Tell the user how to start it, and that **Help ▸ Tutorial** inside comando is a hands-on first session with agents in
the window:

| System | Start |
|---|---|
| macOS | `comando` in Spotlight or the Applications folder, or `open -a comando` |
| Linux | `comando` in a terminal |

## 7. Upgrade

1. Choose the release and download its file as in [§2](#2-choose-the-release-and-the-file), or by hand as in
   [§1](#1-prerequisites).
2. Stop the machine's cdb first. It runs on after comando quits, on the installed application's own
   Java, and any other running comando starts it again. The database button's tooltip names what started it. Ask the
   user to quit every other comando, then to run **Stop the machine's cdb** from the command palette in the one that
   started it. When that one is not running, start it again on its own data root first. A server a kit started is
   stopped by that kit. Then quit comando: macOS `osascript -e 'quit app "comando"'`; on Linux ask the user to close
   its window.
3. Remove the installed application, then install the new one as in [§3](#3-install):
   macOS `rm -rf /Applications/comando.app`; Linux `rm -rf ~/.local/share/comando` (the launcher stays).
4. Check that it starts, as in [§4](#4-check-that-it-starts).

The data in `~/.comando` and `~/.comando-cdb` is kept and read by the new version, which starts the machine's cdb again
when it first writes a metric. The kit and the brain are not touched. When the new release's [The kit](docs/kit.md)
changes what comando reads from a kit ([The manifest](docs/kit.md#5-the-manifest),
[How comando hosts a kit](docs/kit.md#4-how-comando-hosts-a-kit)), ask a session to bring the kit in line with it. A kit
kept on a remote with tags also gets **Upgrade the kit…** on the KIT row when a newer tag of the form `vN.N.N` is out.

## 8. Uninstall

1. Stop the machine's cdb and quit comando, as in [§7](#7-upgrade) step 2.
2. Remove the application:

   | System | Remove |
   |---|---|
   | macOS | `rm -rf /Applications/comando.app` |
   | Linux | `rm -rf ~/.local/share/comando ~/.local/bin/comando` |

3. Ask the user before removing their data: `~/.comando` holds their panels, connections, sessions and logs;
   `~/.comando-cdb` holds the metrics and measurements of every comando and kit on the machine; on macOS the connection
   passwords are in the login keychain under the service `comando` (`security delete-generic-password -s comando`, once
   per saved password).
4. The kit and the brain stay. To remove them: back the brain up first (**Back up the brain**, or a copy of
   `~/comando-brain`); when the kit has a jobs tool, remove its scheduled jobs with
   `echo '[]' | python3 ~/comando-kit/install/kit.py jobs set --root ~/comando-kit` (exit 0 done,
   1 done in part, 2 refused, 3 an error); then ask the user to move `~/comando-kit`, and `~/comando-brain` if they want
   it gone too, to the Trash. Never delete them yourself.
