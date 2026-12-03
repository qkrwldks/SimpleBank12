package com.example.simplebank;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class Account {
    public long cents;          // 현금 (센트 단위)
    public long deposited;      // 누적 입금 (센트)
    public long withdrawn;      // 누적 출금 (센트)
    public long wdDay;          // 출금 한도 계산용 날짜
    public long wdToday;        // 오늘 출금액 (센트)
    public boolean alerts = true;
    public final Map<String, Position> holdings = new LinkedHashMap<>();
    public final List<Trade> history = new ArrayList<>(); // 오래된 것 → 최신 순

    public static class Position {
        public double qty;   // 보유 수량
        public long cost;    // 매수 원가 합계 (센트, 수수료 제외)
    }

    public record Trade(long time, String type, String symbol, double qty, double price,
                        long usdCents, long feeCents) {
        public String serialize() {
            return time + "," + type + "," + symbol + "," + qty + "," + price + "," + usdCents + "," + feeCents;
        }

        public static Trade parse(String s) {
            String[] p = s.split(",");
            return new Trade(Long.parseLong(p[0]), p[1], p[2], Double.parseDouble(p[3]),
                    Double.parseDouble(p[4]), Long.parseLong(p[5]), Long.parseLong(p[6]));
        }
    }

    public void addTrade(Trade t) {
        history.add(t);
        while (history.size() > 50) history.remove(0);
    }
}
