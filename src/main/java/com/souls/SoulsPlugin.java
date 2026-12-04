package com.souls;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.*;

public class SoulsPlugin extends JavaPlugin implements Listener, TabExecutor {

    // ====================== CONFIG (edit these) ======================
    private static final int    SPEED_AMPLIFIER        = 1;      // Speed 2
    private static final int    STRENGTH_AMPLIFIER     = 1;      // Strength 2
    private static final int    RESISTANCE_AMPLIFIER   = 0;      // Resistance 1
    private static final double RESISTANCE_MAX_HEALTH  = 28.0;   // 14 hearts
    private static final int    LIGHTNING_EVERY_HITS   = 5;
    private static final double SPEED_ATTACK_SPEED     = 10.0;   // vanilla default is 4.0
    private static final int    SPEED_ABILITY_TICKS    = 200;    // 10s duration
    private static final long   SPEED_ABILITY_CD_MS    = 20_000; // 20s cooldown
    private static final int    COMBO_DAMAGE_THRESHOLD = 5;
    private static final double COMBO_DAMAGE_MULT      = 1.4;
    private static final int    BEAM_COMBO_REQUIRED    = 10;
    private static final double BLOOD_BEAM_DAMAGE      = 10.0;   // 5 hearts
    private static final long   COMBO_TIMEOUT_MS       = 3000;
    private static final double CHARGE_MAX             = 20.0;   // damage stored to fill the bar
    private static final double BEAM_RANGE             = 40.0;
    // =================================================================

    enum Soul {
        SPEED("Speed Soul", NamedTextColor.AQUA, "⚡",
                "Permanent Speed II",
                "Every 5th hit strikes lightning",
                "F: faster attack cooldown for a short time"),
        STRENGTH("Strength Soul", NamedTextColor.RED, "✦",
                "Permanent Strength II",
                "5-hit combo: x1.4 damage",
                "F at 10-hit combo: blood beam (5 hearts)"),
        RESISTANCE("Resistance Soul", NamedTextColor.GOLD, "⛨",
                "14 hearts + Resistance I",
                "Damage you take charges the boss bar",
                "F: shoot the stored damage at your target");

        final String display;
        final NamedTextColor color;
        final String icon;
        final String[] lore;

        Soul(String display, NamedTextColor color, String icon, String... lore) {
            this.display = display;
            this.color = color;
            this.icon = icon;
            this.lore = lore;
        }
    }

    private static class Combo {
        UUID target;
        int count;
        long last;
    }

    private NamespacedKey shardKey, mainKey, sideKey;
    private final Map<UUID, Combo> combos = new HashMap<>();
    private final Map<UUID, Integer> speedHits = new HashMap<>();
    private final Map<UUID, Long> speedCooldown = new HashMap<>();
    private final Map<UUID, Double> charge = new HashMap<>();
    private final Map<UUID, BossBar> bars = new HashMap<>();
    private boolean busy = false; // true while the plugin itself is dealing damage

