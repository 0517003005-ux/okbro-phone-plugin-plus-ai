package me.server.phone;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Takes "photos" by ray-tracing what the player sees onto a 128x128 map item. */
public final class PhotoCamera {

    private static final int SIZE = 128;
    private static final int TOTAL = SIZE * SIZE;
    private static final int PER_TICK = 1400;
    private static final double RANGE = 64;
    private static final double FOV = 75;

    private final PhonePlugin plugin;
    private final File dir;
    private final Set<UUID> busy = new HashSet<>();
    private final Map<UUID, Long> lastShot = new HashMap<>();

    public PhotoCamera(PhonePlugin plugin) {
        this.plugin = plugin;
        this.dir = new File(plugin.getDataFolder(), "photos");
        dir.mkdirs();
    }

    public void forget(UUID id) {
        busy.remove(id);
    }

    public void takePhoto(Player p) {
        UUID id = p.getUniqueId();
        long now = System.currentTimeMillis();
        long cd = plugin.getConfig().getLong("photo-cooldown-seconds", 10) * 1000L;
        Long last = lastShot.get(id);
        if (busy.contains(id)) return;
        if (last != null && now - last < cd) {
            p.sendMessage(Component.text("Your camera is still recharging.", NamedTextColor.GRAY));
            return;
        }
        busy.add(id);
        lastShot.put(id, now);

        new BukkitRunnable() {
            int n = 3;

            @Override
            public void run() {
                if (!p.isOnline()) { busy.remove(id); cancel(); return; }
                if (n > 0) {
                    p.sendActionBar(Component.text("Photo in " + n + "...  aim your view", NamedTextColor.LIGHT_PURPLE));
                    n--;
                    return;
                }
                cancel();
                capture(p);
            }
        }.runTaskTimer(plugin, 0L, 20L);
    }

    private void capture(Player p) {
        UUID id = p.getUniqueId();
        World world = p.getWorld();
        Location eye = p.getEyeLocation();
        Vector f = eye.getDirection().normalize();
        Vector r = f.clone().crossProduct(new Vector(0, 1, 0));
        if (r.lengthSquared() < 1e-6) r = new Vector(1, 0, 0);
        r.normalize();
        Vector u = r.clone().crossProduct(f).normalize();
        final Vector right = r;
        final double tan = Math.tan(Math.toRadians(FOV / 2));
        final double day = dayFactor(world.getTime());
        final String shooter = p.getName();

        p.playSound(p.getLocation(), Sound.BLOCK_COMPARATOR_CLICK, 1f, 1.8f);
        p.sendActionBar(Component.text("Developing photo...", NamedTextColor.LIGHT_PURPLE));

        BufferedImage img = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);

