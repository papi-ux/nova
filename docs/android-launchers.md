# Add Nova games to an Android launcher

This is a 1.5.1 development feature. Published 1.5.0 packages do not include this
bulk-export flow. It is separate from Nova's native Linux/Steam shortcut installer.

Nova can prepare game entries for Beacon, ES-DE, Daijisho or Pegasus. A game opens
in Nova and streams from a PC already paired with this device; exporting it does
not install that game on Android or give a launcher access to your PC credentials.

## Start with the library

1. Open the paired PC's game library and **Library Options**.
2. Under **Launchers**, choose **Add games to a launcher** and select your launcher.
3. Use Android's folder picker to select the launcher's game folder. Nova creates
   a `nova` folder there, or uses the selected folder if it is already named `nova`.
4. For ES-DE, optionally select ES-DE's own folder too. Nova can then prepare its
   Nova system entry and find rules, and put covers in the matching media folder.
5. Read the summary, then open **Setup steps**. The command is generated for the
   Nova package actually installed, including Beta or debug variants, and can be
   copied there. Follow your launcher's platform/player setup using that command.

Spaces and entries without a stable game identity are skipped and counted.
Android grants access to the folder you choose; Nova asks for no broad storage
permission for this feature.

## What each launcher receives

| Launcher | Entries and setup | Artwork |
| --- | --- | --- |
| Beacon | `.art` entries and a command for a custom platform | Let Beacon manage its artwork |
| Daijisho | `.art` entries and player launch arguments | Let Daijisho manage its artwork |
| ES-DE | `.art` entries; optional merges into `custom_systems/es_systems.xml` and `es_find_rules.xml` for Nova's system | `downloaded_media/nova/covers` in the ES-DE folder |
| Pegasus | `.art` entries plus `metadata.pegasus.txt` containing per-game launch commands | A `boxFront.jpg` under each entry's media folder |

Launcher command syntax and folder conventions can vary by launcher version.
This development implementation has source and software checks; actual launcher
imports, Android provider behavior and device controls still need qualification.
An exported file by itself is not proof that an external launcher accepted it.

## Keep it current

**Update games** reuses the selected launcher's remembered folders and the current
PC library. Entries are matched by PC and game identity rather than title, so a
rename can update an existing entry. A collision gets a distinct name. Removed
games are not automatically pruned; remove an unwanted launcher entry yourself.

Nova keeps unrelated files and user artwork. It updates a cover it previously
wrote only while the cover still matches its recorded bytes. Beacon and Daijisho
can use their own artwork scraping. ES-DE configuration merging changes Nova's
system/find-rule entries; malformed or unsupported configuration is left untouched
and reported.

**Cancel** stops after the game in hand. Entries already written stay, and the
summary explains a partial run. If Android revokes a folder grant, a card goes
missing or a provider refuses a write, choose **Pick folder** and grant the intended
folder again. A read-only card needs a writable destination.

## Opening an entry safely

A `.art` entry names a PC and game, not a password or pairing certificate. Nova
still checks the saved paired host and the usual launch/session rules. Older
single-game `.art` exports remain readable.

External launchers using a `content://` entry must grant Nova permission to read
that file, for example with `--grant-read-uri-permission`. Nova reads it only when
Android actually holds a read grant for Nova on it; an Intent flag alone is not a
permission grant. A grant Nova already holds also counts, such as the one for the
folder you chose for export. Without a grant Nova says so, even when Android keeps
the launcher's provider hidden from Nova until the launcher grants access.

Nova refuses its own providers, unresolved providers, oversized or malformed
entries, and invalid host/game input. It reads at most 16 KiB, off the main thread,
on at most two threads of its own. Leaving the screen stops a read from a provider
that does not answer. While both of those threads wait on such a provider, another
entry is refused as unreadable instead of waiting.
