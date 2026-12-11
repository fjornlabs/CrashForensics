<img src="assets/logo.png" alt="CrashForensics logo" width="96">

# CrashForensics

**Find out why your server crashes, lags and kicks players.**

CrashForensics watches your NeoForge server and turns every crash, disconnect, lag spike and player bug report into an
*incident*: one place with the logs, what the player was doing, what the server looked like at that moment, and the
most likely cause. Your staff work through incidents in a web panel (and on Discord, if you like), record what fixed
them, and the next time the same problem shows up, the fix is already there.

![Overview: server health, charts, what needs attention](screenshots/01-overview.png)

---

## What it records

- **Crashes**: server crashes (found at the next start) and players' game crashes.
- **Disconnects**: players kicked with an error ("Invalid player data", timeouts, network errors, mismatched mods...).
- **Lag**: when the tick time stays too high, with the players, chunks and entities around it.
- **Health problems**: low TPS or high memory, CPU stutters, long garbage collection, many players leaving at once,
  entities piling up, low disk space, slow starts, crash loops and unclean stops.
- **Bug reports**: players press a key (or type `/bugreport`) and describe a problem that is not a crash. They can add
  pictures and files.
- **What the player did**: the last minutes before an incident, such as blocks placed or broken, items used, screens
  opened and commands run. Private commands only show their name.

## Finding the cause

- Logs and crash reports are read by 60 built-in rules, which explain the problem in plain words and say what
  to do. Examples: a mod needing a newer Java, a missing dependency, a broken mixin, a mod refusing to run with another,
  the frozen line in a server freeze. Rules can be added, edited and shared with other servers.
- **Related incidents** are grouped: the same crash for several players, the same mod in many stack traces, crashes
  near the same place.
- **Alerts** point at what keeps going wrong: a chunk or block entity, a mod, a type of system, a spike in incidents,
  new errors in the server log, words you watch for.
- **Fixes** are a knowledge base. A fix is tied to findings or to words in the description, and is suggested
  automatically when they show up again. It can also be shown to players.
- It spots **regressions** (a fixed problem coming back after a mod update) and problems that are **probably fixed**
  (gone since a mod changed).

## The staff panel

A web panel served by the mod itself. Nothing to host, no database.

- **Overview**: server health charts, what needs attention, top causes, a weekly summary.
- **Incidents and bug reports**: filters, search, bulk actions, severity and status, staff notes, attached logs,
  "ask the player for their log" (they get a clickable chat message), "report to the mod's GitHub" (filled in for you).
- **Player pages**: everything about one player, and deleting their data on request.
- **Mods**: the server's mods compared with your client modpack on CurseForge (missing, extra or different versions,
  client-only mods marked), available updates, crash-free streaks per mod version, and the history of mod and config
  changes.
- **Tools**: maintenance mode for planned restarts, exports, archive, analysing a pasted log.
- **Settings**: everything in `config.json` and `discord.json`, grouped in tabs, without editing files (admins only).
- Global search, browser notifications for serious incidents, light and dark theme.

**Access**: every staff member gets a personal link in game with `/forensics panel`. There are three roles: **helper**
(look, add notes and logs, ask for logs), **staff** (everything else) and **admin** (settings, access, staff action
log). Roles come from operator levels or, with **LuckPerms**, from permission nodes that admins can set right in the
panel. A shared token and an admin token in `crash-forensics/tokens.json` work too. Every change is logged in the
staff action log.

### Screenshots

The server, players and mods in these pictures are made up.

| | |
|---|---|
| **An incident: the cause, what to do, and a fix that worked before** | **Alerts: places, mods and systems that keep crashing** |
| [![Incident](screenshots/03-incident.png)](screenshots/03-incident.png) | [![Alerts](screenshots/07-alerts.png)](screenshots/07-alerts.png) |
| **Mods: the server compared with the client pack** | **Fixes: what worked, and how often** |
| [![Mods](screenshots/06-mods.png)](screenshots/06-mods.png) | [![Fixes](screenshots/09-fixes.png)](screenshots/09-fixes.png) |

More in the [screenshots](screenshots) folder.

## Discord (optional)

- Posts incidents, alerts, bug reports and a daily or weekly summary to your channels, and keeps the posts up to date.
- Buttons on posts: investigating, resolved (with a form to record the fix), false positive, fix worked, ask for log.
- Slash commands: `/status`, `/incident`, `/lastcrash`, `/knownissues`, `/asklog`.
- **Tickets**: when a player opens a ticket with an incident ID (or names a player who just crashed), the bot links it
  to the incident, shows what staff need, and keeps the conversation and any logs with the incident.