        new BukkitRunnable() {
            int next = 0;

            @Override
            public void run() {
                if (!p.isOnline()) { busy.remove(id); cancel(); return; }
                for (int k = 0; k < PER_TICK && next < TOTAL; k++, next++) {
                    int x = next % SIZE, y = next / SIZE;
                    double sx = ((x + 0.5) / SIZE * 2 - 1) * tan;
                    double sy = (1 - (y + 0.5) / SIZE * 2) * tan;
                    Vector dir = f.clone().add(right.clone().multiply(sx)).add(u.clone().multiply(sy)).normalize();
                    img.setRGB(x, y, pixel(world, eye, dir, day));
                }
                if (next >= TOTAL) {
                    cancel();
                    busy.remove(id);
                    finish(p, world, img, shooter);
                }
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    @SuppressWarnings("deprecation")
    private void finish(Player p, World world, BufferedImage img, String shooter) {
        MapView view = Bukkit.createMap(world);
        view.setScale(MapView.Scale.NORMAL);
        view.setTrackingPosition(false);
        view.setUnlimitedTracking(false);
        for (MapRenderer old : new ArrayList<>(view.getRenderers())) view.removeRenderer(old);
        view.addRenderer(new ImageRenderer(img));

        try {
            ImageIO.write(img, "png", new File(dir, view.getId() + ".png"));
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not save photo: " + ex.getMessage());
        }

        ItemStack item = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) item.getItemMeta();
        meta.setMapView(view);
        meta.displayName(Component.text("Photo", NamedTextColor.LIGHT_PURPLE).decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text("Taken by " + shooter, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text(PhonePlugin.fmtTime(System.currentTimeMillis()), NamedTextColor.DARK_GRAY)
                        .decoration(TextDecoration.ITALIC, false)));
        item.setItemMeta(meta);

        p.getInventory().addItem(item).values()
                .forEach(it -> p.getWorld().dropItemNaturally(p.getLocation(), it));
        p.sendActionBar(Component.text("Photo saved to your inventory!", NamedTextColor.GREEN));
    }

    /** Re-attach saved photos after a restart. */
    @SuppressWarnings("deprecation")
    public void attachIfPhoto(MapView view) {
        File f = new File(dir, view.getId() + ".png");
        if (!f.isFile()) return;
        try {
            BufferedImage img = ImageIO.read(f);
            for (MapRenderer old : new ArrayList<>(view.getRenderers())) view.removeRenderer(old);
            view.addRenderer(new ImageRenderer(img));
        } catch (IOException ex) {
            plugin.getLogger().warning("Could not load photo " + f.getName() + ": " + ex.getMessage());
        }
    }

    // ---------------------------------------------------------------- shading

    private static double dayFactor(long t) {
        t = t % 24000;
        if (t < 12000) return 1.0;
        if (t < 13800) return 1.0 - 0.75 * (t - 12000) / 1800.0;
        if (t < 22200) return 0.25;
        return 0.25 + 0.75 * (t - 22200) / 1800.0;
    }

    private static int pixel(World world, Location eye, Vector dir, double day) {
        RayTraceResult hit = world.rayTraceBlocks(eye, dir, RANGE, FluidCollisionMode.ALWAYS, true);
        double[] horizon = skyColor(0, day);
        if (hit == null || hit.getHitBlock() == null) {
            double[] s = skyColor(dir.getY(), day);
            return pack(s[0], s[1], s[2]);
        }
        Block b = hit.getHitBlock();
        BlockFace face = hit.getHitBlockFace();
        Color mc = b.getBlockData().getMapColor();
        double r = mc.getRed(), g = mc.getGreen(), bl = mc.getBlue();
        if (r + g + bl == 0) { r = g = bl = 120; }

        double fs = 0.8;
        if (face != null) {
            fs = switch (face) {
                case UP -> 1.0;
                case DOWN -> 0.55;
                case NORTH, SOUTH -> 0.82;
                default -> 0.68;
            };
        }
        Block front = face == null ? b : b.getRelative(face);
        double level = Math.max(front.getLightFromSky() * day, front.getLightFromBlocks()) / 15.0;
        double lf = 0.15 + 0.85 * level;

        double dist = hit.getHitPosition().distance(eye.toVector());
        double fog = Math.max(0, Math.min(1, (dist - RANGE * 0.5) / (RANGE * 0.5)));

        double rr = r * fs * lf * (1 - fog) + horizon[0] * fog;
        double gg = g * fs * lf * (1 - fog) + horizon[1] * fog;
        double bb = bl * fs * lf * (1 - fog) + horizon[2] * fog;
        return pack(rr, gg, bb);
    }

    private static double[] skyColor(double dirY, double day) {
        double t = Math.max(0, Math.min(1, dirY * 1.6));
        double k = Math.max(day, 0.12);
        return new double[]{
                (185 + (95 - 185) * t) * k,
                (210 + (150 - 210) * t) * k,
                (240 + (235 - 240) * t) * k
        };
    }

    private static int pack(double r, double g, double b) {
        int ri = (int) Math.max(0, Math.min(255, r));
        int gi = (int) Math.max(0, Math.min(255, g));
        int bi = (int) Math.max(0, Math.min(255, b));
        return (ri << 16) | (gi << 8) | bi;
    }

    private static final class ImageRenderer extends MapRenderer {
        private final BufferedImage img;
        private boolean drawn = false;

        ImageRenderer(BufferedImage img) {
            super(false);
            this.img = img;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void render(MapView map, MapCanvas canvas, Player player) {
            if (drawn) return;
            canvas.drawImage(0, 0, img);
            drawn = true;
        }
    }
}
