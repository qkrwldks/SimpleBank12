package com.example.simplebank;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

public class BankPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int BLOCK_VALUE = 9; // 다이아 블록 1개 = 9달러

    private final Map<UUID, Account> accounts = new HashMap<>();
    private final List<String> listed = new CopyOnWriteArrayList<>();
    private File accountsFile;
    private Objective objective;
    private PriceService prices;
    private long feesCents = 0;
    private boolean koreanColors;
    private LandManager lands;

    private static class DepositHolder implements InventoryHolder {
        Inventory inv;
        @Override public @NotNull Inventory getInventory() { return inv; }
    }

    private static class WithdrawHolder implements InventoryHolder {
        Inventory inv;
        @Override public @NotNull Inventory getInventory() { return inv; }
    }

    // ================= 활성화 / 비활성화 =================
    @Override
    public void onEnable() {
        var cfg = getConfig();
        cfg.addDefault("coins", List.of("BTC", "ETH", "BNB", "SOL", "XRP", "DOGE", "ADA", "TRX", "AVAX", "LINK", "DOT", "LTC"));
        cfg.addDefault("fee-percent", 1.0);
        cfg.addDefault("min-order-usd", 1.0);
        cfg.addDefault("price-api", "https://data-api.binance.vision");
        cfg.addDefault("price-interval-seconds", 5);
        cfg.addDefault("price-stale-seconds", 20);
        cfg.addDefault("korean-colors", false);
        cfg.addDefault("alert.enabled", true);
        cfg.addDefault("alert.threshold-percent", 3.0);
        cfg.addDefault("alert.window-minutes", 5);
        cfg.addDefault("limits.daily-withdraw-usd", 0);
        cfg.addDefault("limits.max-invest-usd", 0);
        cfg.addDefault("land.price-usd", 32);
        cfg.addDefault("land.tax-per-day-usd", 1);
        cfg.addDefault("land.tax-grace-days", 7);
        cfg.addDefault("land.refund-percent", 50);
        cfg.addDefault("land.max-per-player", 0);
        cfg.addDefault("land.blocked-worlds", new ArrayList<String>());
        cfg.addDefault("land.blocked-words", new ArrayList<String>());
        cfg.addDefault("land.home-cooldown-seconds", 10);
        cfg.options().copyDefaults(true);
        saveConfig();

        koreanColors = cfg.getBoolean("korean-colors");
        for (String c : cfg.getStringList("coins")) {
            String u = c.trim().toUpperCase(Locale.ROOT);
            if (!u.isEmpty() && !listed.contains(u)) listed.add(u);
        }

        load();
        lands = new LandManager(this);

        var board = Bukkit.getScoreboardManager().getMainScoreboard();
        objective = board.getObjective("bank");
        if (objective != null) objective.unregister();
        objective = board.registerNewObjective("bank", Criteria.DUMMY, Component.empty());
        objective.setDisplaySlot(DisplaySlot.BELOW_NAME);

        prices = new PriceService(getLogger(),
                cfg.getString("price-api", "https://data-api.binance.vision").replaceAll("/+$", ""),
                Math.max(2, cfg.getInt("price-interval-seconds", 5)),
                Math.max(5, cfg.getInt("price-stale-seconds", 20)),
                cfg.getBoolean("alert.enabled", true),
                cfg.getDouble("alert.threshold-percent", 3.0),
                cfg.getInt("alert.window-minutes", 5),
                () -> new ArrayList<>(listed),
                alert -> Bukkit.getScheduler().runTask(this, () -> broadcastAlert(alert)));
        prices.start();

        getCommand("bank").setExecutor(this);
        getCommand("bank").setTabCompleter(this);
        CoinCommand coin = new CoinCommand(this);
        getCommand("coin").setExecutor(coin);
        getCommand("coin").setTabCompleter(coin);
        Bukkit.getPluginManager().registerEvents(this, this);
        LandCommand landCmd = new LandCommand(this, lands);
        getCommand("land").setExecutor(landCmd);
        getCommand("land").setTabCompleter(landCmd);
        Bukkit.getPluginManager().registerEvents(new LandListener(this, lands), this);
        lands.start();

        for (Player p : Bukkit.getOnlinePlayers()) updateDisplay(p);
    }

    @Override
    public void onDisable() {
        if (prices != null) prices.stop();
        for (Player p : Bukkit.getOnlinePlayers()) {
            Inventory top = p.getOpenInventory().getTopInventory();
            if (top.getHolder() instanceof DepositHolder) processDeposit(p, top);
        }
        save();
        if (lands != null) { lands.stop(); lands.save(); }
        if (objective != null) objective.unregister();
    }

    // ================= CoinCommand 에서 쓰는 공개 메서드 =================
    public Account account(UUID id) { return accounts.computeIfAbsent(id, k -> new Account()); }
    public Map<UUID, Account> accounts() { return accounts; }
    public List<String> listed() { return listed; }
    public PriceService prices() { return prices; }
    public LandManager lands() { return lands; }

    // ---- 영토 시스템에서 쓰는 돈 처리 (센트 단위, UUID 기준) ----
    public boolean hasCents(UUID id, long c) { return account(id).cents >= c; }

    public boolean withdrawCents(UUID id, long c) {
        Account a = account(id);
        if (c < 0 || a.cents < c) return false;
        a.cents -= c;
        refreshDisplay(id);
        return true;
    }

    public void depositCents(UUID id, long c) {
        if (c <= 0) return;
        account(id).cents += c;
        refreshDisplay(id);
    }

    public void refreshDisplay(UUID id) {
        Player p = Bukkit.getPlayer(id);
        if (p != null && objective != null) updateDisplay(p);
    }

    public long feesCents() { return feesCents; }
    public void addFees(long c) { feesCents += c; }

    public long minOrderCents() { return Math.round(getConfig().getDouble("min-order-usd", 1.0) * 100.0); }
    public long maxInvestCents() { return getConfig().getLong("limits.max-invest-usd", 0) * 100; }

    public double feeRate(Player p) {
        if (p.hasPermission("simplebank.fee.zero")) return 0.0;
        return Math.max(0.0, getConfig().getDouble("fee-percent", 1.0)) / 100.0;
    }

    public long coinValueCents(Account a) {
        double sum = 0;
        for (Map.Entry<String, Account.Position> e : a.holdings.entrySet()) {
            PriceService.Quote q = prices.last(e.getKey());
            sum += q != null ? e.getValue().qty * q.price() * 100.0 : e.getValue().cost;
        }
        return Math.round(sum);
    }

    public long totalAssetsCents(Account a) { return a.cents + coinValueCents(a); }

    public void addCoin(String coin) {
        if (!listed.contains(coin)) listed.add(coin);
        getConfig().set("coins", new ArrayList<>(listed));
        saveConfig();
        prices.refreshNow();
    }

    public void removeCoin(String coin) {
        listed.remove(coin);
        getConfig().set("coins", new ArrayList<>(listed));
        saveConfig();
    }

    public TextColor signColor(double v) {
        if (v > 0) return koreanColors ? NamedTextColor.RED : NamedTextColor.GREEN;
        if (v < 0) return koreanColors ? TextColor.color(0x5599FF) : NamedTextColor.RED;
        return NamedTextColor.GRAY;
    }

    // ================= 포맷 =================
    public static String money(long cents) {
        return String.format(Locale.US, "%s$%,.2f", cents < 0 ? "-" : "", Math.abs(cents) / 100.0);
    }

    public static String signedMoney(long cents) {
        return String.format(Locale.US, "%s$%,.2f", cents < 0 ? "-" : "+", Math.abs(cents) / 100.0);
    }

    public static String priceFmt(double p) {
        if (p >= 100) return String.format(Locale.US, "%,.2f", p);
        if (p >= 1) return String.format(Locale.US, "%,.4f", p);
        if (p >= 0.01) return String.format(Locale.US, "%.6f", p);
        return String.format(Locale.US, "%.8f", p);
    }

    public static String qtyFmt(double q) {
        return new BigDecimal(q).setScale(8, RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }

    // ================= /bank 명령어 =================
    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command cmd,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있습니다.");
            return true;
        }
        String sub = args.length >= 1 ? args[0] : "";

        if (sub.equalsIgnoreCase("deposit") || sub.equals("입금")) {
            openDepositGui(p);

        } else if (sub.equalsIgnoreCase("withdraw") || sub.equals("출금")) {
            if (args.length == 1) {
                openWithdrawGui(p);
            } else if (args[1].equalsIgnoreCase("all") || args[1].equals("전부")) {
                withdraw(p, account(p.getUniqueId()).cents / 100);
            } else {
                try {
                    withdraw(p, Long.parseLong(args[1].replace(",", "")));
                } catch (NumberFormatException ex) {
                    p.sendMessage(Component.text("숫자를 입력해 주세요. 예) /은행 출금 100", NamedTextColor.RED));
                }
            }

        } else if (sub.equalsIgnoreCase("balance") || sub.equals("잔고")) {
            Account a = account(p.getUniqueId());
            long coins = coinValueCents(a);
            p.sendMessage(Component.text("현금 " + money(a.cents) + "  |  코인 평가 " + money(coins)
                    + "  |  총 자산 " + money(a.cents + coins), NamedTextColor.GREEN));

        } else {
            p.sendMessage(Component.text("/은행 입금, /은행 출금 [금액|전부], /은행 잔고  |  코인: /코인", NamedTextColor.YELLOW));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender s, @NotNull Command c,
                                      @NotNull String a, @NotNull String[] args) {
        if (args.length == 1) return List.of("deposit", "withdraw", "balance", "입금", "출금", "잔고");
        if (args.length == 2 && (args[0].equalsIgnoreCase("withdraw") || args[0].equals("출금")))
            return List.of("전부", "1", "10", "100");
        return List.of();
    }

    // ================= 입금 GUI =================
    private void openDepositGui(Player p) {
        DepositHolder holder = new DepositHolder();
        Inventory inv = Bukkit.createInventory(holder, 27, Component.text("은행 입금"));
        holder.inv = inv;

        ItemStack pane = named(Material.GRAY_STAINED_GLASS_PANE, Component.text(" "), List.of());
        for (int i = 0; i < 9; i++) inv.setItem(i, pane);

        inv.setItem(4, named(Material.DIAMOND,
                Component.text("1달러 = 1다이아", NamedTextColor.AQUA),
                List.of(Component.text("다이아 블록 1개 = 9달러", NamedTextColor.AQUA),
                        Component.text("아래 공간에 넣어주세요", NamedTextColor.GRAY),
                        Component.text("창을 닫으면 입금됩니다", NamedTextColor.GRAY))));

        p.openInventory(inv);
    }

    @EventHandler
    public void onDepositClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof DepositHolder)) return;
        if (e.getClickedInventory() == e.getView().getTopInventory() && e.getSlot() < 9) {
            e.setCancelled(true);
        }
        if (e.getAction() == InventoryAction.COLLECT_TO_CURSOR) e.setCancelled(true);
    }

    @EventHandler
    public void onDepositDrag(InventoryDragEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof DepositHolder)) return;
        for (int slot : e.getRawSlots()) {
            if (slot < 9) { e.setCancelled(true); return; }
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        if (!(e.getInventory().getHolder() instanceof DepositHolder)) return;
        processDeposit((Player) e.getPlayer(), e.getInventory());
    }

    private void processDeposit(Player p, Inventory inv) {
        long diamonds = 0, blocks = 0;
        for (int i = 9; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (item == null || item.getType() == Material.AIR) continue;

            switch (item.getType()) {
                case DIAMOND -> diamonds += item.getAmount();
                case DIAMOND_BLOCK -> blocks += item.getAmount();
                default -> p.getInventory().addItem(item).values()
                        .forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
            }
            inv.setItem(i, null);
        }

        long total = diamonds + blocks * BLOCK_VALUE;
        if (total > 0) {
            Account acc = account(p.getUniqueId());
            acc.cents += total * 100;
            acc.deposited += total * 100;
            save();
            updateDisplay(p);
            p.sendMessage(Component.text("입금 완료! 다이아 " + diamonds + "개, 다이아 블록 " + blocks
                    + "개 (+$" + String.format(Locale.US, "%,d", total) + ")", NamedTextColor.GREEN));
        }
    }

    // ================= 출금 =================
    private void openWithdrawGui(Player p) {
        WithdrawHolder holder = new WithdrawHolder();
        Inventory inv = Bukkit.createInventory(holder, 27, Component.text("은행 출금"));
        holder.inv = inv;
        fillWithdrawGui(inv, p);
        p.openInventory(inv);
    }

    private void fillWithdrawGui(Inventory inv, Player p) {
        ItemStack pane = named(Material.GRAY_STAINED_GLASS_PANE, Component.text(" "), List.of());
        for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, pane);

        inv.setItem(4, named(Material.EMERALD,
                Component.text("현금: " + money(account(p.getUniqueId()).cents), NamedTextColor.GREEN),
                List.of(Component.text("1달러 = 1다이아, 9달러 = 다이아 블록 1개", NamedTextColor.GRAY),
                        Component.text("출금은 정수 달러 단위입니다", NamedTextColor.GRAY))));

        inv.setItem(10, withdrawButton(Material.DIAMOND, 1));
        inv.setItem(11, withdrawButton(Material.DIAMOND, 10));
        inv.setItem(12, withdrawButton(Material.DIAMOND_BLOCK, 100));
        inv.setItem(13, withdrawButton(Material.DIAMOND_BLOCK, 1000));
        inv.setItem(15, named(Material.CHEST,
                Component.text("전부 출금", NamedTextColor.GOLD),
                List.of(Component.text("클릭: 현금 전부 출금", NamedTextColor.GRAY))));
    }

    private ItemStack withdrawButton(Material mat, long amount) {
        return named(mat,
                Component.text("$" + String.format(Locale.US, "%,d", amount) + " 출금", NamedTextColor.AQUA),
                List.of(Component.text("클릭하여 출금", NamedTextColor.GRAY)));
    }

    @EventHandler
    public void onWithdrawClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!(top.getHolder() instanceof WithdrawHolder)) return;
        e.setCancelled(true);

        if (e.getClickedInventory() != top) return;
        if (!(e.getWhoClicked() instanceof Player p)) return;

        long amount = switch (e.getSlot()) {
            case 10 -> 1;
            case 11 -> 10;
            case 12 -> 100;
            case 13 -> 1000;
            case 15 -> account(p.getUniqueId()).cents / 100;
            default -> 0;
        };
        if (amount <= 0) return;

        withdraw(p, amount);
        fillWithdrawGui(top, p);
    }

    @EventHandler
    public void onWithdrawDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof WithdrawHolder) e.setCancelled(true);
    }

    /** amount: 정수 달러 */
    private void withdraw(Player p, long amount) {
        Account acc = account(p.getUniqueId());
        long bal = acc.cents / 100;
        if (amount <= 0) {
            p.sendMessage(Component.text("1 이상의 금액을 입력해 주세요.", NamedTextColor.RED));
            return;
        }
        if (bal < amount) {
            p.sendMessage(Component.text("현금이 부족합니다. (출금 가능: $" + bal + ")", NamedTextColor.RED));
            return;
        }

        long dailyLimit = getConfig().getLong("limits.daily-withdraw-usd", 0) * 100;
        long today = LocalDate.now().toEpochDay();
        if (acc.wdDay != today) {
            acc.wdDay = today;
            acc.wdToday = 0;
        }
        if (dailyLimit > 0 && acc.wdToday + amount * 100 > dailyLimit) {
            long remain = Math.max(0, dailyLimit - acc.wdToday) / 100;
            p.sendMessage(Component.text("오늘 출금 한도를 초과합니다. 남은 한도: $" + remain, NamedTextColor.RED));
            return;
        }

        long blocks = amount / BLOCK_VALUE;
        long diamonds = amount % BLOCK_VALUE;

        long refund = give(p, Material.DIAMOND_BLOCK, blocks) * BLOCK_VALUE
                + give(p, Material.DIAMOND, diamonds);
        long paid = amount - refund;

        if (paid <= 0) {
            p.sendMessage(Component.text("인벤토리에 공간이 없습니다.", NamedTextColor.RED));
            return;
        }

        acc.cents -= paid * 100;
        acc.withdrawn += paid * 100;
        acc.wdToday += paid * 100;
        save();
        updateDisplay(p);

        String msg = "출금 완료! -$" + String.format(Locale.US, "%,d", paid);
        if (refund > 0) msg += " (인벤토리가 가득 차서 $" + refund + "는 출금되지 않았습니다)";
        p.sendMessage(Component.text(msg, NamedTextColor.GREEN));
    }

    private long give(Player p, Material mat, long count) {
        long notGiven = 0;
        while (count > 0) {
            int n = (int) Math.min(count, mat.getMaxStackSize());
            var rest = p.getInventory().addItem(new ItemStack(mat, n));
            count -= n;
            if (!rest.isEmpty()) {
                for (ItemStack r : rest.values()) notGiven += r.getAmount();
                notGiven += count;
                break;
            }
        }
        return notGiven;
    }

    private ItemStack named(Material mat, Component name, List<Component> lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(name.decoration(TextDecoration.ITALIC, false));
        if (!lore.isEmpty()) {
            meta.lore(lore.stream().map(c -> c.decoration(TextDecoration.ITALIC, false)).toList());
        }
        item.setItemMeta(meta);
        return item;
    }

    // ================= 급등락 알림 =================
    private void broadcastAlert(PriceService.Alert a) {
        boolean up = a.changePercent() > 0;
        Component msg = Component.text("[코인] ", NamedTextColor.GOLD)
                .append(Component.text(a.symbol() + (up ? " 급등 " : " 급락 "), NamedTextColor.WHITE))
                .append(Component.text(String.format(Locale.US, "%+.2f%%", a.changePercent()), signColor(a.changePercent())))
                .append(Component.text(" (최근 " + a.minutes() + "분) → $" + priceFmt(a.price()), NamedTextColor.GRAY));
        for (Player p : Bukkit.getOnlinePlayers()) {
            Account acc = accounts.get(p.getUniqueId());
            if (acc == null || acc.alerts) p.sendMessage(msg);
        }
    }

    // ================= 이름표 아래 표시 (현금 잔고) =================
    public void updateDisplay(Player p) {
        Account acc = accounts.get(p.getUniqueId());
        long dollars = acc == null ? 0 : acc.cents / 100;
        Component text = Component.text("$ ", NamedTextColor.GREEN)
                .append(Component.text(format(dollars), NamedTextColor.WHITE));
        var score = objective.getScore(p.getName());
        score.setScore(0);
        score.numberFormat(NumberFormat.fixed(text));
    }

    private String format(long n) {
        if (n >= 1_000_000_000L) return trim(n / 1_000_000_000.0) + "B";
        if (n >= 1_000_000L) return trim(n / 1_000_000.0) + "M";
        if (n >= 1_000L) return trim(n / 1_000.0) + "K";
        return String.valueOf(n);
    }

    private String trim(double v) {
        double r = Math.floor(v * 10) / 10.0;
        return (r == (long) r) ? String.valueOf((long) r) : String.valueOf(r);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) { updateDisplay(e.getPlayer()); }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        objective.getScoreboard().resetScores(e.getPlayer().getName());
    }

    // ================= 저장 / 불러오기 =================
    private void load() {
        accountsFile = new File(getDataFolder(), "accounts.yml");
        File old = new File(getDataFolder(), "data.yml");

        if (!accountsFile.exists()) {
            if (old.exists()) { // 이전 버전(data.yml: UUID → 정수 달러) 자동 변환
                YamlConfiguration oc = YamlConfiguration.loadConfiguration(old);
                for (String key : oc.getKeys(false)) {
                    try {
                        long dollars = oc.getLong(key);
                        Account a = new Account();
                        a.cents = dollars * 100;
                        a.deposited = dollars * 100;
                        accounts.put(UUID.fromString(key), a);
                    } catch (IllegalArgumentException ignored) { }
                }
                save();
                getLogger().info("data.yml 의 잔고를 accounts.yml 로 변환했습니다.");
            }
            return;
        }

        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(accountsFile);
        feesCents = cfg.getLong("stats.fees");
        ConfigurationSection players = cfg.getConfigurationSection("players");
        if (players == null) return;

        for (String key : players.getKeys(false)) {
            try {
                UUID id = UUID.fromString(key);
                ConfigurationSection s = players.getConfigurationSection(key);
                if (s == null) continue;
                Account a = new Account();
                a.cents = s.getLong("cents");
                a.deposited = s.getLong("deposited");
                a.withdrawn = s.getLong("withdrawn");
                a.wdDay = s.getLong("wd-day");
                a.wdToday = s.getLong("wd-today");
                a.alerts = s.getBoolean("alerts", true);

                ConfigurationSection h = s.getConfigurationSection("holdings");
                if (h != null) {
                    for (String sym : h.getKeys(false)) {
                        Account.Position pos = new Account.Position();
                        pos.qty = h.getDouble(sym + ".qty");
                        pos.cost = h.getLong(sym + ".cost");
                        if (pos.qty > 0) a.holdings.put(sym, pos);
                    }
                }
                for (String line : s.getStringList("history")) {
                    try { a.history.add(Account.Trade.parse(line)); } catch (Exception ignored) { }
                }
                accounts.put(id, a);
            } catch (IllegalArgumentException ex) {
                getLogger().warning("잘못된 계정 데이터를 건너뜁니다: " + key);
            }
        }
    }

    public void save() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("stats.fees", feesCents);
        for (Map.Entry<UUID, Account> e : accounts.entrySet()) {
            String base = "players." + e.getKey();
            Account a = e.getValue();
            cfg.set(base + ".cents", a.cents);
            cfg.set(base + ".deposited", a.deposited);
            cfg.set(base + ".withdrawn", a.withdrawn);
            cfg.set(base + ".wd-day", a.wdDay);
            cfg.set(base + ".wd-today", a.wdToday);
            cfg.set(base + ".alerts", a.alerts);
            for (Map.Entry<String, Account.Position> h : a.holdings.entrySet()) {
                cfg.set(base + ".holdings." + h.getKey() + ".qty", h.getValue().qty);
                cfg.set(base + ".holdings." + h.getKey() + ".cost", h.getValue().cost);
            }
            List<String> hist = new ArrayList<>();
            for (Account.Trade t : a.history) hist.add(t.serialize());
            cfg.set(base + ".history", hist);
        }
        try {
            getDataFolder().mkdirs();
            File tmp = new File(getDataFolder(), "accounts.yml.tmp");
            cfg.save(tmp);
            Files.move(tmp.toPath(), accountsFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            getLogger().severe("accounts.yml 저장 실패: " + ex.getMessage());
        }
    }
}
