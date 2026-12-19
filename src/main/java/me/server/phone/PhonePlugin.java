package me.server.phone;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import net.milkbowl.vault.economy.Economy;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class PhonePlugin extends JavaPlugin implements CommandExecutor, TabCompleter {

    public static final String UI_TAG = "phone_ui_part";
    /** Time zone used for every time the phone shows. Default is WIB (Asia/Jakarta); see "timezone" in config.yml. */
    private static ZoneId zone = ZoneId.of("Asia/Jakarta");
    private static DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d/M HH:mm").withZone(zone);

    public static ZoneId zone() { return zone; }

    public record Entry(String who, long time, String text, boolean read) {}

    /** A money transfer being typed in chat. amount <= 0 means "waiting for the amount", otherwise "waiting for confirm". */
    private record TransferState(UUID to, String toName, double amount) {}

    private NamespacedKey phoneKey;
    private NamespacedKey modelKey;
    private NamespacedKey editionKey;
    private File dataFile;
    private YamlConfiguration data;
    private PhotoCamera camera;
    private MarketManager market;
    private final Map<UUID, Boolean> marketSelling = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, TransferState> transfers = new java.util.concurrent.ConcurrentHashMap<>();
    /** Players who are chatting with the assistant, and when they last said something. */
    private final Map<UUID, Long> aiAsking = new java.util.concurrent.ConcurrentHashMap<>();
    private AiAssistant ai;

    public AiAssistant ai() {
        if (ai == null) ai = new AiAssistant(this);
        return ai;
    }
    private int beat = 0;

    private final Map<UUID, PhoneSession> sessions = new HashMap<>();
    private final Map<UUID, UUID> ringing = new HashMap<>();   // callee -> caller
    private final Map<UUID, UUID> outgoing = new HashMap<>();  // caller -> callee
    private final Map<UUID, UUID> connected = new HashMap<>(); // both directions
    private final Map<UUID, Long> ringStart = new HashMap<>();
    private final Map<UUID, UUID> composing = new HashMap<>(); // sender -> recipient
    private final Map<UUID, Long> closedAt = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        String zoneName = getConfig().getString("timezone", "Asia/Jakarta");
        try {
            zone = ZoneId.of(zoneName);
        } catch (Exception ex) {
            getLogger().warning("Unknown timezone '" + zoneName + "' in config.yml, using Asia/Jakarta (WIB).");
            zone = ZoneId.of("Asia/Jakarta");
        }
        TIME = DateTimeFormatter.ofPattern("d/M HH:mm").withZone(zone);
        phoneKey = new NamespacedKey(this, "is_phone");
        modelKey = new NamespacedKey(this, "phone_model");
        editionKey = new NamespacedKey(this, "phone_edition");
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        camera = new PhotoCamera(this);
        market = new MarketManager(this);
        var economyRegistration = getServer().getServicesManager().getRegistration(Economy.class);
        if (economyRegistration != null) market.setEconomy(economyRegistration.getProvider());
        else getLogger().warning("Vault economy provider not found. Phone marketplace is disabled.");

        getServer().getPluginManager().registerEvents(new PhoneListener(this), this);
        PluginCommand cmd = getCommand("phone");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        if (getConfig().getBoolean("craftable", true)) {
            ShapedRecipe r = new ShapedRecipe(new NamespacedKey(this, "phone_recipe"), createPhone());
            r.shape("IGI", "IRI", "III");
            r.setIngredient('I', Material.IRON_INGOT);
            r.setIngredient('G', Material.GLASS_PANE);
            r.setIngredient('R', Material.REDSTONE);
            Bukkit.addRecipe(r);
        }

        // remove any leftover UI parts from a crash
        for (World w : getServer().getWorlds()) {
            for (Entity e : w.getEntities()) {
                if (e.getScoreboardTags().contains(UI_TAG)) e.remove();
            }
        }

        getServer().getScheduler().runTaskTimer(this, this::tick, 10L, 10L);
    }

    @Override
    public void onDisable() {
        for (PhoneSession s : new ArrayList<>(sessions.values())) s.close();
        sessions.clear();
        saveData();
    }

    public PhotoCamera camera() { return camera; }
    public MarketManager market() { return market; }

    // ---------------------------------------------------------------- item

    public ItemStack createPhone() { return createPhone(PhoneModel.DEFAULT); }

    public ItemStack createPhone(PhoneModel model) { return createPhone(model, PhoneEdition.AUTO); }

    public ItemStack createPhone(PhoneModel model, PhoneEdition edition) {
        Material m = Material.matchMaterial(getConfig().getString("item-material", "ECHO_SHARD"));
        if (m == null) m = Material.ECHO_SHARD;
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(Component.text(model.displayName(), model.color()).decoration(TextDecoration.ITALIC, false));
        meta.getPersistentDataContainer().set(modelKey, PersistentDataType.STRING, model.id());
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("Right-click to use", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        if (edition != PhoneEdition.AUTO) {
            lore.add(Component.text(edition == PhoneEdition.BEDROCK ? "Bedrock edition" : "Java edition",
                    NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false));
        }
        meta.lore(lore);
        meta.getPersistentDataContainer().set(editionKey, PersistentDataType.STRING, edition.id());
        meta.getPersistentDataContainer().set(phoneKey, PersistentDataType.BYTE, (byte) 1);
        it.setItemMeta(meta);
        return it;
    }

    public boolean isPhone(ItemStack it) {
        return it != null && it.hasItemMeta()
                && it.getItemMeta().getPersistentDataContainer().has(phoneKey, PersistentDataType.BYTE);
    }

    /** The model of a phone item. Phones made before models existed count as the default model. */
    public PhoneModel modelOf(ItemStack it) {
        if (!isPhone(it)) return PhoneModel.DEFAULT;
        String id = it.getItemMeta().getPersistentDataContainer().get(modelKey, PersistentDataType.STRING);
        PhoneModel m = PhoneModel.fromId(id);
        return m == null ? PhoneModel.DEFAULT : m;
    }

    /** Which layout a phone item opens. Phones made before editions existed are AUTO. */
    public PhoneEdition editionOf(ItemStack it) {
        if (!isPhone(it)) return PhoneEdition.AUTO;
        String id = it.getItemMeta().getPersistentDataContainer().get(editionKey, PersistentDataType.STRING);
        PhoneEdition e = PhoneEdition.fromId(id);
        return e == null ? PhoneEdition.AUTO : e;
    }

    /** The phone in the main hand, otherwise the first one in the inventory, otherwise null. */
    public ItemStack findPhone(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (isPhone(hand)) return hand;
        for (ItemStack it : p.getInventory().getContents()) if (isPhone(it)) return it;
        return null;
    }

    /** Colours of the bar textures in the Bedrock resource pack (same names as the concrete colours). */
    public static final String[] BAR_COLORS = {"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink",
            "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"};

    public static String barColor(Material m) {
        String n = m.name();
        if (n.endsWith("_CONCRETE")) return n.substring(0, n.length() - "_CONCRETE".length()).toLowerCase();
        if (n.equals("EMERALD_BLOCK")) return "green";
        return "gray";
    }

    /** The custom bar item from the resource pack (paper with the item model phone:bar_<color>). */
    public ItemStack packBar(String color) {
        ItemStack it = new ItemStack(Material.PAPER);
        ItemMeta meta = it.getItemMeta();
        NamespacedKey model = NamespacedKey.fromString("phone:bar_" + color);
        if (model != null) meta.setItemModel(model);
        meta.displayName(Component.text("Phone bar: " + color.replace('_', ' '), NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC, false));
        it.setItemMeta(meta);
        return it;
    }

    /** What a Bedrock phone bar wears on its head: a plain block, or the resource-pack texture when bedrock-pack is on. */
    public ItemStack barItem(Material m) {
        if (!getConfig().getBoolean("bedrock-pack", false)) return new ItemStack(m);
        return packBar(barColor(m));
    }

    /** Bedrock players (joined through Geyser/Floodgate) only see text, so they get a text-only phone. */
    public boolean isBedrock(Player p) {
        if (!getConfig().getBoolean("bedrock-mode", true)) return false;
        if (p.getUniqueId().getMostSignificantBits() == 0L) return true;   // Floodgate UUIDs
        String prefix = getConfig().getString("bedrock-prefix", ".");
        return prefix != null && !prefix.isEmpty() && p.getName().startsWith(prefix);
    }

    public boolean hasPhone(Player p) {
        for (ItemStack it : p.getInventory().getContents()) if (isPhone(it)) return true;
        return false;
    }

    // ------------------------------------------------------------ sessions

    public void openPhone(Player p) { openPhone(p, findPhone(p)); }

    public void openPhone(Player p, ItemStack phone) {
        UUID id = p.getUniqueId();
        if (sessions.containsKey(id)) return;
        if (System.currentTimeMillis() - closedAt.getOrDefault(id, 0L) < 400) return;
        // Bedrock players get full-screen forms instead of the floating phone
        PhoneEdition edition = editionOf(phone);
        boolean bedrockLayout = edition == PhoneEdition.BEDROCK || (edition == PhoneEdition.AUTO && isBedrock(p));
        if (bedrockLayout && formsFor(p)) { forms().home(p, modelOf(phone)); return; }
        PhoneSession s = new PhoneSession(this, p, modelOf(phone), editionOf(phone));
        sessions.put(id, s);
        s.open();
    }

    public void closePhone(Player p) {
        PhoneSession s = sessions.remove(p.getUniqueId());
        if (s != null) {
            s.closeAnimated();
            closedAt.put(p.getUniqueId(), System.currentTimeMillis());
        }
    }

    public void click(Player p, UUID entityId) {
        PhoneSession s = sessions.get(p.getUniqueId());
        if (s != null) s.click(entityId);
    }

    public boolean hasSession(Player p) { return sessions.containsKey(p.getUniqueId()); }

    private void refresh(UUID id) {
        PhoneSession s = sessions.get(id);
        if (s != null) s.render();
    }

    private void refreshAll() {
        for (PhoneSession s : new ArrayList<>(sessions.values())) s.render();
    }

    private void tick() {
        for (PhoneSession s : new ArrayList<>(sessions.values())) {
            // Poll the actual player state as a reliable fallback to the toggle event.
            // This prevents the phone's display entities (including the home subtitle)
            // from remaining visible if another plugin interferes with sneak events.
            if (!s.stillValid() || s.player().isSneaking()) {
                closePhone(s.player());
            }
        }
        if (++beat % 2 == 0) {
            ring();
            for (PhoneSession s : new ArrayList<>(sessions.values())) s.reshow();
        }
    }

    // --------------------------------------------------------------- calls

    public PhoneSession.Page callPage(UUID id) {
        if (ringing.containsKey(id)) return PhoneSession.Page.INCOMING;
        if (connected.containsKey(id)) return PhoneSession.Page.IN_CALL;
        if (outgoing.containsKey(id)) return PhoneSession.Page.RINGING;
        return null;
    }

    public UUID callPartner(UUID id) {
        if (ringing.containsKey(id)) return ringing.get(id);
        if (connected.containsKey(id)) return connected.get(id);
        return outgoing.get(id);
    }

    public UUID partnerOf(UUID id) { return connected.get(id); }

    private boolean busy(UUID id) {
        return ringing.containsKey(id) || outgoing.containsKey(id) || connected.containsKey(id);
    }

    public void startCall(Player caller, Player callee) {
        UUID a = caller.getUniqueId(), b = callee.getUniqueId();
        if (a.equals(b)) { info(caller, "You can't call yourself."); return; }
        if (busy(a)) { info(caller, "You're already in a call."); return; }
        if (busy(b)) { info(caller, callee.getName() + " is busy."); return; }
        if (!hasPhone(callee)) { info(caller, callee.getName() + " has no phone signal."); return; }

        ringing.put(b, a);
        outgoing.put(a, b);
        ringStart.put(b, System.currentTimeMillis());

        callee.sendMessage(Component.text("Incoming call from " + caller.getName() + "  ", NamedTextColor.GREEN)
                .append(Component.text("[Answer]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand("/phone answer")))
                .append(Component.text(" "))
                .append(Component.text("[Decline]", NamedTextColor.RED, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand("/phone decline"))));
        callee.playSound(callee.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1f, 1.5f);
        if (formsFor(callee)) forms().incoming(callee, caller.getName());
        refresh(a);
        refresh(b);
    }

    public void answer(Player callee) {
        UUID b = callee.getUniqueId();
        UUID a = ringing.remove(b);
        if (a == null) { info(callee, "No incoming call."); return; }
        ringStart.remove(b);
        outgoing.remove(a);
        connected.put(a, b);
        connected.put(b, a);
        Player caller = Bukkit.getPlayer(a);
        if (caller != null) info(caller, callee.getName() + " answered. Type in chat to talk.");
        info(callee, "Connected. Type in chat to talk. Hang up with /phone hangup or the phone.");
        refresh(a);
        refresh(b);
    }

    /** Ends whatever call state the player is in (decline, cancel or hang up). */
    public void hangup(Player p) {
        UUID id = p.getUniqueId();
        if (ringing.containsKey(id)) {
            UUID caller = ringing.remove(id);
            ringStart.remove(id);
            outgoing.remove(caller);
            notifyId(caller, p.getName() + " declined the call.");
            refresh(caller);
            refresh(id);
            return;
        }
        if (outgoing.containsKey(id)) {
            UUID callee = outgoing.remove(id);
            ringing.remove(callee);
            ringStart.remove(callee);
            notifyId(callee, "Missed call from " + p.getName() + ".");
            refresh(callee);
            refresh(id);
            return;
        }
        UUID other = connected.remove(id);
        if (other != null) {
            connected.remove(other);
            notifyId(other, p.getName() + " hung up.");
            refresh(other);
            refresh(id);
            return;
        }
        info(p, "You're not in a call.");
    }

    private void ring() {
        long now = System.currentTimeMillis();
        for (UUID callee : new ArrayList<>(ringing.keySet())) {
            UUID caller = ringing.get(callee);
            Player ce = Bukkit.getPlayer(callee);
            Player cr = Bukkit.getPlayer(caller);
            if (ce == null || cr == null || now - ringStart.getOrDefault(callee, now) > 30_000) {
                ringing.remove(callee);
                ringStart.remove(callee);
                outgoing.remove(caller);
                if (cr != null) info(cr, "No answer.");
                if (ce != null) info(ce, "Missed call.");
                refresh(callee);
                refresh(caller);
                continue;
            }
            ce.playSound(ce.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1f, 1.5f);
            ce.sendActionBar(Component.text("Incoming call from " + cr.getName()
                    + " - right-click your phone", NamedTextColor.GREEN));
        }
    }

    public void leave(Player p) {
        closePhone(p);
        UUID id = p.getUniqueId();
        composing.remove(id);
        marketSelling.remove(id);
        transfers.remove(id);
        aiAsking.remove(id);
        if (ai != null) ai.forget(id);
        if (callPage(id) != null) hangup(p);
        camera.forget(id);
        if (bedrockPhone != null) bedrockPhone.forget(id);
    }

    // ------------------------------------------------------- bedrock forms

    private BedrockPhone bedrockPhone;

    /** Can this player get the form phone right now? (forms turned on, Floodgate installed, and they joined through it) */
    private boolean formsFor(Player p) {
        if (!"forms".equalsIgnoreCase(getConfig().getString("bedrock-ui", "forms"))) return false;
        if (!Bukkit.getPluginManager().isPluginEnabled("floodgate")) return false;
        return BedrockPhone.canUse(p);
    }

    private BedrockPhone forms() {
        if (bedrockPhone == null) bedrockPhone = new BedrockPhone(this);
        return bedrockPhone;
    }

    public void photo(Player p) {
        if (!hasPhone(p)) info(p, "You need a phone item first.");
        else camera.takePhoto(p);
    }

    /** Reads an amount typed in a form. Returns -1 (after telling the player why) if it can't be used. */
    public double parseTransferAmount(Player p, String text) {
        double amount;
        try { amount = Double.parseDouble(text.trim().replace(",", "")); }
        catch (NumberFormatException ex) { info(p, "Invalid amount."); return -1; }
        if (!MarketManager.validAmount(amount)) { info(p, "Amount must be greater than zero."); return -1; }
        amount = market.normalize(amount);
        if (!MarketManager.validAmount(amount)) { info(p, "Amount is too small."); return -1; }
        if (!market.canAfford(p, amount)) { info(p, "You don't have enough money."); return -1; }
        return amount;
    }

    /** Sends the money and tells both players. */
    public void finishTransfer(Player p, UUID toId, String toName, double amount) {
        String error = market.transfer(p, toId, amount);
        if (error != null) { info(p, error); return; }
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        p.sendMessage(Component.text("You sent " + market.format(amount) + " to " + toName + ".", NamedTextColor.GREEN));
        Player to = Bukkit.getPlayer(toId);
        if (to != null) {
            to.playSound(to.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.4f);
            to.sendMessage(Component.text("You received " + market.format(amount) + " from " + p.getName() + ".",
                    NamedTextColor.GREEN));
        }
    }

    // ----------------------------------------------------------- marketplace

    public void beginMarketSell(Player p) {
        if (!market.isAvailable()) { info(p, "Marketplace economy is unavailable (Vault + EssentialsX required)."); return; }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) { info(p, "Hold the item you want to sell in your main hand."); return; }
        closePhone(p);
        transfers.remove(p.getUniqueId());
        aiAsking.remove(p.getUniqueId());
        marketSelling.put(p.getUniqueId(), true);
        p.sendMessage(Component.text("Enter a price for the entire held stack in chat, or type cancel.",
                NamedTextColor.AQUA));
    }

    public boolean isMarketSelling(UUID id) { return marketSelling.containsKey(id); }

    public void handleMarketPrice(Player p, String text) {
        marketSelling.remove(p.getUniqueId());
        if (text.equalsIgnoreCase("cancel")) { info(p, "Listing cancelled."); return; }
        double price;
        try { price = Double.parseDouble(text.replace(",", "")); }
        catch (NumberFormatException ex) { info(p, "Invalid price. Open Market and try again."); return; }
        if (!Double.isFinite(price) || price <= 0) { info(p, "Price must be greater than zero."); return; }
        if (market.create(p, price)) info(p, "Your item is now listed on the Marketplace for " + market.format(price) + ".");
        else info(p, "Could not create listing. Your item should remain in your inventory.");
        refreshAll();
    }

    public void buyMarketListing(Player p, String listingId) {
        MarketManager.Listing listing = market.get(listingId);
        if (listing == null) { info(p, "That listing is no longer available."); refresh(p.getUniqueId()); return; }
        if (listing.sellerId().equals(p.getUniqueId())) { info(p, "You cannot buy your own listing."); return; }
        if (market.buy(p, listingId)) {
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        } else info(p, "Purchase failed. Check your balance, inventory space, and listing availability.");
        refreshAll();
    }

    public void cancelMarketListing(Player p, String listingId) {
        if (market.cancel(p, listingId)) info(p, "Listing cancelled and item returned.");
        else info(p, "Could not cancel that listing.");
        refreshAll();
    }


    // ------------------------------------------------------------ assistant

    /** Java phone: closes the phone and waits for the question in chat. */
    public void beginAsk(Player p) {
        if (!ai().enabled()) { info(p, "The assistant isn't set up on this server."); return; }
        closePhone(p);
        UUID id = p.getUniqueId();
        composing.remove(id);
        marketSelling.remove(id);
        transfers.remove(id);
        aiAsking.put(id, System.currentTimeMillis());
        p.sendMessage(Component.text("You're now chatting with " + ai().name()
                + ". Type your questions in chat, and type exit when you're done.", NamedTextColor.AQUA));
        p.sendMessage(Component.text("Your questions are sent to an outside AI service. Answers can be wrong.",
                NamedTextColor.DARK_GRAY));
    }

    /** True while the player is chatting with the assistant. The session ends by itself after a quiet spell. */
    public boolean isAiAsking(UUID id) {
        Long last = aiAsking.get(id);
        if (last == null) return false;
        long timeout = getConfig().getLong("ai-session-timeout-seconds", 120) * 1000L;
        if (System.currentTimeMillis() - last > timeout) { aiAsking.remove(id); return false; }
        return true;
    }

    private void handleAiChat(Player p, String text) {
        UUID id = p.getUniqueId();
        String word = text.trim().toLowerCase();
        if (word.equals("exit") || word.equals("cancel") || word.equals("stop") || word.equals("done") || word.equals("quit")) {
            aiAsking.remove(id);
            info(p, "Chat is back to normal.");
            return;
        }
        aiAsking.put(id, System.currentTimeMillis());   // keep the session going
        p.sendMessage(Component.text("Thinking...", NamedTextColor.GRAY));
        ai().ask(p, text, answer -> {
            if (!p.isOnline()) return;
            p.sendMessage(Component.text(ai().name() + ": ", NamedTextColor.AQUA)
                    .append(Component.text(answer, NamedTextColor.WHITE)));
        });
    }

    // ------------------------------------------------------------ transfers

    public void beginTransfer(Player p, UUID to, String toName) {
        if (!market.isAvailable()) { info(p, "Transfers are unavailable (Vault + EssentialsX required)."); return; }
        closePhone(p);
        UUID id = p.getUniqueId();
        composing.remove(id);
        marketSelling.remove(id);
        aiAsking.remove(id);
        transfers.put(id, new TransferState(to, toName, -1));
        p.sendMessage(Component.text("Enter the amount to send to " + toName + " in chat, or type cancel.",
                NamedTextColor.AQUA));
    }

    public boolean isTransferring(UUID id) { return transfers.containsKey(id); }

    private void handleTransferChat(Player p, String text) {
        UUID id = p.getUniqueId();
        TransferState st = transfers.remove(id);
        if (st == null) return;
        String t = text.trim();
        if (t.equalsIgnoreCase("cancel")) { info(p, "Transfer cancelled."); return; }

        if (st.amount() <= 0) {
            // step 1: the amount
            double amount;
            try { amount = Double.parseDouble(t.replace(",", "")); }
            catch (NumberFormatException ex) { info(p, "Invalid amount. Open Transfer and try again."); return; }
            if (!MarketManager.validAmount(amount)) { info(p, "Amount must be greater than zero."); return; }
            amount = market.normalize(amount);
            if (!MarketManager.validAmount(amount)) { info(p, "Amount is too small."); return; }
            if (!market.canAfford(p, amount)) { info(p, "You don't have enough money."); return; }
            transfers.put(id, new TransferState(st.to(), st.toName(), amount));
            p.sendMessage(Component.text("Send " + market.format(amount) + " to " + st.toName()
                    + "? Type confirm to send, or cancel.", NamedTextColor.GOLD));
            return;
        }

        // step 2: confirmation
        if (!t.equalsIgnoreCase("confirm")) { info(p, "Transfer cancelled."); return; }
        String error = market.transfer(p, st.to(), st.amount());
        if (error != null) { info(p, error); return; }
        p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        p.sendMessage(Component.text("You sent " + market.format(st.amount()) + " to " + st.toName() + ".",
                NamedTextColor.GREEN));
        Player to = Bukkit.getPlayer(st.to());
        if (to != null) {
            to.playSound(to.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.4f);
            to.sendMessage(Component.text("You received " + market.format(st.amount()) + " from "
                    + p.getName() + ".", NamedTextColor.GREEN));
        }
    }

    // ---------------------------------------------------------- messaging

    public void beginCompose(Player p, UUID to, String toName) {
        closePhone(p);
        transfers.remove(p.getUniqueId());
        aiAsking.remove(p.getUniqueId());
        composing.put(p.getUniqueId(), to);
        p.sendMessage(Component.text("Type your message to " + toName
                + " in chat (or type cancel).", NamedTextColor.AQUA));
    }

    public boolean isComposing(UUID id) { return composing.containsKey(id); }

    public void handleChat(Player p, String text) {
        UUID id = p.getUniqueId();
        if (marketSelling.containsKey(id)) { handleMarketPrice(p, text); return; }
        if (transfers.containsKey(id)) { handleTransferChat(p, text); return; }
        if (aiAsking.containsKey(id)) { handleAiChat(p, text); return; }
        UUID to = composing.remove(id);
        if (to != null) {
            if (text.equalsIgnoreCase("cancel")) { info(p, "Message cancelled."); return; }
            deliverMessage(p, to, text);
            return;
        }
        UUID other = connected.get(id);
        if (other != null) {
            Component line = Component.text("[Call] ", NamedTextColor.GREEN)
                    .append(Component.text(p.getName() + ": ", NamedTextColor.GRAY))
                    .append(Component.text(text, NamedTextColor.WHITE));
            p.sendMessage(line);
            Player o = Bukkit.getPlayer(other);
            if (o != null) o.sendMessage(line);
        }
    }

    public void deliverMessage(Player from, UUID toId, String text) {
        if (text.length() > 200) text = text.substring(0, 200);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.getName());
        m.put("time", System.currentTimeMillis());
        m.put("text", text);
        m.put("read", false);
        append("inbox." + toId, m, 30);

        OfflinePlayer op = Bukkit.getOfflinePlayer(toId);
        info(from, "Message sent to " + (op.getName() == null ? "player" : op.getName()) + ".");
        Player to = Bukkit.getPlayer(toId);
        if (to != null) {
            to.playSound(to.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.6f);
            to.sendMessage(Component.text("New message from " + from.getName() + " - open your phone to read it.",
                    NamedTextColor.AQUA));
            refresh(toId);
        }
    }

    public List<Entry> inbox(UUID id) { return readList("inbox." + id); }

    public int unread(UUID id) {
        int n = 0;
        for (Entry e : inbox(id)) if (!e.read()) n++;
        return n;
    }

    public void markRead(UUID id) {
        String path = "inbox." + id;
        List<Object> out = new ArrayList<>();
        boolean changed = false;
        for (Object o : data.getList(path, List.of())) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> c = new LinkedHashMap<>();
                m.forEach((k, v) -> c.put(String.valueOf(k), v));
                if (!Boolean.TRUE.equals(c.get("read"))) changed = true;
                c.put("read", true);
                out.add(c);
            } else out.add(o);
        }
        if (changed) { data.set(path, out); saveData(); }
    }

    // ------------------------------------------------------- announcements

    public List<Entry> announcements() { return readList("announcements"); }

    public void announce(String author, String text) {
        if (text.length() > 240) text = text.substring(0, 240);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", author);
        m.put("time", System.currentTimeMillis());
        m.put("text", text);
        append("announcements", m, 20);
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 1f, 1f);
            p.showTitle(Title.title(Component.text("Announcement", NamedTextColor.GOLD),
                    Component.text(text, NamedTextColor.WHITE)));
            p.sendMessage(Component.text("[Announcement] ", NamedTextColor.GOLD)
                    .append(Component.text(text, NamedTextColor.WHITE)));
        }
        refreshAll();
    }

    // ------------------------------------------------------------- storage

    private List<Entry> readList(String path) {
        List<Entry> out = new ArrayList<>();
        for (Object o : data.getList(path, List.of())) {
            if (o instanceof Map<?, ?> m) {
                long t = m.get("time") instanceof Number n ? n.longValue() : 0L;
                out.add(new Entry(String.valueOf(m.get("from")), t, String.valueOf(m.get("text")),
                        Boolean.TRUE.equals(m.get("read"))));
            }
        }
        return out;
    }

    private void append(String path, Map<String, Object> m, int max) {
        List<Object> l = new ArrayList<>(data.getList(path, List.of()));
        l.add(m);
        while (l.size() > max) l.remove(0);
        data.set(path, l);
        saveData();
    }

    private void saveData() {
        try {
            data.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Could not save data.yml: " + e.getMessage());
        }
    }

    public static String fmtTime(long t) { return TIME.format(Instant.ofEpochMilli(t)); }

    public static String nameOf(UUID id) {
        String n = Bukkit.getOfflinePlayer(id).getName();
        return n == null ? "Unknown" : n;
    }

    public void info(Player p, String s) { p.sendMessage(Component.text(s, NamedTextColor.GRAY)); }

    private void notifyId(UUID id, String s) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) info(p, s);
    }

    // ------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "open" : args[0].toLowerCase();
        switch (sub) {
            case "bedrocktest" -> {
                // /phone bedrocktest [player]  - spawns 4 sample stands (A-D) in front of that player for 20 seconds
                if (!sender.hasPermission("phone.give")) { sender.sendMessage("No permission."); return true; }
                Player who = args.length > 1 ? Bukkit.getPlayer(args[1])
                        : (sender instanceof Player self ? self : null);
                if (who == null) { sender.sendMessage("Usage: /phone bedrocktest [player]"); return true; }
                org.bukkit.util.Vector dir = who.getEyeLocation().getDirection();
                dir.setY(0);
                if (dir.lengthSquared() < 1e-6) dir = new org.bukkit.util.Vector(0, 0, 1);
                dir.normalize();
                org.bukkit.util.Vector side = new org.bukkit.util.Vector(-dir.getZ(), 0, dir.getX());
                float yaw = (float) Math.toDegrees(Math.atan2(dir.getX(), -dir.getZ()));
                // A = normal stand, B = small + invisible + marker (what the phone uses), C = small + invisible, D = normal + invisible
                final boolean[] small = {false, true, true, false};
                final boolean[] invisible = {false, true, true, true};
                final boolean[] marker = {false, true, false, false};
                final String[] names = {"A", "B", "C", "D"};
                final List<org.bukkit.entity.Entity> stands = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    Location l = who.getLocation().add(dir.clone().multiply(3)).add(side.clone().multiply((i - 1.5) * 1.3));
                    l.setYaw(yaw);
                    final int k = i;
                    org.bukkit.entity.ArmorStand st = l.getWorld().spawn(l, org.bukkit.entity.ArmorStand.class, e -> {
                        e.setVisibleByDefault(false);
                        e.setPersistent(false);
                        e.setGravity(false);
                        e.setBasePlate(false);
                        e.setArms(false);
                        e.setInvulnerable(true);
                        e.setSmall(small[k]);
                        e.setInvisible(invisible[k]);
                        e.setMarker(marker[k]);
                        e.addScoreboardTag(UI_TAG);
                        e.customName(Component.text(names[k], NamedTextColor.YELLOW));
                        e.setCustomNameVisible(true);
                        e.getEquipment().setHelmet(new ItemStack(Material.LIME_CONCRETE));
                    });
                    who.showEntity(this, st);
                    stands.add(st);
                }
                Bukkit.getScheduler().runTaskLater(this, () -> stands.forEach(org.bukkit.entity.Entity::remove), 400L);
                who.sendMessage(Component.text("Four test stands (A-D) are in front of you for 20 seconds.", NamedTextColor.AQUA));
                sender.sendMessage("Spawned test stands for " + who.getName() + ".");
            }
            case "packitems" -> {
                if (!sender.hasPermission("phone.give")) { sender.sendMessage("No permission."); return true; }
                if (!(sender instanceof Player self)) { sender.sendMessage("Run this in game."); return true; }
                for (String color : BAR_COLORS)
                    self.getInventory().addItem(packBar(color)).values()
                            .forEach(it -> self.getWorld().dropItemNaturally(self.getLocation(), it));
                sender.sendMessage("Gave " + BAR_COLORS.length + " phone bar items. Map them with Rainbow (see README).");
            }
            case "give" -> {
                if (!sender.hasPermission("phone.give")) { sender.sendMessage("No permission."); return true; }
                // /phone give [player] [model] [edition]   (leave the player out to give it to yourself)
                String usage = "Usage: /phone give [player] [model] [edition]  (models: " + PhoneModel.idList()
                        + "; editions: " + PhoneEdition.idList() + ")";
                List<String> words = new ArrayList<>(List.of(args).subList(1, args.length));
                Player target = null;
                if (!words.isEmpty()) {
                    Player named = Bukkit.getPlayer(words.get(0));
                    if (named != null) { target = named; words.remove(0); }
                }
                boolean selfTarget = false;
                if (target == null) {
                    if (sender instanceof Player self) { target = self; selfTarget = true; }
                    else { sender.sendMessage(usage); return true; }
                }
                PhoneModel model = null;
                PhoneEdition edition = null;
                for (int i = 0; i < words.size(); i++) {
                    String w = words.get(i);
                    PhoneModel pm = PhoneModel.fromId(w);
                    PhoneEdition pe = PhoneEdition.fromId(w);
                    if (pm != null && model == null) model = pm;
                    else if (pe != null && edition == null) edition = pe;
                    else {
                        sender.sendMessage(i == 0 && selfTarget && pm == null && pe == null
                                ? "Player not found: " + w : usage);
                        return true;
                    }
                }
                final PhoneModel giveModel = model == null ? PhoneModel.DEFAULT : model;
                final PhoneEdition giveEdition = edition == null ? PhoneEdition.AUTO : edition;
                final Player to = target;
                to.getInventory().addItem(createPhone(giveModel, giveEdition)).values()
                        .forEach(it -> to.getWorld().dropItemNaturally(to.getLocation(), it));
                sender.sendMessage("Gave a " + giveModel.displayName()
                        + (giveEdition == PhoneEdition.AUTO ? "" : " (" + giveEdition.id() + " edition)")
                        + " to " + to.getName() + ".");
            }
            case "announce" -> {
                if (!sender.hasPermission("phone.announce")) { sender.sendMessage("No permission."); return true; }
                if (args.length < 2) { sender.sendMessage("Usage: /phone announce <text>"); return true; }
                announce(sender.getName(), String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)));
            }
            default -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
                switch (sub) {
                    case "open" -> {
                        if (!hasPhone(p)) info(p, "You need a phone item first.");
                        else openPhone(p);
                    }
                    case "answer" -> answer(p);
                    case "decline", "hangup" -> hangup(p);
                    case "photo" -> {
                        if (!hasPhone(p)) info(p, "You need a phone item first.");
                        else camera.takePhoto(p);
                    }
                    case "call" -> {
                        Player t = args.length > 1 ? Bukkit.getPlayerExact(args[1]) : null;
                        if (t == null) info(p, "Usage: /phone call <online player>");
                        else startCall(p, t);
                    }
                    case "msg" -> {
                        if (args.length < 3) { info(p, "Usage: /phone msg <player> <text>"); return true; }
                        OfflinePlayer t = Bukkit.getOfflinePlayerIfCached(args[1]);
                        if (t == null) { info(p, "Unknown player."); return true; }
                        deliverMessage(p, t.getUniqueId(),
                                String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)));
                    }
                    default -> info(p, "Unknown subcommand.");
                }
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : List.of("open", "call", "msg", "answer", "decline", "hangup", "photo", "give", "packitems", "bedrocktest", "announce"))
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
        } else if (args.length == 2 && List.of("call", "msg", "give").contains(args[0].toLowerCase())) {
            for (Player p : Bukkit.getOnlinePlayers())
                if (p.getName().toLowerCase().startsWith(args[1].toLowerCase())) out.add(p.getName());
            if (args[0].equalsIgnoreCase("give")) {
                for (PhoneModel m : PhoneModel.values())
                    if (m.id().startsWith(args[1].toLowerCase())) out.add(m.id());
                for (PhoneEdition ed : PhoneEdition.values())
                    if (ed.id().startsWith(args[1].toLowerCase())) out.add(ed.id());
            }
        } else if (args.length >= 3 && args.length <= 4 && args[0].equalsIgnoreCase("give")) {
            String prefix = args[args.length - 1].toLowerCase();
            for (PhoneModel m : PhoneModel.values())
                if (m.id().startsWith(prefix)) out.add(m.id());
            for (PhoneEdition ed : PhoneEdition.values())
                if (ed.id().startsWith(prefix)) out.add(ed.id());
        }
        return out;
    }
}
