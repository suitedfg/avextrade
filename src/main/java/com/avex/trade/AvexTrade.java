package com.avex.trade;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public final class AvexTrade extends JavaPlugin implements Listener {
    private final Map<UUID, UUID> incoming = new HashMap<>();
    private final Map<UUID, Long> requestExpiry = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, List<ItemStack>> pendingReturns = new HashMap<>();
    private final Set<UUID> disconnecting = new HashSet<>();
    private YamlConfiguration returnData;
    private java.io.File returnDataFile;

    // A 54-slot chest: four columns per player, with the center column reserved for controls.
    private static final int LEFT_ACCEPT = 22, RIGHT_ACCEPT = 31, CANCEL = 4;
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

    @Override public void onEnable() {
        returnDataFile = new java.io.File(getDataFolder(), "pending-returns.yml");
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            getLogger().severe("Could not create plugin data folder.");
        }
        returnData = YamlConfiguration.loadConfiguration(returnDataFile);
        loadPendingReturns();
        Objects.requireNonNull(getCommand("trade")).setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("AvexTrade enabled.");
    }

    @Override public void onDisable() {
        for (Session s : new HashSet<>(sessions.values())) cancelSession(s, "Server shutting down.");
        savePendingReturns();
        incoming.clear();
        requestExpiry.clear();
    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        UUID requester = incoming.remove(id);
        requestExpiry.remove(id);
        if (requester != null) {
            Player other = Bukkit.getPlayer(requester);
            if (other != null) other.sendMessage("§cTrade request cancelled because " + p.getName() + " left.");
        }
        // Remove requests sent by the player who is leaving.
        for (Map.Entry<UUID, UUID> entry : new HashMap<>(incoming).entrySet()) {
            if (entry.getValue().equals(id)) {
                incoming.remove(entry.getKey());
                requestExpiry.remove(entry.getKey());
                Player recipient = Bukkit.getPlayer(entry.getKey());
                if (recipient != null) recipient.sendMessage("§cTrade request cancelled because " + p.getName() + " left.");
            }
        }
        Session active = sessions.get(id);
        if (active != null) {
            disconnecting.add(id);
            cancelSession(active, "Trade cancelled because a player disconnected.");
            disconnecting.remove(id);
            savePendingReturns();
        }
    }

    @EventHandler
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        Player p = e.getPlayer();
        List<ItemStack> pending = pendingReturns.remove(p.getUniqueId());
        if (pending == null || pending.isEmpty()) return;
        Bukkit.getScheduler().runTask(this, () -> {
            List<ItemStack> stillPending = new ArrayList<>();
            for (ItemStack item : pending) {
                Map<Integer, ItemStack> leftovers = p.getInventory().addItem(item);
                stillPending.addAll(leftovers.values());
            }
            if (!stillPending.isEmpty()) {
                pendingReturns.put(p.getUniqueId(), stillPending);
                savePendingReturns();
                p.sendMessage("§eSome trade items are still waiting for inventory space. Clear room and they will be retried on your next join.");
            } else {
                savePendingReturns();
                p.sendMessage("§aReturned items from your interrupted trade.");
            }
        });
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("This command can only be used in-game.");
            return true;
        }
        if (!p.hasPermission("avextrade.use")) {
            p.sendMessage("§cYou don't have permission to trade.");
            return true;
        }
        if (args.length == 0) {
            p.sendMessage("§eUsage: /trade <player|accept|deny|cancel>");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "accept" -> acceptRequest(p);
            case "deny" -> denyRequest(p);
            case "cancel" -> {
                Session s = sessions.get(p.getUniqueId());
                if (s == null) p.sendMessage("§cYou aren't in a trade.");
                else cancelSession(s, "Trade cancelled.");
            }
            default -> {
                if (args.length != 1) {
                    p.sendMessage("§eUsage: /trade <player>");
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[0]);
                if (target == null || !target.isOnline()) {
                    p.sendMessage("§cThat player is not online.");
                    return true;
                }
                if (target.equals(p)) {
                    p.sendMessage("§cYou can't trade with yourself.");
                    return true;
                }
                if (sessions.containsKey(p.getUniqueId()) || sessions.containsKey(target.getUniqueId())
                        || incoming.containsKey(p.getUniqueId()) || incoming.containsKey(target.getUniqueId())) {
                    p.sendMessage("§cYou or that player already has a pending request or active trade.");
                    return true;
                }
                incoming.put(target.getUniqueId(), p.getUniqueId());
                requestExpiry.put(target.getUniqueId(), System.currentTimeMillis() + 30_000L);
                p.sendMessage("§aTrade request sent to §f" + target.getName() + "§a.");
                target.sendMessage("§e" + p.getName() + " §awants to trade with you.");
                target.sendMessage("§7Type §f/trade accept §7or §f/trade deny§7. Expires in 30 seconds.");
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    UUID from = incoming.get(target.getUniqueId());
                    Long expiry = requestExpiry.get(target.getUniqueId());
                    if (from != null && from.equals(p.getUniqueId()) && expiry != null
                            && expiry <= System.currentTimeMillis()) {
                        incoming.remove(target.getUniqueId());
                        requestExpiry.remove(target.getUniqueId());
                        if (p.isOnline()) p.sendMessage("§cYour trade request to " + target.getName() + " expired.");
                        if (target.isOnline()) target.sendMessage("§cThe trade request expired.");
                    }
                }, 600L);
            }
        }
        return true;
    }

    private void acceptRequest(Player target) {
        UUID fromId = incoming.remove(target.getUniqueId());
        Long expiry = requestExpiry.remove(target.getUniqueId());
        if (fromId == null || expiry == null || expiry < System.currentTimeMillis()) {
            target.sendMessage("§cYou don't have a valid pending trade request.");
            return;
        }
        Player from = Bukkit.getPlayer(fromId);
        if (from == null || !from.isOnline() || sessions.containsKey(fromId) || sessions.containsKey(target.getUniqueId())) {
            target.sendMessage("§cThat trade request is no longer valid.");
            return;
        }
        Session s = new Session(from, target);
        sessions.put(from.getUniqueId(), s);
        sessions.put(target.getUniqueId(), s);
        refresh(s);
        from.openInventory(s.inventory);
        target.openInventory(s.inventory);
        from.sendMessage("§aTrade started with " + target.getName() + ".");
        target.sendMessage("§aTrade started with " + from.getName() + ".");
    }

    private void denyRequest(Player target) {
        UUID fromId = incoming.remove(target.getUniqueId());
        requestExpiry.remove(target.getUniqueId());
        if (fromId == null) {
            target.sendMessage("§cYou don't have a pending trade request.");
            return;
        }
        Player from = Bukkit.getPlayer(fromId);
        target.sendMessage("§cTrade request denied.");
        if (from != null) from.sendMessage("§c" + target.getName() + " denied your trade request.");
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Session s = sessions.get(p.getUniqueId());
        if (s == null || e.getView().getTopInventory() != s.inventory) return;

        int raw = e.getRawSlot();
        if (raw < 0) return;
        // Double-click collection can pull matching stacks across the shared view.
        // Block it anywhere in the view while a trade is active.
        if (e.getClick() == ClickType.DOUBLE_CLICK) {
            e.setCancelled(true);
            return;
        }
        if (raw >= s.inventory.getSize()) {
            // No shift-transfer from player inventory into the shared trade inventory.
            if (e.isShiftClick()) e.setCancelled(true);
            return;
        }
        if (raw == CANCEL) {
            e.setCancelled(true);
            cancelSession(s, "Trade cancelled.");
            return;
        }
        if (raw == LEFT_ACCEPT || raw == RIGHT_ACCEPT) {
            e.setCancelled(true);
            boolean isLeft = p.getUniqueId().equals(s.left.getUniqueId());
            if ((isLeft && raw != LEFT_ACCEPT) || (!isLeft && raw != RIGHT_ACCEPT)) return;
            if (isLeft) s.leftAccepted = !s.leftAccepted;
            else s.rightAccepted = !s.rightAccepted;
            refresh(s);
            if (s.leftAccepted && s.rightAccepted) completeTrade(s);
            return;
        }

        boolean isLeft = p.getUniqueId().equals(s.left.getUniqueId());
        boolean ownSlot = isLeft ? contains(LEFT_OFFER, raw) : contains(RIGHT_OFFER, raw);
        if (!ownSlot || e.isShiftClick()) {
            e.setCancelled(true);
            return;
        }
        // Only ordinary left/right clicks are allowed in an offer slot. This rejects
        // number keys, offhand swaps, creative actions, collect-to-cursor and other
        // inventory actions that can move items outside the intended offer slot.
        if (e.getClick() != ClickType.LEFT && e.getClick() != ClickType.RIGHT) {
            e.setCancelled(true);
            return;
        }
        // Normal clicks are allowed only in the player's own offer area.
        Bukkit.getScheduler().runTask(this, () -> {
            if (sessions.get(s.left.getUniqueId()) == s) {
                s.leftAccepted = false;
                s.rightAccepted = false;
                refresh(s);
            }
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Session s = sessions.get(p.getUniqueId());
        if (s == null || e.getView().getTopInventory() != s.inventory) return;
        boolean isLeft = p.getUniqueId().equals(s.left.getUniqueId());
        for (int raw : e.getRawSlots()) {
            if (raw < s.inventory.getSize()) {
                boolean own = isLeft ? contains(LEFT_OFFER, raw) : contains(RIGHT_OFFER, raw);
                if (!own) {
                    e.setCancelled(true);
                    return;
                }
            }
        }
        Bukkit.getScheduler().runTask(this, () -> {
            if (sessions.get(s.left.getUniqueId()) == s) {
                s.leftAccepted = false;
                s.rightAccepted = false;
                refresh(s);
            }
        });
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (!(e.getPlayer() instanceof Player p)) return;
        Session s = sessions.get(p.getUniqueId());
        if (s != null && e.getInventory() == s.inventory && !s.completing) {
            Bukkit.getScheduler().runTask(this, () -> {
                if (sessions.get(p.getUniqueId()) == s && !p.getOpenInventory().getTopInventory().equals(s.inventory))
                    cancelSession(s, "Trade cancelled because a player closed the trade.");
            });
        }
    }

    private void completeTrade(Session s) {
        if (s.completing) return;
        s.completing = true;
        List<ItemStack> leftItems = collect(s.inventory, LEFT_OFFER);
        List<ItemStack> rightItems = collect(s.inventory, RIGHT_OFFER);
        if (!canFit(s.left, rightItems) || !canFit(s.right, leftItems)) {
            s.completing = false;
            s.leftAccepted = false;
            s.rightAccepted = false;
            refresh(s);
            s.left.sendMessage("§cTrade cannot complete: one or both inventories need more space.");
            s.right.sendMessage("§cTrade cannot complete: one or both inventories need more space.");
            return;
        }
        clear(s.inventory, LEFT_OFFER);
        clear(s.inventory, RIGHT_OFFER);
        give(s.left, rightItems);
        give(s.right, leftItems);
        finish(s);
        s.left.sendMessage("§aTrade completed successfully!");
        s.right.sendMessage("§aTrade completed successfully!");
    }

    private boolean canFit(Player player, List<ItemStack> items) {
        Inventory simulation = Bukkit.createInventory(null, 36);
        simulation.setContents(player.getInventory().getStorageContents());
        Map<Integer, ItemStack> leftovers = simulation.addItem(cloneItems(items).toArray(new ItemStack[0]));
        return leftovers.isEmpty();
    }

    private void give(Player player, List<ItemStack> items) {
        Map<Integer, ItemStack> leftovers = player.getInventory().addItem(cloneItems(items).toArray(new ItemStack[0]));
        // This should not occur because capacity was checked immediately before the exchange.
        if (!leftovers.isEmpty()) {
    pendingReturns.computeIfAbsent(player.getUniqueId(), k -> new ArrayList<>()).addAll(leftovers.values());
    savePendingReturns();
    player.sendMessage("§eSome trade items are pending and will be returned when you rejoin.");
        }
    }

    private List<ItemStack> cloneItems(List<ItemStack> items) {
        List<ItemStack> copy = new ArrayList<>();
        for (ItemStack item : items) copy.add(item.clone());
        return copy;
    }

    private List<ItemStack> collect(Inventory inv, int[] slots) {
        List<ItemStack> items = new ArrayList<>();
        for (int slot : slots) {
            ItemStack item = inv.getItem(slot);
            if (item != null && item.getType() != Material.AIR) items.add(item.clone());
        }
        return items;
    }

    private void clear(Inventory inv, int[] slots) {
        for (int slot : slots) inv.setItem(slot, null);
    }

    private void cancelSession(Session s, String reason) {
        if (s == null || s.completing) return;
        List<ItemStack> left = collect(s.inventory, LEFT_OFFER);
        List<ItemStack> right = collect(s.inventory, RIGHT_OFFER);
        returnItems(s.left, left);
        returnItems(s.right, right);
        finish(s);
        if (s.left.isOnline()) s.left.sendMessage("§c" + reason);
        if (s.right.isOnline()) s.right.sendMessage("§c" + reason);
    }

    private void returnItems(Player player, List<ItemStack> items) {
        if (items.isEmpty()) return;
        if (disconnecting.contains(player.getUniqueId()) || !player.isOnline()) {
            pendingReturns.computeIfAbsent(player.getUniqueId(), k -> new ArrayList<>()).addAll(cloneItems(items));
            savePendingReturns();
            return;
        }
        List<ItemStack> leftoversAll = new ArrayList<>();
        for (ItemStack item : items) {
            Map<Integer, ItemStack> leftovers = player.getInventory().addItem(item.clone());
            leftoversAll.addAll(leftovers.values());
        }
        if (!leftoversAll.isEmpty()) {
            pendingReturns.computeIfAbsent(player.getUniqueId(), k -> new ArrayList<>()).addAll(leftoversAll);
            savePendingReturns();
            player.sendMessage("§eSome returned trade items are pending because your inventory is full. They will be retried when you rejoin.");
        }
    }

    private void loadPendingReturns() {
        if (returnData == null) return;
        for (String key : returnData.getKeys(false)) {
            try {
                UUID playerId = UUID.fromString(key);
                List<?> raw = returnData.getList(key);
                if (raw == null) continue;
                List<ItemStack> items = new ArrayList<>();
                for (Object value : raw) {
                    if (value instanceof ItemStack item && item.getType() != Material.AIR) items.add(item.clone());
                }
                if (!items.isEmpty()) pendingReturns.put(playerId, items);
            } catch (IllegalArgumentException ex) {
                getLogger().warning("Ignoring invalid pending-return UUID: " + key);
            }
        }
    }

    private void savePendingReturns() {
        if (returnData == null || returnDataFile == null) return;
        for (String key : new HashSet<>(returnData.getKeys(false))) returnData.set(key, null);
        for (Map.Entry<UUID, List<ItemStack>> entry : pendingReturns.entrySet()) {
            if (!entry.getValue().isEmpty()) returnData.set(entry.getKey().toString(), entry.getValue());
        }
        try {
            returnData.save(returnDataFile);
        } catch (java.io.IOException ex) {
            getLogger().severe("Could not save pending trade returns: " + ex.getMessage());
        }
    }

    private void finish(Session s) {
        sessions.remove(s.left.getUniqueId());
        sessions.remove(s.right.getUniqueId());
        s.completing = true;
        s.left.closeInventory();
        s.right.closeInventory();
    }

    private void refresh(Session s) {
        s.inventory.setItem(LEFT_ACCEPT, button(s.leftAccepted ? Material.LIME_CONCRETE : Material.RED_CONCRETE,
                s.left.getName() + (s.leftAccepted ? " accepted" : " - click to accept")));
        s.inventory.setItem(RIGHT_ACCEPT, button(s.rightAccepted ? Material.LIME_CONCRETE : Material.RED_CONCRETE,
                s.right.getName() + (s.rightAccepted ? " accepted" : " - click to accept")));
        s.inventory.setItem(CANCEL, button(Material.BARRIER, "Cancel trade"));
        s.inventory.setItem(13, button(Material.GRAY_STAINED_GLASS_PANE, " "));
        s.inventory.setItem(40, button(Material.GRAY_STAINED_GLASS_PANE, " "));
        s.inventory.setItem(49, button(Material.GRAY_STAINED_GLASS_PANE, " "));
    }

    private ItemStack button(Material material, String name) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("§f" + name);
            item.setItemMeta(meta);
        }
        return item;
    }

    private final class Session {
        final Player left, right;
        final Inventory inventory;
        boolean leftAccepted, rightAccepted, completing;
        Session(Player left, Player right) {
            this.left = left;
            this.right = right;
            this.inventory = Bukkit.createInventory(null, 54, "§8Trade: " + left.getName() + " ↔ " + right.getName());
        }
    }
}
