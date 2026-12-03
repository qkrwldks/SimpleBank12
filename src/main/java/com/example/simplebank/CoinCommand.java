package com.example.simplebank;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class CoinCommand implements TabExecutor {

    private static final long NONE = -1;
    private static final long ALL = -2;
    private static final String STALE = "시세를 불러오지 못했거나 지연되어 지금은 거래할 수 없습니다. 잠시 후 다시 시도해 주세요.";
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private record Pending(boolean buy, String coin, long expires) {}

    private final BankPlugin plugin;
    private final Map<UUID, Pending> pending = new HashMap<>();

    public CoinCommand(BankPlugin plugin) {
        this.plugin = plugin;
    }

    // ================= 명령어 분기 =================
    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command cmd,
                             @NotNull String label, @NotNull String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("관리") || sub.equals("admin")) {
            admin(sender, args);
            return true;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있습니다.");
            return true;
        }

        switch (sub) {
            case "상장목록", "list" -> list(p);
            case "시세", "price" -> price(p, args);
            case "구매", "buy" -> trade(p, args, true);
            case "판매", "sell" -> trade(p, args, false);
            case "목록", "portfolio" -> portfolio(p);
            case "내역", "history" -> history(p);
            case "랭킹", "rank" -> rank(p, args);
            case "차트", "chart" -> chart(p, args);
            case "알림", "alert" -> toggleAlert(p);
            case "확인", "confirm" -> confirm(p);
            default -> help(p);
        }
        return true;
    }

    private void help(Player p) {
        p.sendMessage(Component.text("===== 모의 코인 투자 =====", NamedTextColor.GOLD));
        String[] lines = {
                "/코인 상장목록  - 투자 가능한 코인과 시세",
                "/코인 시세 <코인>  - 현재가, 24시간 변동률",
                "/코인 구매 <코인> <금액|전부>",
                "/코인 판매 <코인> <금액|전부>",
                "/코인 목록  - 내 보유 코인, 평단가, 수익률",
                "/코인 내역  - 최근 거래 기록",
                "/코인 랭킹 [자산|수익]",
                "/코인 차트 <코인>  - 바이낸스 차트 링크",
                "/코인 알림  - 급등락 알림 켜기/끄기"
        };
        for (String l : lines) p.sendMessage(Component.text(l, NamedTextColor.YELLOW));
        p.sendMessage(Component.text("현재 거래 수수료: " + feeText(p), NamedTextColor.GRAY));
    }

    // ================= 상장목록 / 시세 / 차트 =================
    private void list(Player p) {
        p.sendMessage(Component.text("===== 모의투자 상장 코인 (USDT 기준) =====", NamedTextColor.GOLD));
        for (String c : plugin.listed()) {
            PriceService.Quote q = plugin.prices().last(c);
            Component line = Component.text(" " + c, NamedTextColor.WHITE);
            if (q == null) {
                line = line.append(Component.text("  시세 불러오는 중...", NamedTextColor.GRAY));
            } else {
                line = line.append(Component.text("  $" + BankPlugin.priceFmt(q.price()), NamedTextColor.YELLOW))
                        .append(Component.text("  " + pct(q.change24h()), plugin.signColor(q.change24h())));
                if (plugin.prices().fresh(c) == null) {
                    line = line.append(Component.text(" (지연)", NamedTextColor.DARK_GRAY));
                }
            }
            p.sendMessage(line
                    .clickEvent(ClickEvent.runCommand("/coin price " + c))
                    .hoverEvent(HoverEvent.showText(Component.text("클릭: 상세 시세 / 구매 / 판매"))));
        }
        p.sendMessage(Component.text("수수료 " + feeText(p) + "  |  /코인 구매 <코인> <금액|전부>", NamedTextColor.GRAY));
    }

    private void price(Player p, String[] args) {
        if (args.length < 2) {
            err(p, "사용법: /코인 시세 <코인>");
            return;
        }
        String coin = listedCoin(p, args[1]);
        if (coin == null) return;
        PriceService.Quote q = plugin.prices().last(coin);
        if (q == null) {
            err(p, STALE);
            return;
        }
        p.sendMessage(Component.text("===== " + coin + "/USDT =====", NamedTextColor.GOLD));
        p.sendMessage(Component.text("현재가  ", NamedTextColor.GRAY)
                .append(Component.text("$" + BankPlugin.priceFmt(q.price()), NamedTextColor.YELLOW)));
        p.sendMessage(Component.text("24시간  ", NamedTextColor.GRAY)
                .append(Component.text(pct(q.change24h()), plugin.signColor(q.change24h()))));

        Account a = plugin.accounts().get(p.getUniqueId());
        if (a != null && a.holdings.containsKey(coin)) {
            p.sendMessage(Component.text("보유  " + BankPlugin.qtyFmt(a.holdings.get(coin).qty) + "개", NamedTextColor.GRAY));
        }

        Component buttons = Component.empty()
                .append(Component.text("[구매]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.suggestCommand("/coin buy " + coin + " ")))
                .append(Component.text("  "))
                .append(Component.text("[판매]", NamedTextColor.GOLD, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.suggestCommand("/coin sell " + coin + " ")))
                .append(Component.text("  "))
                .append(Component.text("[차트]", NamedTextColor.AQUA, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.openUrl(chartUrl(coin))));
        p.sendMessage(buttons);
    }

    private void chart(Player p, String[] args) {
        if (args.length < 2) {
            err(p, "사용법: /코인 차트 <코인>");
            return;
        }
        String coin = listedCoin(p, args[1]);
        if (coin == null) return;
        String url = chartUrl(coin);
        p.sendMessage(Component.text("▶ 바이낸스 " + coin + "/USDT 차트 열기", NamedTextColor.AQUA, TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.openUrl(url))
                .hoverEvent(HoverEvent.showText(Component.text(url))));
    }

    private String chartUrl(String coin) {
        return "https://www.binance.com/en/trade/" + coin + "_USDT";
    }

    // ================= 구매 / 판매 =================
    private void trade(Player p, String[] args, boolean buy) {
        if (args.length < 3) {
            err(p, "사용법: /코인 " + (buy ? "구매" : "판매") + " <코인> <금액|전부>   예) /코인 " + (buy ? "구매" : "판매") + " btc 100");
            return;
        }
        String coin = listedCoin(p, args[1]);
        if (coin == null) return;
        long amt = parseAmount(args[2]);
        if (amt == NONE) {
            err(p, "금액을 올바르게 입력해 주세요. (달러, 소수 둘째 자리까지) 예) 100, 12.5, 전부");
            return;
        }
        if (amt == ALL) {
            askConfirm(p, buy, coin);
            return;
        }
        if (buy) buy(p, coin, amt);
        else sell(p, coin, amt);
    }

    /** 달러 금액 → 센트. '전부'는 ALL, 잘못된 입력은 NONE */
    private long parseAmount(String s) {
        if (s.equals("전부") || s.equalsIgnoreCase("all")) return ALL;
        try {
            BigDecimal v = new BigDecimal(s.replace(",", "").replace("$", ""));
            if (v.signum() <= 0 || v.compareTo(new BigDecimal("1000000000000")) > 0) return NONE;
            long cents = v.setScale(2, RoundingMode.DOWN).movePointRight(2).longValueExact();
            return cents > 0 ? cents : NONE;
        } catch (ArithmeticException | NumberFormatException e) {
            return NONE;
        }
    }

    private void askConfirm(Player p, boolean buy, String coin) {
        PriceService.Quote q = plugin.prices().fresh(coin);
        if (q == null) {
            err(p, STALE);
            return;
        }
        Account a = plugin.account(p.getUniqueId());
        String desc;
        if (buy) {
            if (a.cents < plugin.minOrderCents()) {
                err(p, "잔고가 부족합니다. (현금 " + BankPlugin.money(a.cents) + ", 최소 주문 " + BankPlugin.money(plugin.minOrderCents()) + ")");
                return;
            }
            desc = "현금 " + BankPlugin.money(a.cents) + " 전부로 " + coin + " 구매";
        } else {
            Account.Position pos = a.holdings.get(coin);
            if (pos == null) {
                err(p, coin + "을(를) 보유하고 있지 않습니다.");
                return;
            }
            desc = coin + " " + BankPlugin.qtyFmt(pos.qty) + "개 전부 판매 (약 "
                    + BankPlugin.money(Math.round(pos.qty * q.price() * 100.0)) + ")";
        }
        pending.put(p.getUniqueId(), new Pending(buy, coin, System.currentTimeMillis() + 30_000L));
        p.sendMessage(Component.text("⚠ " + desc + "합니다. 진행할까요?", NamedTextColor.YELLOW));
        p.sendMessage(Component.empty()
                .append(Component.text("[ 확인 ]", NamedTextColor.GREEN, TextDecoration.BOLD)
                        .clickEvent(ClickEvent.runCommand("/coin confirm"))
                        .hoverEvent(HoverEvent.showText(Component.text("클릭하여 실행"))))
                .append(Component.text("  30초 안에 클릭하거나 /코인 확인 입력", NamedTextColor.GRAY)));
    }

    private void confirm(Player p) {
        Pending pd = pending.remove(p.getUniqueId());
        if (pd == null || pd.expires() < System.currentTimeMillis()) {
            err(p, "확인할 주문이 없거나 시간이 지났습니다. 다시 입력해 주세요.");
            return;
        }
        if (pd.buy()) buy(p, pd.coin(), ALL);
        else sell(p, pd.coin(), ALL);
    }

    private void buy(Player p, String coin, long order) {
        PriceService.Quote q = plugin.prices().fresh(coin);
        if (q == null) {
            err(p, STALE);
            return;
        }
        Account a = plugin.account(p.getUniqueId());
        if (order == ALL) order = a.cents;
        long min = plugin.minOrderCents();

        if (order > a.cents) {
            err(p, "잔고가 부족합니다. (현금 " + BankPlugin.money(a.cents) + ")");
            return;
        }
        if (order < min) {
            err(p, "최소 주문 금액은 " + BankPlugin.money(min) + "입니다. (현금 " + BankPlugin.money(a.cents) + ")");
            return;
        }

        long fee = Math.round(order * plugin.feeRate(p));
        long net = order - fee;
        double qty = net / 100.0 / q.price();
        if (net <= 0 || qty <= 0) {
            err(p, "주문을 처리할 수 없습니다.");
            return;
        }

        long maxInvest = plugin.maxInvestCents();
        if (maxInvest > 0) {
            long invested = a.holdings.values().stream().mapToLong(x -> x.cost).sum();
            if (invested + net > maxInvest) {
                err(p, "투자 한도를 초과합니다. 남은 투자 가능액: "
                        + BankPlugin.money(Math.max(0, maxInvest - invested)));
                return;
            }
        }

        a.cents -= order;
        Account.Position pos = a.holdings.computeIfAbsent(coin, k -> new Account.Position());
        pos.qty += qty;
        pos.cost += net;
        plugin.addFees(fee);
        a.addTrade(new Account.Trade(System.currentTimeMillis(), "BUY", coin, qty, q.price(), order, fee));
        plugin.save();
        plugin.updateDisplay(p);

        p.sendMessage(Component.text("구매 완료! " + coin + " " + BankPlugin.qtyFmt(qty) + "개 @ $"
                + BankPlugin.priceFmt(q.price()), NamedTextColor.GREEN));
        p.sendMessage(Component.text("결제 " + BankPlugin.money(order) + " (수수료 " + BankPlugin.money(fee)
                + ")  |  남은 현금 " + BankPlugin.money(a.cents), NamedTextColor.GRAY));
    }

    private void sell(Player p, String coin, long gross) {
        PriceService.Quote q = plugin.prices().fresh(coin);
        if (q == null) {
            err(p, STALE);
            return;
        }
        Account a = plugin.account(p.getUniqueId());
        Account.Position pos = a.holdings.get(coin);
        if (pos == null || pos.qty <= 0) {
            err(p, coin + "을(를) 보유하고 있지 않습니다.");
            return;
        }

        long valueCents = Math.round(pos.qty * q.price() * 100.0);
        boolean all;
        double qty;
        if (gross == ALL) {
            all = true;
        } else {
            if (gross < plugin.minOrderCents()) {
                err(p, "최소 주문 금액은 " + BankPlugin.money(plugin.minOrderCents()) + "입니다.");
                return;
            }
            if (gross > valueCents + 1) {
                err(p, "보유 수량이 부족합니다. (보유 " + BankPlugin.qtyFmt(pos.qty) + "개 ≈ " + BankPlugin.money(valueCents) + ")");
                return;
            }
            all = gross >= valueCents - 1; // 거의 전부면 전부로 처리
        }
        if (all) {
            qty = pos.qty;
            gross = valueCents;
        } else {
            qty = gross / 100.0 / q.price();
        }

        long fee = Math.round(gross * plugin.feeRate(p));
        long proceeds = gross - fee;
        long costReduced = all ? pos.cost : Math.round(pos.cost * (qty / pos.qty));
        long pnl = proceeds - costReduced;

        a.cents += proceeds;
        if (all) {
            a.holdings.remove(coin);
        } else {
            pos.qty -= qty;
            pos.cost -= costReduced;
            if (pos.qty < 1e-10) a.holdings.remove(coin);
        }
        plugin.addFees(fee);
        a.addTrade(new Account.Trade(System.currentTimeMillis(), "SELL", coin, qty, q.price(), gross, fee));
        plugin.save();
        plugin.updateDisplay(p);

        p.sendMessage(Component.text("판매 완료! " + coin + " " + BankPlugin.qtyFmt(qty) + "개 @ $"
                + BankPlugin.priceFmt(q.price()), NamedTextColor.GREEN));
        p.sendMessage(Component.text("정산 " + BankPlugin.money(proceeds) + " (수수료 " + BankPlugin.money(fee)
                + ")  |  실현 손익 ", NamedTextColor.GRAY)
                .append(Component.text(BankPlugin.signedMoney(pnl), plugin.signColor(pnl))));
        p.sendMessage(Component.text("현금 " + BankPlugin.money(a.cents), NamedTextColor.GRAY));
    }

    // ================= 내 코인 목록 =================
    private void portfolio(Player p) {
        Account a = plugin.account(p.getUniqueId());
        p.sendMessage(Component.text("===== 내 코인 =====", NamedTextColor.GOLD));

        long totalValue = 0;
        long totalCost = 0;
        for (Map.Entry<String, Account.Position> e : a.holdings.entrySet()) {
            String coin = e.getKey();
            Account.Position pos = e.getValue();
            PriceService.Quote q = plugin.prices().last(coin);
            long value = q != null ? Math.round(pos.qty * q.price() * 100.0) : pos.cost;
            long pnl = value - pos.cost;
            double rate = pos.cost > 0 ? pnl * 100.0 / pos.cost : 0;
            double avg = pos.cost / 100.0 / pos.qty;
            totalValue += value;
            totalCost += pos.cost;

            p.sendMessage(Component.text(coin + "  " + BankPlugin.qtyFmt(pos.qty) + "개", NamedTextColor.WHITE)
                    .append(Component.text("   평단 $" + BankPlugin.priceFmt(avg), NamedTextColor.GRAY))
                    .append(Component.text("   현재 " + (q != null ? "$" + BankPlugin.priceFmt(q.price()) : "-"), NamedTextColor.GRAY)));
            p.sendMessage(Component.text("   평가 " + BankPlugin.money(value) + "   손익 ", NamedTextColor.GRAY)
                    .append(Component.text(BankPlugin.signedMoney(pnl) + " (" + pct(rate) + ")", plugin.signColor(pnl))));
        }

        if (a.holdings.isEmpty()) {
            p.sendMessage(Component.text("보유 중인 코인이 없습니다. /코인 상장목록 에서 시작해 보세요.", NamedTextColor.GRAY));
        } else {
            long coinPnl = totalValue - totalCost;
            double coinRate = totalCost > 0 ? coinPnl * 100.0 / totalCost : 0;
            p.sendMessage(Component.text("코인 손익 합계  ", NamedTextColor.GRAY)
                    .append(Component.text(BankPlugin.signedMoney(coinPnl) + " (" + pct(coinRate) + ")", plugin.signColor(coinPnl))));
        }

        long total = a.cents + totalValue;
        p.sendMessage(Component.text("현금 " + BankPlugin.money(a.cents) + "  |  코인 평가 " + BankPlugin.money(totalValue)
                + "  |  총 자산 " + BankPlugin.money(total), NamedTextColor.YELLOW));

        if (a.deposited > 0) {
            long profit = total - (a.deposited - a.withdrawn);
            double rate = profit * 100.0 / a.deposited;
            p.sendMessage(Component.text("입출금 기준 총 손익  ", NamedTextColor.GRAY)
                    .append(Component.text(BankPlugin.signedMoney(profit) + " (" + pct(rate) + ")", plugin.signColor(profit))));
        }
    }

    // ================= 내역 / 랭킹 / 알림 =================
    private void history(Player p) {
        Account a = plugin.account(p.getUniqueId());
        p.sendMessage(Component.text("===== 최근 거래 내역 =====", NamedTextColor.GOLD));
        if (a.history.isEmpty()) {
            p.sendMessage(Component.text("거래 기록이 없습니다.", NamedTextColor.GRAY));
            return;
        }
        int from = Math.max(0, a.history.size() - 10);
        for (int i = a.history.size() - 1; i >= from; i--) {
            Account.Trade t = a.history.get(i);
            boolean buy = t.type().equals("BUY");
            p.sendMessage(Component.text("[" + TIME.format(Instant.ofEpochMilli(t.time())) + "] ", NamedTextColor.DARK_GRAY)
                    .append(Component.text(buy ? "구매 " : "판매 ", buy ? NamedTextColor.GREEN : NamedTextColor.GOLD))
                    .append(Component.text(t.symbol() + " " + BankPlugin.qtyFmt(t.qty()) + "개 @ $"
                            + BankPlugin.priceFmt(t.price()) + " | " + BankPlugin.money(t.usdCents())
                            + " (수수료 " + BankPlugin.money(t.feeCents()) + ")", NamedTextColor.GRAY)));
        }
    }

    private void rank(Player p, String[] args) {
        boolean byProfit = args.length >= 2 && (args[1].equals("수익") || args[1].equalsIgnoreCase("profit"));

        record Row(UUID id, long assets, long profit, double rate) {}
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<UUID, Account> e : plugin.accounts().entrySet()) {
            Account a = e.getValue();
            if (a.deposited <= 0 && a.cents <= 0 && a.holdings.isEmpty()) continue;
            long assets = plugin.totalAssetsCents(a);
            long profit = assets - (a.deposited - a.withdrawn);
            double rate = a.deposited > 0 ? profit * 100.0 / a.deposited : 0;
            rows.add(new Row(e.getKey(), assets, profit, rate));
        }
        if (byProfit) rows.sort((x, y) -> Long.compare(y.profit(), x.profit()));
        else rows.sort((x, y) -> Long.compare(y.assets(), x.assets()));

        p.sendMessage(Component.text("===== 랭킹 (" + (byProfit ? "수익" : "총 자산") + ") =====", NamedTextColor.GOLD));
        if (rows.isEmpty()) {
            p.sendMessage(Component.text("아직 데이터가 없습니다.", NamedTextColor.GRAY));
            return;
        }
        int myRank = -1;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.id().equals(p.getUniqueId())) myRank = i + 1;
            if (i >= 10) continue;
            Component line = Component.text((i + 1) + ". " + name(r.id()) + "  ", NamedTextColor.WHITE);
            if (byProfit) {
                line = line.append(Component.text(BankPlugin.signedMoney(r.profit()) + " (" + pct(r.rate()) + ")",
                        plugin.signColor(r.profit())));
            } else {
                line = line.append(Component.text(BankPlugin.money(r.assets()), NamedTextColor.YELLOW));
            }
            p.sendMessage(line);
        }
        if (myRank > 10) {
            p.sendMessage(Component.text("내 순위: " + myRank + "위", NamedTextColor.GRAY));
        }
        p.sendMessage(Component.text("/코인 랭킹 자산  |  /코인 랭킹 수익", NamedTextColor.DARK_GRAY));
    }

    private void toggleAlert(Player p) {
        Account a = plugin.account(p.getUniqueId());
        a.alerts = !a.alerts;
        plugin.save();
        p.sendMessage(Component.text("급등락 알림을 " + (a.alerts ? "켰습니다." : "껐습니다."), NamedTextColor.GREEN));
    }

    // ================= 관리자 =================
    private void admin(CommandSender s, String[] args) {
        if (!s.hasPermission("simplebank.admin")) {
            err(s, "권한이 없습니다.");
            return;
        }
        String act = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        switch (act) {
            case "추가", "add" -> adminAdd(s, args);
            case "제거", "remove" -> adminRemove(s, args);
            case "초기화", "reset" -> adminReset(s, args);
            case "통계", "stats" -> adminStats(s);
            default -> {
                s.sendMessage(Component.text("/코인 관리 추가 <코인>", NamedTextColor.YELLOW));
                s.sendMessage(Component.text("/코인 관리 제거 <코인> [강제]  (강제: 보유자 전원 현재가로 청산)", NamedTextColor.YELLOW));
                s.sendMessage(Component.text("/코인 관리 초기화 <플레이어> [코인]  (보유 코인 삭제, 환불 없음)", NamedTextColor.YELLOW));
                s.sendMessage(Component.text("/코인 관리 통계", NamedTextColor.YELLOW));
            }
        }
    }

    private void adminAdd(CommandSender s, String[] args) {
        if (args.length < 3) {
            err(s, "사용법: /코인 관리 추가 <코인>");
            return;
        }
        String coin = args[2].toUpperCase(Locale.ROOT);
        if (!coin.matches("[A-Z0-9]{2,10}")) {
            err(s, "코인 심볼이 올바르지 않습니다.");
            return;
        }
        if (plugin.listed().contains(coin)) {
            err(s, "이미 상장되어 있습니다.");
            return;
        }
        s.sendMessage(Component.text("바이낸스에서 " + coin + "USDT 확인 중...", NamedTextColor.GRAY));
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            boolean ok = plugin.prices().verify(coin);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!ok) {
                    err(s, coin + "USDT 를 바이낸스에서 찾을 수 없어 상장하지 못했습니다.");
                    return;
                }
                plugin.addCoin(coin);
                s.sendMessage(Component.text(coin + " 상장 완료!", NamedTextColor.GREEN));
            });
        });
    }

    private void adminRemove(CommandSender s, String[] args) {
        if (args.length < 3) {
            err(s, "사용법: /코인 관리 제거 <코인> [강제]");
            return;
        }
        String coin = args[2].toUpperCase(Locale.ROOT);
        if (!plugin.listed().contains(coin)) {
            err(s, "상장 목록에 없는 코인입니다.");
            return;
        }
        boolean force = args.length >= 4 && (args[3].equals("강제") || args[3].equalsIgnoreCase("force"));
        long holders = plugin.accounts().values().stream().filter(a -> a.holdings.containsKey(coin)).count();

        if (holders > 0 && !force) {
            err(s, "현재 " + holders + "명이 보유 중입니다. 보유자 전원을 현재가로(수수료 없이) 청산하고 제거하려면: /코인 관리 제거 "
                    + coin + " 강제");
            return;
        }
        if (holders > 0) {
            PriceService.Quote q = plugin.prices().fresh(coin);
            if (q == null) {
                err(s, STALE);
                return;
            }
            for (Account a : plugin.accounts().values()) {
                Account.Position pos = a.holdings.remove(coin);
                if (pos != null) a.cents += Math.round(pos.qty * q.price() * 100.0);
            }
            for (Player online : Bukkit.getOnlinePlayers()) plugin.updateDisplay(online);
        }
        plugin.removeCoin(coin);
        plugin.save();
        s.sendMessage(Component.text(coin + " 상장 폐지 완료." + (holders > 0 ? " (보유자 " + holders + "명 청산)" : ""),
                NamedTextColor.GREEN));
    }

    private void adminReset(CommandSender s, String[] args) {
        if (args.length < 3) {
            err(s, "사용법: /코인 관리 초기화 <플레이어> [코인]");
            return;
        }
        OfflinePlayer target = Bukkit.getPlayerExact(args[2]);
        if (target == null) target = Bukkit.getOfflinePlayerIfCached(args[2]);
        if (target == null) {
            err(s, "플레이어를 찾을 수 없습니다: " + args[2]);
            return;
        }
        Account a = plugin.accounts().get(target.getUniqueId());
        if (a == null) {
            err(s, "해당 플레이어의 계정이 없습니다.");
            return;
        }
        if (args.length >= 4) {
            String coin = args[3].toUpperCase(Locale.ROOT);
            if (a.holdings.remove(coin) == null) {
                err(s, args[2] + " 님은 " + coin + "을(를) 보유하고 있지 않습니다.");
                return;
            }
            s.sendMessage(Component.text(args[2] + " 님의 " + coin + " 포지션을 삭제했습니다. (환불 없음)", NamedTextColor.GREEN));
        } else {
            int n = a.holdings.size();
            a.holdings.clear();
            s.sendMessage(Component.text(args[2] + " 님의 모든 코인 포지션 " + n + "개를 삭제했습니다. (환불 없음)", NamedTextColor.GREEN));
        }
        plugin.save();
    }

    private void adminStats(CommandSender s) {
        long dep = 0, wd = 0, cash = 0, coinVal = 0;
        for (Account a : plugin.accounts().values()) {
            dep += a.deposited;
            wd += a.withdrawn;
            cash += a.cents;
            coinVal += plugin.coinValueCents(a);
        }
        long net = dep - wd;
        long assets = cash + coinVal;
        long userPnl = assets - net;

        s.sendMessage(Component.text("===== 은행/코인 통계 =====", NamedTextColor.GOLD));
        s.sendMessage(Component.text("계정 수: " + plugin.accounts().size(), NamedTextColor.GRAY));
        s.sendMessage(Component.text("누적 입금 " + BankPlugin.money(dep) + "  |  누적 출금 " + BankPlugin.money(wd)
                + "  |  순입금 " + BankPlugin.money(net), NamedTextColor.GRAY));
        s.sendMessage(Component.text("유저 현금 합계 " + BankPlugin.money(cash) + "  |  코인 평가 합계 "
                + BankPlugin.money(coinVal) + "  |  총 자산 " + BankPlugin.money(assets), NamedTextColor.GRAY));
        s.sendMessage(Component.text("누적 수수료 수입 " + BankPlugin.money(plugin.feesCents()), NamedTextColor.GRAY));
        s.sendMessage(Component.text("유저 전체 손익(총 자산 − 순입금)  ", NamedTextColor.YELLOW)
                .append(Component.text(BankPlugin.signedMoney(userPnl), plugin.signColor(userPnl))));
        s.sendMessage(Component.text("양수: 유저가 모두 출금하면 서버 다이아가 그만큼 늘어납니다 / 음수: 서버에서 다이아가 줄어든 상태",
                NamedTextColor.DARK_GRAY));
    }

    // ================= 탭 자동완성 =================
    @Override
    public List<String> onTabComplete(@NotNull CommandSender s, @NotNull Command c,
                                      @NotNull String a, @NotNull String[] args) {
        List<String> out = new ArrayList<>();
        boolean admin = s.hasPermission("simplebank.admin");

        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("상장목록", "시세", "구매", "판매", "목록", "내역", "랭킹", "차트", "알림", "확인"));
            if (admin) subs.add("관리");
            return StringUtil.copyPartialMatches(args[0], subs, out);
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (args.length == 2) {
            switch (sub) {
                case "구매", "buy", "판매", "sell", "시세", "price", "차트", "chart" ->
                        StringUtil.copyPartialMatches(args[1], plugin.listed(), out);
                case "랭킹", "rank" -> StringUtil.copyPartialMatches(args[1], List.of("자산", "수익"), out);
                case "관리", "admin" -> {
                    if (admin) StringUtil.copyPartialMatches(args[1], List.of("추가", "제거", "초기화", "통계"), out);
                }
                default -> { }
            }
            return out;
        }

        if (args.length == 3) {
            switch (sub) {
                case "구매", "buy" -> StringUtil.copyPartialMatches(args[2], List.of("전부", "10", "100", "1000"), out);
                case "판매", "sell" -> StringUtil.copyPartialMatches(args[2], List.of("전부", "10", "100"), out);
                case "관리", "admin" -> {
                    if (!admin) break;
                    String act = args[1].toLowerCase(Locale.ROOT);
                    if (act.equals("제거") || act.equals("remove")) {
                        StringUtil.copyPartialMatches(args[2], plugin.listed(), out);
                    } else if (act.equals("초기화") || act.equals("reset")) {
                        List<String> names = new ArrayList<>();
                        for (Player pl : Bukkit.getOnlinePlayers()) names.add(pl.getName());
                        StringUtil.copyPartialMatches(args[2], names, out);
                    }
                }
                default -> { }
            }
            return out;
        }

        if (args.length == 4 && admin && (sub.equals("관리") || sub.equals("admin"))) {
            String act = args[1].toLowerCase(Locale.ROOT);
            if (act.equals("제거") || act.equals("remove")) {
                StringUtil.copyPartialMatches(args[3], List.of("강제"), out);
            } else if (act.equals("초기화") || act.equals("reset")) {
                StringUtil.copyPartialMatches(args[3], plugin.listed(), out);
            }
        }
        return out;
    }

    // ================= 공통 =================
    private String listedCoin(CommandSender s, String raw) {
        String c = raw.toUpperCase(Locale.ROOT);
        if (!plugin.listed().contains(c)) {
            err(s, "상장되지 않은 코인입니다: " + c + "  (/코인 상장목록 으로 확인)");
            return null;
        }
        return c;
    }

    private String feeText(Player p) {
        return String.format(Locale.US, "%.2f%%", plugin.feeRate(p) * 100.0);
    }

    private static String pct(double v) {
        return String.format(Locale.US, "%+.2f%%", v);
    }

    private static String name(UUID id) {
        String n = Bukkit.getOfflinePlayer(id).getName();
        return n != null ? n : id.toString().substring(0, 8);
    }

    private static void err(CommandSender s, String msg) {
        s.sendMessage(Component.text(msg, NamedTextColor.RED));
    }
}
