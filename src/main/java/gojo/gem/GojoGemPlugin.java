package gojo.gem;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class GojoGemPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private NamespacedKey tierKey;
    private NamespacedKey specialItemKey;

    private final Map<UUID, Long> hollowCd = new HashMap<>();
    private final Map<UUID, Long> blinkCd = new HashMap<>();
    private final Map<UUID, Long> domainCd = new HashMap<>();
    private final Map<UUID, Long> domainLocked = new HashMap<>();
    private final Map<UUID, Long> projectileImmune = new HashMap<>();
    private final Map<UUID, Long> lastRightClick = new HashMap<>();
    private final Map<UUID, Long> hudAlertUntil = new HashMap<>();
    private final Map<UUID, BukkitTask> charging = new HashMap<>();
    private final Map<UUID, Domain> domains = new HashMap<>();
    private final Set<BlockPos> protectedDomainBlocks = new HashSet<>();
    private BukkitTask actionBarTask;

    private static final Component SELECTOR_TITLE = Component.text("Bliss Gem Selector", NamedTextColor.DARK_PURPLE)
            .decoration(TextDecoration.BOLD, true);
    private static final Component TRADER_TITLE = Component.text("Bliss Gem Trader", NamedTextColor.GOLD)
            .decoration(TextDecoration.BOLD, true);

    private record BlockPos(UUID worldId, int x, int y, int z) {
        static BlockPos of(Block b) {
            return new BlockPos(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
        }
    }

    private static final class Domain {
        Player caster;
        Location center;
        double radius;
        long startTime;
        long endTime;
        int tickCount;
        BukkitTask task;
        final Map<BlockPos, BlockData> originalBlocks = new LinkedHashMap<>();
        final List<List<BlockPos>> buildRings = new ArrayList<>();
        int nextRingIndex = 0;
    }

    // ------------------------------------------------------------------ setup

    @Override
    public void onEnable() {
        saveDefaultConfig();
        tierKey = new NamespacedKey(this, "gojo_tier");
        specialItemKey = new NamespacedKey(this, "bliss_special_item");
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("gojogem") != null) {
            getCommand("gojogem").setExecutor(this);
            getCommand("gojogem").setTabCompleter(this);
        }
        if (getCommand("gemselector") != null) {
            getCommand("gemselector").setExecutor(this);
        }
        if (getCommand("cooldown") != null) {
            getCommand("cooldown").setExecutor(this);
            getCommand("cooldown").setTabCompleter(this);
        }
        startActionBarHud();
    }

    @Override
    public void onDisable() {
        if (actionBarTask != null) actionBarTask.cancel();
        for (BukkitTask t : charging.values()) t.cancel();
        charging.clear();
        for (Domain d : new ArrayList<>(domains.values())) endDomain(d, false);
        domains.clear();
        protectedDomainBlocks.clear();
    }

    // ------------------------------------------------------------------ Live Bliss Action Bar HUD

    private void startActionBarHud() {
        actionBarTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (!getConfig().getBoolean("actionbar.enabled", true)) return;
                boolean showInInv = getConfig().getBoolean("actionbar.show-in-inventory", true);
                long now = System.currentTimeMillis();

                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (hudAlertUntil.getOrDefault(p.getUniqueId(), 0L) > now) continue;

                    int tier = showInInv ? bestTierInInventory(p)
                            : Math.max(tier(p.getInventory().getItemInMainHand()), tier(p.getInventory().getItemInOffHand()));
                    if (tier <= 0) continue;

                    p.sendActionBar(buildActionBarHud(p, tier, now));
                }
            }
        }.runTaskTimer(this, 0L, 4L);
    }

    private Component buildActionBarHud(Player p, int tier, long now) {
        UUID id = p.getUniqueId();
        String purpleIcon = getConfig().getString("actionbar.purple-icon", "✦");
        String blinkIcon = getConfig().getString("actionbar.blink-icon", "⚡");
        String domainIcon = getConfig().getString("actionbar.domain-icon", "◎");
        String readyText = getConfig().getString("actionbar.ready-text", "READY");

        long domLockRem = domainLocked.getOrDefault(id, 0L) - now;
        if (domLockRem > 0) {
            return Component.text("✖ SEALED BY DOMAIN (" + formatSeconds(domLockRem) + ") ✖", NamedTextColor.DARK_RED)
                    .decoration(TextDecoration.BOLD, true);
        }

        long purpleRem = hollowCd.getOrDefault(id, 0L) - now;
        long blinkRem = blinkCd.getOrDefault(id, 0L) - now;
        long domainRem = domainCd.getOrDefault(id, 0L) - now;

        Component sep = Component.text("  |  ", NamedTextColor.DARK_GRAY);

        Component purplePart = formatAbilitySlot(purpleIcon + " Purple: ", purpleRem, readyText, NamedTextColor.LIGHT_PURPLE);
        Component blinkPart = formatAbilitySlot(blinkIcon + " Blink: ", blinkRem, readyText, NamedTextColor.AQUA);
        Component domainPart = formatAbilitySlot(domainIcon + " Domain: ", domainRem, readyText, NamedTextColor.WHITE);

        return purplePart.append(sep).append(blinkPart).append(sep).append(domainPart);
    }

    private Component formatAbilitySlot(String label, long remMs, String readyText, NamedTextColor labelColor) {
        Component prefix = Component.text(label, labelColor);
        if (remMs <= 0) {
            return prefix.append(Component.text(readyText, NamedTextColor.GREEN).decoration(TextDecoration.BOLD, true));
        }
        NamedTextColor timerColor = remMs <= 3000 ? NamedTextColor.YELLOW : NamedTextColor.RED;
        return prefix.append(Component.text(formatSeconds(remMs), timerColor).decoration(TextDecoration.BOLD, true));
    }

    private String formatSeconds(long remMs) {
        if (remMs < 10000) {
            return String.format("%.1fs", remMs / 1000.0);
        }
        return (remMs / 1000 + 1) + "s";
    }

    private void flashAlert(Player p, Component msg, long durationMs) {
        hudAlertUntil.put(p.getUniqueId(), System.currentTimeMillis() + durationMs);
        p.sendActionBar(msg);
    }

    private void resetCooldowns(Player p) {
        UUID id = p.getUniqueId();
        hollowCd.remove(id);
        blinkCd.remove(id);
        domainCd.remove(id);
        domainLocked.remove(id);
        flashAlert(p, Component.text("All Gojo Gem cooldowns reset!", NamedTextColor.GREEN).decoration(TextDecoration.BOLD, true), 1200);
    }

    // ------------------------------------------------------------------ items

    private ItemStack createGem(int tier) {
        ItemStack item = new ItemStack(Material.AMETHYST_SHARD);
        ItemMeta meta = item.getItemMeta();
        NamedTextColor color = tier == 2 ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.AQUA;
        meta.displayName(Component.text("Limitless Gem [Tier " + tier + "]", color)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("The strongest.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.empty());
        lore.add(Component.text("Left click: Hollow Purple", NamedTextColor.DARK_PURPLE).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("Right click: Limitless Blink", NamedTextColor.AQUA).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("Shift + double right click: Domain Expansion", NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false));
        if (tier == 1) {
            lore.add(Component.empty());
            lore.add(Component.text("Use a Gem Upgrader to reach Tier 2", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
        }
        meta.lore(lore);
        meta.setItemModel(new NamespacedKey("bliss", "limitless_gem_t" + tier));
        CustomModelDataComponent cmd = meta.getCustomModelDataComponent();
        cmd.setFloats(List.of(1000f + tier));
        meta.setCustomModelDataComponent(cmd);
        meta.getPersistentDataContainer().set(tierKey, PersistentDataType.INTEGER, tier);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createUpgrader() {
        ItemStack item = new ItemStack(Material.NETHER_STAR);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Gem Upgrader [Tier 1 -> Tier 2]", NamedTextColor.GOLD)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("Right-click while carrying a Tier 1 Gem", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("to awaken its Tier 2 Limitless power.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        meta.setItemModel(new NamespacedKey("bliss", "gem_upgrader"));
        CustomModelDataComponent cmd = meta.getCustomModelDataComponent();
        cmd.setFloats(List.of(1003f));
        meta.setCustomModelDataComponent(cmd);
        meta.getPersistentDataContainer().set(specialItemKey, PersistentDataType.STRING, "upgrader");
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createTrader() {
        ItemStack item = new ItemStack(Material.ECHO_SHARD);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Gem Trader", NamedTextColor.LIGHT_PURPLE)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("Right-click to open the Gem Trader", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("to reroll or exchange your current gem.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        meta.setItemModel(new NamespacedKey("bliss", "gem_trader"));
        CustomModelDataComponent cmd = meta.getCustomModelDataComponent();
        cmd.setFloats(List.of(1004f));
        meta.setCustomModelDataComponent(cmd);
        meta.getPersistentDataContainer().set(specialItemKey, PersistentDataType.STRING, "trader");
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack createSelectorItem() {
        ItemStack item = new ItemStack(Material.COMPASS);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Gem Selector", NamedTextColor.AQUA)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("Right-click to choose your starting gem.", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        meta.setItemModel(new NamespacedKey("bliss", "gem_selector"));
        CustomModelDataComponent cmd = meta.getCustomModelDataComponent();
        cmd.setFloats(List.of(1005f));
        meta.setCustomModelDataComponent(cmd);
        meta.getPersistentDataContainer().set(specialItemKey, PersistentDataType.STRING, "selector");
        item.setItemMeta(meta);
        return item;
    }

    private String specialItemType(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(specialItemKey, PersistentDataType.STRING);
    }

    private int tier(ItemStack item) {
        if (item == null || item.getType() != Material.AMETHYST_SHARD || !item.hasItemMeta()) return 0;
        Integer t = item.getItemMeta().getPersistentDataContainer().get(tierKey, PersistentDataType.INTEGER);
        return t == null ? 0 : t;
    }

    private int bestTierInInventory(Player p) {
        int best = 0;
        for (ItemStack it : p.getInventory().getContents()) best = Math.max(best, tier(it));
        return best;
    }

    // ------------------------------------------------------------------ Bliss GUIs (Selector & Trader)

    private void openSelectorGui(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, SELECTOR_TITLE);
        ItemStack filler = makeGlass(Material.BLACK_STAINED_GLASS_PANE);
        for (int i = 0; i < 27; i++) inv.setItem(i, filler);

        inv.setItem(11, createGem(1));
        inv.setItem(15, createGem(2));
        p.openInventory(inv);
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
    }

    private void openTraderGui(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, TRADER_TITLE);
        ItemStack filler = makeGlass(Material.PURPLE_STAINED_GLASS_PANE);
        for (int i = 0; i < 27; i++) inv.setItem(i, filler);

        ItemStack swapBtn = new ItemStack(Material.AMETHYST_CLUSTER);
        ItemMeta meta = swapBtn.getItemMeta();
        meta.displayName(Component.text("Exchange / Reroll into Limitless Gem", NamedTextColor.LIGHT_PURPLE)
                .decoration(TextDecoration.BOLD, true)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        lore.add(Component.text("Consumes 1 Gem Trader and converts your", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("current gem (keeping its Tier) into Limitless!", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);
        swapBtn.setItemMeta(meta);

        inv.setItem(13, swapBtn);
        p.openInventory(inv);
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.1f);
    }

    private ItemStack makeGlass(Material mat) {
        ItemStack glass = new ItemStack(mat);
        ItemMeta m = glass.getItemMeta();
        m.displayName(Component.text(" "));
        glass.setItemMeta(m);
        return glass;
    }

    @EventHandler
    public void onGuiClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        Component title = e.getView().title();

        if (title.equals(SELECTOR_TITLE)) {
            e.setCancelled(true);
            ItemStack clicked = e.getCurrentItem();
            int chosenTier = tier(clicked);
            if (chosenTier > 0) {
                p.closeInventory();
                boolean replaced = false;
                for (int i = 0; i < p.getInventory().getSize(); i++) {
                    if (tier(p.getInventory().getItem(i)) > 0) {
                        p.getInventory().setItem(i, createGem(chosenTier));
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) p.getInventory().addItem(createGem(chosenTier));
                consumeSpecialItem(p, "selector");
                p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.3f);
                p.sendMessage(Component.text("You selected the Limitless Gem [Tier " + chosenTier + "]!", NamedTextColor.AQUA));
            }
            return;
        }

        if (title.equals(TRADER_TITLE)) {
            e.setCancelled(true);
            if (e.getSlot() == 13) {
                p.closeInventory();
                if (!consumeSpecialItem(p, "trader")) {
                    p.sendMessage(Component.text("You need a Gem Trader item in your inventory!", NamedTextColor.RED));
                    return;
                }
                int existingTier = Math.max(1, bestTierInInventory(p));
                boolean replaced = false;
                for (int i = 0; i < p.getInventory().getSize(); i++) {
                    if (tier(p.getInventory().getItem(i)) > 0) {
                        p.getInventory().setItem(i, createGem(existingTier));
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) p.getInventory().addItem(createGem(existingTier));
                p.playSound(p.getLocation(), Sound.ENTITY_ILLUSIONER_MIRROR_MOVE, 1f, 1.2f);
                p.sendMessage(Component.text("Traded for Limitless Gem [Tier " + existingTier + "]!", NamedTextColor.LIGHT_PURPLE));
            }
        }
    }

    private boolean consumeSpecialItem(Player p, String type) {
        for (int i = 0; i < p.getInventory().getSize(); i++) {
            ItemStack it = p.getInventory().getItem(i);
            if (type.equals(specialItemType(it))) {
                it.setAmount(it.getAmount() - 1);
                return true;
            }
        }
        return false;
    }

    private void handleUpgraderUse(Player p, ItemStack held) {
        for (int i = 0; i < p.getInventory().getSize(); i++) {
            ItemStack it = p.getInventory().getItem(i);
            if (tier(it) == 1) {
                it.setAmount(it.getAmount() - 1);
                if (it.getAmount() <= 0) {
                    p.getInventory().setItem(i, createGem(2));
                } else {
                    p.getInventory().addItem(createGem(2));
                }
                held.setAmount(held.getAmount() - 1);
                p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1.2f);
                p.getWorld().spawnParticle(Particle.END_ROD, p.getLocation().add(0, 1, 0), 30, 0.5, 0.8, 0.5, 0.08);
                p.sendMessage(Component.text("Your Limitless Gem has awakened to Tier 2!", NamedTextColor.LIGHT_PURPLE)
                        .decoration(TextDecoration.BOLD, true));
                return;
            }
        }
        flashAlert(p, Component.text("You need a Tier 1 Limitless Gem to upgrade!", NamedTextColor.RED), 1500);
    }

    // ------------------------------------------------------------------ config helpers

    private double num(int tier, String path) {
        return getConfig().getDouble("tier" + (tier == 2 ? 2 : 1) + "." + path);
    }

    // ------------------------------------------------------------------ cooldown helpers

    private boolean onCooldown(Player p, Map<UUID, Long> map) {
        long rem = map.getOrDefault(p.getUniqueId(), 0L) - System.currentTimeMillis();
        if (rem > 0) {
            flashAlert(p, Component.text("On cooldown: " + formatSeconds(rem), NamedTextColor.RED), 900);
            return true;
        }
        return false;
    }

    private boolean isLocked(Player p) {
        long rem = domainLocked.getOrDefault(p.getUniqueId(), 0L) - System.currentTimeMillis();
        if (rem > 0) {
            flashAlert(p, Component.text("You can't use your gem inside a Domain!", NamedTextColor.DARK_RED), 900);
            return true;
        }
        return false;
    }

    private void setCooldown(Map<UUID, Long> map, Player p, double seconds) {
        map.put(p.getUniqueId(), System.currentTimeMillis() + (long) (seconds * 1000));
    }

    // ------------------------------------------------------------------ input

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        Action a = e.getAction();

        if ((a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK) && e.getHand() == EquipmentSlot.HAND) {
            ItemStack main = p.getInventory().getItemInMainHand();
            String special = specialItemType(main);
            if ("upgrader".equals(special)) {
                e.setCancelled(true);
                handleUpgraderUse(p, main);
                return;
            }
            if ("trader".equals(special)) {
                e.setCancelled(true);
                openTraderGui(p);
                return;
            }
            if ("selector".equals(special)) {
                e.setCancelled(true);
                openSelectorGui(p);
                return;
            }
        }

        if (a == Action.LEFT_CLICK_AIR || a == Action.LEFT_CLICK_BLOCK) {
            if (e.getHand() != EquipmentSlot.HAND) return;
            int held = tier(p.getInventory().getItemInMainHand());
            if (held > 0) {
                e.setCancelled(true);
                fireHollowPurple(p, held);
                return;
            }
            return;
        }

        if (a == Action.RIGHT_CLICK_AIR || a == Action.RIGHT_CLICK_BLOCK) {
            int t = tier(e.getItem());
            if (t == 0) return;
            e.setCancelled(true);
            UUID id = p.getUniqueId();
            long now = System.currentTimeMillis();

            if (p.isSneaking()) {
                Long last = lastRightClick.get(id);
                if (last != null && now - last < 50) return;
                if (last != null && now - last <= 450) {
                    lastRightClick.remove(id);
                    startDomain(p, t);
                } else {
                    lastRightClick.put(id, now);
                }
                return;
            }
            if (e.getHand() == EquipmentSlot.HAND) blink(p, t);
        }
    }

    @EventHandler
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        int held = tier(p.getInventory().getItemInMainHand());
        if (held > 0) {
            e.setCancelled(true);
            fireHollowPurple(p, held);
        }
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Long until = projectileImmune.get(p.getUniqueId());
        if (until != null && until > System.currentTimeMillis()
                && e instanceof EntityDamageByEntityEvent be && be.getDamager() instanceof Projectile) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Domain d = domains.get(e.getEntity().getUniqueId());
        if (d != null) endDomain(d, true);
        cancelCharge(e.getEntity().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        cancelCharge(id);
        Domain d = domains.get(id);
        if (d != null) endDomain(d, true);
    }

    private void cancelCharge(UUID id) {
        BukkitTask t = charging.remove(id);
        if (t != null) t.cancel();
    }

    // ------------------------------------------------------------------ Unbreakable & Sealed Domain Barrier Protection

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainTeleportEscape(PlayerTeleportEvent e) {
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;

        for (Domain d : domains.values()) {
            if (!d.center.getWorld().equals(from.getWorld())) continue;
            boolean startedInside = from.distance(d.center) <= d.radius;
            if (!startedInside) continue;

            boolean endsOutside = !to.getWorld().equals(d.center.getWorld())
                    || to.distance(d.center) > d.radius - 1.2;
            if (endsOutside) {
                e.setCancelled(true);
                flashAlert(e.getPlayer(), Component.text("You cannot escape an active Domain!", NamedTextColor.DARK_RED), 900);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainBlockBreak(BlockBreakEvent e) {
        if (protectedDomainBlocks.contains(BlockPos.of(e.getBlock()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainBlockPlace(BlockPlaceEvent e) {
        if (protectedDomainBlocks.contains(BlockPos.of(e.getBlock()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> protectedDomainBlocks.contains(BlockPos.of(b)));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> protectedDomainBlocks.contains(BlockPos.of(b)));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainPistonExtend(BlockPistonExtendEvent e) {
        for (Block b : e.getBlocks()) {
            if (protectedDomainBlocks.contains(BlockPos.of(b))
                    || protectedDomainBlocks.contains(BlockPos.of(b.getRelative(e.getDirection())))) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainPistonRetract(BlockPistonRetractEvent e) {
        for (Block b : e.getBlocks()) {
            if (protectedDomainBlocks.contains(BlockPos.of(b))) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainEntityChangeBlock(EntityChangeBlockEvent e) {
        if (protectedDomainBlocks.contains(BlockPos.of(e.getBlock()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDomainLiquidFlow(BlockFromToEvent e) {
        if (protectedDomainBlocks.contains(BlockPos.of(e.getToBlock()))) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ True Damage Helper

    private void applyTrueDamage(LivingEntity target, Player source, double trueHeartsDamage) {
        if (target.isDead() || trueHeartsDamage <= 0) return;
        double currentHealth = target.getHealth();
        double absorption = target.getAbsorptionAmount();

        if (absorption >= trueHeartsDamage) {
            target.setAbsorptionAmount(absorption - trueHeartsDamage);
            target.damage(0.01, source);
        } else {
            double remaining = trueHeartsDamage - absorption;
            target.setAbsorptionAmount(0.0);
            if (currentHealth - remaining <= 0.0) {
                target.setHealth(0.5);
                target.damage(1000.0, source);
            } else {
                target.setHealth(Math.max(0.5, currentHealth - remaining));
                target.damage(0.01, source);
            }
        }
    }

    // ------------------------------------------------------------------ Hollow Purple (Instant Flux-Style Particle Beam Only + True Damage)

    private void fireHollowPurple(Player p, int tier) {
        if (isLocked(p) || onCooldown(p, hollowCd)) return;
        setCooldown(hollowCd, p, num(tier, "hollow-purple.cooldown"));

        final double length = num(tier, "hollow-purple.length");
        final double half = num(tier, "hollow-purple.width") / 2.0;
        final double trueDamage = num(tier, "hollow-purple.true-damage");
        final boolean breakBlocks = getConfig().getBoolean("hollow-purple-break-blocks", false);

        Location eye = p.getEyeLocation();
        final Vector dir = eye.getDirection().normalize();
        // Start beam 2.8 blocks in front of the player's camera so it never blocks first-person view
        final Location start = eye.clone().add(dir.clone().multiply(2.8)).add(0, -0.25, 0);
        Vector rt = dir.clone().crossProduct(new Vector(0, 1, 0));
        if (rt.lengthSquared() < 1e-6) rt = new Vector(1, 0, 0);
        final Vector right = rt.normalize();
        final Vector up = right.clone().crossProduct(dir).normalize();
        final World w = p.getWorld();

        w.playSound(p.getLocation(), Sound.ENTITY_WARDEN_SONIC_BOOM, 2f, 0.85f);
        w.playSound(p.getLocation(), Sound.ENTITY_GENERIC_EXPLODE, 1.4f, 1.3f);

        // Hit detection along the full beam path
        Location hitOrigin = eye.clone().add(dir.clone().multiply(1.0));
        double reach = length / 2 + half + 2;
        Location mid = hitOrigin.clone().add(dir.clone().multiply(length / 2));
        for (Entity en : w.getNearbyEntities(mid, reach, reach, reach)) {
            if (!(en instanceof LivingEntity le) || le.equals(p)) continue;
            Vector rel = le.getBoundingBox().getCenter().subtract(hitOrigin.toVector());
            double along = rel.dot(dir);
            if (along < 0 || along > length + 1) continue;
            double perp = rel.clone().subtract(dir.clone().multiply(along)).length();
            if (perp <= half + 0.5) {
                applyTrueDamage(le, p, trueDamage);
                le.setVelocity(le.getVelocity().add(dir.clone().multiply(1.0).add(new Vector(0, 0.35, 0))));
                w.spawnParticle(Particle.EXPLOSION, le.getLocation().add(0, 1, 0), 1);
            }
        }

        if (breakBlocks) {
            for (double s = 0; s <= length; s += 1.0) {
                for (int dx = -(int) Math.ceil(half); dx <= (int) Math.ceil(half); dx++) {
                    for (int dy = -(int) Math.ceil(half); dy <= (int) Math.ceil(half); dy++) {
                        if (Math.hypot(dx, dy) > half) continue;
                        Location l = hitOrigin.clone().add(dir.clone().multiply(s))
                                .add(right.clone().multiply(dx)).add(up.clone().multiply(dy));
                        Block b = l.getBlock();
                        if (b.getType() != Material.AIR && b.getType().getHardness() >= 0
                                && !protectedDomainBlocks.contains(BlockPos.of(b))) {
                            b.setType(Material.AIR, false);
                        }
                    }
                }
            }
        }

        // Pure Hollow Purple laser beam (no floating orbs, no permanent particles)
        new BukkitRunnable() {
            int tick = 0;
            final Particle.DustOptions coreWhite = new Particle.DustOptions(Color.fromRGB(250, 230, 255), 1.9f);
            final Particle.DustOptions beamPurple = new Particle.DustOptions(Color.fromRGB(180, 40, 255), 1.7f);
            final Particle.DustOptions edgeViolet = new Particle.DustOptions(Color.fromRGB(110, 0, 210), 1.4f);

            @Override
            public void run() {
                tick++;
                double maxLen = Math.min(length, length * tick / 3.0);

                for (double s = 0.0; s <= maxLen; s += 0.25) {
                    Location c = start.clone().add(dir.clone().multiply(s));

                    // Bright white-lavender center line
                    w.spawnParticle(Particle.DUST, c, 2, 0.04, 0.04, 0.04, 0, coreWhite);

                    // Rotating purple outer beam rails
                    double spiralAng = (s * 1.1) + (tick * 0.5);
                    double beamRadius = Math.max(0.45, half * 0.72);
                    for (int k = 0; k < 4; k++) {
                        double ang = spiralAng + (Math.PI * 0.5 * k);
                        Location railPt = c.clone()
                                .add(right.clone().multiply(Math.cos(ang) * beamRadius))
                                .add(up.clone().multiply(Math.sin(ang) * beamRadius));
                        w.spawnParticle(Particle.DUST, railPt, 1, 0.02, 0.02, 0.02, 0,
                                (k % 2 == 0) ? beamPurple : edgeViolet);
                    }
                }

                // Shockwave rings along the beam and at the tip
                if (tick <= 6) {
                    for (double ringDist : new double[]{0.5, length * 0.5, maxLen}) {
                        if (ringDist > maxLen) continue;
                        Location ringCenter = start.clone().add(dir.clone().multiply(ringDist));
                        double ringR = (ringDist == maxLen) ? (half * 0.9) : (half * 0.75);
                        for (int k = 0; k < 22; k++) {
                            double ang = Math.PI * 2 * k / 22.0;
                            Location ringPt = ringCenter.clone()
                                    .add(right.clone().multiply(Math.cos(ang) * ringR))
                                    .add(up.clone().multiply(Math.sin(ang) * ringR));
                            w.spawnParticle(Particle.DUST, ringPt, 1, 0.02, 0.02, 0.02, 0, coreWhite);
                        }
                    }
                }

                if (tick >= 14) cancel();
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    // ------------------------------------------------------------------ Limitless Blink

    private void blink(Player p, int tier) {
        if (isLocked(p) || onCooldown(p, blinkCd)) return;

        double dist = num(tier, "blink.distance");
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        RayTraceResult hit = p.getWorld().rayTraceBlocks(eye, dir, dist, FluidCollisionMode.NEVER, true);
        double d = hit == null ? dist : Math.max(0, hit.getHitPosition().distance(eye.toVector()) - 0.7);

        Location from = p.getLocation();
        Location base = from.clone().add(dir.clone().multiply(d));
        Location dest = null;
        for (int up = 0; up <= 3; up++) {
            Location test = base.clone().add(0, up, 0);
            if (test.getBlock().isPassable() && test.clone().add(0, 1, 0).getBlock().isPassable()) {
                dest = test;
                break;
            }
        }
        if (dest == null) {
            flashAlert(p, Component.text("No room to blink there!", NamedTextColor.RED), 900);
            return;
        }
        dest.setYaw(from.getYaw());
        dest.setPitch(from.getPitch());

        World w = p.getWorld();
        Particle.DustOptions blue = new Particle.DustOptions(Color.fromRGB(80, 200, 255), 1.8f);
        int steps = (int) Math.max(1, d * 2);
        for (int i = 0; i <= steps; i++) {
            Location trail = from.clone().add(0, 1, 0).add(dir.clone().multiply(d * i / steps));
            w.spawnParticle(Particle.DUST, trail, 3, 0.15, 0.35, 0.15, 0, blue);
        }
        w.spawnParticle(Particle.END_ROD, from.clone().add(0, 1, 0), 12, 0.25, 0.5, 0.25, 0.04);
        w.playSound(from, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.8f);

        p.teleport(dest);
        p.setFallDistance(0);
        w.spawnParticle(Particle.END_ROD, dest.clone().add(0, 1, 0), 12, 0.25, 0.5, 0.25, 0.04);
        w.playSound(dest, Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.8f);

        projectileImmune.put(p.getUniqueId(), System.currentTimeMillis() + 500);
        setCooldown(blinkCd, p, num(tier, "blink.cooldown"));
    }

    // ------------------------------------------------------------------ Domain Expansion: Unlimited Void (Solid Unbreakable Sealed Cosmic Sphere)

    private void startDomain(Player p, int tier) {
        UUID id = p.getUniqueId();
        if (domains.containsKey(id)) return;
        if (isLocked(p) || onCooldown(p, domainCd)) return;

        final double radius = num(tier, "domain.radius");
        final double configuredDuration = num(tier, "domain.duration");
        final long duration = (long) ((configuredDuration > 0 ? configuredDuration : 10.0) * 1000);

        setCooldown(domainCd, p, num(tier, "domain.cooldown"));

        // Domain clash: overlapping domains shatter each other
        for (Domain other : new ArrayList<>(domains.values())) {
            if (other.center.getWorld().equals(p.getWorld())
                    && other.center.distance(p.getLocation()) < other.radius + radius) {
                Bukkit.broadcast(Component.text("⚡ Domain Clash! " + p.getName() + " and " + other.caster.getName()
                        + " shattered both barriers!", NamedTextColor.GOLD));
                other.center.getWorld().playSound(other.center, Sound.BLOCK_GLASS_BREAK, 3f, 0.5f);
                endDomain(other, false);
                return;
            }
        }

        Domain d = new Domain();
        d.caster = p;
        d.center = p.getLocation().getBlock().getLocation().add(0.5, 0.0, 0.5);
        d.radius = radius;
        d.startTime = System.currentTimeMillis();
        d.endTime = d.startTime + duration;
        d.tickCount = 0;

        prepareDomainSphere(d);
        domains.put(id, d);

        World w = d.center.getWorld();
        w.playSound(d.center, Sound.BLOCK_END_PORTAL_SPAWN, 3f, 0.55f);
        w.playSound(d.center, Sound.ENTITY_WARDEN_HEARTBEAT, 2f, 0.8f);
        w.playSound(d.center, Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, 2f, 0.6f);

        for (Player other : w.getPlayers()) {
            if (other.getLocation().distance(d.center) <= radius + 14) {
                other.showTitle(Title.title(
                        Component.text("Domain Expansion", NamedTextColor.AQUA).decoration(TextDecoration.BOLD, true),
                        Component.text("Unlimited Void", NamedTextColor.WHITE)));
            }
        }

        // Seals shut rapidly (0.2s total) so nobody inside can escape out the top
        d.task = new BukkitRunnable() {
            @Override
            public void run() {
                if (!p.isOnline() || p.isDead() || System.currentTimeMillis() >= d.endTime) {
                    endDomain(d, true);
                    return;
                }
                d.tickCount++;
                buildNextSphereSlices(d);
                if (d.tickCount % 3 == 1) {
                    tickDomain(d);
                } else {
                    enforceDomainBarrier(d);
                }
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    private void prepareDomainSphere(Domain d) {
        World w = d.center.getWorld();
        int cx = d.center.getBlockX();
        int cy = d.center.getBlockY();
        int cz = d.center.getBlockZ();
        int rInt = (int) Math.ceil(d.radius);
        double outerR = d.radius;
        double innerR = Math.max(2.0, d.radius - 1.35);

        int minY = Math.max(w.getMinHeight() + 1, cy - rInt);
        int maxY = Math.min(w.getMaxHeight() - 2, cy + rInt);

        for (int y = minY; y <= maxY; y++) {
            List<BlockPos> layer = new ArrayList<>();
            for (int x = cx - rInt; x <= cx + rInt; x++) {
                for (int z = cz - rInt; z <= cz + rInt; z++) {
                    double dist = Math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy) + (z - cz) * (z - cz));
                    if (dist <= outerR && dist >= innerR) {
                        Block b = w.getBlockAt(x, y, z);
                        BlockPos pos = BlockPos.of(b);
                        if (protectedDomainBlocks.contains(pos)) continue;
                        Material mat = b.getType();
                        if (mat == Material.BEDROCK || mat == Material.END_PORTAL || mat == Material.END_PORTAL_FRAME) continue;
                        layer.add(pos);
                    }
                }
            }
            if (!layer.isEmpty()) {
                d.buildRings.add(layer);
            }
        }
    }

    private void buildNextSphereSlices(Domain d) {
        if (d.nextRingIndex >= d.buildRings.size()) return;
        World w = d.center.getWorld();
        int slicesPerStep = Math.max(1, (int) Math.ceil(d.buildRings.size() / 4.0));

        for (int s = 0; s < slicesPerStep && d.nextRingIndex < d.buildRings.size(); s++, d.nextRingIndex++) {
            List<BlockPos> slice = d.buildRings.get(d.nextRingIndex);
            for (BlockPos pos : slice) {
                Block b = w.getBlockAt(pos.x(), pos.y(), pos.z());
                if (!d.originalBlocks.containsKey(pos)) {
                    d.originalBlocks.put(pos, b.getBlockData().clone());
                }
                protectedDomainBlocks.add(pos);
                b.setType(pickDomainBlock(pos, d), false);
            }
        }
        w.playSound(d.center, Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 1.8f, 0.6f + (d.nextRingIndex * 0.04f));
    }

    private Material pickDomainBlock(BlockPos pos, Domain d) {
        int cx = d.center.getBlockX();
        int cy = d.center.getBlockY();
        int cz = d.center.getBlockZ();
        double dist = Math.sqrt((pos.x() - cx) * (pos.x() - cx)
                + (pos.y() - cy) * (pos.y() - cy)
                + (pos.z() - cz) * (pos.z() - cz));

        int hash = Math.abs(pos.x() * 73856093 ^ pos.y() * 19349663 ^ pos.z() * 83492791);
        int mod = hash % 100;

        if (dist > d.radius - 0.68) {
            if (mod < 22) return Material.CRYING_OBSIDIAN;
            if (mod < 30) return Material.PURPLE_STAINED_GLASS;
            return Material.OBSIDIAN;
        }

        if (mod < 6) return Material.SEA_LANTERN;
        if (mod < 12) return Material.SHROOMLIGHT;
        if (mod < 22) return Material.AMETHYST_BLOCK;
        if (mod < 34) return Material.CRYING_OBSIDIAN;
        if (mod < 44) return Material.BLUE_ICE;
        if (mod < 56) return Material.BLACK_GLAZED_TERRACOTTA;
        return Material.BLACK_CONCRETE;
    }

    private void enforceDomainBarrier(Domain d) {
        World w = d.center.getWorld();
        double maxInside = Math.max(1.5, d.radius - 1.5);
        for (Entity en : w.getNearbyEntities(d.center, d.radius + 0.5, d.radius + 0.5, d.radius + 0.5)) {
            if (!(en instanceof LivingEntity le)) continue;
            double dist = le.getLocation().distance(d.center);
            if (dist >= maxInside && dist <= d.radius + 0.3) {
                Vector pull = d.center.toVector().subtract(le.getLocation().toVector());
                if (pull.lengthSquared() > 1e-6) {
                    pull.normalize().multiply(0.45);
                    le.setVelocity(pull);
                }
            }
        }
    }

    private void tickDomain(Domain d) {
        World w = d.center.getWorld();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();

        enforceDomainBarrier(d);

        for (int i = 0; i < 22; i++) {
            Vector v = new Vector(rnd.nextGaussian(), rnd.nextGaussian(), rnd.nextGaussian());
            if (v.lengthSquared() < 1e-6) continue;
            v.normalize().multiply(rnd.nextDouble() * Math.max(1.0, d.radius - 2.0));
            Location pt = d.center.clone().add(v);
            if (pt.getY() >= d.center.getY()) {
                w.spawnParticle(i % 2 == 0 ? Particle.END_ROD : Particle.PORTAL, pt, 1, 0, 0, 0, 0.01);
            }
        }

        for (Entity en : w.getNearbyEntities(d.center, d.radius, d.radius, d.radius)) {
            if (!(en instanceof LivingEntity le)) continue;
            double dist = le.getLocation().distance(d.center);
            if (dist > d.radius - 1.2) continue;

            if (le.equals(d.caster)) {
                le.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 25, 1, false, false, true));
                le.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 25, 1, false, false, true));
                le.addPotionEffect(new PotionEffect(PotionEffectType.NIGHT_VISION, 60, 0, false, false, false));
            } else {
                le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 25, 4, false, false, true));
                le.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 35, 0, false, false, true));
                le.addPotionEffect(new PotionEffect(PotionEffectType.NAUSEA, 45, 0, false, false, true));
                le.addPotionEffect(new PotionEffect(PotionEffectType.WEAKNESS, 25, 1, false, false, true));

                if (le instanceof Player victim) {
                    domainLocked.put(victim.getUniqueId(), System.currentTimeMillis() + 1000);
                }
            }
        }
    }

    private void endDomain(Domain d, boolean message) {
        if (d.task != null) d.task.cancel();
        domains.remove(d.caster.getUniqueId());
        World w = d.center.getWorld();

        for (Map.Entry<BlockPos, BlockData> entry : d.originalBlocks.entrySet()) {
            BlockPos pos = entry.getKey();
            protectedDomainBlocks.remove(pos);
            w.getBlockAt(pos.x(), pos.y(), pos.z()).setBlockData(entry.getValue(), false);
        }
        d.originalBlocks.clear();
        d.buildRings.clear();

        w.playSound(d.center, Sound.BLOCK_GLASS_BREAK, 2.5f, 0.65f);
        w.spawnParticle(Particle.END_ROD, d.center.clone().add(0, 1, 0), 45, d.radius * 0.4, 1.5, d.radius * 0.4, 0.1);

        if (message && d.caster.isOnline()) {
            flashAlert(d.caster, Component.text("Unlimited Void has shattered.", NamedTextColor.GRAY), 1200);
        }
        for (Entity en : w.getNearbyEntities(d.center, d.radius + 2, d.radius + 2, d.radius + 2)) {
            if (en instanceof Player victim) domainLocked.remove(victim.getUniqueId());
        }
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (cmd.getName().equalsIgnoreCase("gemselector")) {
            if (!(sender instanceof Player p)) {
                sender.sendMessage(Component.text("Only players can open the Gem Selector.", NamedTextColor.RED));
                return true;
            }
            openSelectorGui(p);
            return true;
        }

        if (cmd.getName().equalsIgnoreCase("cooldown")) {
            if (!sender.hasPermission("gojogem.admin")) {
                sender.sendMessage(Component.text("You don't have permission.", NamedTextColor.RED));
                return true;
            }
            Player target = resolveTarget(sender, args, 0);
            if (target == null) return true;
            resetCooldowns(target);
            if (!target.equals(sender)) {
                sender.sendMessage(Component.text("Reset Gojo Gem cooldowns for " + target.getName() + ".", NamedTextColor.GREEN));
            }
            return true;
        }

        if (!sender.hasPermission("gojogem.admin")) {
            sender.sendMessage(Component.text("You don't have permission.", NamedTextColor.RED));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            sender.sendMessage(Component.text("GojoGem config reloaded.", NamedTextColor.GREEN));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("cooldown")) {
            Player target = resolveTarget(sender, args, 1);
            if (target == null) return true;
            resetCooldowns(target);
            if (!target.equals(sender)) {
                sender.sendMessage(Component.text("Reset Gojo Gem cooldowns for " + target.getName() + ".", NamedTextColor.GREEN));
            }
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("give")) {
            int tier = 1;
            if (args.length >= 2) {
                try {
                    tier = Integer.parseInt(args[1]);
                } catch (NumberFormatException ex) {
                    tier = 0;
                }
            }
            if (tier != 1 && tier != 2) {
                sender.sendMessage(Component.text("Tier must be 1 or 2.", NamedTextColor.RED));
                return true;
            }
            Player target = resolveTarget(sender, args, 2);
            if (target == null) return true;
            target.getInventory().addItem(createGem(tier));
            sender.sendMessage(Component.text("Gave a Tier " + tier + " Limitless Gem to " + target.getName() + ".", NamedTextColor.GREEN));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("upgrader")) {
            Player target = resolveTarget(sender, args, 1);
            if (target == null) return true;
            target.getInventory().addItem(createUpgrader());
            sender.sendMessage(Component.text("Gave a Gem Upgrader to " + target.getName() + ".", NamedTextColor.GREEN));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("trader")) {
            Player target = resolveTarget(sender, args, 1);
            if (target == null) return true;
            target.getInventory().addItem(createTrader());
            sender.sendMessage(Component.text("Gave a Gem Trader to " + target.getName() + ".", NamedTextColor.GREEN));
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("selector")) {
            Player target = resolveTarget(sender, args, 1);
            if (target == null) return true;
            target.getInventory().addItem(createSelectorItem());
            sender.sendMessage(Component.text("Gave a Gem Selector to " + target.getName() + ".", NamedTextColor.GREEN));
            return true;
        }
        sender.sendMessage(Component.text("Usage: /gojogem <give <1|2> | upgrader | trader | selector | cooldown> [player]  |  /gojogem reload", NamedTextColor.YELLOW));
        return true;
    }

    private Player resolveTarget(CommandSender sender, String[] args, int index) {
        Player target = null;
        if (args.length > index) target = Bukkit.getPlayerExact(args[index]);
        else if (sender instanceof Player self) target = self;
        if (target == null) {
            sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
        }
        return target;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (cmd.getName().equalsIgnoreCase("cooldown")) {
            if (args.length == 1) {
                for (Player pl : Bukkit.getOnlinePlayers()) out.add(pl.getName());
            }
            return out;
        }
        if (args.length == 1) {
            out.add("give");
            out.add("upgrader");
            out.add("trader");
            out.add("selector");
            out.add("cooldown");
            out.add("reload");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            out.add("1");
            out.add("2");
        } else if ((args.length == 3 && args[0].equalsIgnoreCase("give"))
                || (args.length == 2 && (args[0].equalsIgnoreCase("upgrader")
                || args[0].equalsIgnoreCase("trader")
                || args[0].equalsIgnoreCase("selector")
                || args[0].equalsIgnoreCase("cooldown")))) {
            for (Player pl : Bukkit.getOnlinePlayers()) out.add(pl.getName());
        }
        return out;
    }
}
