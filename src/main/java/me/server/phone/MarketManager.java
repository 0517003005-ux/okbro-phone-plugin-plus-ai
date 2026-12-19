package me.server.phone;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class MarketManager {
    public record Listing(String id, UUID sellerId, String sellerName, double price, ItemStack item) {}

    private final PhonePlugin plugin;
    private final File file;
    private final YamlConfiguration data;
    private Economy economy;

    public MarketManager(PhonePlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "market.yml");
        this.data = YamlConfiguration.loadConfiguration(file);
    }

    public void setEconomy(Economy economy) { this.economy = economy; }
    public boolean isAvailable() { return economy != null; }
    public String format(double amount) {
        return economy == null ? String.format(java.util.Locale.US, "%.2f", amount) : economy.format(amount);
    }

    private static final double MAX_AMOUNT = 1_000_000_000_000d;

    /** Rounds to the economy's decimal places (2 if the economy doesn't say). */
    public double normalize(double amount) {
        int digits = economy == null ? 2 : economy.fractionalDigits();
        if (digits < 0) digits = 2;
        double scale = Math.pow(10, digits);
        return Math.round(amount * scale) / scale;
    }

    public static boolean validAmount(double amount) {
        return Double.isFinite(amount) && amount > 0 && amount <= MAX_AMOUNT;
    }

    public boolean canAfford(Player p, double amount) {
        return isAvailable() && economy.getBalance(p) >= amount;
    }

    /** Moves money between two players. Returns null on success, otherwise a message for the sender. */
    public String transfer(Player from, UUID toId, double amount) {
        if (!isAvailable()) return "Transfers are unavailable (Vault + EssentialsX required).";
        if (from.getUniqueId().equals(toId)) return "You can't send money to yourself.";
        if (!validAmount(amount)) return "Invalid amount.";
        if (economy.getBalance(from) < amount) return "You don't have enough money.";

        OfflinePlayer to = Bukkit.getOfflinePlayer(toId);
        var withdrawal = economy.withdrawPlayer(from, amount);
        if (!withdrawal.transactionSuccess()) return "The payment could not be completed. You were not charged.";
        var deposit = economy.depositPlayer(to, amount);
        if (!deposit.transactionSuccess()) {
            var refund = economy.depositPlayer(from, amount);
            if (!refund.transactionSuccess()) {
                plugin.getLogger().severe("Transfer refund failed: " + from.getName() + " -> " + toId
                        + " amount " + amount + ". Admin review is required.");
            }
            return "The payment could not be completed. You were not charged.";
        }
        plugin.getLogger().info("Transfer: " + from.getName() + " -> "
                + (to.getName() == null ? toId.toString() : to.getName()) + " " + economy.format(amount));
        return null;
    }

    public List<Listing> listings() {
        List<Listing> out = new ArrayList<>();
        ConfigurationSection section = data.getConfigurationSection("listings");
        if (section == null) return out;
        for (String id : section.getKeys(false)) {
            String path = "listings." + id;
            String seller = data.getString(path + ".seller", "");
            String name = data.getString(path + ".name", "Unknown");
            double price = data.getDouble(path + ".price", 0);
            ItemStack item = data.getItemStack(path + ".item");
            try {
                if (seller.isBlank() || item == null || item.getType().isAir() || price <= 0) continue;
                out.add(new Listing(id, UUID.fromString(seller), name, price, item));
            } catch (IllegalArgumentException ignored) { }
        }
        out.sort(Comparator.comparing(Listing::id));
        return out;
    }

    public Listing get(String id) {
        for (Listing listing : listings()) if (listing.id().equals(id)) return listing;
        return null;
    }

    public boolean create(Player seller, double price) {
        if (!isAvailable() || !Double.isFinite(price) || price <= 0 || price > 1_000_000_000_000d) return false;
        ItemStack hand = seller.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) return false;

        ItemStack escrow = hand.clone();
        seller.getInventory().setItemInMainHand(new ItemStack(org.bukkit.Material.AIR));
        String id = UUID.randomUUID().toString();
        String path = "listings." + id;
        data.set(path + ".seller", seller.getUniqueId().toString());
        data.set(path + ".name", seller.getName());
        data.set(path + ".price", price);
        data.set(path + ".item", escrow);
        if (!save()) {
            seller.getInventory().addItem(escrow).values()
                    .forEach(item -> seller.getWorld().dropItemNaturally(seller.getLocation(), item));
            data.set(path, null);
            return false;
        }
        return true;
    }

    public boolean buy(Player buyer, String id) {
        if (!isAvailable()) return false;
        Listing listing = get(id);
        if (listing == null || listing.sellerId().equals(buyer.getUniqueId())) return false;
        if (economy.getBalance(buyer) < listing.price()) return false;

        ItemStack item = listing.item().clone();
        if (!canFit(buyer, item)) return false;

        var withdrawal = economy.withdrawPlayer(buyer, listing.price());
        if (!withdrawal.transactionSuccess()) return false;

        OfflinePlayer seller = Bukkit.getOfflinePlayer(listing.sellerId());
        var deposit = economy.depositPlayer(seller, listing.price());
        if (!deposit.transactionSuccess()) {
            economy.depositPlayer(buyer, listing.price());
            return false;
        }

        data.set("listings." + id, null);
        if (!save()) {
            // Restore the listing and reverse the economy transfer if persistence fails.
            String path = "listings." + id;
            data.set(path + ".seller", listing.sellerId().toString());
            data.set(path + ".name", listing.sellerName());
            data.set(path + ".price", listing.price());
            data.set(path + ".item", listing.item());
            save();
            var sellerRefund = economy.withdrawPlayer(seller, listing.price());
            var buyerRefund = economy.depositPlayer(buyer, listing.price());
            if (!sellerRefund.transactionSuccess() || !buyerRefund.transactionSuccess()) {
                plugin.getLogger().severe("Market transaction rollback failed for listing " + id
                        + ". Admin review is required.");
            }
            return false;
        }
        buyer.getInventory().addItem(item);
        buyer.sendMessage("§aPurchased " + item.getAmount() + "x " + item.getType().name()
                + " for " + economy.format(listing.price()) + ".");
        Player onlineSeller = Bukkit.getPlayer(listing.sellerId());
        if (onlineSeller != null) onlineSeller.sendMessage("§aYour market listing sold for "
                + economy.format(listing.price()) + ".");
        return true;
    }

    public boolean cancel(Player seller, String id) {
        Listing listing = get(id);
        if (listing == null || !listing.sellerId().equals(seller.getUniqueId())) return false;
        data.set("listings." + id, null);
        if (!save()) {
            String path = "listings." + id;
            data.set(path + ".seller", listing.sellerId().toString());
            data.set(path + ".name", listing.sellerName());
            data.set(path + ".price", listing.price());
            data.set(path + ".item", listing.item());
            save();
            plugin.getLogger().severe("Could not save market.yml while cancelling listing " + id);
            return false;
        }
        seller.getInventory().addItem(listing.item().clone()).values()
                .forEach(item -> seller.getWorld().dropItemNaturally(seller.getLocation(), item));
        return true;
    }

    private boolean canFit(Player player, ItemStack item) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        int remaining = item.getAmount();
        for (ItemStack slot : contents) {
            if (slot == null || slot.getType().isAir()) {
                remaining -= item.getMaxStackSize();
            } else if (slot.isSimilar(item)) {
                remaining -= Math.max(0, slot.getMaxStackSize() - slot.getAmount());
            }
            if (remaining <= 0) return true;
        }
        return false;
    }

    private boolean save() {
        try {
            data.save(file);
            return true;
        } catch (IOException ex) {
            plugin.getLogger().severe("Could not save market.yml: " + ex.getMessage());
            return false;
        }
    }
}
