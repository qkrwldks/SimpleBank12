package com.example.simplebank;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.*;

public class LandManager {

    public record Key(String world, int x, int z) { }

    private final BankPlugin plugin;
    private final Map<Key, Territory> map = new HashMap<>();
    private final File file;
    private BukkitTask taxTask;
    private long taxCollectedCents = 0;

    public LandManager(BankPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "territories.yml");
        load();
    }

    // ---------- 설정값 ----------
    public long priceCents() { return Math.round(plugin.getConfig().getDouble("land.price-usd", 32) * 100); }
    public long taxCents() { return Math.round(plugin.getConfig().getDouble("land.tax-per-day-usd", 1) * 100); }
    public int graceDays() { return Math.max(1, plugin.getConfig().getInt("land.tax-grace-days", 7)); }
    public int refundPercent() { return Math.min(100, Math.max(0, plugin.getConfig().getInt("land.refund-percent", 50))); }
    public int maxPerPlayer() { return plugin.getConfig().getInt("land.max-per-player", 0); }
    public int homeCooldown() { return Math.max(0, plugin.getConfig().getInt("land.home-cooldown-seconds", 10)); }
    public long taxCollectedCents() { return taxCollectedCents; }

    // ---------- 조회 ----------
    public Key keyOf(Location l) {
        return new Key(l.getWorld().getName(), l.getBlockX() >> 4, l.getBlockZ() >> 4);
    }

    public Territory at(Location l) {
        if (l == null || l.getWorld() == null) return null;
        return map.get(keyOf(l));
    }

    public Territory at(Block b) {
        return map.get(new Key(b.getWorld().getName(), b.getX() >> 4, b.getZ() >> 4));
    }

    public Territory at(String world, int cx, int cz) { return map.get(new Key(world, cx, cz)); }

    public Collection<Territory> all() { return map.values(); }

    public List<Territory> ownedBy(UUID id) {
        List<Territory> out = new ArrayList<>();
        for (Territory t : map.values()) if (t.owner.equals(id)) out.add(t);
        out.sort(Comparator.comparingLong(t -> t.createdAt));
        return out;
    }

    public Territory byName(UUID owner, String name) {
        for (Territory t : map.values()) {
            if (t.owner.equals(owner) && t.name.equalsIgnoreCase(name)) return t;
        }
        return null;
    }

    public static String nameOf(UUID id) {
        OfflinePlayer op = Bukkit.getOfflinePlayer(id);
        String n = op.getName();
        return n == null ? id.toString().substring(0, 8) : n;
    }

    // ---------- 이름 검증 ----------
    public String validateName(String name) {
        if (name == null) return "이름을 입력하세요.";
        name = name.trim();
        if (name.length() < 2 || name.length() > 16) return "이름은 2~16자여야 합니다.";
        if (!name.matches("[가-힣A-Za-z0-9_ ]+")) return "이름에는 한글, 영문, 숫자, 밑줄(_), 공백만 쓸 수 있습니다.";
        String lower = name.toLowerCase(Locale.ROOT);
        for (String w : plugin.getConfig().getStringList("land.blocked-words")) {
            if (!w.isBlank() && lower.contains(w.toLowerCase(Locale.ROOT))) return "사용할 수 없는 단어가 포함되어 있습니다.";
        }
        return null;
    }

    // ---------- 점령 ----------
    /** 성공하면 null, 실패하면 사유 문자열. */
    public String claim(Player p, String name) {
        name = name == null ? "" : name.trim();
        String err = validateName(name);
        if (err != null) return err;

        Location loc = p.getLocation();
        if (plugin.getConfig().getStringList("land.blocked-worlds").contains(loc.getWorld().getName())) {
            return "이 월드에서는 영토를 점령할 수 없습니다.";
        }
        Key k = keyOf(loc);
        Territory ex = map.get(k);
        if (ex != null) {
            return ex.owner.equals(p.getUniqueId()) ? "이미 내 영토입니다." : "이미 " + nameOf(ex.owner) + " 님의 영토입니다.";
        }
        if (byName(p.getUniqueId(), name) != null) return "같은 이름의 영토가 이미 있습니다.";
        int max = maxPerPlayer();
        if (max > 0 && ownedBy(p.getUniqueId()).size() >= max) return "영토는 최대 " + max + "개까지 가질 수 있습니다.";

        long price = priceCents();
        if (!plugin.withdrawCents(p.getUniqueId(), price)) {
            return "잔고가 부족합니다. (필요: " + BankPlugin.money(price) + ")";
        }
        Territory t = new Territory();
        t.world = k.world();
        t.cx = k.x();
        t.cz = k.z();
        t.owner = p.getUniqueId();
        t.name = name;
        t.createdAt = System.currentTimeMillis();
        t.acquiredAt = t.createdAt;
        t.lastTaxDay = LocalDate.now().toEpochDay();
        map.put(k, t);
        save();
        return null;
    }

    /** 영토 해제. refund 가 true 면 환급. 이 영토의 주인에게 환급된 센트를 반환. */
    public long release(Territory t, boolean refund) {
        map.remove(new Key(t.world, t.cx, t.cz));
        long back = 0;
        if (refund) {
            back = priceCents() * refundPercent() / 100;
            if (back > 0) plugin.depositCents(t.owner, back);
        }
        save();
        return back;
    }

    // ---------- 세금 ----------
    public void start() {
        // 10분마다 검사 (자정이 지나면 하루치 세금 징수)
        taxTask = Bukkit.getScheduler().runTaskTimer(plugin, this::collectTax, 20L * 30, 20L * 60 * 10);
    }

    public void stop() {
        if (taxTask != null) taxTask.cancel();
    }

    public void collectTax() {
        long today = LocalDate.now().toEpochDay();
        long tax = taxCents();
        boolean changed = false;
        List<Territory> release = new ArrayList<>();

        for (Territory t : new ArrayList<>(map.values())) {
            long missed = today - t.lastTaxDay;
            if (missed <= 0) continue;
            changed = true;
            if (tax <= 0) { t.lastTaxDay = today; continue; }
            for (long i = 0; i < missed; i++) {
                if (plugin.withdrawCents(t.owner, tax)) {
                    taxCollectedCents += tax;
                    t.unpaidDays = 0;
                    t.lastTaxDay++;
                } else {
                    t.unpaidDays++;
                    t.lastTaxDay++;
                    if (t.unpaidDays >= graceDays()) { release.add(t); break; }
                }
            }
            t.lastTaxDay = today;
        }
        for (Territory t : release) {
            map.remove(new Key(t.world, t.cx, t.cz));
            Bukkit.getLogger().info("[SimpleBank] 세금 미납으로 영토 해제: " + t.name + " (" + nameOf(t.owner) + ")");
            Player p = Bukkit.getPlayer(t.owner);
            if (p != null) p.sendMessage(net.kyori.adventure.text.Component.text(
                    "[영토] 세금을 " + graceDays() + "일 이상 내지 못해 '" + t.name + "' 영토가 해제되었습니다.",
                    net.kyori.adventure.text.format.NamedTextColor.RED));
        }
        if (changed) save();
    }

    // ---------- 저장 / 불러오기 ----------
    private void load() {
        if (!file.exists()) return;
        YamlConfiguration c = YamlConfiguration.loadConfiguration(file);
        taxCollectedCents = c.getLong("stats.tax");
        ConfigurationSection sec = c.getConfigurationSection("t");
        if (sec == null) return;
        for (String idx : sec.getKeys(false)) {
            try {
                ConfigurationSection s = sec.getConfigurationSection(idx);
                if (s == null) continue;
                Territory t = new Territory();
                t.world = s.getString("world");
                t.cx = s.getInt("cx");
                t.cz = s.getInt("cz");
                t.owner = UUID.fromString(s.getString("owner", ""));
                t.name = s.getString("name", "");
                t.createdAt = s.getLong("created");
                t.acquiredAt = s.getLong("acquired", t.createdAt);
                t.lastTaxDay = s.getLong("last-tax-day", LocalDate.now().toEpochDay());
                t.unpaidDays = s.getInt("unpaid");
                for (String u : s.getStringList("trusted")) {
                    try { t.trusted.add(UUID.fromString(u)); } catch (IllegalArgumentException ignored) { }
                }
                ConfigurationSection f = s.getConfigurationSection("flags");
                if (f != null) for (String key : f.getKeys(false)) t.flags.put(key, f.getBoolean(key));
                t.hasHome = s.getBoolean("home.set");
                if (t.hasHome) {
                    t.hx = s.getDouble("home.x");
                    t.hy = s.getDouble("home.y");
                    t.hz = s.getDouble("home.z");
                    t.hyaw = (float) s.getDouble("home.yaw");
                    t.hpitch = (float) s.getDouble("home.pitch");
                }
                if (t.world != null) map.put(new Key(t.world, t.cx, t.cz), t);
            } catch (Exception ex) {
                plugin.getLogger().warning("territories.yml 항목을 건너뜁니다: " + idx);
            }
        }
    }

    public void save() {
        YamlConfiguration c = new YamlConfiguration();
        c.set("stats.tax", taxCollectedCents);
        int i = 0;
        for (Territory t : map.values()) {
            String b = "t." + (i++) + ".";
            c.set(b + "world", t.world);
            c.set(b + "cx", t.cx);
            c.set(b + "cz", t.cz);
            c.set(b + "owner", t.owner.toString());
            c.set(b + "name", t.name);
            c.set(b + "created", t.createdAt);
            c.set(b + "acquired", t.acquiredAt);
            c.set(b + "last-tax-day", t.lastTaxDay);
            c.set(b + "unpaid", t.unpaidDays);
            List<String> tr = new ArrayList<>();
            for (UUID u : t.trusted) tr.add(u.toString());
            c.set(b + "trusted", tr);
            for (Map.Entry<String, Boolean> e : t.flags.entrySet()) c.set(b + "flags." + e.getKey(), e.getValue());
            c.set(b + "home.set", t.hasHome);
            if (t.hasHome) {
                c.set(b + "home.x", t.hx);
                c.set(b + "home.y", t.hy);
                c.set(b + "home.z", t.hz);
                c.set(b + "home.yaw", (double) t.hyaw);
                c.set(b + "home.pitch", (double) t.hpitch);
            }
        }
        try {
            plugin.getDataFolder().mkdirs();
            File tmp = new File(plugin.getDataFolder(), "territories.yml.tmp");
            c.save(tmp);
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            plugin.getLogger().severe("territories.yml 저장 실패: " + ex.getMessage());
        }
    }
}