- A "Report a problem" button: players fill in a form on Discord (with pictures) and it becomes a bug report.
- Works with Simple Discord Link's linked accounts if installed.

## For players

Installing CrashForensics on players' games is **optional**: players without it can join and play normally. With it,
and with your server's address in its config (see Getting started):

- Their crash reports are sent to your staff automatically. A small window tells them it was sent, with an ID they
  can give to staff.
- A key (set it in Controls, "Report a problem") opens a bug report window where they can add pictures and files.
- `/lastcrash` and `/knownissues` tell them about their last crash and known problems with fixes.

Until an address and upload token are set in `config/crashforensics-client.json`, nothing is sent.

## Commands

| Command | Who | What |
|---|---|---|
| `/forensics` | staff | Overview and help |
| `/forensics panel` | staff | Your personal panel link |
| `/forensics status` | staff | Server health, what needs attention, whether Discord and the panel work |
| `/forensics recent [player]` | staff | Newest incidents |
| `/forensics incident <id>` | staff | Show or resolve an incident |
| `/forensics maintenance <minutes>\|off` | staff | Planned downtime: nothing is recorded as an incident |
| `/forensics reload` | staff | Apply changes to the config files |
| `/forensics discord test\|digest` | staff | Test the bot, send the summary now |
| `/bugreport`, `/lastcrash`, `/knownissues` | everyone | Report a problem, last crash, known problems |

## Requirements

- Minecraft **1.21.1**, **NeoForge**, Java 21.
- The server part runs on **dedicated servers** (not in single player or LAN).
- Optional:
  - **LuckPerms** for roles. On 1.21.1 use LuckPerms-NeoForge 5.4.150: the 5.4.140 build stops players from joining, and the newest
    builds need a later Minecraft and Java 25.
  - **spark** for automatic profiles when the server lags.
  - **Simple Discord Link** for linked Discord accounts.
  - A free **CurseForge API key** for the client pack comparison and update checks on CurseForge.

## Getting started

1. Put the jar in the server's `mods` folder and start the server once.
2. As an operator, run `/forensics panel` in game and open the link. The panel runs on port 8765 by default. To reach it
   from outside, forward that port and set the public address under Settings → General.
3. Optional: add your Discord bot token and channel IDs under Settings → Discord.
4. Optional, for crash uploads and bug reports with pictures: add the mod to your client pack, with
   `config/crashforensics-client.json` filled in. `apiUrl` is your panel's address, `uploadToken` is the value of that
   name in the server's `crash-forensics/tokens.json`. **Only share the `uploadToken`**; the other two tokens in that file
   open the panel. Please tell your players that the pack sends crash reports.

## Privacy and security

**On the server**

- Everything is stored in your server's `crash-forensics` folder. Nothing is sent to the mod's author.
- On by default: twice a day, and when mods change, the checksums of your mod files are looked up on Modrinth (and on
  CurseForge, if you add a key) to find updates and changelogs. Turn it off under Settings → General.
- If spark is installed, a profile is made when the server lags and uploaded to spark's website, which gives staff a link.
  Turn it off under Settings → Recording.
- Discord and the client pack comparison are only used once you set them up.
- Recorded player actions include commands, but not the text of chat messages, and only the name of commands that hold
  passwords or private messages. The server log lines attached to an incident can contain chat, as the log itself does.

**On players' games** (only with an address and token set)

- At the start: the player's name, the mod list and basic system details (memory, graphics card, operating system, Java).
- After a crash, also one in single player or on another server: the crash report, the game log (which includes the chat
  they saw), which server they were on, and the keybinds used and screens opened in the last 5 minutes.
- After a lost connection: the log of that session.
- To send a report even when the game is already dead, the mod starts a small helper next to the game. It is part of the
  mod's own jar, runs with the game's Java, waits for the game to end, and sends the report if it crashed. Turn it off with
  `useHelperProcess` in the config file; reports then go out at the next game start.
- IP addresses, user folder names and access tokens are removed from logs before they are sent. The config file can limit
  what is sent or turn it off.

**The panel** uses long random tokens, locks out wrong guesses and checks where requests come from. It uses plain HTTP
unless you set up a certificate, so use HTTPS (its own, or a proxy in front) when you open it to the internet. Admins can
delete everything about a player.
