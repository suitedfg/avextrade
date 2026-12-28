# AvexTrade 1.1.0

Paper 26.3 / Java 25 trading plugin for Avex SMP.

## What's new in 1.1.0
- Creates `plugins/AvexTrade/config.yml` automatically the first time it starts.
- Configurable GUI title, button text, colors, lore, materials, and control slots.
- Adds a sunflower money-offer button for each player.
- Clicking a sunflower asks the player to type an amount in chat. Type `cancel` to leave the current amount unchanged, or `0` to remove the money offer.
- Money offers use Vault and a registered economy provider.
- Money is withdrawn when offered, refunded when the trade is cancelled, and paid to the other player only after both accept.
- Failed refunds are recorded in `pending-returns.yml` for retry.
- `/trade reload` reloads text and GUI settings (requires `avextrade.admin`).

## Requirements
- Paper 26.3
- Java 25
- Vault plus a Vault-compatible economy plugin for money trading. Without an economy provider, item trading still works, but money buttons are disabled.

## Build
The included GitHub Actions workflow builds using Java 25 and Gradle. The JAR is written to `build/libs/AvexTrade-1.1.0.jar` and uploaded as the `AvexTrade-JAR` artifact.

## Update the GitHub project
1. Extract this ZIP.
2. Copy the contents of the `AvexTrade` folder into the root of your existing GitHub repository, replacing the older project files.
3. Commit and push the changes.
4. Open the repository's **Actions** tab and open the latest **Build plugin** run.
5. When it succeeds, download the `AvexTrade-JAR` artifact.

## Install on Bisect
1. Make sure Vault and your economy plugin are installed and enabled if you want money trading.
2. Replace the old AvexTrade JAR in the server's `plugins` folder with `AvexTrade-1.1.0.jar`.
3. Restart the server.
4. AvexTrade will create `plugins/AvexTrade/config.yml` automatically.
5. Edit `config.yml`, then run `/trade reload` (or restart the server).

Only upload the compiled `.jar` to the server's `plugins` folder. Do not upload the source ZIP.

## Configuration notes
- Use `&` color codes in menu text, for example `&e&lAdd Money`.
- The money display uses `{amount}` as a placeholder, for example `display-format: "${amount}"`.
- The five control slots must remain in the center column of the 54-slot inventory: slots where `slot % 9 == 4`.
- Money trading uses the primary Vault economy. A separate custom currency needs a separate economy integration.
