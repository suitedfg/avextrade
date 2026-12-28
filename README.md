# AvexTrade 1.2.2

Paper trading plugin for Avex SMP.

## 1.2.2 changes
- Clicking either sunflower sends the configured money prompt and then closes only the clicking player's trade window on the next server tick.
- The closing event is treated as temporary while money input is pending, so it does not cancel the trade or return the offered items.
- After the player submits an amount (or `cancel` / invalid text), the same trade inventory is reopened and the existing offers are preserved.
- The prompt timeout still reopens the trade if no chat input is received.

## Build
Requires Java 25 and Gradle 9.9.4. Run `gradle build`.

## Install
Upload `build/libs/AvexTrade-1.2.2.jar` to the server's `plugins` folder and restart. Back up the existing `plugins/AvexTrade/config.yml` and `pending-returns.yml` before replacing a live version.

Money trading requires Vault and a Vault-compatible economy provider.
