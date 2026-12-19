package me.server.phone;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.server.MapInitializeEvent;
import org.bukkit.inventory.EquipmentSlot;

import java.util.UUID;

public final class PhoneListener implements Listener {

    private final PhonePlugin plugin;

    public PhoneListener(PhonePlugin plugin) { this.plugin = plugin; }

    @EventHandler
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        Action a = e.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        if (!plugin.isPhone(e.getItem())) return;
        e.setCancelled(true);
        plugin.openPhone(e.getPlayer(), e.getItem());
    }

    @EventHandler
    public void onButtonRightClick(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getRightClicked() instanceof Interaction i && i.getScoreboardTags().contains(PhonePlugin.UI_TAG)) {
            e.setCancelled(true);
            plugin.click(e.getPlayer(), i.getUniqueId());
        }
    }

    @EventHandler
    public void onButtonLeftClick(EntityDamageByEntityEvent e) {
        if (e.getEntity() instanceof Interaction i && i.getScoreboardTags().contains(PhonePlugin.UI_TAG)) {
            e.setCancelled(true);
            if (e.getDamager() instanceof Player p) plugin.click(p, i.getUniqueId());
        }
    }

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent e) {
        if (e.isSneaking() && plugin.hasSession(e.getPlayer())) plugin.closePhone(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        if (!plugin.isComposing(id) && !plugin.isMarketSelling(id) && !plugin.isTransferring(id)
                && !plugin.isAiAsking(id) && plugin.partnerOf(id) == null) return;
        e.setCancelled(true);
        String text = PlainTextComponentSerializer.plainText().serialize(e.message());
        Bukkit.getScheduler().runTask(plugin, () -> plugin.handleChat(p, text));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { plugin.leave(e.getPlayer()); }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            int n = plugin.unread(p.getUniqueId());
            if (p.isOnline() && n > 0) {
                p.sendMessage(Component.text("You have " + n + " unread message(s) on your phone.",
                        NamedTextColor.AQUA));
            }
        }, 40L);
    }

    @EventHandler
    public void onMapInit(MapInitializeEvent e) { plugin.camera().attachIfPhoto(e.getMap()); }
}
