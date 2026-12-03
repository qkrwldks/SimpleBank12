package com.example.simplebank;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.world.StructureGrowEvent;

import java.util.*;

public class LandListener implements Listener {

    private static final String BYPASS = "simplebank.land.bypass";
    private static final Set<String> HOSTILE_SPAWN_REASONS = Set.of(
            "NATURAL", "REINFORCEMENTS", "PATROL", "VILLAGE_INVASION", "RAID", "TRAP", "JOCKEY");

    private final BankPlugin plugin;
    private final LandManager lands;
    private final Map<UUID, Long> lastMsg = new HashMap<>();

    public LandListener(BankPlugin plugin, LandManager lands) {
        this.plugin = plugin;
        this.lands = lands;
    }

    // ---------- 공통 판정 ----------
    /** 이 플레이어가 이 위치에서 행동할 수 없으면 true. */
    private boolean denied(Player p, Location l) {
        Territory t = lands.at(l);
        if (t == null) return false;
        if (p.hasPermission(BYPASS)) return false;
        return !t.isTrusted(p.getUniqueId());
    }

    private void deny(Player p, Location l) {
        long now = System.currentTimeMillis();
        Long last = lastMsg.get(p.getUniqueId());
        if (last != null && now - last < 1000) return;
        lastMsg.put(p.getUniqueId(), now);
        Territory t = lands.at(l);
        String who = t == null ? "" : LandManager.nameOf(t.owner);
        p.sendActionBar(Component.text("이곳은 " + who + " 님의 영토입니다.", NamedTextColor.RED));
    }

    private boolean check(org.bukkit.event.Cancellable e, Player p, Location l) {
        if (p == null) return false;
        if (denied(p, l)) {
            e.setCancelled(true);
            deny(p, l);
            return true;
        }
        return false;
    }

    private UUID ownerAt(Location l) {
        Territory t = lands.at(l);
        return t == null ? null : t.owner;
    }

    private UUID ownerAt(Block b) {
        Territory t = lands.at(b);
        return t == null ? null : t.owner;
    }

