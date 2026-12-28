package com.avex.trade;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class AvexTrade extends JavaPlugin implements Listener {
    private final Map<UUID, UUID> incoming = new HashMap<>();
    private final Map<UUID, Long> requestExpiry = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, List<ItemStack>> pendingReturns = new HashMap<>();
    private final Map<UUID, Double> pendingMoneyReturns = new HashMap<>();
    private final Set<UUID> disconnecting = new HashSet<>();
    private final Set<UUID> pendingMoneyInput = ConcurrentHashMap.newKeySet();

    private YamlConfiguration returnData;
    private File returnDataFile;
    private Economy economy;

    // Each player owns four columns of the shared 6-row chest. The middle column is controls.
    private static final int[] LEFT_OFFER = offerSlots(true);
    private static final int[] RIGHT_OFFER = offerSlots(false);

    private static int[] offerSlots(boolean left) {
        int[] slots = new int[24];
        int n = 0;
        for (int row = 0; row < 6; row++) {
            for (int col = left ? 0 : 5; left ? col <= 3 : col <= 8; col++) {
                slots[n++] = row * 9 + col;
            }
        }
        return slots;
    }

    private static boolean contains(int[] slots, int slot) {
        for (int candidate : slots) if (candidate == slot) return true;
        return false;
    }

    @Override
    public void onEnable() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Could not create plugin data folder.");
        }

        // Copies the bundled defaults to plugins/AvexTrade/config.yml on first startup.
        saveDefaultConfig();
        returnDataFile = new File(getDataFolder(), "pending-returns.yml");
        returnData = YamlConfiguration.loadConfiguration(returnDataFile);
        loadPendingReturns();
        setupEconomy();

        Objects.requireNonNull(getCommand("trade"), "The trade command is missing from plugin.yml")
                .setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        // Economy plugins may register their Vault provider later in the enable cycle.
        Bukkit.getScheduler().runTask(this, this::setupEconomy);
        getLogger().info("AvexTrade enabled. Configuration: " + new File(getDataFolder(), "config.yml").getPath());
    }

    @Override
    public void onDisable() {
        for (Session session : new HashSet<>(sessions.values())) {
            cancelSession(session, text("messages.server-shutdown"));
        }
        savePendingReturns();
        incoming.clear();
        requestExpiry.clear();
        pendingMoneyInput.clear();
    }

    private void setupEconomy() {
        economy = null;
        if (!getConfig().getBoolean("money.enabled", true)) {
            getLogger().info("Money trading is disabled in config.yml.");
            return;
        }
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) {
            getLogger().warning("Vault was not found. Item trading will work, but the sunflower money feature is disabled.");
            return;
        }
        RegisteredServiceProvider<Economy> registration = getServer().getServicesManager()
                .getRegistration(Economy.class);
        if (registration != null) economy = registration.getProvider();
        if (economy == null) {
            getLogger().warning("Vault is installed, but no economy provider is registered. Money trading is disabled.");
        } else {
            getLogger().info("Hooked into economy provider: " + economy.getName());
            processPendingMoneyReturns();
        }
    }

    private void processPendingMoneyReturns() {
        if (economy == null || pendingMoneyReturns.isEmpty()) return;
        for (Map.Entry<UUID, Double> entry : new HashMap<>(pendingMoneyReturns).entrySet()) {
            OfflinePlayer player = Bukkit.getOfflinePlayer(entry.getKey());
            EconomyResponse response = economy.depositPlayer(player, entry.getValue());
            if (response.transactionSuccess()) {
                pendingMoneyReturns.remove(entry.getKey());
            } else {
                getLogger().warning("Pending money refund remains queued for " + entry.getKey()
                        + ": " + response.errorMessage);
            }
        }
        savePendingReturns();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("avextrade.admin")) {
                sender.sendMessage(message("no-permission"));
                return true;
            }
            reloadConfig();
            setupEconomy();
            for (Session session : new HashSet<>(sessions.values())) refresh(session);
            sender.sendMessage(message("reloaded"));
            return true;
        }

        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be used in-game.");
            return true;
        }
        if (!player.hasPermission("avextrade.use")) {
            tell(player, "no-permission");
            return true;
        }
        if (args.length == 0) {
            tell(player, "usage");
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "accept" -> acceptRequest(player);
            case "deny" -> denyRequest(player);
            case "cancel" -> {
                pendingMoneyInput.remove(player.getUniqueId());
                Session session = sessions.get(player.getUniqueId());
                if (session == null) tell(player, "not-in-trade");
                else cancelSession(session, text("messages.trade-cancelled"));
            }
            default -> {
                if (args.length != 1) {
                    tell(player, "usage");
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[0]);
                if (target == null || !target.isOnline()) {
                    tell(player, "player-not-online", "{player}", args[0]);
                    return true;
                }
                if (target.equals(player)) {
                    tell(player, "cannot-trade-self");
                    return true;
                }
                if (sessions.containsKey(player.getUniqueId()) || sessions.containsKey(target.getUniqueId())
                        || incoming.containsKey(player.getUniqueId()) || incoming.containsKey(target.getUniqueId())) {
                    tell(player, "already-busy");
                    return true;
                }

                incoming.put(target.getUniqueId(), player.getUniqueId());
                long timeout = Math.max(5L, getConfig().getLong("trade.request-expiration-seconds", 30L));
                requestExpiry.put(target.getUniqueId(), System.currentTimeMillis() + timeout * 1000L);
                tell(player, "request-sent", "{player}", target.getName());
                tell(target, "request-received", "{player}", player.getName(), "{seconds}", String.valueOf(timeout));

                Bukkit.getScheduler().runTaskLater(this, () -> {
                    UUID from = incoming.get(target.getUniqueId());
                    Long expiry = requestExpiry.get(target.getUniqueId());
                    if (from != null && from.equals(player.getUniqueId()) && expiry != null
                            && expiry <= System.currentTimeMillis()) {
                        incoming.remove(target.getUniqueId());
                        requestExpiry.remove(target.getUniqueId());
                        if (player.isOnline()) tell(player, "request-expired", "{player}", target.getName());
                        if (target.isOnline()) tell(target, "request-expired-target", "{player}", player.getName());
                    }
                }, timeout * 20L);
            }
        }
        return true;
    }

    private void acceptRequest(Player target) {
        UUID fromId = incoming.remove(target.getUniqueId());
        Long expiry = requestExpiry.remove(target.getUniqueId());
        if (fromId == null || expiry == null || expiry < System.currentTimeMillis()) {
            tell(target, "no-pending-request");
            return;
        }
        Player from = Bukkit.getPlayer(fromId);
        if (from == null || !from.isOnline() || sessions.containsKey(fromId)
                || sessions.containsKey(target.getUniqueId())) {
            tell(target, "request-invalid");
            return;
        }

        Session session = new Session(from, target);
        sessions.put(from.getUniqueId(), session);
        sessions.put(target.getUniqueId(), session);
        refresh(session);
        from.openInventory(session.inventory);
        target.openInventory(session.inventory);
        tell(from, "trade-started", "{player}", target.getName());
        tell(target, "trade-started", "{player}", from.getName());
    }

    private void denyRequest(Player target) {
        UUID fromId = incoming.remove(target.getUniqueId());
        requestExpiry.remove(target.getUniqueId());
        if (fromId == null) {
            tell(target, "no-pending-request");
            return;
        }
        Player from = Bukkit.getPlayer(fromId);
        tell(target, "request-denied");
        if (from != null) tell(from, "request-denied-by-player", "{player}", target.getName());
    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        pendingMoneyInput.remove(id);

        UUID requester = incoming.remove(id);
        requestExpiry.remove(id);
        if (requester != null) {
            Player other = Bukkit.getPlayer(requester);
            if (other != null) tell(other, "request-cancelled-left", "{player}", player.getName());
        }
        for (Map.Entry<UUID, UUID> entry : new HashMap<>(incoming).entrySet()) {
            if (entry.getValue().equals(id)) {
                incoming.remove(entry.getKey());
                requestExpiry.remove(entry.getKey());
                Player recipient = Bukkit.getPlayer(entry.getKey());
                if (recipient != null) tell(recipient, "request-cancelled-left", "{player}", player.getName());
            }
        }

        Session active = sessions.get(id);
        if (active != null) {
            disconnecting.add(id);
            cancelSession(active, text("messages.trade-cancelled-disconnect"));
            disconnecting.remove(id);
            savePendingReturns();
        }
    }

    @EventHandler
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent event) {
        Player player = event.getPlayer();
        List<ItemStack> pending = pendingReturns.remove(player.getUniqueId());
        Double pendingMoney = pendingMoneyReturns.remove(player.getUniqueId());
        if ((pending == null || pending.isEmpty()) && (pendingMoney == null || pendingMoney <= 0)) return;
        Bukkit.getScheduler().runTask(this, () -> {
            List<ItemStack> stillPending = new ArrayList<>();
            if (pending != null) {
                for (ItemStack item : pending) {
                    Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item);
                    stillPending.addAll(leftovers.values());
                }
            }
            if (!stillPending.isEmpty()) pendingReturns.put(player.getUniqueId(), stillPending);

            boolean moneyReturned = pendingMoney == null || pendingMoney <= 0;
            if (!moneyReturned && economy != null) {
                EconomyResponse response = economy.depositPlayer(player, pendingMoney);
                moneyReturned = response.transactionSuccess();
                if (!moneyReturned) {
                    getLogger().severe("Could not return pending trade money to " + player.getUniqueId()
                            + ": " + response.errorMessage);
                }
            }
            if (!moneyReturned) pendingMoneyReturns.put(player.getUniqueId(), pendingMoney);
            savePendingReturns();

            if (!stillPending.isEmpty()) tell(player, "items-waiting-space");
            else if (pending != null && !pending.isEmpty()) tell(player, "items-returned");
            if (!moneyReturned) tell(player, "money-refund-pending");
            else if (pendingMoney != null && pendingMoney > 0) tell(player, "money-refund-returned", "{amount}", moneyFormat(pendingMoney));
        });
    }

    @EventHandler
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        if (!pendingMoneyInput.remove(player.getUniqueId())) return;
        event.setCancelled(true);
        String input = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        Bukkit.getScheduler().runTask(this, () -> handleMoneyInput(player, input));
    }

    private void handleMoneyInput(Player player, String input) {
        Session session = sessions.get(player.getUniqueId());
        if (session == null) return;
        try {
            if (input.equalsIgnoreCase("cancel")) {
                tell(player, "money-input-cancelled");
                return;
            }
            if (!input.matches("[0-9]+(?:\\.[0-9]{1,2})?")) {
                tell(player, "money-invalid-amount");
                return;
            }
            BigDecimal parsed;
            try {
                parsed = new BigDecimal(input);
            } catch (NumberFormatException exception) {
                tell(player, "money-invalid-amount");
                return;
            }
            double amount = parsed.doubleValue();
            double maximum = getConfig().getDouble("money.maximum-offer", 1000000000.0);
            if (!Double.isFinite(amount) || amount < 0 || amount > maximum) {
                tell(player, "money-invalid-amount");
                return;
            }
            setMoneyOffer(session, player, amount);
        } finally {
            // A money prompt may close the inventory on some clients. Reopen it after
            // processing chat, unless it is already open or the trade has ended.
            reopenTradeAfterMoneyInput(player, session);
        }
    }

    private void reopenTradeAfterMoneyInput(Player player, Session session) {
        if (!player.isOnline() || session.completing
                || sessions.get(player.getUniqueId()) != session) return;
        if (player.getOpenInventory().getTopInventory() != session.inventory) {
            refresh(session);
            player.openInventory(session.inventory);
        }
    }

    private void setMoneyOffer(Session session, Player player, double newAmount) {
        if (economy == null || !getConfig().getBoolean("money.enabled", true)) {
            tell(player, "economy-unavailable");
            return;
        }
        boolean left = player.getUniqueId().equals(session.left.getUniqueId());
        double currentAmount = left ? session.leftMoney : session.rightMoney;
        double difference = newAmount - currentAmount;
        if (difference > 0.0000001) {
            EconomyResponse response = economy.withdrawPlayer(player, difference);
            if (!response.transactionSuccess()) {
                tell(player, "money-insufficient", "{amount}", moneyFormat(difference));
                return;
            }
        } else if (difference < -0.0000001) {
            EconomyResponse response = economy.depositPlayer(player, -difference);
            if (!response.transactionSuccess()) {
                getLogger().severe("Could not refund a reduced trade-money offer for " + player.getUniqueId()
                        + ": " + response.errorMessage);
                tell(player, "money-transaction-failed");
                return;
            }
        }

        if (left) session.leftMoney = newAmount;
        else session.rightMoney = newAmount;
        session.leftAccepted = false;
        session.rightAccepted = false;
        refresh(session);
        tell(player, newAmount == 0 ? "money-offer-removed" : "money-offer-set",
                "{amount}", moneyFormat(newAmount));
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Session session = sessions.get(player.getUniqueId());
        if (session == null || event.getView().getTopInventory() != session.inventory) return;
        if (session.moneySettlementBlocked) {
            event.setCancelled(true);
            tell(player, "money-critical-review");
            return;
        }

        int raw = event.getRawSlot();
        if (raw < 0) return;
        if (event.getClick() == ClickType.DOUBLE_CLICK) {
            event.setCancelled(true);
            return;
        }
        if (raw >= session.inventory.getSize()) {
            if (event.isShiftClick()) event.setCancelled(true);
            return;
        }

        if (raw == slot("gui.cancel.slot", 4)) {
            event.setCancelled(true);
            cancelSession(session, text("messages.trade-cancelled"));
            return;
        }

        boolean isLeft = player.getUniqueId().equals(session.left.getUniqueId());
        int acceptLeft = slot("gui.accept.left-slot", 22);
        int acceptRight = slot("gui.accept.right-slot", 31);
        if (raw == acceptLeft || raw == acceptRight) {
            event.setCancelled(true);
            if ((isLeft && raw != acceptLeft) || (!isLeft && raw != acceptRight)) return;
            if (isLeft) session.leftAccepted = !session.leftAccepted;
            else session.rightAccepted = !session.rightAccepted;
            refresh(session);
            if (session.leftAccepted && session.rightAccepted) completeTrade(session);
            return;
        }

        int moneyLeft = slot("gui.money.left-slot", 13);
        int moneyRight = slot("gui.money.right-slot", 40);
        if (raw == moneyLeft || raw == moneyRight) {
            event.setCancelled(true);
            if ((isLeft && raw == moneyLeft) || (!isLeft && raw == moneyRight)) {
                if (economy == null || !getConfig().getBoolean("money.enabled", true)) {
                    tell(player, "economy-unavailable");
                } else {
                    UUID playerId = player.getUniqueId();
                    pendingMoneyInput.add(playerId);
                    tell(player, "money-input-prompt");
                    // If the player closes chat without submitting an amount, end the
                    // prompt cleanly and restore the trade GUI after 60 seconds.
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        if (pendingMoneyInput.remove(playerId)
                                && sessions.get(playerId) == session && player.isOnline()) {
                            tell(player, "money-input-timeout");
                            reopenTradeAfterMoneyInput(player, session);
                        }
                    }, 20L * 60L);
                }
            }
            return;
        }

        boolean ownSlot = isLeft ? contains(LEFT_OFFER, raw) : contains(RIGHT_OFFER, raw);
        if (!ownSlot || event.isShiftClick()) {
            event.setCancelled(true);
            return;
        }
        if (event.getClick() != ClickType.LEFT && event.getClick() != ClickType.RIGHT) {
            event.setCancelled(true);
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            if (sessions.get(session.left.getUniqueId()) == session) {
                session.leftAccepted = false;
                session.rightAccepted = false;
                refresh(session);
            }
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Session session = sessions.get(player.getUniqueId());
        if (session == null || event.getView().getTopInventory() != session.inventory) return;
        boolean isLeft = player.getUniqueId().equals(session.left.getUniqueId());
        for (int raw : event.getRawSlots()) {
            if (raw < session.inventory.getSize()) {
                boolean own = isLeft ? contains(LEFT_OFFER, raw) : contains(RIGHT_OFFER, raw);
                if (!own) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
        Bukkit.getScheduler().runTask(this, () -> {
            if (sessions.get(session.left.getUniqueId()) == session) {
                session.leftAccepted = false;
                session.rightAccepted = false;
                refresh(session);
            }
        });
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        Session session = sessions.get(player.getUniqueId());
        if (session != null && event.getInventory() == session.inventory && !session.completing) {
            // The inventory may close when the client opens chat for the money prompt.
            // That is a temporary input state, not a player cancelling the trade.
            if (pendingMoneyInput.contains(player.getUniqueId())) return;
            Bukkit.getScheduler().runTask(this, () -> {
                if (sessions.get(player.getUniqueId()) == session
                        && !player.getOpenInventory().getTopInventory().equals(session.inventory)) {
                    if (session.moneySettlementBlocked) {
                        if (player.isOnline()) player.openInventory(session.inventory);
                        tell(player, "money-critical-review");
                    } else {
                        cancelSession(session, text("messages.trade-closed"));
                    }
                }
            });
        }
    }

    private void completeTrade(Session session) {
        if (session.completing) return;
        session.completing = true;
        List<ItemStack> leftItems = collect(session.inventory, LEFT_OFFER);
        List<ItemStack> rightItems = collect(session.inventory, RIGHT_OFFER);
        if (!canFit(session.left, rightItems) || !canFit(session.right, leftItems)) {
            session.completing = false;
            session.leftAccepted = false;
            session.rightAccepted = false;
            refresh(session);
            tell(session.left, "inventory-full");
            tell(session.right, "inventory-full");
            return;
        }
        if (!settleMoney(session)) {
            session.completing = false;
            session.leftAccepted = false;
            session.rightAccepted = false;
            refresh(session);
            return;
        }

        clear(session.inventory, LEFT_OFFER);
        clear(session.inventory, RIGHT_OFFER);
        give(session.left, rightItems);
        give(session.right, leftItems);
        finish(session);
        tell(session.left, "trade-completed");
        tell(session.right, "trade-completed");
    }

    private boolean settleMoney(Session session) {
        if (session.leftMoney <= 0 && session.rightMoney <= 0) return true;
        if (economy == null) {
            tell(session.left, "economy-unavailable");
            tell(session.right, "economy-unavailable");
            return false;
        }

        boolean paidToLeft = false;
        if (session.rightMoney > 0) {
            EconomyResponse response = economy.depositPlayer(session.left, session.rightMoney);
            if (!response.transactionSuccess()) {
                tell(session.left, "money-transaction-failed");
                tell(session.right, "money-transaction-failed");
                getLogger().severe("Failed to pay a money trade to " + session.left.getName() + ": " + response.errorMessage);
                return false;
            }
            paidToLeft = true;
        }

        if (session.leftMoney > 0) {
            EconomyResponse response = economy.depositPlayer(session.right, session.leftMoney);
            if (!response.transactionSuccess()) {
                if (paidToLeft) {
                    EconomyResponse rollback = economy.withdrawPlayer(session.left, session.rightMoney);
                    if (!rollback.transactionSuccess()) {
                        session.moneySettlementBlocked = true;
                        getLogger().severe("CRITICAL: Could not roll back a partial trade payout. Trade is locked for staff review. Session: "
                                + session.left.getUniqueId() + " / " + session.right.getUniqueId());
                        tell(session.left, "money-critical-review");
                        tell(session.right, "money-critical-review");
                        return false;
                    }
                }
                tell(session.left, "money-transaction-failed");
                tell(session.right, "money-transaction-failed");
                getLogger().severe("Failed to pay a money trade to " + session.right.getName() + ": " + response.errorMessage);
                return false;
            }
        }

        session.leftMoney = 0;
        session.rightMoney = 0;
        return true;
    }

    private boolean canFit(Player player, List<ItemStack> items) {
        Inventory simulation = Bukkit.createInventory(null, 36);
        simulation.setContents(player.getInventory().getStorageContents());
        Map<Integer, ItemStack> leftovers = simulation.addItem(cloneItems(items).toArray(new ItemStack[0]));
        return leftovers.isEmpty();
    }

    private void give(Player player, List<ItemStack> items) {
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(cloneItems(items).toArray(new ItemStack[0]));
        if (!leftovers.isEmpty()) {
            pendingReturns.computeIfAbsent(player.getUniqueId(), key -> new ArrayList<>()).addAll(leftovers.values());
            savePendingReturns();
            tell(player, "items-waiting-space");
        }
    }

    private List<ItemStack> cloneItems(List<ItemStack> items) {
        List<ItemStack> copy = new ArrayList<>();
        for (ItemStack item : items) copy.add(item.clone());
        return copy;
    }

    private List<ItemStack> collect(Inventory inventory, int[] slots) {
        List<ItemStack> items = new ArrayList<>();
        for (int slot : slots) {
            ItemStack item = inventory.getItem(slot);
            if (item != null && item.getType() != Material.AIR) items.add(item.clone());
        }
        return items;
    }

    private void clear(Inventory inventory, int[] slots) {
        for (int slot : slots) inventory.setItem(slot, null);
    }

    private void cancelSession(Session session, String reason) {
        if (session == null || session.completing) return;
        if (session.moneySettlementBlocked) {
            getLogger().severe("A trade is locked for staff review and cannot be auto-cancelled safely: "
                    + session.left.getUniqueId() + " / " + session.right.getUniqueId());
            if (session.left.isOnline()) tell(session.left, "money-critical-review");
            if (session.right.isOnline()) tell(session.right, "money-critical-review");
            return;
        }

        pendingMoneyInput.remove(session.left.getUniqueId());
        pendingMoneyInput.remove(session.right.getUniqueId());
        List<ItemStack> leftItems = collect(session.inventory, LEFT_OFFER);
        List<ItemStack> rightItems = collect(session.inventory, RIGHT_OFFER);
        returnItems(session.left, leftItems);
        returnItems(session.right, rightItems);
        refundMoney(session.left, session.leftMoney);
        refundMoney(session.right, session.rightMoney);
        session.leftMoney = 0;
        session.rightMoney = 0;
        finish(session);
        if (session.left.isOnline()) session.left.sendMessage(reason);
        if (session.right.isOnline()) session.right.sendMessage(reason);
    }

    private void refundMoney(Player player, double amount) {
        if (amount <= 0) return;
        if (economy == null) {
            getLogger().severe("Cannot immediately refund escrowed trade money because no economy provider is available for "
                    + player.getUniqueId() + ": " + amount + ". The refund has been queued.");
            pendingMoneyReturns.merge(player.getUniqueId(), amount, Double::sum);
            savePendingReturns();
            if (player.isOnline()) tell(player, "money-refund-pending");
            return;
        }
        OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(player.getUniqueId());
        EconomyResponse response = economy.depositPlayer(offlinePlayer, amount);
        if (!response.transactionSuccess()) {
            getLogger().severe("Could not refund trade money to " + player.getUniqueId() + ": " + response.errorMessage);
            pendingMoneyReturns.merge(player.getUniqueId(), amount, Double::sum);
            savePendingReturns();
            if (player.isOnline()) tell(player, "money-refund-failed");
        }
    }

    private void returnItems(Player player, List<ItemStack> items) {
        if (items.isEmpty()) return;
        if (disconnecting.contains(player.getUniqueId()) || !player.isOnline()) {
            pendingReturns.computeIfAbsent(player.getUniqueId(), key -> new ArrayList<>()).addAll(cloneItems(items));
            savePendingReturns();
            return;
        }
        List<ItemStack> leftoversAll = new ArrayList<>();
        for (ItemStack item : items) {
            Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item.clone());
            leftoversAll.addAll(leftovers.values());
        }
        if (!leftoversAll.isEmpty()) {
            pendingReturns.computeIfAbsent(player.getUniqueId(), key -> new ArrayList<>()).addAll(leftoversAll);
            savePendingReturns();
            tell(player, "items-waiting-space");
        }
    }

    private void loadPendingReturns() {
        if (returnData == null) return;
        for (String key : returnData.getKeys(false)) {
            if (key.equalsIgnoreCase("money-returns")) continue;
            try {
                UUID playerId = UUID.fromString(key);
                List<?> raw = returnData.getList(key);
                if (raw == null) continue;
                List<ItemStack> items = new ArrayList<>();
                for (Object value : raw) {
                    if (value instanceof ItemStack item && item.getType() != Material.AIR) items.add(item.clone());
                }
                if (!items.isEmpty()) pendingReturns.put(playerId, items);
            } catch (IllegalArgumentException exception) {
                getLogger().warning("Ignoring invalid pending-return UUID: " + key);
            }
        }
        if (returnData.isConfigurationSection("money-returns")) {
            for (String key : Objects.requireNonNull(returnData.getConfigurationSection("money-returns")).getKeys(false)) {
                try {
                    UUID playerId = UUID.fromString(key);
                    double amount = returnData.getDouble("money-returns." + key, 0.0);
                    if (amount > 0 && Double.isFinite(amount)) pendingMoneyReturns.put(playerId, amount);
                } catch (IllegalArgumentException exception) {
                    getLogger().warning("Ignoring invalid pending money-return UUID: " + key);
                }
            }
        }
    }

    private void savePendingReturns() {
        if (returnData == null || returnDataFile == null) return;
        for (String key : new HashSet<>(returnData.getKeys(false))) returnData.set(key, null);
        for (Map.Entry<UUID, List<ItemStack>> entry : pendingReturns.entrySet()) {
            if (!entry.getValue().isEmpty()) returnData.set(entry.getKey().toString(), entry.getValue());
        }
        for (Map.Entry<UUID, Double> entry : pendingMoneyReturns.entrySet()) {
            if (entry.getValue() > 0) returnData.set("money-returns." + entry.getKey(), entry.getValue());
        }
        try {
            returnData.save(returnDataFile);
        } catch (IOException exception) {
            getLogger().severe("Could not save pending trade returns: " + exception.getMessage());
        }
    }

    private void finish(Session session) {
        sessions.remove(session.left.getUniqueId());
        sessions.remove(session.right.getUniqueId());
        session.completing = true;
        session.left.closeInventory();
        session.right.closeInventory();
    }

    private void refresh(Session session) {
        // Paint the center control column first; configured buttons overwrite their slots.
        Material divider = material("gui.divider.material", Material.GRAY_STAINED_GLASS_PANE);
        String dividerName = menuText("gui.divider.name");
        for (int row = 0; row < 6; row++) {
            session.inventory.setItem(row * 9 + 4,
                    getConfig().getBoolean("gui.divider.enabled", true) ? button(divider, dividerName, List.of()) : null);
        }

        int cancelSlot = slot("gui.cancel.slot", 4);
        int acceptLeftSlot = slot("gui.accept.left-slot", 22);
        int acceptRightSlot = slot("gui.accept.right-slot", 31);
        int moneyLeftSlot = slot("gui.money.left-slot", 13);
        int moneyRightSlot = slot("gui.money.right-slot", 40);

        session.inventory.setItem(cancelSlot, button(
                material("gui.cancel.material", Material.BARRIER),
                menuText("gui.cancel.name"), menuLore("gui.cancel.lore")));

        boolean acceptLeft = session.leftAccepted;
        boolean acceptRight = session.rightAccepted;
        session.inventory.setItem(acceptLeftSlot, button(
                material(acceptLeft ? "gui.accept.accepted-material" : "gui.accept.waiting-material",
                        acceptLeft ? Material.LIME_CONCRETE : Material.RED_CONCRETE),
                menuText(acceptLeft ? "gui.accept.accepted-name" : "gui.accept.waiting-name",
                        "{player}", session.left.getName()),
                menuLore("gui.accept.lore", "{player}", session.left.getName())));
        session.inventory.setItem(acceptRightSlot, button(
                material(acceptRight ? "gui.accept.accepted-material" : "gui.accept.waiting-material",
                        acceptRight ? Material.LIME_CONCRETE : Material.RED_CONCRETE),
                menuText(acceptRight ? "gui.accept.accepted-name" : "gui.accept.waiting-name",
                        "{player}", session.right.getName()),
                menuLore("gui.accept.lore", "{player}", session.right.getName())));

        if (getConfig().getBoolean("money.enabled", true)) {
            boolean available = economy != null;
            session.inventory.setItem(moneyLeftSlot, moneyButton(session.leftMoney, available));
            session.inventory.setItem(moneyRightSlot, moneyButton(session.rightMoney, available));
        }
    }

    private ItemStack moneyButton(double amount, boolean available) {
        if (!available) {
            return button(material("gui.money.unavailable-material", Material.GRAY_DYE),
                    menuText("gui.money.unavailable-name"), menuLore("gui.money.unavailable-lore"));
        }
        return button(material("gui.money.material", Material.SUNFLOWER),
                menuText("gui.money.name", "{amount}", moneyFormat(amount)),
                menuLore("gui.money.lore", "{amount}", moneyFormat(amount)));
    }

    private ItemStack button(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            if (lore != null && !lore.isEmpty()) meta.setLore(lore.stream().map(this::color).toList());
            item.setItemMeta(meta);
        }
        return item;
    }

    private List<String> menuLore(String path, String... replacements) {
        List<String> lines = getConfig().getStringList(path);
        List<String> result = new ArrayList<>();
        for (String line : lines) result.add(replace(line, replacements));
        return result;
    }

    private String menuText(String path, String... replacements) {
        return replace(getConfig().getString(path, path), replacements);
    }

    private Material material(String path, Material fallback) {
        Material material = Material.matchMaterial(getConfig().getString(path, fallback.name()));
        return material == null ? fallback : material;
    }

    private int slot(String path, int fallback) {
        int value = getConfig().getInt(path, fallback);
        // All controls must stay in the center column (slot % 9 == 4), away from both offer areas.
        if (value < 0 || value >= 54 || value % 9 != 4) {
            getLogger().warning("Invalid control slot at " + path + "; use a middle-column slot or the default " + fallback + ".");
            return fallback;
        }
        String[] controlPaths = {
                "gui.cancel.slot", "gui.accept.left-slot", "gui.accept.right-slot",
                "gui.money.left-slot", "gui.money.right-slot"
        };
        for (String otherPath : controlPaths) {
            if (!otherPath.equals(path) && getConfig().getInt(otherPath, defaultSlot(otherPath)) == value) {
                getLogger().warning("Duplicate control slot " + value + " at " + path + "; using default " + fallback + ".");
                return fallback;
            }
        }
        return value;
    }

    private int defaultSlot(String path) {
        return switch (path) {
            case "gui.cancel.slot" -> 4;
            case "gui.accept.left-slot" -> 22;
            case "gui.accept.right-slot" -> 31;
            case "gui.money.left-slot" -> 13;
            case "gui.money.right-slot" -> 40;
            default -> 4;
        };
    }

    private String moneyFormat(double amount) {
        DecimalFormat decimal = new DecimalFormat("#,##0.00");
        String formattedAmount = decimal.format(amount);
        return getConfig().getString("money.display-format", "$" + "{amount}")
                .replace("{amount}", formattedAmount);
    }

    private String message(String key, String... replacements) {
        String prefix = getConfig().getString("messages.prefix", "");
        String body = getConfig().getString("messages." + key, key);
        return color(prefix + replace(body, replacements));
    }

    private void tell(Player player, String key, String... replacements) {
        player.sendMessage(message(key, replacements));
    }

    private String text(String path) {
        return color(getConfig().getString(path, path));
    }

    private String replace(String input, String... replacements) {
        String output = input;
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            output = output.replace(replacements[i], replacements[i + 1]);
        }
        return output;
    }

    private String color(String input) {
        return ChatColor.translateAlternateColorCodes('&', input == null ? "" : input);
    }

    private final class Session {
        final Player left;
        final Player right;
        final Inventory inventory;
        boolean leftAccepted;
        boolean rightAccepted;
        boolean completing;
        boolean moneySettlementBlocked;
        double leftMoney;
        double rightMoney;

        Session(Player left, Player right) {
            this.left = left;
            this.right = right;
            String title = menuText("gui.title", "{player}", left.getName(), "{target}", right.getName());
            this.inventory = Bukkit.createInventory(null, 54, color(title));
        }
    }
}
