package me.server.phone;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.geysermc.cumulus.form.CustomForm;
import org.geysermc.cumulus.form.Form;
import org.geysermc.cumulus.form.ModalForm;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.floodgate.api.FloodgateApi;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The Bedrock phone: full-screen Bedrock forms instead of floating entities.
 * Only loaded when the Floodgate plugin is installed.
 */
final class BedrockPhone {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final int MAX_LISTINGS = 30;

    private final PhonePlugin plugin;
    private final Map<UUID, PhoneModel> models = new HashMap<>();
    private final Map<UUID, Long> lastOpen = new HashMap<>();

    BedrockPhone(PhonePlugin plugin) { this.plugin = plugin; }

    static boolean canUse(Player p) {
        return FloodgateApi.getInstance().isFloodgatePlayer(p.getUniqueId());
    }

    void forget(UUID id) { models.remove(id); lastOpen.remove(id); }

    // ------------------------------------------------------------ helpers

    private void send(Player p, Form form) { FloodgateApi.getInstance().sendForm(p.getUniqueId(), form); }

    /** Form answers arrive on a network thread, but the Bukkit API must be used on the main thread. */
    private void sync(Runnable r) { Bukkit.getScheduler().runTask(plugin, r); }

    private PhoneModel model(Player p) { return models.getOrDefault(p.getUniqueId(), PhoneModel.DEFAULT); }

    private static void add(SimpleForm.Builder b, List<Runnable> actions, String text, Runnable action) {
        b.button(text);
        actions.add(action);
    }

    private void show(Player p, SimpleForm.Builder b, List<Runnable> actions) {
        b.validResultHandler(r -> {
            int i = r.clickedButtonId();
            if (i >= 0 && i < actions.size()) sync(actions.get(i));
        });
        send(p, b.build());
    }

