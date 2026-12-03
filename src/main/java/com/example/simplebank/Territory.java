package com.example.simplebank;

import java.util.*;

/** 청크 1칸 = 영토 1개. */
public class Territory {
    public static final Map<String, Boolean> FLAG_DEFAULTS = new LinkedHashMap<>();
    static {
        FLAG_DEFAULTS.put("pvp", false);
        FLAG_DEFAULTS.put("explosion", false);
        FLAG_DEFAULTS.put("mobspawn", true);
        FLAG_DEFAULTS.put("entry", true);
    }

    public String world;
    public int cx, cz;
    public UUID owner;
    public String name = "";
    public long createdAt;   // 최초 점령 시각
    public long acquiredAt;  // 현재 주인이 얻은 시각
    public long lastTaxDay;  // 마지막으로 세금을 낸 날 (epoch day)
    public int unpaidDays;
    public final Set<UUID> trusted = new HashSet<>();
    public final Map<String, Boolean> flags = new HashMap<>();

    public boolean hasHome;
    public double hx, hy, hz;
    public float hyaw, hpitch;

    public boolean flag(String key) {
        Boolean v = flags.get(key);
        if (v != null) return v;
        return FLAG_DEFAULTS.getOrDefault(key, false);
    }

    public boolean isTrusted(UUID id) {
        return id.equals(owner) || trusted.contains(id);
    }
}