    private Player shooter(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile pr && pr.getShooter() instanceof Player p) return p;
        return null;
    }

    // ---------- 블록 ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) { check(e, e.getPlayer(), e.getBlock().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) { check(e, e.getPlayer(), e.getBlock().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (b == null) return;
        Player p = e.getPlayer();
        if (e.getAction() == org.bukkit.event.block.Action.PHYSICAL) {
            Material m = b.getType();
            if ((m == Material.FARMLAND || m == Material.TURTLE_EGG) && denied(p, b.getLocation())) e.setCancelled(true);
            return;
        }
        if (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return;
        if (!denied(p, b.getLocation())) return;

        boolean block = b.getType().isInteractable();
        Material hand = e.getItem() == null ? Material.AIR : e.getItem().getType();
        String n = hand.name();
        boolean item = n.endsWith("_BUCKET") || n.endsWith("_SPAWN_EGG") || n.endsWith("_BOAT")
                || n.endsWith("_RAFT") || n.endsWith("MINECART") || n.equals("FLINT_AND_STEEL")
                || n.equals("FIRE_CHARGE") || n.equals("BONE_MEAL") || n.equals("ARMOR_STAND")
                || n.equals("END_CRYSTAL") || n.equals("ITEM_FRAME") || n.equals("GLOW_ITEM_FRAME")
                || n.equals("PAINTING") || n.equals("ENDER_EYE") || n.endsWith("_HOE")
                || n.endsWith("_AXE") || n.endsWith("_SHOVEL") || n.equals("SHEARS") || n.equals("LEAD")
                || n.equals("NAME_TAG") || n.equals("TNT");
        if (block || item) {
            e.setCancelled(true);
            deny(p, b.getLocation());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent e) { check(e, e.getPlayer(), e.getRightClicked().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) { check(e, e.getPlayer(), e.getRightClicked().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) { check(e, e.getPlayer(), e.getBlock().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) { check(e, e.getPlayer(), e.getBlock().getLocation()); }

    // ---------- 전투 / 엔티티 ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        Player atk = shooter(e.getDamager());
        Entity victim = e.getEntity();
        Territory t = lands.at(victim.getLocation());
        if (t == null) return;

        if (victim instanceof Player) {
            if (atk != null && !t.flag("pvp") && !atk.hasPermission(BYPASS)) {
                e.setCancelled(true);
                atk.sendActionBar(Component.text("이 영토에서는 PvP가 꺼져 있습니다.", NamedTextColor.RED));
            }
            return;
        }
        if (atk == null) return;
        if (victim instanceof Enemy) return;
        check(e, atk, victim.getLocation());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHangingBreak(HangingBreakByEntityEvent e) {
        Player p = shooter(e.getRemover());
        if (p != null) check(e, p, e.getEntity().getLocation());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHangingPlace(HangingPlaceEvent e) { check(e, e.getPlayer(), e.getEntity().getLocation()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicleDamage(VehicleDamageEvent e) {
        Player p = shooter(e.getAttacker());
        if (p != null) check(e, p, e.getVehicle().getLocation());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent e) {
        Player p = shooter(e.getAttacker());
        if (p != null) check(e, p, e.getVehicle().getLocation());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent e) {
        if (!(e.getEntity() instanceof Enemy)) return;
        if (!HOSTILE_SPAWN_REASONS.contains(e.getSpawnReason().name())) return;
        Territory t = lands.at(e.getLocation());
        if (t != null && !t.flag("mobspawn")) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        if (e.getEntity() instanceof Enemy && lands.at(e.getBlock()) != null) e.setCancelled(true);
    }

    // ---------- 불 / 폭발 ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        if (lands.at(e.getBlock()) == null) return;
        Player p = e.getPlayer();
        if (p != null) check(e, p, e.getBlock().getLocation());
        else e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (lands.at(e.getBlock()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> {
            Territory t = lands.at(b);
            return t != null && !t.flag("explosion");
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> {
            Territory t = lands.at(b);
            return t != null && !t.flag("explosion");
        });
    }

    // ---------- 기계 장치 / 흐름 ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        UUID owner = ownerAt(e.getBlock());
        BlockFace dir = e.getDirection();
        if (!Objects.equals(owner, ownerAt(e.getBlock().getRelative(dir)))) { e.setCancelled(true); return; }
        for (Block b : e.getBlocks()) {
            if (!Objects.equals(owner, ownerAt(b)) || !Objects.equals(owner, ownerAt(b.getRelative(dir)))) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        UUID owner = ownerAt(e.getBlock());
        BlockFace dir = e.getDirection();
        for (Block b : e.getBlocks()) {
            if (!Objects.equals(owner, ownerAt(b)) || !Objects.equals(owner, ownerAt(b.getRelative(dir.getOppositeFace())))) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        UUID to = ownerAt(e.getToBlock());
        if (to == null) return;
        if (!to.equals(ownerAt(e.getBlock()))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent e) {
        Block b = e.getBlock();
        if (!(b.getBlockData() instanceof Directional d)) return;
        Block target = b.getRelative(d.getFacing());
        if (!Objects.equals(ownerAt(b), ownerAt(target))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onGrow(StructureGrowEvent e) {
        UUID owner = ownerAt(e.getLocation());
        e.getBlocks().removeIf(s -> !Objects.equals(owner, ownerAt(s.getLocation())));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) {
        Location a = e.getSource().getLocation();
        Location b = e.getDestination().getLocation();
        if (a == null || b == null) return;
        if (!Objects.equals(ownerAt(a), ownerAt(b))) e.setCancelled(true);
    }

    // ---------- 이동 / 출입 ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;
        if ((from.getBlockX() >> 4) == (to.getBlockX() >> 4)
                && (from.getBlockZ() >> 4) == (to.getBlockZ() >> 4)
                && from.getWorld() == to.getWorld()) return;

        Player p = e.getPlayer();
        Territory tt = lands.at(to);
        Territory ft = lands.at(from);
        if (tt == ft) return;

        if (tt != null && !tt.flag("entry") && !p.hasPermission(BYPASS) && !tt.isTrusted(p.getUniqueId())) {
            e.setCancelled(true);
            p.sendActionBar(Component.text("이 영토는 출입이 제한되어 있습니다.", NamedTextColor.RED));
            return;
        }
        if (tt != null) {
            p.sendActionBar(Component.text("영토: " + tt.name + " (" + LandManager.nameOf(tt.owner) + ")", NamedTextColor.GREEN));
        } else if (ft != null) {
            p.sendActionBar(Component.text("영토를 벗어났습니다.", NamedTextColor.GRAY));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Location to = e.getTo();
        if (to == null) return;
        Territory t = lands.at(to);
        Player p = e.getPlayer();
        if (t != null && !t.flag("entry") && !p.hasPermission(BYPASS) && !t.isTrusted(p.getUniqueId())) {
            e.setCancelled(true);
            p.sendActionBar(Component.text("이 영토는 출입이 제한되어 있습니다.", NamedTextColor.RED));
        }
    }

    // ---------- 접속 / 종료 ----------
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!p.isOnline()) return;
            for (Territory t : lands.ownedBy(p.getUniqueId())) {
                if (t.unpaidDays > 0) {
                    p.sendMessage(Component.text("[영토] '" + t.name + "' 세금이 " + t.unpaidDays + "일 밀렸습니다. "
                            + lands.graceDays() + "일이 되면 영토가 해제됩니다. 입금해 주세요.", NamedTextColor.RED));
                }
            }
        }, 40L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { lastMsg.remove(e.getPlayer().getUniqueId()); }
}