    private static List<Player> others(Player p) {
        List<Player> list = new ArrayList<>(Bukkit.getOnlinePlayers());
        list.removeIf(o -> o.getUniqueId().equals(p.getUniqueId()));
        list.sort(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER));
        return list;
    }

    private static String nameOf(UUID id) {
        Player online = Bukkit.getPlayer(id);
        if (online != null) return online.getName();
        OfflinePlayer off = Bukkit.getOfflinePlayer(id);
        return off.getName() == null ? "someone" : off.getName();
    }

    // --------------------------------------------------------------- home

    void home(Player p, PhoneModel m) {
        long now = System.currentTimeMillis();
        Long last = lastOpen.get(p.getUniqueId());
        if (last != null && now - last < 500) return;   // right-click can fire twice
        lastOpen.put(p.getUniqueId(), now);
        models.put(p.getUniqueId(), m);
        home(p);
    }

    void home(Player p) {
        UUID id = p.getUniqueId();
        PhoneSession.Page call = plugin.callPage(id);
        int unread = plugin.unread(id);

        StringBuilder content = new StringBuilder("§l" + LocalTime.now(PhonePlugin.zone()).format(CLOCK) + "§r");
        if (unread > 0) content.append("\n§e").append(unread).append(unread == 1 ? " unread message" : " unread messages").append("§r");
        if (call != null) {
            UUID other = plugin.callPartner(id);
            String who = other == null ? "someone" : nameOf(other);
            String line = call == PhoneSession.Page.INCOMING ? "Incoming call from "
                    : call == PhoneSession.Page.IN_CALL ? "In a call with " : "Calling ";
            content.append("\n§a").append(line).append(who).append("§r");
        }

        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title(model(p).displayName()).content(content.toString());
        if (call == PhoneSession.Page.INCOMING) {
            add(b, actions, "Answer", () -> plugin.answer(p));
            add(b, actions, "Decline", () -> plugin.hangup(p));
        } else if (call != null) {
            add(b, actions, call == PhoneSession.Page.IN_CALL ? "Hang up" : "Cancel call", () -> plugin.hangup(p));
        }
        add(b, actions, "Calls", () -> calls(p));
        add(b, actions, unread > 0 ? "Messages (" + unread + ")" : "Messages", () -> messages(p));
        add(b, actions, "Camera", () -> plugin.photo(p));
        add(b, actions, "News", () -> news(p));
        add(b, actions, "Marketplace", () -> market(p));
        add(b, actions, "Transfer", () -> transfer(p));
        if (plugin.ai().enabled()) add(b, actions, plugin.ai().name(), () -> assistant(p));
        add(b, actions, "Close", () -> { });
        show(p, b, actions);
    }

    // ----------------------------------------------------------- assistant

    private void assistant(Player p) {
        CustomForm form = CustomForm.builder()
                .title(plugin.ai().name())
                .input("Ask a question", "Type here", "")
                .validResultHandler(r -> {
                    String text = r.next();
                    sync(() -> {
                        if (text == null || text.isBlank()) { home(p); return; }
                        plugin.info(p, "Thinking...");
                        plugin.ai().ask(p, text, answer -> assistantReply(p, text, answer));
                    });
                })
                .build();
        send(p, form);
    }

    private void assistantReply(Player p, String question, String answer) {
        if (!p.isOnline()) return;
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title(plugin.ai().name())
                .content("§7You: " + question + "§r\n\n" + answer
                        + "\n\n§8Answers come from an outside AI service and can be wrong.§r");
        add(b, actions, "Ask another question", () -> assistant(p));
        add(b, actions, "Back", () -> home(p));
        show(p, b, actions);
    }

    /** Asks a ringing player whether to answer. */
    void incoming(Player callee, String callerName) {
        ModalForm form = ModalForm.builder()
                .title("Incoming call")
                .content(callerName + " is calling you.")
                .button1("Answer")
                .button2("Decline")
                .validResultHandler(r -> {
                    int i = r.clickedButtonId();
                    sync(() -> { if (i == 0) plugin.answer(callee); else plugin.hangup(callee); });
                })
                .build();
        send(callee, form);
    }

    // --------------------------------------------------------- pick a player

    private void pickPlayer(Player p, String title, Consumer<Player> chosen) {
        List<Player> list = others(p);
        SimpleForm.Builder b = SimpleForm.builder().title(title)
                .content(list.isEmpty() ? "Nobody else is online." : "Choose a player.");
        List<Runnable> actions = new ArrayList<>();
        for (Player t : list) {
            add(b, actions, t.getName(), () -> {
                if (t.isOnline()) chosen.accept(t);
                else plugin.info(p, t.getName() + " is no longer online.");
            });
        }
        add(b, actions, "Back", () -> home(p));
        show(p, b, actions);
    }

    // -------------------------------------------------------------- calls

    private void calls(Player p) {
        pickPlayer(p, "Calls", t -> plugin.startCall(p, t));
    }

    // ----------------------------------------------------------- messages

    private void messages(Player p) {
        int unread = plugin.unread(p.getUniqueId());
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title("Messages")
                .content(unread > 0 ? "§e" + unread + " unread§r" : "No new messages");
        add(b, actions, unread > 0 ? "Inbox (" + unread + ")" : "Inbox", () -> inbox(p));
        add(b, actions, "Send message", () -> pickPlayer(p, "Send message to?", t -> compose(p, t)));
        add(b, actions, "Back", () -> home(p));
        show(p, b, actions);
    }

    private void inbox(Player p) {
        List<PhonePlugin.Entry> all = plugin.inbox(p.getUniqueId());
        StringBuilder sb = new StringBuilder();
        if (all.isEmpty()) sb.append("No messages");
        int from = Math.max(0, all.size() - 8);
        for (int i = all.size() - 1; i >= from; i--) {
            PhonePlugin.Entry e = all.get(i);
            sb.append(e.read() ? "§7" : "§e").append(e.who()).append("  ").append(PhonePlugin.fmtTime(e.time()))
                    .append("§r\n").append(e.text()).append("\n\n");
        }
        plugin.markRead(p.getUniqueId());
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title("Inbox").content(sb.toString());
        add(b, actions, "Back", () -> messages(p));
        show(p, b, actions);
    }

    private void compose(Player p, Player to) {
        CustomForm form = CustomForm.builder()
                .title("Message to " + to.getName())
                .input("Message", "Type your message", "")
                .validResultHandler(r -> {
                    String text = r.next();
                    sync(() -> {
                        if (text == null || text.isBlank()) { plugin.info(p, "Message not sent: it was empty."); return; }
                        plugin.deliverMessage(p, to.getUniqueId(), text.trim());
                    });
                })
                .build();
        send(p, form);
    }

    // --------------------------------------------------------------- news

    private void news(Player p) {
        List<PhonePlugin.Entry> all = plugin.announcements();
        StringBuilder sb = new StringBuilder();
        if (all.isEmpty()) sb.append("No announcements");
        int from = Math.max(0, all.size() - 8);
        for (int i = all.size() - 1; i >= from; i--) {
            PhonePlugin.Entry e = all.get(i);
            sb.append("§6").append(e.who()).append("  ").append(PhonePlugin.fmtTime(e.time())).append("§r\n")
                    .append(e.text()).append("\n\n");
        }
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title("News").content(sb.toString());
        add(b, actions, "Back", () -> home(p));
        show(p, b, actions);
    }

    // -------------------------------------------------------- marketplace

    private static String describe(MarketManager.Listing l) {
        return l.item().getAmount() + "x " + PhoneSession.niceName(l.item().getType());
    }

    private void market(Player p) {
        if (!plugin.market().isAvailable()) {
            plugin.info(p, "Marketplace economy is unavailable (Vault + EssentialsX required).");
            return;
        }
        List<MarketManager.Listing> all = plugin.market().listings();
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title("Marketplace")
                .content(all.isEmpty() ? "No listings yet." : "Tap a listing to buy it.");
        for (int i = 0; i < all.size() && i < MAX_LISTINGS; i++) {
            MarketManager.Listing l = all.get(i);
            add(b, actions, describe(l) + "\n" + plugin.market().format(l.price()) + "  -  " + l.sellerName(),
                    () -> confirmBuy(p, l));
        }
        add(b, actions, "Sell held item", () -> sell(p));
        add(b, actions, "My items", () -> myItems(p));
        add(b, actions, "Back", () -> home(p));
        show(p, b, actions);
    }

    private void confirmBuy(Player p, MarketManager.Listing l) {
        ModalForm form = ModalForm.builder()
                .title("Buy item")
                .content(describe(l) + "\nPrice: " + plugin.market().format(l.price()) + "\nSeller: " + l.sellerName())
                .button1("Buy")
                .button2("Cancel")
                .validResultHandler(r -> {
                    int i = r.clickedButtonId();
                    sync(() -> { if (i == 0) plugin.buyMarketListing(p, l.id()); });
                })
                .build();
        send(p, form);
    }

    private void sell(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) {
            plugin.info(p, "Hold the item you want to sell in your main hand.");
            return;
        }
        CustomForm form = CustomForm.builder()
                .title("Sell held item")
                .input("Price for all " + hand.getAmount() + "x " + PhoneSession.niceName(hand.getType()),
                        "For example 250", "")
                .validResultHandler(r -> {
                    String text = r.next();
                    sync(() -> plugin.handleMarketPrice(p, text == null ? "" : text.trim()));
                })
                .build();
        send(p, form);
    }

    private void myItems(Player p) {
        List<MarketManager.Listing> mine = new ArrayList<>();
        for (MarketManager.Listing l : plugin.market().listings())
            if (l.sellerId().equals(p.getUniqueId())) mine.add(l);
        List<Runnable> actions = new ArrayList<>();
        SimpleForm.Builder b = SimpleForm.builder().title("My items")
                .content(mine.isEmpty() ? "You have nothing listed." : "Tap a listing to remove it.");
        for (int i = 0; i < mine.size() && i < MAX_LISTINGS; i++) {
            MarketManager.Listing l = mine.get(i);
            add(b, actions, describe(l) + "\n" + plugin.market().format(l.price()), () -> confirmRemove(p, l));
        }
        add(b, actions, "Back", () -> market(p));
        show(p, b, actions);
    }

    private void confirmRemove(Player p, MarketManager.Listing l) {
        ModalForm form = ModalForm.builder()
                .title("Remove listing")
                .content(describe(l) + "\nThe item goes back to you.")
                .button1("Remove")
                .button2("Keep")
                .validResultHandler(r -> {
                    int i = r.clickedButtonId();
                    sync(() -> { if (i == 0) plugin.cancelMarketListing(p, l.id()); });
                })
                .build();
        send(p, form);
    }

    // ----------------------------------------------------------- transfer

    private void transfer(Player p) {
        if (!plugin.market().isAvailable()) {
            plugin.info(p, "Transfers are unavailable (Vault + EssentialsX required).");
            return;
        }
        pickPlayer(p, "Transfer to?", t -> amount(p, t));
    }

    private void amount(Player p, Player to) {
        CustomForm form = CustomForm.builder()
                .title("Send money to " + to.getName())
                .input("Amount", "For example 250", "")
                .validResultHandler(r -> {
                    String text = r.next();
                    sync(() -> {
                        double amount = plugin.parseTransferAmount(p, text == null ? "" : text);
                        if (amount > 0) confirmTransfer(p, to, amount);
                    });
                })
                .build();
        send(p, form);
    }

    private void confirmTransfer(Player p, Player to, double amount) {
        UUID toId = to.getUniqueId();
        String toName = to.getName();
        ModalForm form = ModalForm.builder()
                .title("Confirm transfer")
                .content("Send " + plugin.market().format(amount) + " to " + toName + "?")
                .button1("Send")
                .button2("Cancel")
                .validResultHandler(r -> {
                    int i = r.clickedButtonId();
                    sync(() -> { if (i == 0) plugin.finishTransfer(p, toId, toName, amount); });
                })
                .build();
        send(p, form);
    }
}
