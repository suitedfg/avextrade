# AvexTrade 1.2.1

Paper 26.3 / Java 25 trading plugin, developed and tested on Avex SMP.

## What's new in 1.2.1
- Adds `/trade editor` (also `/trade edit` and `/trade config`) for administrators with `avextrade.admin`.
- In-game editor categories for GUI text/titles, button materials, player messages, layout/timing, and economy settings.
- Left-click a setting to edit it; right-click to reset that setting to the bundled default.
- Text and numeric settings are entered in private chat; editor input is not broadcast to other players.
- Material settings accept a Bukkit material name (for example `SUNFLOWER`) or `hand` to use the item held in the admin's main hand.
- Lore lines are separated with `|` in chat.
- Every successful change is immediately saved to `plugins/AvexTrade/config.yml`.
- `/trade reload` remains available to reload external edits made in the config file.

## Editable settings
- Trade inventory title, divider display/name/material.
- Cancel, accept, and money button names, lore, materials, and control slots.
- Every scalar player message under `messages.*`.
- Trade request expiration.
- Money trading enabled flag, maximum offer, currency display format, and all money button appearance settings.

The trade GUI's center-column controls must remain in slots 4, 13, 22, 31, 40, or 49. The editor validates slot entries and rejects duplicates.

## Commands
- `/trade <player>` — send a request
- `/trade accept` / `/trade deny` — handle a request
- `/trade cancel` — cancel a trade
- `/trade reload` — reload config (admin)
- `/trade editor` — open the in-game config editor (admin)

## Requirements
- Paper 26.3, Java 25
- Vault and a Vault-compatible economy provider for money trading

## Build
Use the included GitHub Actions workflow. It builds with Java 25 and Gradle 9.9.4. The JAR is emitted as `build/libs/AvexTrade-1.2.1.jar` and uploaded as the `AvexTrade-JAR` artifact.

## Install
1. Back up the current `plugins/AvexTrade/config.yml` and `pending-returns.yml`.
2. Replace the existing AvexTrade JAR with `AvexTrade-1.2.1.jar`.
3. Restart the server.
4. Grant admins `avextrade.admin` (default: OP).
5. Use `/trade editor` in-game.

Only upload the compiled JAR to the server's `plugins` folder, not this source ZIP.


Money button fix: either sunflower in the shared trade GUI starts the clicking player's own money prompt. The escrow remains assigned to the clicking player.
