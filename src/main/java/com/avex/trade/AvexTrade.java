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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
    private final Map<UUID, EditorMenu> openEditors = new HashMap<>();
    private final Map<UUID, EditorPrompt> pendingEditorInput = new ConcurrentHashMap<>();

    private YamlConfiguration returnData;
    private File returnDataFile;
    private Economy economy;
    private YamlConfiguration defaultConfig;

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
        loadBundledDefaults();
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
        pendingEditorInput.clear();
        openEditors.clear();
    }

    private void loadBundledDefaults() {
        try (InputStream input = getResource("config.yml")) {
            if (input == null) {
                getLogger().warning("Bundled config.yml was not found; per-setting reset is unavailable.");
                defaultConfig = new YamlConfiguration();
                return;
            }
            defaultConfig = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (IOException exception) {
            getLogger().warning("Could not load bundled configuration defaults: " + exception.getMessage());
            defaultConfig = new YamlConfiguration();
        }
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

        if (args.length > 0 && (args[0].equalsIgnoreCase("editor")
                || args[0].equalsIgnoreCase("edit") || args[0].equalsIgnoreCase("config"))) {
            if (!(sender instanceof Player admin)) {
                sender.sendMessage("The AvexTrade configuration editor can only be opened in-game.");
                return true;
            }
            if (!admin.hasPermission("avextrade.admin")) {
                tell(admin, "no-permission");
                return true;
            }
            if (sessions.containsKey(admin.getUniqueId())) {
                admin.sendMessage(color("&cYou cannot open the configuration editor during an active trade."));
                return true;
            }
            pendingMoneyInput.remove(admin.getUniqueId());
            openEditorMain(admin);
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
        pendingEditorInput.remove(id);
        openEditors.remove(id);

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
        String input = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();

        EditorPrompt editorPrompt = pendingEditorInput.remove(player.getUniqueId());
        if (editorPrompt != null) {
            event.setCancelled(true);
            Bukkit.getScheduler().runTask(this, () -> handleEditorInput(player, editorPrompt, input));
            return;
        }

        if (!pendingMoneyInput.remove(player.getUniqueId())) return;
        event.setCancelled(true);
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
        EditorMenu editorMenu = openEditors.get(player.getUniqueId());
        if (editorMenu != null && event.getView().getTopInventory() == editorMenu.inventory) {
            handleEditorClick(event, player, editorMenu);
            return;
        }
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
            // Both players see the same shared inventory. Either sunflower opens the
            // clicking player's own money prompt; setMoneyOffer() always escrows from
            // the clicking player, never from the other trader.
            if (economy == null || !getConfig().getBoolean("money.enabled", true)) {
                tell(player, "economy-unavailable");
                return;
            }

            UUID playerId = player.getUniqueId();
            if (!pendingMoneyInput.add(playerId)) {
                tell(player, "money-input-prompt");
                return;
            }
            tell(player, "money-input-prompt");
            // Close the trade GUI on the next tick so the player can clearly see the
            // chat prompt. The pendingMoneyInput flag is set before closing, so
            // onClose() knows this is temporary and must not cancel the trade.
            // The exact Session and offered items remain in memory while chat is open.
            Bukkit.getScheduler().runTask(this, (Runnable) () -> {
                if (pendingMoneyInput.contains(playerId)
                        && sessions.get(playerId) == session
                        && player.isOnline()
                        && player.getOpenInventory().getTopInventory() == session.inventory) {
                    player.closeInventory();
                }
            });
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (pendingMoneyInput.remove(playerId)
                        && sessions.get(playerId) == session && player.isOnline()) {
                    tell(player, "money-input-timeout");
                    reopenTradeAfterMoneyInput(player, session);
                }
            }, 20L * 60L);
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
        EditorMenu editorMenu = openEditors.get(player.getUniqueId());
        if (editorMenu != null && event.getView().getTopInventory() == editorMenu.inventory) {
            event.setCancelled(true);
            return;
        }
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
        EditorMenu editorMenu = openEditors.get(player.getUniqueId());
        if (editorMenu != null && event.getInventory() == editorMenu.inventory) {
            openEditors.remove(player.getUniqueId());
        }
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

    // ---------------------------------------------------------------------
    // In-game configuration editor. All edits are saved directly to config.yml.
    // ---------------------------------------------------------------------

    private enum EditorType { TEXT, LORE, MATERIAL, BOOLEAN, INTEGER, DECIMAL }

    private record EditorOption(String path, String label, EditorType type) { }

    private record EditorPrompt(String category, int page, EditorOption option) { }

    private static final class EditorMenu {
        final String category;
        final int page;
        final Inventory inventory;

        EditorMenu(String category, int page, Inventory inventory) {
            this.category = category;
            this.page = page;
            this.inventory = inventory;
        }
    }

    private void openEditorMain(Player player) {
        Inventory inventory = Bukkit.createInventory(null, 27, color("&8AvexTrade &bConfiguration"));
        inventory.setItem(10, button(Material.WRITABLE_BOOK, "&b&lGUI Text & Titles", List.of(
                "&7Edit the trade menu title, button names", "&7and item lore.")));
        inventory.setItem(12, button(Material.BRICKS, "&6&lButton Materials", List.of(
                "&7Change the icons/materials used", "&7for trade controls.")));
        inventory.setItem(14, button(Material.OAK_SIGN, "&e&lPlayer Messages", List.of(
                "&7Edit every message stored under", "&7messages.* in config.yml.")));
        inventory.setItem(16, button(Material.COMPARATOR, "&a&lLayout & Timing", List.of(
                "&7Change control slots, divider visibility", "&7and request expiration.")));
        inventory.setItem(22, button(Material.GOLD_INGOT, "&6&lEconomy Settings", List.of(
                "&7Configure money trading, amount limits", "&7and currency display.")));
        inventory.setItem(26, button(Material.BARRIER, "&cClose", List.of("&7Close this editor.")));
        openEditorInventory(player, new EditorMenu("main", 0, inventory));
    }

    private void openEditorCategory(Player player, String category, int page) {
        List<EditorOption> options = editorOptions(category);
        int pages = Math.max(1, (options.size() + 44) / 45);
        int safePage = Math.max(0, Math.min(page, pages - 1));
        String title = "&8Editor: &b" + editorCategoryName(category) + " &7(" + (safePage + 1) + "/" + pages + ")";
        Inventory inventory = Bukkit.createInventory(null, 54, color(title));

        for (int slot = 0; slot < 45; slot++) {
            int index = safePage * 45 + slot;
            if (index >= options.size()) {
                inventory.setItem(slot, button(Material.GRAY_STAINED_GLASS_PANE, "&8 ", List.of()));
                continue;
            }
            EditorOption option = options.get(index);
            Material icon = editorIcon(option);
            String current = editorValue(option.path());
            if (current.length() > 90) current = current.substring(0, 87) + "...";
            inventory.setItem(slot, button(icon, "&b" + option.label(), List.of(
                    "&8" + option.path(),
                    "&7Current: &f" + current,
                    "",
                    "&eLeft-click: edit",
                    "&6Right-click: reset to default")));
        }

        inventory.setItem(45, button(Material.ARROW, "&ePrevious Page", List.of("&7Go to the previous page.")));
        inventory.setItem(49, button(Material.BARRIER, "&cMain Menu", List.of("&7Return to editor categories.")));
        inventory.setItem(51, button(Material.BOOK, "&aSaved Automatically", List.of("&7Every successful change is saved", "&7to plugins/AvexTrade/config.yml.")));
        inventory.setItem(53, button(Material.ARROW, "&eNext Page", List.of("&7Go to the next page.")));
        openEditorInventory(player, new EditorMenu(category, safePage, inventory));
    }

    private void openEditorInventory(Player player, EditorMenu menu) {
        // Open first: the close event for the previous editor inventory must not remove this new state.
        player.openInventory(menu.inventory);
        openEditors.put(player.getUniqueId(), menu);
    }

    private String editorCategoryName(String category) {
        return switch (category) {
            case "gui-text" -> "GUI Text";
            case "materials" -> "Materials";
            case "messages" -> "Messages";
            case "layout" -> "Layout & Timing";
            case "economy" -> "Economy";
            default -> "Configuration";
        };
    }

    private List<EditorOption> editorOptions(String category) {
        List<EditorOption> options = new ArrayList<>();
        switch (category) {
            case "gui-text" -> {
                options.add(new EditorOption("gui.title", "Trade Menu Title", EditorType.TEXT));
                options.add(new EditorOption("gui.divider.name", "Divider Name", EditorType.TEXT));
                options.add(new EditorOption("gui.cancel.name", "Cancel Button Name", EditorType.TEXT));
                options.add(new EditorOption("gui.cancel.lore", "Cancel Button Lore", EditorType.LORE));
                options.add(new EditorOption("gui.accept.waiting-name", "Waiting Button Name", EditorType.TEXT));
                options.add(new EditorOption("gui.accept.accepted-name", "Accepted Button Name", EditorType.TEXT));
                options.add(new EditorOption("gui.accept.lore", "Accept Button Lore", EditorType.LORE));
                options.add(new EditorOption("gui.money.name", "Money Button Name", EditorType.TEXT));
                options.add(new EditorOption("gui.money.lore", "Money Button Lore", EditorType.LORE));
                options.add(new EditorOption("gui.money.unavailable-name", "Money Unavailable Name", EditorType.TEXT));
                options.add(new EditorOption("gui.money.unavailable-lore", "Money Unavailable Lore", EditorType.LORE));
            }
            case "materials" -> {
                options.add(new EditorOption("gui.divider.material", "Divider Material", EditorType.MATERIAL));
                options.add(new EditorOption("gui.cancel.material", "Cancel Button Material", EditorType.MATERIAL));
                options.add(new EditorOption("gui.accept.waiting-material", "Waiting Button Material", EditorType.MATERIAL));
                options.add(new EditorOption("gui.accept.accepted-material", "Accepted Button Material", EditorType.MATERIAL));
                options.add(new EditorOption("gui.money.material", "Money Button Material", EditorType.MATERIAL));
                options.add(new EditorOption("gui.money.unavailable-material", "Money Unavailable Material", EditorType.MATERIAL));
            }
            case "messages" -> {
                if (getConfig().isConfigurationSection("messages")) {
                    List<String> keys = new ArrayList<>(Objects.requireNonNull(
                            getConfig().getConfigurationSection("messages")).getKeys(false));
                    Collections.sort(keys);
                    for (String key : keys) {
                        String path = "messages." + key;
                        if (getConfig().isString(path)) {
                            options.add(new EditorOption(path, "Message: " + key, EditorType.TEXT));
                        }
                    }
                }
            }
            case "layout" -> {
                options.add(new EditorOption("gui.divider.enabled", "Show Center Divider", EditorType.BOOLEAN));
                options.add(new EditorOption("gui.cancel.slot", "Cancel Button Slot", EditorType.INTEGER));
                options.add(new EditorOption("gui.accept.left-slot", "Left Accept Button Slot", EditorType.INTEGER));
                options.add(new EditorOption("gui.accept.right-slot", "Right Accept Button Slot", EditorType.INTEGER));
                options.add(new EditorOption("gui.money.left-slot", "Left Money Button Slot", EditorType.INTEGER));
                options.add(new EditorOption("gui.money.right-slot", "Right Money Button Slot", EditorType.INTEGER));
                options.add(new EditorOption("trade.request-expiration-seconds", "Request Expiration (seconds)", EditorType.INTEGER));
            }
            case "economy" -> {
                options.add(new EditorOption("money.enabled", "Enable Money Trading", EditorType.BOOLEAN));
                options.add(new EditorOption("money.maximum-offer", "Maximum Money Offer", EditorType.DECIMAL));
                options.add(new EditorOption("money.display-format", "Currency Display Format", EditorType.TEXT));
            }
        }
        return options;
    }

    private Material editorIcon(EditorOption option) {
        if (option.type() == EditorType.MATERIAL) {
            Material configured = Material.matchMaterial(getConfig().getString(option.path(), ""));
            if (configured != null && configured.isItem()) return configured;
        }
        return switch (option.type()) {
            case BOOLEAN -> getConfig().getBoolean(option.path()) ? Material.LIME_DYE : Material.GRAY_DYE;
            case LORE -> Material.BOOK;
            case INTEGER -> Material.CLOCK;
            case DECIMAL -> Material.GOLD_NUGGET;
            case MATERIAL -> Material.BRICKS;
            case TEXT -> Material.PAPER;
        };
    }

    private String editorValue(String path) {
        Object value = getConfig().get(path);
        if (value == null) return "<unset>";
        if (value instanceof List<?> list) {
            List<String> strings = new ArrayList<>();
            for (Object line : list) strings.add(String.valueOf(line));
            return String.join(" | ", strings);
        }
        return String.valueOf(value);
    }

    private void handleEditorClick(InventoryClickEvent event, Player player, EditorMenu menu) {
        event.setCancelled(true);
        if (!player.hasPermission("avextrade.admin")) {
            openEditors.remove(player.getUniqueId());
            Bukkit.getScheduler().runTask(this, (Runnable) player::closeInventory);
            tell(player, "no-permission");
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= menu.inventory.getSize()) return;

        if (menu.category.equals("main")) {
            String category = switch (slot) {
                case 10 -> "gui-text";
                case 12 -> "materials";
                case 14 -> "messages";
                case 16 -> "layout";
                case 22 -> "economy";
                case 26 -> "close";
                default -> null;
            };
            if ("close".equals(category)) {
                Bukkit.getScheduler().runTask(this, (Runnable) player::closeInventory);
            } else if (category != null) {
                Bukkit.getScheduler().runTask(this, () -> openEditorCategory(player, category, 0));
            }
            return;
        }

        if (slot == 45) {
            Bukkit.getScheduler().runTask(this, () -> openEditorCategory(player, menu.category, menu.page - 1));
            return;
        }
        if (slot == 49) {
            Bukkit.getScheduler().runTask(this, () -> openEditorMain(player));
            return;
        }
        if (slot == 53) {
            Bukkit.getScheduler().runTask(this, () -> openEditorCategory(player, menu.category, menu.page + 1));
            return;
        }
        if (slot >= 45) return;

        List<EditorOption> options = editorOptions(menu.category);
        int optionIndex = menu.page * 45 + slot;
        if (optionIndex < 0 || optionIndex >= options.size()) return;
        EditorOption option = options.get(optionIndex);

        if (event.getClick().isRightClick()) {
            Bukkit.getScheduler().runTask(this, () -> resetEditorOption(player, menu.category, menu.page, option));
        } else if (option.type() == EditorType.BOOLEAN) {
            Bukkit.getScheduler().runTask(this, () -> {
                boolean newValue = !getConfig().getBoolean(option.path());
                if (option.path().equals("money.enabled") && !newValue && hasActiveMoneyOffers()) {
                    player.sendMessage(color("&cYou cannot disable money trading while a trade has money escrowed. Let that trade finish or cancel first."));
                    openEditorCategory(player, menu.category, menu.page);
                    return;
                }
                getConfig().set(option.path(), newValue);
                saveConfig();
                afterEditorChange(option.path());
                player.sendMessage(color("&aSaved &f" + option.path() + " &ato config.yml."));
                openEditorCategory(player, menu.category, menu.page);
            });
        } else {
            Bukkit.getScheduler().runTask(this, () -> beginEditorPrompt(player, menu.category, menu.page, option));
        }
    }

    private void beginEditorPrompt(Player player, String category, int page, EditorOption option) {
        UUID playerId = player.getUniqueId();
        EditorPrompt prompt = new EditorPrompt(category, page, option);
        pendingEditorInput.put(playerId, prompt);
        Bukkit.getScheduler().runTask(this, () -> {
            if (!player.isOnline() || !pendingEditorInput.containsKey(playerId)) return;
            player.closeInventory();
            player.sendMessage(color("&8[&bAvexTrade Editor&8] &eEditing: &f" + option.label()));
            player.sendMessage(color("&7Config path: &f" + option.path()));
            switch (option.type()) {
                case MATERIAL -> player.sendMessage(color("&7Enter a Bukkit material name (e.g. &fSUNFLOWER&7), or type &fhand &7to use the item in your main hand."));
                case LORE -> player.sendMessage(color("&7Enter lore lines separated by &f|&7. Use &fcancel &7to go back."));
                case TEXT -> player.sendMessage(color("&7Enter the new text. Use &f& &7for color codes and {placeholders} where supported. Type &fcancel &7to go back."));
                case INTEGER -> player.sendMessage(color("&7Enter a whole number. Type &fcancel &7to go back."));
                case DECIMAL -> player.sendMessage(color("&7Enter a number. Type &fcancel &7to go back."));
                case BOOLEAN -> { }
            }
            player.sendMessage(color("&8Current value: &7" + editorValue(option.path())));
        });
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (pendingEditorInput.remove(playerId, prompt) && player.isOnline()) {
                player.sendMessage(color("&eConfiguration input timed out. No change was made."));
                openEditorCategory(player, category, page);
            }
        }, 20L * 60L);
    }

    private void handleEditorInput(Player player, EditorPrompt prompt, String input) {
        if (!player.isOnline()) return;
        if (!player.hasPermission("avextrade.admin")) {
            tell(player, "no-permission");
            return;
        }
        if (input.equalsIgnoreCase("cancel")) {
            player.sendMessage(color("&7No changes made."));
            openEditorCategory(player, prompt.category(), prompt.page());
            return;
        }
        if (input.length() > 512) {
            player.sendMessage(color("&cThat value is too long (maximum 512 characters)."));
            openEditorCategory(player, prompt.category(), prompt.page());
            return;
        }

        String path = prompt.option().path();
        try {
            switch (prompt.option().type()) {
                case TEXT -> getConfig().set(path, input);
                case LORE -> {
                    String[] split = input.split("\\s*\\|\\s*", -1);
                    if (split.length > 20) throw new IllegalArgumentException("Lore can contain at most 20 lines.");
                    List<String> lines = new ArrayList<>();
                    for (String line : split) lines.add(line.trim());
                    getConfig().set(path, lines);
                }
                case MATERIAL -> {
                    Material selected;
                    if (input.equalsIgnoreCase("hand")) selected = player.getInventory().getItemInMainHand().getType();
                    else selected = Material.matchMaterial(input);
                    if (selected == null || selected == Material.AIR || !selected.isItem()) {
                        throw new IllegalArgumentException("Unknown or unusable item material. Enter a valid material name or hold an item and type hand.");
                    }
                    getConfig().set(path, selected.name());
                }
                case INTEGER -> {
                    int value = Integer.parseInt(input);
                    if (path.endsWith(".slot") || path.endsWith("-slot")) {
                        validateEditorSlot(path, value);
                    } else if (path.equals("trade.request-expiration-seconds") && (value < 5 || value > 3600)) {
                        throw new IllegalArgumentException("Request expiration must be between 5 and 3600 seconds.");
                    }
                    getConfig().set(path, value);
                }
                case DECIMAL -> {
                    double value = Double.parseDouble(input);
                    if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException("Enter a valid non-negative number.");
                    getConfig().set(path, value);
                }
                case BOOLEAN -> throw new IllegalArgumentException("Use the menu to toggle this setting.");
            }
            saveConfig();
            afterEditorChange(path);
            player.sendMessage(color("&aSaved &f" + path + " &ato plugins/AvexTrade/config.yml."));
        } catch (NumberFormatException exception) {
            player.sendMessage(color("&cInvalid number. No changes were saved."));
        } catch (IllegalArgumentException exception) {
            player.sendMessage(color("&c" + exception.getMessage()));
        }
        openEditorCategory(player, prompt.category(), prompt.page());
    }

    private void validateEditorSlot(String path, int value) {
        if (value < 0 || value >= 54 || value % 9 != 4) {
            throw new IllegalArgumentException("Control slots must be 0-53 and in the center column (slot % 9 = 4). Example: 4, 13, 22, 31, 40, 49.");
        }
        String[] paths = { "gui.cancel.slot", "gui.accept.left-slot", "gui.accept.right-slot",
                "gui.money.left-slot", "gui.money.right-slot" };
        for (String other : paths) {
            if (!other.equals(path) && getConfig().getInt(other, defaultSlot(other)) == value) {
                throw new IllegalArgumentException("That slot is already being used by " + other + ". Choose another center-column slot.");
            }
        }
    }

    private void resetEditorOption(Player player, String category, int page, EditorOption option) {
        if (defaultConfig == null || !defaultConfig.contains(option.path())) {
            player.sendMessage(color("&cThere is no bundled default for this setting."));
            openEditorCategory(player, category, page);
            return;
        }
        getConfig().set(option.path(), defaultConfig.get(option.path()));
        saveConfig();
        afterEditorChange(option.path());
        player.sendMessage(color("&aReset &f" + option.path() + " &ato its default value."));
        openEditorCategory(player, category, page);
    }

    private boolean hasActiveMoneyOffers() {
        Set<Session> uniqueSessions = new HashSet<>(sessions.values());
        for (Session session : uniqueSessions) {
            if (session.leftMoney > 0 || session.rightMoney > 0) return true;
        }
        return false;
    }

    private void afterEditorChange(String path) {
        if (path.equals("money.enabled")) setupEconomy();
        for (Session session : new HashSet<>(sessions.values())) refresh(session);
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