    @Override
    public void onEnable() {
        shardKey = new NamespacedKey(this, "soul_shard");
        mainKey = new NamespacedKey(this, "main_soul");
        sideKey = new NamespacedKey(this, "side_soul");
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("soul").setExecutor(this);
        getCommand("soul").setTabCompleter(this);

        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) tick(p);
        }, 10L, 10L);

        for (Player p : Bukkit.getOnlinePlayers()) onLoadoutChange(p);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            BossBar b = bars.remove(p.getUniqueId());
            if (b != null) p.hideBossBar(b);
            resetAttributes(p);
        }
    }

    // ====================== Items ======================

    private ItemStack makeShard(Soul s) {
        ItemStack it = new ItemStack(Material.ECHO_SHARD);
        ItemMeta m = it.getItemMeta();
        m.displayName(Component.text(s.display, s.color, TextDecoration.BOLD)
                .decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        for (String l : s.lore) {
            lore.add(Component.text(l, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        }
        lore.add(Component.empty());
        lore.add(Component.text("Right-click to equip", NamedTextColor.DARK_GRAY)
                .decoration(TextDecoration.ITALIC, false));
        m.lore(lore);
        m.setEnchantmentGlintOverride(true);
        m.getPersistentDataContainer().set(shardKey, PersistentDataType.STRING, s.name());
        it.setItemMeta(m);
        return it;
    }

    private Soul shardType(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        String v = it.getItemMeta().getPersistentDataContainer().get(shardKey, PersistentDataType.STRING);
        return parse(v);
    }

    private Soul parse(String v) {
        if (v == null) return null;
        try {
            return Soul.valueOf(v.toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ====================== Slots ======================

    private Soul getSlot(Player p, NamespacedKey key) {
        return parse(p.getPersistentDataContainer().get(key, PersistentDataType.STRING));
    }

    private void setSlot(Player p, NamespacedKey key, Soul s) {
        PersistentDataContainer pdc = p.getPersistentDataContainer();
        if (s == null) pdc.remove(key);
        else pdc.set(key, PersistentDataType.STRING, s.name());
    }

    private Soul main(Player p) { return getSlot(p, mainKey); }
    private Soul side(Player p) { return getSlot(p, sideKey); }

    private void cycle(Player p) {
        Soul m = main(p), s = side(p);
        if (m == null && s == null) {
            p.sendMessage(Component.text("You have no souls equipped.", NamedTextColor.RED));
            return;
        }
        setSlot(p, mainKey, s);
        setSlot(p, sideKey, m);
        onLoadoutChange(p);
        p.playSound(p.getLocation(), Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.4f);
        Soul now = main(p);
        p.sendMessage(Component.text("Main soul: ", NamedTextColor.GRAY)
                .append(now == null ? Component.text("None", NamedTextColor.DARK_GRAY)
                        : Component.text(now.display, now.color)));
    }

    // Called whenever the main soul changes / on join / respawn
    private void onLoadoutChange(Player p) {
        p.removePotionEffect(PotionEffectType.SPEED);
        p.removePotionEffect(PotionEffectType.STRENGTH);
        p.removePotionEffect(PotionEffectType.RESISTANCE);
        resetAttributes(p);

        Soul m = main(p);
        AttributeInstance hp = p.getAttribute(Attribute.MAX_HEALTH);
        if (m == Soul.RESISTANCE && hp != null) {
            hp.setBaseValue(RESISTANCE_MAX_HEALTH);
        }

        BossBar bar = bars.get(p.getUniqueId());
        if (m == Soul.RESISTANCE) {
            if (bar == null) {
                bar = BossBar.bossBar(Component.text("Stored Damage"), 0f,
                        BossBar.Color.RED, BossBar.Overlay.PROGRESS);
                bars.put(p.getUniqueId(), bar);
                p.showBossBar(bar);
            }
            updateBar(p);
        } else if (bar != null) {
            p.hideBossBar(bar);
            bars.remove(p.getUniqueId());
        }
        combos.remove(p.getUniqueId());
        speedHits.remove(p.getUniqueId());
    }

    private void resetAttributes(Player p) {
        AttributeInstance hp = p.getAttribute(Attribute.MAX_HEALTH);
        if (hp != null) {
            hp.setBaseValue(hp.getDefaultValue());
            if (p.getHealth() > hp.getValue()) p.setHealth(hp.getValue());
        }
        AttributeInstance as = p.getAttribute(Attribute.ATTACK_SPEED);
        if (as != null) as.setBaseValue(as.getDefaultValue());
    }

    private void updateBar(Player p) {
        BossBar bar = bars.get(p.getUniqueId());
        if (bar == null) return;
        double c = Math.min(charge.getOrDefault(p.getUniqueId(), 0.0), CHARGE_MAX);
        bar.progress((float) (c / CHARGE_MAX));
        boolean full = c >= CHARGE_MAX;
        bar.color(full ? BossBar.Color.GREEN : BossBar.Color.RED);
        bar.name(Component.text(String.format("Stored Damage: %.1f / %.0f", c, CHARGE_MAX),
                full ? NamedTextColor.GREEN : NamedTextColor.RED)
                .append(Component.text(c > 0 ? "  (press F to fire)" : "", NamedTextColor.GRAY)));
    }

    // ====================== Tick: effects + HUD ======================

    private void tick(Player p) {
        Soul m = main(p);
        if (m == Soul.SPEED) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, 40, SPEED_AMPLIFIER, true, false, false));
        } else if (m == Soul.STRENGTH) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, 40, STRENGTH_AMPLIFIER, true, false, false));
        } else if (m == Soul.RESISTANCE) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, 40, RESISTANCE_AMPLIFIER, true, false, false));
        }

        Component bar = slotText("MAIN", m).append(Component.text("   |   ", NamedTextColor.DARK_GRAY))
                .append(slotText("SIDE", side(p)));
        if (m == Soul.STRENGTH) {
            Combo c = combos.get(p.getUniqueId());
            if (c != null && System.currentTimeMillis() - c.last <= COMBO_TIMEOUT_MS && c.count > 0) {
                bar = bar.append(Component.text("   Combo: " + c.count, NamedTextColor.RED));
            }
        }
        p.sendActionBar(bar);
    }

    private Component slotText(String label, Soul s) {
        Component l = Component.text(label + ": ", NamedTextColor.GRAY);
        if (s == null) {
            return l.append(Component.text("✖ Empty", NamedTextColor.DARK_GRAY));
        }
        return l.append(Component.text("✔ " + s.icon + " " + s.display, s.color));
    }

    // ====================== Events ======================

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        onLoadoutChange(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        bars.remove(id);
        combos.remove(id);
        speedHits.remove(id);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        UUID id = e.getEntity().getUniqueId();
        charge.remove(id);
        combos.remove(id);
        speedHits.remove(id);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> {
            onLoadoutChange(p);
            AttributeInstance hp = p.getAttribute(Attribute.MAX_HEALTH);
            if (hp != null) p.setHealth(hp.getValue());
        });
    }

    // Right-click a shard to equip it
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        ItemStack item = p.getInventory().getItemInMainHand();
        Soul type = shardType(item);
        if (type == null) return;
        e.setCancelled(true);

        NamespacedKey slot;
        String slotName;
        if (main(p) == null) {
            slot = mainKey;
            slotName = "main";
        } else if (side(p) == null) {
            slot = sideKey;
            slotName = "side";
        } else {
            p.sendMessage(Component.text("Both soul slots are full. Use /soul unequip <main|side>.", NamedTextColor.RED));
            return;
        }
        item.setAmount(item.getAmount() - 1);
        setSlot(p, slot, type);
        onLoadoutChange(p);
        p.playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 1f, 1.5f);
        p.sendMessage(Component.text("Equipped ", NamedTextColor.GRAY)
                .append(Component.text(type.display, type.color))
                .append(Component.text(" in your " + slotName + " slot.", NamedTextColor.GRAY)));
    }

    // F key: ability. Shift+F: cycle main/side.
    @EventHandler
    public void onSwapHands(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        if (p.isSneaking()) {
            if (main(p) != null || side(p) != null) {
                e.setCancelled(true);
                cycle(p);
            }
            return;
        }
        Soul m = main(p);
        if (m == null) return;
        e.setCancelled(true);
        switch (m) {
            case SPEED -> speedAbility(p);
            case STRENGTH -> strengthAbility(p);
            case RESISTANCE -> resistanceAbility(p);
        }
    }

    // Player deals damage
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (busy) return;
        if (!(e.getDamager() instanceof Player p)) return;
        if (!(e.getEntity() instanceof LivingEntity target)) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && e.getCause() != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK) return;

        Soul m = main(p);
        if (m == Soul.SPEED) {
            int hits = speedHits.merge(p.getUniqueId(), 1, Integer::sum);
            if (hits % LIGHTNING_EVERY_HITS == 0) {
                target.getWorld().strikeLightning(target.getLocation());
            }
        } else if (m == Soul.STRENGTH) {
            long now = System.currentTimeMillis();
            Combo c = combos.computeIfAbsent(p.getUniqueId(), k -> new Combo());
            if (!target.getUniqueId().equals(c.target) || now - c.last > COMBO_TIMEOUT_MS) {
                c.target = target.getUniqueId();
                c.count = 0;
            }
            c.count++;
            c.last = now;
            if (c.count >= COMBO_DAMAGE_THRESHOLD) {
                e.setDamage(e.getDamage() * COMBO_DAMAGE_MULT);
                target.getWorld().spawnParticle(Particle.DAMAGE_INDICATOR,
                        target.getLocation().add(0, 1, 0), 6, 0.3, 0.4, 0.3, 0.1);
            }
        }
    }

    // Player takes damage
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        combos.remove(p.getUniqueId()); // getting hit breaks your combo
        if (main(p) == Soul.RESISTANCE) {
            double dmg = e.getFinalDamage();
            if (dmg > 0) {
                charge.merge(p.getUniqueId(), dmg, (a, b) -> Math.min(CHARGE_MAX, a + b));
                updateBar(p);
            }
        }
    }

    // ====================== Abilities ======================

    private void speedAbility(Player p) {
        long now = System.currentTimeMillis();
        long readyAt = speedCooldown.getOrDefault(p.getUniqueId(), 0L);
        if (now < readyAt) {
            p.sendActionBar(Component.text(
                    "Speed ability on cooldown: " + ((readyAt - now) / 1000 + 1) + "s", NamedTextColor.RED));
            return;
        }
        AttributeInstance as = p.getAttribute(Attribute.ATTACK_SPEED);
        if (as == null) return;
        as.setBaseValue(SPEED_ATTACK_SPEED);
        speedCooldown.put(p.getUniqueId(), now + SPEED_ABILITY_CD_MS);
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1f, 1.8f);
        p.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, p.getLocation().add(0, 1, 0), 30, 0.4, 0.6, 0.4, 0.2);
        p.sendMessage(Component.text("Faster attack speed!", NamedTextColor.AQUA));

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                AttributeInstance a = p.getAttribute(Attribute.ATTACK_SPEED);
                if (a != null) a.setBaseValue(a.getDefaultValue());
            }
        }, SPEED_ABILITY_TICKS);
    }

    private void strengthAbility(Player p) {
        Combo c = combos.get(p.getUniqueId());
        int count = 0;
        if (c != null && System.currentTimeMillis() - c.last <= COMBO_TIMEOUT_MS) count = c.count;
        if (count < BEAM_COMBO_REQUIRED) {
            p.sendActionBar(Component.text("Need a " + BEAM_COMBO_REQUIRED + "-hit combo (" + count + "/"
                    + BEAM_COMBO_REQUIRED + ")", NamedTextColor.RED));
            return;
        }
        c.count = 0;
        p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_SONIC_BOOM, 0.8f, 1.5f);
        fireBeam(p, BLOOD_BEAM_DAMAGE, Color.fromRGB(180, 0, 0), 1.6f);
    }

    private void resistanceAbility(Player p) {
        double stored = charge.getOrDefault(p.getUniqueId(), 0.0);
        if (stored <= 0) {
            p.sendActionBar(Component.text("No stored damage yet.", NamedTextColor.RED));
            return;
        }
        charge.put(p.getUniqueId(), 0.0);
        updateBar(p);
        p.playSound(p.getLocation(), Sound.ENTITY_IRON_GOLEM_DAMAGE, 1f, 0.6f);
        fireBeam(p, stored, Color.fromRGB(255, 170, 0), 1.3f);
    }

    private void fireBeam(Player p, double damage, Color color, float size) {
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        World w = p.getWorld();

        RayTraceResult r = w.rayTrace(eye, dir, BEAM_RANGE, FluidCollisionMode.NEVER, true, 0.5,
                en -> en instanceof LivingEntity && !en.equals(p)
                        && !(en instanceof Player pl && pl.getGameMode() == GameMode.SPECTATOR));

        double dist = BEAM_RANGE;
        if (r != null) dist = r.getHitPosition().distance(eye.toVector());

        Particle.DustOptions dust = new Particle.DustOptions(color, size);
        for (double d = 1.0; d < dist; d += 0.4) {
            Location l = eye.clone().add(dir.clone().multiply(d)).subtract(0, 0.25, 0);
            w.spawnParticle(Particle.DUST, l, 2, 0.05, 0.05, 0.05, 0, dust);
        }

        if (r != null && r.getHitEntity() instanceof LivingEntity le) {
            busy = true;
            try {
                le.damage(damage, p);
            } finally {
                busy = false;
            }
            w.spawnParticle(Particle.DUST, le.getLocation().add(0, 1, 0), 40, 0.4, 0.5, 0.4, 0, dust);
            w.playSound(le.getLocation(), Sound.ENTITY_PLAYER_HURT, 1f, 0.7f);
        }
    }

    // ====================== Commands ======================

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(Component.text("/soul <give|swap|unequip|info>", NamedTextColor.GRAY));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "give" -> {
                if (!sender.hasPermission("souls.admin")) {
                    sender.sendMessage(Component.text("No permission.", NamedTextColor.RED));
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(Component.text("/soul give <speed|strength|resistance> [player]", NamedTextColor.RED));
                    return true;
                }
                Soul s = parse(args[1]);
                if (s == null) {
                    sender.sendMessage(Component.text("Unknown soul.", NamedTextColor.RED));
                    return true;
                }
                Player target = args.length >= 3 ? Bukkit.getPlayerExact(args[2])
                        : (sender instanceof Player pl ? pl : null);
                if (target == null) {
                    sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
                    return true;
                }
                giveItem(target, makeShard(s));
                sender.sendMessage(Component.text("Gave " + s.display + " to " + target.getName(), NamedTextColor.GREEN));
            }
            case "swap" -> {
                if (sender instanceof Player p) cycle(p);
            }
            case "unequip" -> {
                if (!(sender instanceof Player p)) return true;
                if (args.length < 2) {
                    p.sendMessage(Component.text("/soul unequip <main|side>", NamedTextColor.RED));
                    return true;
                }
                NamespacedKey key = args[1].equalsIgnoreCase("main") ? mainKey
                        : args[1].equalsIgnoreCase("side") ? sideKey : null;
                if (key == null) {
                    p.sendMessage(Component.text("Choose main or side.", NamedTextColor.RED));
                    return true;
                }
                Soul s = getSlot(p, key);
                if (s == null) {
                    p.sendMessage(Component.text("That slot is empty.", NamedTextColor.RED));
                    return true;
                }
                setSlot(p, key, null);
                giveItem(p, makeShard(s));
                onLoadoutChange(p);
                p.sendMessage(Component.text("Unequipped " + s.display + ".", NamedTextColor.GRAY));
            }
            case "info" -> {
                if (!(sender instanceof Player p)) return true;
                p.sendMessage(slotText("MAIN", main(p)));
                p.sendMessage(slotText("SIDE", side(p)));
                p.sendMessage(Component.text("Right-click shard: equip | F: ability | Shift+F: cycle", NamedTextColor.DARK_GRAY));
            }
            default -> sender.sendMessage(Component.text("/soul <give|swap|unequip|info>", NamedTextColor.GRAY));
        }
        return true;
    }

    private void giveItem(Player p, ItemStack it) {
        Map<Integer, ItemStack> left = p.getInventory().addItem(it);
        for (ItemStack rest : left.values()) p.getWorld().dropItemNaturally(p.getLocation(), rest);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1) return filter(List.of("give", "swap", "unequip", "info"), args[0]);
        if (args.length == 2 && args[0].equalsIgnoreCase("give"))
            return filter(List.of("speed", "strength", "resistance"), args[1]);
        if (args.length == 2 && args[0].equalsIgnoreCase("unequip"))
            return filter(List.of("main", "side"), args[1]);
        if (args.length == 3 && args[0].equalsIgnoreCase("give")) return null; // player names
        return List.of();
    }

    private List<String> filter(List<String> opts, String prefix) {
        List<String> out = new ArrayList<>();
        for (String o : opts) if (o.startsWith(prefix.toLowerCase())) out.add(o);
        return out;
    }
}
