package com.example.simplebank;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 바이낸스 공개 API에서 시세를 주기적으로(비동기) 받아 메모리에 보관한다. */
public class PriceService {

    public record Quote(double price, double change24h, long time) {}

    public record Alert(String symbol, double changePercent, double price, int minutes) {}

    private static final Pattern OBJ = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern SYMBOL = Pattern.compile("\"symbol\"\\s*:\\s*\"([A-Z0-9]+)\"");
    private static final Pattern LAST = Pattern.compile("\"lastPrice\"\\s*:\\s*\"([0-9.eE+-]+)\"");
    private static final Pattern CHANGE = Pattern.compile("\"priceChangePercent\"\\s*:\\s*\"([0-9.eE+-]+)\"");

    private final Logger log;
    private final String baseUrl;
    private final int intervalSec;
    private final int staleSec;
    private final boolean alertEnabled;
    private final double alertThreshold;
    private final int alertWindowMin;
    private final Supplier<List<String>> coins;
    private final Consumer<Alert> alertSink;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Quote> quotes = new ConcurrentHashMap<>();
    private final Map<String, double[]> refs = new ConcurrentHashMap<>(); // 코인 → {기준가, 기준시각}
    private ScheduledExecutorService exec;

    public PriceService(Logger log, String baseUrl, int intervalSec, int staleSec,
                        boolean alertEnabled, double alertThreshold, int alertWindowMin,
                        Supplier<List<String>> coins, Consumer<Alert> alertSink) {
        this.log = log;
        this.baseUrl = baseUrl;
        this.intervalSec = intervalSec;
        this.staleSec = staleSec;
        this.alertEnabled = alertEnabled;
        this.alertThreshold = alertThreshold;
        this.alertWindowMin = alertWindowMin;
        this.coins = coins;
        this.alertSink = alertSink;
    }

    public void start() {
        exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SimpleBank-Prices");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(this::safeRefresh, 0, intervalSec, TimeUnit.SECONDS);
    }

    public void stop() {
        if (exec != null) exec.shutdownNow();
    }

    public void refreshNow() {
        if (exec == null || exec.isShutdown()) return;
        exec.execute(this::safeRefresh);
    }

    private void safeRefresh() {
        try {
            refresh();
        } catch (Throwable t) {
            log.warning("시세 갱신 실패: " + t);
        }
    }

    /** 최근 시세(지연 여부 무관). 없으면 null */
    public Quote last(String coin) {
        return quotes.get(coin);
    }

    /** 신선한 시세만. 오래됐거나 없으면 null (거래 차단용) */
    public Quote fresh(String coin) {
        Quote q = quotes.get(coin);
        if (q == null || System.currentTimeMillis() - q.time() > staleSec * 1000L) return null;
        return q;
    }

    /** 바이낸스에 COINUSDT 가 존재하는지 확인 (블로킹 - 비동기 스레드에서 호출) */
    public boolean verify(String coin) {
        try {
            return get(baseUrl + "/api/v3/ticker/price?symbol=" + coin + "USDT").statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private HttpResponse<String> get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private void refresh() throws Exception {
        List<String> list = coins.get();
        if (list.isEmpty()) return;

        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(list.get(i)).append("USDT\"");
        }
        sb.append(']');

        long now = System.currentTimeMillis();
        HttpResponse<String> res = get(baseUrl + "/api/v3/ticker/24hr?symbols="
                + URLEncoder.encode(sb.toString(), StandardCharsets.UTF_8));

        if (res.statusCode() == 200) {
            parse(res.body(), now);
        } else if (res.statusCode() == 400) {
            // 목록 중 존재하지 않는 코인이 있으면 전체가 400 → 하나씩 조회
            for (String c : list) {
                HttpResponse<String> r = get(baseUrl + "/api/v3/ticker/24hr?symbol=" + c + "USDT");
                if (r.statusCode() == 200) parse(r.body(), now);
                else log.warning(c + "USDT 시세를 가져오지 못했습니다. config.yml의 coins에서 제거를 고려하세요.");
            }
        } else {
            String body = res.body();
            log.warning("시세 API 오류 " + res.statusCode() + ": "
                    + (body.length() > 200 ? body.substring(0, 200) : body));
        }
    }

    private void parse(String body, long now) {
        Matcher m = OBJ.matcher(body);
        while (m.find()) {
            String o = m.group();
            Matcher s = SYMBOL.matcher(o);
            Matcher l = LAST.matcher(o);
            if (!s.find() || !l.find()) continue;
            String sym = s.group(1);
            if (!sym.endsWith("USDT")) continue;
            String coin = sym.substring(0, sym.length() - 4);
            double price = Double.parseDouble(l.group(1));
            if (price <= 0) continue;
            Matcher c = CHANGE.matcher(o);
            double change = c.find() ? Double.parseDouble(c.group(1)) : 0;
            quotes.put(coin, new Quote(price, change, now));
            checkAlert(coin, price, now);
        }
    }

    private void checkAlert(String coin, double price, long now) {
        double[] ref = refs.get(coin);
        if (ref == null) {
            refs.put(coin, new double[]{price, now});
            return;
        }
        double change = (price - ref[0]) / ref[0] * 100.0;
        if (alertEnabled && Math.abs(change) >= alertThreshold) {
            int minutes = (int) Math.max(1, (now - (long) ref[1]) / 60_000L);
            alertSink.accept(new Alert(coin, change, price, minutes));
            refs.put(coin, new double[]{price, now});
        } else if (now - (long) ref[1] >= alertWindowMin * 60_000L) {
            refs.put(coin, new double[]{price, now});
        }
    }
}
