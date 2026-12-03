package com.example.simplebank;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class LandCommand implements CommandExecutor, TabCompleter {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final Map<String, String> FLAG_NAMES = new LinkedHashMap<>();
    static {
        FLAG_NAMES.put("pvp", "pvp");
        FLAG_NAMES.put("폭발", "explosion");
        FLAG_NAMES.put("몹", "mobspawn");
        FLAG_NAMES.put("출입", "entry");
    }
    private static final Map<String, String> FLAG_LABEL = Map.of(
            "pvp", "PvP", "explosion", "폭발", "mobspawn", "적대 몹 스폰", "entry", "외부인 출입");

    private final BankPlugin plugin;
    private final LandManager lands;
    private final Map<UUID, LandManager.Key> abandon = new HashMap<>();
    private final Map<UUID, Long> abandonTime = new HashMap<>();
    private final Map<UUID, Long> homeUsed = new HashMap<>();

    public LandCommand(BankPlugin plugin, LandManager lands) {
        this.plugin = plugin;
        this.lands = lands;
    }

    private void say(CommandSender s, String text, NamedTextColor c) {
        s.sendMessage(Component.text("[영토] ", NamedTextColor.GOLD).append(Component.text(text, c)));
    }

    private void ok(CommandSender s, String t) { say(s, t, NamedTextColor.GREEN); }
    private void err(CommandSender s, String t) { say(s, t, NamedTextColor.RED); }
    private void info(CommandSender s, String t) { say(s, t, NamedTextColor.WHITE); }

    private void help(CommandSender s) {
        String[] lines = {
                "/영토 구매 <이름> - 지금 서 있는 청크를 점령 (" + BankPlugin.money(lands.priceCents()) + ")",
                "/영토 정보 - 서 있는 영토 정보",
                "/영토 목록 - 내 영토 목록",
                "/영토 포기 - 영토 포기 (" + lands.refundPercent() + "% 환급)",
                "/영토 신뢰 <닉> [전체] / 신뢰해제 <닉> [전체]",
                "/영토 설정 <pvp|폭발|몹|출입> <켬|끔>",
                "/영토 이름 <새이름>",
                "/영토 홈 [이름] / 홈설정",
                "/영토 경계 - 청크 경계 표시"
        };
        for (String l : lines) s.sendMessage(Component.text(l, NamedTextColor.YELLOW));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있습니다.");
            return true;
        }
        if (a.length == 0) { help(p); return true; }

        switch (a[0]) {
            case "구매", "점령" -> buy(p, a);
            case "정보" -> showInfo(p);
            case "목록" -> list(p);
            case "포기" -> giveUp(p, a);
            case "신뢰" -> trust(p, a, true);
            case "신뢰해제" -> trust(p, a, false);
            case "설정" -> setFlag(p, a);
            case "이름" -> rename(p, a);
            case "홈" -> home(p, a);
            case "홈설정" -> setHome(p);
            case "경계" -> border(p);
            case "관리" -> admin(p, a);
            default -> help(p);
        }
        return true;
    }

    // ---------- 구매 ----------
    private void buy(Player p, String[] a) {
        if (a.length < 2) { err(p, "사용법: /영토 구매 <이름>"); return; }
        String name = String.join(" ", Arrays.copyOfRange(a, 1, a.length));
        String e = lands.claim(p, name);
        if (e != null) { err(p, e); return; }
        ok(p, "'" + name.trim() + "' 영토를 점령했습니다! (-" + BankPlugin.money(lands.priceCents())
                + ", 하루 유지세 " + BankPlugin.money(lands.taxCents()) + ")");
    }

    // ---------- 정보 ----------
    private void showInfo(Player p) {
        Territory t = lands.at(p.getLocation());
        if (t == null) {
            info(p, "여기는 주인 없는 땅입니다. 점령 가격: " + BankPlugin.money(lands.priceCents()));
            return;
        }
        String biome;
        try {
            biome = p.getLocation().getBlock().getBiome().getKey().getKey();
        } catch (Exception ex) {
            biome = "알 수 없음";
        }
        String since = DATE.format(Instant.ofEpochMilli(t.acquiredAt).atZone(ZoneId.systemDefault()));
        info(p, "이름: " + t.name);
        info(p, "주인: " + LandManager.nameOf(t.owner));
        info(p, "위치: " + t.world + " 청크 (" + t.cx + ", " + t.cz + ")");
        info(p, "바이옴: " + biome);
        info(p, "소유 시작: " + since);
        if (t.unpaidDays > 0) info(p, "세금 미납: " + t.unpaidDays + "일");
        if (t.isTrusted(p.getUniqueId())) {
            StringBuilder sb = new StringBuilder();
            for (UUID u : t.trusted) sb.append(LandManager.nameOf(u)).append(' ');
            info(p, "신뢰: " + (sb.length() == 0 ? "없음" : sb.toString().trim()));
            StringBuilder f = new StringBuilder();
            for (Map.Entry<String, String> e : FLAG_NAMES.entrySet()) {
                f.append(e.getKey()).append('=').append(t.flag(e.getValue()) ? "켬" : "끔").append("  ");
            }
            info(p, "설정: " + f.toString().trim());
        }
    }

    // ---------- 목록 ----------
    private void list(Player p) {
        List<Territory> mine = lands.ownedBy(p.getUniqueId());
        if (mine.isEmpty()) { info(p, "가진 영토가 없습니다."); return; }
        info(p, "내 영토 " + mine.size() + "개 (하루 세금 " + BankPlugin.money(lands.taxCents() * mine.size()) + ")");
        for (Territory t : mine) {
            String extra = t.unpaidDays > 0 ? " [미납 " + t.unpaidDays + "일]" : "";
            p.sendMessage(Component.text(" - " + t.name + "  (" + t.world + " " + t.cx + ", " + t.cz + ")" + extra,
                    t.unpaidDays > 0 ? NamedTextColor.RED : NamedTextColor.GRAY));
        }
    }

    // ---------- 포기 ----------
    private void giveUp(Player p, String[] a) {
        Territory t = lands.at(p.getLocation());
        if (t == null || !t.owner.equals(p.getUniqueId())) { err(p, "내 영토 위에서만 포기할 수 있습니다."); return; }
        LandManager.Key k = new LandManager.Key(t.world, t.cx, t.cz);
        long now = System.currentTimeMillis();
        if (a.length >= 2 && a[1].equals("확인")) {
            Long at = abandonTime.get(p.getUniqueId());
            if (at == null || now - at > 30_000 || !k.equals(abandon.get(p.getUniqueId()))) {
                err(p, "먼저 /영토 포기 를 입력하세요.");
                return;
            }
            abandon.remove(p.getUniqueId());
            abandonTime.remove(p.getUniqueId());
            long back = lands.release(t, true);
            ok(p, "'" + t.name + "' 영토를 포기했습니다. 환급: " + BankPlugin.money(back));
            return;
        }
        abandon.put(p.getUniqueId(), k);
        abandonTime.put(p.getUniqueId(), now);
        long back = lands.priceCents() * lands.refundPercent() / 100;
        err(p, "정말 '" + t.name + "' 영토를 포기할까요? 환급 " + BankPlugin.money(back)
                + ". 30초 안에 /영토 포기 확인 을 입력하세요.");
    }

    // ---------- 신뢰 ----------
    private OfflinePlayer findPlayer(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        return Bukkit.getOfflinePlayerIfCached(name);
    }

    private void trust(Player p, String[] a, boolean add) {
        if (a.length < 2) { err(p, "사용법: /영토 " + (add ? "신뢰" : "신뢰해제") + " <닉> [전체]"); return; }
        OfflinePlayer target = findPlayer(a[1]);
        if (target == null) { err(p, "'" + a[1] + "' 플레이어를 찾을 수 없습니다. (서버에 접속한 적이 있어야 합니다)"); return; }
        if (target.getUniqueId().equals(p.getUniqueId())) { err(p, "자기 자신은 지정할 수 없습니다."); return; }

        List<Territory> targets = new ArrayList<>();
        if (a.length >= 3 && a[2].equals("전체")) {
            targets.addAll(lands.ownedBy(p.getUniqueId()));
        } else {
            Territory t = lands.at(p.getLocation());
            if (t == null || !t.owner.equals(p.getUniqueId())) { err(p, "내 영토 위에서 사용하거나 끝에 '전체'를 붙이세요."); return; }
            targets.add(t);
        }
        if (targets.isEmpty()) { err(p, "가진 영토가 없습니다."); return; }
        for (Territory t : targets) {
            if (add) t.trusted.add(target.getUniqueId()); else t.trusted.remove(target.getUniqueId());
        }
        lands.save();
        ok(p, (target.getName() == null ? a[1] : target.getName()) + " 님을 " + targets.size() + "개 영토에서 "
                + (add ? "신뢰했습니다." : "신뢰 해제했습니다."));
    }

    // ---------- 설정 ----------
    private void setFlag(Player p, String[] a) {
        Territory t = lands.at(p.getLocation());
        if (t == null || !t.owner.equals(p.getUniqueId())) { err(p, "내 영토 위에서만 설정할 수 있습니다."); return; }
        if (a.length < 3 || !FLAG_NAMES.containsKey(a[1]) || !(a[2].equals("켬") || a[2].equals("끔"))) {
            err(p, "사용법: /영토 설정 <pvp|폭발|몹|출입> <켬|끔>");
            return;
        }
        String key = FLAG_NAMES.get(a[1]);
        boolean on = a[2].equals("켬");
        t.flags.put(key, on);
        lands.save();
        ok(p, FLAG_LABEL.get(key) + " : " + (on ? "켬" : "끔"));
    }

    // ---------- 이름 ----------
    private void rename(Player p, String[] a) {
        Territory t = lands.at(p.getLocation());
        if (t == null || !t.owner.equals(p.getUniqueId())) { err(p, "내 영토 위에서만 바꿀 수 있습니다."); return; }
        if (a.length < 2) { err(p, "사용법: /영토 이름 <새이름>"); return; }
        String name = String.join(" ", Arrays.copyOfRange(a, 1, a.length)).trim();
        String e = lands.validateName(name);
        if (e != null) { err(p, e); return; }
        Territory dup = lands.byName(p.getUniqueId(), name);
        if (dup != null && dup != t) { err(p, "같은 이름의 영토가 이미 있습니다."); return; }
        t.name = name;
        lands.save();
        ok(p, "영토 이름을 '" + name + "' (으)로 바꿨습니다.");
    }

    // ---------- 홈 ----------
    private void setHome(Player p) {
        Territory t = lands.at(p.getLocation());
        if (t == null || !t.owner.equals(p.getUniqueId())) { err(p, "내 영토 위에서만 설정할 수 있습니다."); return; }
        Location l = p.getLocation();
        t.hasHome = true;
        t.hx = l.getX();
        t.hy = l.getY();
        t.hz = l.getZ();
        t.hyaw = l.getYaw();
        t.hpitch = l.getPitch();
        lands.save();
        ok(p, "이 영토의 홈을 설정했습니다.");
    }

    private void home(Player p, String[] a) {
        List<Territory> mine = lands.ownedBy(p.getUniqueId());
        if (mine.isEmpty()) { err(p, "가진 영토가 없습니다."); return; }
        Territory t;
        if (a.length >= 2) {
            String name = String.join(" ", Arrays.copyOfRange(a, 1, a.length)).trim();
            t = lands.byName(p.getUniqueId(), name);
            if (t == null) { err(p, "'" + name + "' 영토를 찾을 수 없습니다."); return; }
        } else {
            t = null;
            for (Territory x : mine) if (x.hasHome) { t = x; break; }
            if (t == null) t = mine.get(0);
        }
        World w = Bukkit.getWorld(t.world);
        if (w == null) { err(p, "월드를 찾을 수 없습니다."); return; }

        long now = System.currentTimeMillis();
        long cd = lands.homeCooldown() * 1000L;
        Long last = homeUsed.get(p.getUniqueId());
        if (last != null && now - last < cd) {
            err(p, "잠시 후 다시 사용하세요. (" + ((cd - (now - last)) / 1000 + 1) + "초)");
            return;
        }
        Location dest;
        if (t.hasHome) {
            dest = new Location(w, t.hx, t.hy, t.hz, t.hyaw, t.hpitch);
        } else {
            int bx = t.cx * 16 + 8;
            int bz = t.cz * 16 + 8;
            dest = new Location(w, bx + 0.5, w.getHighestBlockYAt(bx, bz) + 1, bz + 0.5);
        }
        homeUsed.put(p.getUniqueId(), now);
        p.teleportAsync(dest);
        ok(p, "'" + t.name + "' 영토로 이동합니다.");
    }

    // ---------- 경계 ----------
    private void border(Player p) {
        final World w = p.getWorld();
        final int cx = p.getLocation().getBlockX() >> 4;
        final int cz = p.getLocation().getBlockZ() >> 4;
        final double x0 = cx * 16.0;
        final double z0 = cz * 16.0;
        final double x1 = x0 + 16.0;
        final double z1 = z0 + 16.0;
        ok(p, "청크 경계를 10초간 표시합니다.");
        new BukkitRunnable() {
            int ticks = 0;
            @Override
            public void run() {
                if (!p.isOnline() || p.getWorld() != w || ticks++ >= 20) { cancel(); return; }
                double y = p.getLocation().getY();
                for (double dy = -1; dy <= 3; dy += 2) {
                    for (double i = 0; i <= 16; i += 2) {
                        p.spawnParticle(Particle.END_ROD, x0 + i, y + dy, z0, 1, 0, 0, 0, 0);
                        p.spawnParticle(Particle.END_ROD, x0 + i, y + dy, z1, 1, 0, 0, 0, 0);
                        p.spawnParticle(Particle.END_ROD, x0, y + dy, z0 + i, 1, 0, 0, 0, 0);
                        p.spawnParticle(Particle.END_ROD, x1, y + dy, z0 + i, 1, 0, 0, 0, 0);
                    }
                }
            }
        }.runTaskTimer(plugin, 0L, 10L);
    }

    // ---------- 관리자 ----------
    private void admin(Player p, String[] a) {
        if (!p.hasPermission("simplebank.admin")) { err(p, "권한이 없습니다."); return; }
        if (a.length < 2) { err(p, "사용법: /영토 관리 <강제해제|통계>"); return; }
        switch (a[1]) {
            case "강제해제" -> {
                Territory t = lands.at(p.getLocation());
                if (t == null) { err(p, "주인 있는 영토 위에서 사용하세요."); return; }
                lands.release(t, false);
                ok(p, "'" + t.name + "' (" + LandManager.nameOf(t.owner) + ") 영토를 강제로 해제했습니다. (환급 없음)");
            }
            case "통계" -> {
                Set<UUID> owners = new HashSet<>();
                for (Territory t : lands.all()) owners.add(t.owner);
                info(p, "전체 영토: " + lands.all().size() + "개, 소유자: " + owners.size() + "명");
                info(p, "누적 징수 세금: " + BankPlugin.money(lands.taxCollectedCents()));
            }
            default -> err(p, "사용법: /영토 관리 <강제해제|통계>");
        }
    }

    // ---------- 탭 완성 ----------
    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            out.addAll(List.of("구매", "정보", "목록", "포기", "신뢰", "신뢰해제", "설정", "이름", "홈", "홈설정", "경계"));
            if (s.hasPermission("simplebank.admin")) out.add("관리");
        } else if (a.length == 2) {
            switch (a[0]) {
                case "신뢰", "신뢰해제" -> { for (Player pl : Bukkit.getOnlinePlayers()) out.add(pl.getName()); }
                case "설정" -> out.addAll(FLAG_NAMES.keySet());
                case "포기" -> out.add("확인");
                case "관리" -> out.addAll(List.of("강제해제", "통계"));
                case "홈" -> {
                    if (s instanceof Player p) for (Territory t : lands.ownedBy(p.getUniqueId())) out.add(t.name);
                }
                default -> { }
            }
        } else if (a.length == 3) {
            if (a[0].equals("설정")) out.addAll(List.of("켬", "끔"));
            if (a[0].equals("신뢰") || a[0].equals("신뢰해제")) out.add("전체");
        }
        String prefix = a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out;
    }
}
