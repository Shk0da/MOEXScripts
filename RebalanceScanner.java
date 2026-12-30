///usr/bin/env java "$0" "$@" ; exit $? // for Java 11+ single-file source-code programs

import java.io.*;
import java.math.*;
import java.net.*;
import java.net.http.*;
import java.security.*;
import java.security.cert.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.UUID;
import java.util.concurrent.atomic.*;
import java.util.regex.*;
import javax.net.ssl.*;

public class RebalanceScanner {

    static final Properties props;
    static final String TCS_API_KEY;
    static {
        props = new Properties();
        try { props.load(new FileInputStream(System.getProperty("user.dir") + "/application.properties")); }
        catch (Exception e) { System.out.println("  [WARN] loadProperties: " + e.getMessage()); }
        TCS_API_KEY = props.getProperty("tcs.apiKey", "");
    }

    static final Locale US = Locale.US;

    // ── Data classes ─────────────────────────────────────────────────

    static class TcsAccount {
        final String id, name, status, type;
        TcsAccount(String i, String n, String s, String t) { id = i; name = n; status = s; type = t; }
    }

    static class TcsPortfolioPosition {
        final String figi, instrumentType, ticker, classCode, uid;
        final double quantity, curPrice;
        final Double avgPrice;
        TcsPortfolioPosition(String f, String it, double q, Double ap, Double cp, String t, String cc, String u) {
            figi = f; instrumentType = it; quantity = q; avgPrice = ap; curPrice = cp; ticker = t; classCode = cc; uid = u;
        }
    }

    static class InstrumentInfo {
        final String figi, ticker, classCode, instrumentType, maturityDate, isin, uid;
        final int lot;
        InstrumentInfo(String f, String t, String cc, String it, String md, String i, String u, int l) {
            figi = f; ticker = t; classCode = cc; instrumentType = it; maturityDate = md; isin = i; uid = u; lot = l;
        }
    }

    static class RebalanceTarget {
        final String instrumentType, ticker;
        final double weightPercent;
        RebalanceTarget(String it, String t, double w) { instrumentType = it; ticker = t; weightPercent = w; }
    }

    static class InstrumentAnalysis {
        final RebalanceTarget target;
        final InstrumentInfo instrument;
        final double currentQty, currentPrice, currentValue, targetValue, diffValue;
        final int diffQty;
        InstrumentAnalysis(RebalanceTarget t, InstrumentInfo i, double cq, double cp, double cv, double tv, double dv, int dq) {
            target = t; instrument = i; currentQty = cq; currentPrice = cp; currentValue = cv; targetValue = tv; diffValue = dv; diffQty = dq;
        }
    }

    static class RebalanceAction {
        final String type, ticker, figi, classCode, uid;
        final int quantity, lot;
        final double price, amount;
        RebalanceAction(String tp, String t, String f, String cc, String u, int q, int l, double p, double a) {
            type = tp; ticker = t; figi = f; classCode = cc; uid = u; quantity = q; lot = l; price = p; amount = a;
        }
    }

    // ── SSL ──────────────────────────────────────────────────────────

    // Keep platform TLS certificate and hostname verification enabled.
    static HttpClient createHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    // ── JSON utilities ───────────────────────────────────────────────

    static String extractString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    static int extractInt(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** Parse a T-Invest MoneyValue/Quotation without reading fields from a neighbouring object.
     * T-Invest sends signed units as strings and signed nanos as integers. */
    static Double extractMoney(String json, String key) {
        String scope;
        if ("units".equals(key)) {
            // Used only on an isolated MoneyValue object inside a money array.
            scope = json;
        } else {
            Matcher object = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\{([^{}]*)\\}").matcher(json);
            if (!object.find()) return null;
            scope = object.group(1);
        }
        Matcher unitsMatcher = Pattern.compile("\"units\"\\s*:\\s*\"?(-?\\d+)\"?").matcher(scope);
        if (!unitsMatcher.find()) return null;
        Matcher nanoMatcher = Pattern.compile("\"nano\"\\s*:\\s*\"?(-?\\d+)\"?").matcher(scope);
        long units = Long.parseLong(unitsMatcher.group(1));
        long nano = nanoMatcher.find() ? Long.parseLong(nanoMatcher.group(1)) : 0L;
        return units + nano / 1_000_000_000.0;
    }

    static List<String> extractNestedArray(String json, String key) {
        int idx = json.indexOf("\"" + key + "\"");
        if (idx < 0) return Collections.emptyList();
        String rest = json.substring(idx);
        int start = rest.indexOf('[');
        if (start < 0) return Collections.emptyList();
        int depth = 0; boolean inStr = false; int itemStart = -1;
        List<String> items = new ArrayList<>();
        for (int i = start + 1; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '"') inStr = !inStr;
            if (inStr) continue;
            if (c == '[') depth++;
            else if (c == ']') { depth--; if (depth < 0) break; }
            else if (c == '{') { if (depth == 0 && itemStart < 0) itemStart = i; depth++; }
            else if (c == '}') { depth--; if (depth == 0 && itemStart >= 0) { items.add(rest.substring(itemStart, i + 1)); itemStart = -1; } }
        }
        return items;
    }

    // ── Formatting ───────────────────────────────────────────────────

    static String fmt(double value, int decimals) {
        String pattern = decimals > 0 ? "%,." + decimals + "f" : "%,.0f";
        return String.format(US, pattern, value).replace(',', ' ');
    }
    static String fmt(double value) { return fmt(value, 0); }

    // ── TCS API Client ───────────────────────────────────────────────

    static final HttpClient HTTP = createHttpClient();

    /** POST с retry только на 429 (rate limit). На остальных ошибках — возвращает тело ответа. */
    static String post(String url, String body, int retries, boolean silent) {
        for (int attempt = 1; attempt <= retries; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + TCS_API_KEY)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 429) {
                    long wait = attempt < retries ? 3L : 0L;
                    if (!silent) System.out.println("  [WARN] Rate limit (429), попытка " + attempt + "/" + retries + ", жду " + wait + "с...");
                    Thread.sleep(wait * 1000L);
                    continue;
                }
                if (resp.statusCode() != 200) {
                    if (!silent) System.out.println("  [ERROR] HTTP " + resp.statusCode() + " — " + url);
                    if (!silent) System.out.println("  [ERROR] Response: " + resp.body());
                    return null;
                }
                Thread.sleep(150L);
                return resp.body();
            } catch (Exception e) {
                if (attempt == retries) {
                    System.out.println("  [ERROR] " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    return null;
                }
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
            }
        }
        return null;
    }
    static String post(String url, String body) { return post(url, body, 3, false); }

    static List<TcsAccount> getAccounts() {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.UsersService/GetAccounts",
            "{\"status\": \"ACCOUNT_STATUS_OPEN\"}");
        if (json == null) return Collections.emptyList();
        List<TcsAccount> result = new ArrayList<>();
        for (String a : extractNestedArray(json, "accounts")) {
            result.add(new TcsAccount(extractString(a, "id"), extractString(a, "name"), extractString(a, "status"), extractString(a, "type")));
        }
        return result;
    }

    static boolean portfolioLoaded = false;
    static Double portfolioValueFromApi = null;

    static List<TcsPortfolioPosition> getPortfolio(String accountId) {
        portfolioLoaded = false;
        portfolioValueFromApi = null;
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OperationsService/GetPortfolio",
            "{\"accountId\": \"" + accountId + "\", \"currency\": \"RUB\"}");
        if (json == null) return Collections.emptyList();
        portfolioLoaded = true;
        portfolioValueFromApi = extractMoney(json, "totalAmountPortfolio");
        List<TcsPortfolioPosition> result = new ArrayList<>();
        for (String p : extractNestedArray(json, "positions")) {
            Double qty = extractMoney(p, "quantity");
            if (qty == null || qty == 0.0) continue;
            Double currentPrice = extractMoney(p, "currentPrice");
            result.add(new TcsPortfolioPosition(
                extractString(p, "figi"), extractString(p, "instrumentType"), qty,
                extractMoney(p, "averagePositionPrice"), currentPrice,
                extractString(p, "ticker"), extractString(p, "classCode"), extractString(p, "instrumentUid")));
        }
        return result;
    }

    /** Null means an API/parsing failure: trading must stop rather than treat it as zero cash. */
    static Double getWithdrawLimits(String accountId) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OperationsService/GetWithdrawLimits",
            "{\"accountId\": \"" + accountId + "\"}", 3, false);
        if (json == null || !json.contains("\"money\"")) return null;
        double free = extractCashTotal(json) - extractBlockedMargin(json);
        return Math.max(0.0, free);
    }

    static List<InstrumentInfo> findAllInstruments(String query) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.InstrumentsService/FindInstrument",
            "{\"query\": \"" + query + "\"}", 2, false);
        if (json == null) return Collections.emptyList();
        List<InstrumentInfo> result = new ArrayList<>();
        for (String inst : extractNestedArray(json, "instruments")) {
            int lot = extractInt(inst, "lot");
            if (lot < 1) lot = 1;
            result.add(new InstrumentInfo(
                extractString(inst, "figi"), extractString(inst, "ticker"), extractString(inst, "classCode"),
                extractString(inst, "instrumentType"), extractString(inst, "maturityDate"),
                extractString(inst, "isin"), extractString(inst, "uid"), lot));
        }
        return result;
    }

    static double[] getOrderBookBestPrices(String instrumentId) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.MarketDataService/GetOrderBook",
            "{\"depth\": 1, \"instrumentId\": \"" + instrumentId + "\"}", 2, false);
        if (json == null) return null;
        List<String> bids = extractNestedArray(json, "bids");
        List<String> asks = extractNestedArray(json, "asks");
        if (bids.isEmpty() || asks.isEmpty()) return null;
        Double bestBid = extractMoney(bids.get(0), "price");
        Double bestAsk = extractMoney(asks.get(0), "price");
        if (bestBid == null || bestAsk == null || bestBid <= 0 || bestAsk <= 0) return null;
        return new double[]{bestBid, bestAsk};
    }

    static Double getOrderBookAskPrice(String instrumentId) {
        double[] prices = getOrderBookBestPrices(instrumentId);
        if (prices == null) return null;
        return prices[1]; // ask = best sell price
    }

    static Double getOrderBookBidPrice(String instrumentId) {
        double[] prices = getOrderBookBestPrices(instrumentId);
        if (prices == null) return null;
        return prices[0]; // bid = best buy price
    }

    static Map<String, Double> getLastPrices(List<String> instIds) {
        if (instIds.isEmpty()) return Collections.emptyMap();
        StringBuilder sb = new StringBuilder();
        for (String id : instIds) { if (sb.length() > 0) sb.append(","); sb.append("\"").append(id).append("\""); }
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.MarketDataService/GetLastPrices",
            "{\"instrumentId\": [" + sb + "]}", 2, false);
        if (json == null) return Collections.emptyMap();
        Map<String, Double> result = new LinkedHashMap<>();
        for (String p : extractNestedArray(json, "lastPrices")) {
            Double price = extractMoney(p, "price");
            if (price == null || price <= 0) continue;
            for (String key : new String[]{extractString(p, "instrumentUid"), extractString(p, "uid"),
                extractString(p, "figi"), extractString(p, "ticker") + "_" + extractString(p, "classCode")}) {
                if (!key.isEmpty() && !key.equals("_")) result.put(key, price);
            }
        }
        return result;
    }

    static Double getLastPrice(String instrumentId) {
        Map<String, Double> prices = getLastPrices(Collections.singletonList(instrumentId));
        Double price = prices.get(instrumentId);
        // GetLastPrices returns UID/FIGI, even if queried by ticker_classCode.
        return price != null ? price : (prices.size() > 0 ? prices.values().iterator().next() : null);
    }

    static Double getCandlesByUid(String uid) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.MarketDataService/GetCandles",
            "{\"instrumentId\": \"" + uid + "\", \"interval\": \"CANDLE_INTERVAL_DAY\", \"limit\": 1}", 2, true);
        if (json == null) return null;
        List<String> candles = extractNestedArray(json, "candles");
        if (candles.isEmpty()) return null;
        return extractMoney(candles.get(0), "close");
    }

    static String postOrder(String accountId, String figi, long quantity, String direction, String ticker, String classCode, String uid) {
        String instrumentId = !uid.isEmpty() ? uid : (!figi.isEmpty() ? figi :
            (!ticker.isEmpty() && !classCode.isEmpty() ? ticker + "_" + classCode : ""));
        if (instrumentId.isEmpty() || quantity <= 0) return null;
        String orderId = UUID.randomUUID().toString();
        String body = "{\"accountId\": \"" + accountId + "\", \"instrumentId\": \"" + instrumentId +
            "\", \"quantity\": " + quantity + ", \"direction\": \"" + direction +
            "\", \"orderType\": \"ORDER_TYPE_MARKET\", \"orderId\": \"" + orderId + "\"}";
        System.out.println("  [API] PostOrder: " + direction + " " + quantity + " лот(ов) x " + (ticker.isEmpty() ? figi : ticker));
        // No automatic retry for uncertain trading POST results (duplicate execution risk).
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OrdersService/PostOrder", body, 1, false);
        if (json == null) return null;
        String rejects = extractString(json, "rejectReason");
        if (!rejects.isEmpty() && !rejects.endsWith("_UNSPECIFIED")) {
            System.out.println("  [ERROR] Ордер отклонён: " + rejects);
            return null;
        }
        String responseOrderId = extractString(json, "orderId");
        if (responseOrderId.isEmpty()) System.out.println("  [ERROR] API не вернул orderId; результат неизвестен");
        return responseOrderId.isEmpty() ? null : responseOrderId;
    }

    static double sumRubMoney(String json, String arrayName) {
        double total = 0.0;
        for (String obj : extractNestedArray(json, arrayName)) {
            if (!"rub".equalsIgnoreCase(extractString(obj, "currency"))) continue;
            Double value = extractMoney(obj, "units");
            if (value != null) total += value;
        }
        return total;
    }

    static double extractCashTotal(String json) {
        return sumRubMoney(json, "money");
    }

    static double extractBlockedMargin(String json) {
        return sumRubMoney(json, "blocked") + sumRubMoney(json, "blockedGuarantee");
    }

    // ── Rebalance config parser ──────────────────────────────────────

    static List<RebalanceTarget> parseRebalanceConfig(String config) {
        List<RebalanceTarget> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        double weightSum = 0.0;
        for (String entry : config.split(";")) {
            entry = entry.trim();
            if (entry.isEmpty()) continue;
            String[] parts = entry.split(":", -1);
            if (parts.length != 3) throw new IllegalArgumentException("Неверный формат rebalance: " + entry);
            String type = parts[0].trim().toUpperCase(US);
            String ticker = parts[1].trim().toUpperCase(US);
            if (!Arrays.asList("STOCK", "BOND", "ETF").contains(type) || ticker.isEmpty() || "TMON@".equals(ticker))
                throw new IllegalArgumentException("Неверный тип или тикер (TMON@ управляется автоматически): " + entry);
            if (!seen.add(ticker)) throw new IllegalArgumentException("Дублирование тикера: " + ticker);
            double weight;
            try { weight = Double.parseDouble(parts[2].trim()); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Некорректный вес: " + entry); }
            if (!Double.isFinite(weight) || weight <= 0 || weight > 100)
                throw new IllegalArgumentException("Вес должен быть в диапазоне (0,100]: " + entry);
            weightSum += weight;
            result.add(new RebalanceTarget(type, ticker, weight));
        }
        if (weightSum > 100.000001) throw new IllegalArgumentException("Сумма целевых долей > 100%");
        return result;
    }

    // ── Rebalance logic ──────────────────────────────────────────────

    static boolean hasCompatibleType(InstrumentInfo inst, RebalanceTarget target) {
        String actual = inst.instrumentType == null ? "" : inst.instrumentType.trim().toLowerCase(US);
        if (actual.isEmpty()) return true; // Some FindInstrument responses omit the string type.
        if ("STOCK".equals(target.instrumentType))
            return actual.equals("share") || actual.equals("stock") || actual.equals("instrument_type_share");
        if ("BOND".equals(target.instrumentType))
            return actual.equals("bond") || actual.equals("instrument_type_bond");
        return actual.equals("etf") || actual.equals("instrument_type_etf");
    }

    /** Require an exact ticker plus the expected exchange section.
     * T_TQBR is T-Technologies, not US AT&T (T_SPBXM).
     * Do not use the first fuzzy search hit when the ticker is short. */
    static InstrumentInfo findBestInstrument(List<InstrumentInfo> instruments, RebalanceTarget target) {
        List<String> preferredSections = "STOCK".equals(target.instrumentType)
            ? Arrays.asList("TQBR") : "BOND".equals(target.instrumentType)
            ? Arrays.asList("TQOB", "TQCB") : Arrays.asList("TQTF", "SPBRU");
        for (String section : preferredSections) {
            List<InstrumentInfo> matches = new ArrayList<>();
            for (InstrumentInfo inst : instruments) {
                if (inst.ticker.equalsIgnoreCase(target.ticker)
                    && section.equalsIgnoreCase(inst.classCode)
                    && hasCompatibleType(inst, target)
                    && inst.lot > 0) matches.add(inst);
            }
            if (matches.size() == 1) return matches.get(0);
            if (matches.size() > 1) return null; // Ambiguous even within the same trading section.
        }
        return null;
    }

    static Object[] calculateRebalance(List<RebalanceTarget> targets, List<TcsPortfolioPosition> positions,
                                        double cash, InstrumentInfo tmonInstrument) {
        String tmonFigiDefault = "TCS70A106DL2";
        String tmonClassCodeDefault = "SPBRU";

        // Find TMON@ in portfolio
        TcsPortfolioPosition tmonPosition = null;
        String tmonFigi = tmonInstrument != null ? tmonInstrument.figi : tmonFigiDefault;
        String tmonClassCode = tmonInstrument != null ? tmonInstrument.classCode : tmonClassCodeDefault;
        String tmonUid = tmonInstrument != null ? tmonInstrument.uid : "";
        for (TcsPortfolioPosition pos : positions) {
            if (pos.figi.equals(tmonFigi) || pos.ticker.equalsIgnoreCase("TMON@") ||
                (pos.instrumentType.equalsIgnoreCase("ETF") && pos.figi.contains("TMON"))) {
                tmonPosition = pos;
                break;
            }
        }

        // Calculate total portfolio value
        double totalSecuritiesValue = 0.0, cashInPortfolio = 0.0;
        for (TcsPortfolioPosition pos : positions) {
            double value = pos.quantity * (pos.curPrice > 0 ? pos.curPrice : 0.0);
            if (pos.instrumentType.equalsIgnoreCase("CURRENCY")) cashInPortfolio += value;
            else if (!pos.instrumentType.equalsIgnoreCase("FUTURES")) totalSecuritiesValue += value;
        }
        double estimatedValue = totalSecuritiesValue + (cashInPortfolio > 0 ? cashInPortfolio : Math.max(0, cash));
        double totalPortfolioValue = portfolioValueFromApi != null && portfolioValueFromApi >= 0
            ? portfolioValueFromApi : estimatedValue;
        System.out.println("  Оценка по API: " + (portfolioValueFromApi != null ? fmt(portfolioValueFromApi, 2) : "нет данных"));
        double totalWeight = 0.0;
        for (RebalanceTarget t : targets) totalWeight += t.weightPercent;

        System.out.println("  Общая стоимость портфеля: " + fmt(totalPortfolioValue, 2) + " руб.");
        System.out.println("  Кэш в портфеле: " + fmt(cashInPortfolio, 2) + " руб.");
        System.out.println("  Ценные бумаги: " + fmt(totalSecuritiesValue, 2) + " руб.");
        System.out.printf("  Суммарный вес целей: %.1f%%\n", totalWeight);

        if (totalWeight > 100) {
            System.out.println("  [ERROR] Суммарный вес целей превышает 100%!");
            return new Object[]{Collections.emptyList(), Collections.emptyList()};
        }

        // Find instruments and get prices
        List<InstrumentAnalysis> analyses = new ArrayList<>();
        System.out.println();
        System.out.println("  Поиск инструментов в API и получение цен из стакана...");
        System.out.println();

        boolean missingMarketData = false;
        for (RebalanceTarget target : targets) {
            List<InstrumentInfo> allInstruments = findAllInstruments(target.ticker);
            if (allInstruments.isEmpty()) {
                System.out.println("  [WARN] Инструмент " + target.ticker + " (" + target.instrumentType + ") не найден в API");
                missingMarketData = true;
                analyses.add(new InstrumentAnalysis(target, null, 0, 0, 0, totalPortfolioValue * target.weightPercent / 100.0, 0, 0));
                continue;
            }

            InstrumentInfo instrument = findBestInstrument(allInstruments, target);
            if (instrument == null) {
                System.out.println("  [ERROR] Нет единственного совпадения тикера/площадки для " + target.ticker);
                for (InstrumentInfo candidate : allInstruments)
                    if (candidate.ticker.equalsIgnoreCase(target.ticker))
                        System.out.println("    Кандидат: " + candidate.ticker + " " + candidate.classCode
                            + " type=" + candidate.instrumentType + " figi=" + candidate.figi);
                missingMarketData = true;
                analyses.add(new InstrumentAnalysis(target, null, 0, 0, 0, totalPortfolioValue * target.weightPercent / 100.0, 0, 0));
                continue;
            }
            System.out.println("  " + target.ticker + ": classCode=" + instrument.classCode + ", figi=" + instrument.figi);

            String instrumentId = !instrument.uid.isEmpty() ? instrument.uid : (!instrument.figi.isEmpty() ?
                instrument.figi : instrument.ticker + "_" + instrument.classCode);

            // Get price from order book
            Double midPrice = getOrderBookAskPrice(instrumentId);
            double price;
            if (midPrice != null) {
                System.out.printf("    %s: стакан ask = %.2f руб.\n", target.ticker, midPrice);
                price = midPrice;
            } else {
                Double fallback = getLastPrice(instrumentId);
                if (fallback != null) {
                    System.out.printf("    %s: последняя цена = %.2f руб. (стакан недоступен)\n", target.ticker, fallback);
                    price = fallback;
                } else {
                    Double candlePrice = !instrument.uid.isEmpty() ? getCandlesByUid(instrument.uid) : null;
                    if (candlePrice != null) {
                        System.out.printf("    %s: цена свечи = %.2f руб. (стакан недоступен)\n", target.ticker, candlePrice);
                        price = candlePrice;
                    } else {
                        System.out.println("    " + target.ticker + ": [WARN] цена недоступна!");
                        price = 0.0;
                        missingMarketData = true;
                    }
                }
            }

            // Current position
            TcsPortfolioPosition pos = null;
            for (TcsPortfolioPosition p : positions) {
                if (p.ticker.equalsIgnoreCase(target.ticker) || p.figi.equals(instrument.figi)) { pos = p; break; }
            }
            double currentQty = pos != null ? pos.quantity : 0.0;
            double currentPriceForVal = pos != null && pos.curPrice > 0 ? pos.curPrice : price;
            double currentValue = currentQty * currentPriceForVal;
            double targetValue = totalPortfolioValue * target.weightPercent / 100.0;
            double diffValue = currentValue - targetValue;
            int lot = instrument != null ? instrument.lot : 1;
            // No forced minimum lot: never deliberately overshoot a small target.
            int diffQty = price > 0 ? (int)(diffValue / price / lot) : 0;

            analyses.add(new InstrumentAnalysis(target, instrument, currentQty, price, currentValue, targetValue, diffValue, diffQty));
        }

        // TMON@ calculation
        double tmonTargetWeight = 100.0 - totalWeight;
        double tmonTargetValue = totalPortfolioValue * tmonTargetWeight / 100.0;
        double tmonPositionValue = tmonPosition != null ? tmonPosition.quantity * (tmonPosition.curPrice > 0 ? tmonPosition.curPrice : 0.0) : 0.0;

        String tmonInstrumentId = !tmonUid.isEmpty() ? tmonUid : (!tmonFigi.isEmpty() ? tmonFigi : "TMON@_SPBRU");
        double[] tmonPrices = getOrderBookBestPrices(tmonInstrumentId);
        double tmonBid = tmonPrices != null ? tmonPrices[0] : 0.0;
        double tmonAsk = tmonPrices != null ? tmonPrices[1] : 0.0;
        if (tmonAsk <= 0) {
            Double lp = getLastPrice(tmonInstrumentId);
            if (lp != null) tmonAsk = tmonBid = lp;
        }
        if (tmonAsk <= 0 && !tmonUid.isEmpty()) {
            Double candle = getCandlesByUid(tmonUid);
            if (candle != null && candle > 0) tmonAsk = tmonBid = candle;
        }
        int tmonLot = tmonInstrument != null ? Math.max(1, tmonInstrument.lot) : 1;
        if (tmonAsk <= 0) {
            System.out.println("  [ERROR] Неизвестна цена TMON@. Торговый план не будет сформирован.");
            missingMarketData = true;
        }

        if (tmonTargetWeight > 0) {
            System.out.printf("    TMON@: bid=%.2f, ask=%.2f руб.\n", tmonBid, tmonAsk);
        }

        if (tmonPosition != null && tmonPosition.curPrice <= 0 && tmonAsk > 0)
            tmonPositionValue = tmonPosition.quantity * tmonAsk;
        double tmonDiffValue = tmonPositionValue - tmonTargetValue;
        // Для продажи TMON@ — bid, для покупки — ask
        int tmonDiffQty = tmonDiffValue > 0 && tmonBid > 0 ? (int)(tmonDiffValue / tmonBid / tmonLot) :
                          tmonDiffValue < 0 && tmonAsk > 0 ? (int)(tmonDiffValue / tmonAsk / tmonLot) : 0;
        if (missingMarketData) {
            System.out.println("  [ERROR] Недоступны данные для одной из целей: запрещаю формирование торговых заявок.");
            return new Object[]{analyses, Collections.emptyList()};
        }

        // Build actions
        List<RebalanceAction> actions = new ArrayList<>();
        double totalBuyAmount = 0.0;

        for (InstrumentAnalysis a : analyses) {
            if (a.diffQty < 0 && a.instrument != null) {
                int qty = -a.diffQty;
                int lot = a.instrument != null ? a.instrument.lot : 1;
                double amount = qty * lot * a.currentPrice;
                totalBuyAmount += amount;
                actions.add(new RebalanceAction("BUY", a.target.ticker, a.instrument.figi, a.instrument.classCode, a.instrument.uid, -a.diffQty, lot, a.currentPrice, amount));
            }
        }

        if (totalBuyAmount > 0) {
            if (cash >= totalBuyAmount) {
                System.out.println("  [INFO] Кэша достаточно (" + fmt(cash) + " р.) для покупок на " + fmt(totalBuyAmount) + " р.");
            } else {
                double deficit = totalBuyAmount - cash;
                // The money-market allocation is a strategic 5% target, not a fully spendable cash pool.
                int tmonMaxQty = tmonPosition != null && tmonBid > 0
                    ? Math.max(0, (int)Math.floor((tmonPositionValue - tmonTargetValue) / (tmonBid * tmonLot)))
                    : 0;
                int tmonSellQty = tmonBid > 0 ? Math.min((int)Math.ceil(deficit / (tmonBid * tmonLot) * 1.02), tmonMaxQty) : 0;
                double tmonSellAmount = tmonSellQty * tmonLot * tmonBid;
                if (tmonSellQty > 0 && tmonSellAmount > 0) {
                    System.out.println("  [INFO] Кэша недостаточно: нужно " + fmt(totalBuyAmount) + " р., есть " + fmt(cash) + " р.");
                    System.out.println("  [INFO] Продаем " + tmonSellQty + " шт. TMON@ по bid " + fmt(tmonBid, 2) + " р.");
                    actions.add(new RebalanceAction("SELL", "TMON@", tmonFigi, tmonClassCode, tmonUid, tmonSellQty, tmonLot, tmonBid, tmonSellAmount));
                }
            }
        }

        for (InstrumentAnalysis a : analyses) {
            if (a.diffQty > 0 && a.instrument != null) {
                System.out.println("  [INFO] " + a.target.ticker + ": избыточная доля +" + fmt(a.diffValue) + " р. (" + (int)a.currentQty + " шт). Бумаги не продаются — остаются в портфеле.");
            }
        }

        double totalSellAmount = 0.0;
        for (RebalanceAction a : actions) { if (a.type.equals("SELL")) totalSellAmount += a.amount; }
        double cashAfterBuysAndSells = cash + totalSellAmount - totalBuyAmount;
        // Buy the TMON@ target shortfall, not all spare cash (avoid overweighting).
        double soldTmonValue = totalSellAmount;
        double tmonShortfall = Math.max(0.0, tmonTargetValue - (tmonPositionValue - soldTmonValue));
        double safeCash = Math.max(0.0, cashAfterBuysAndSells * 0.98);
        if (tmonTargetWeight > 0 && tmonAsk > 0) {
            int tmonBuyQty = (int)(Math.min(safeCash, tmonShortfall) / (tmonAsk * tmonLot));
            double tmonBuyAmount = tmonBuyQty * tmonLot * tmonAsk;
            if (tmonBuyQty > 0) {
                System.out.println("  [INFO] TMON@: докупаем " + tmonBuyQty + " лот(ов) на " + fmt(tmonBuyAmount) + " р.");
                actions.add(new RebalanceAction("BUY", "TMON@", tmonFigi, tmonClassCode, tmonUid, tmonBuyQty, tmonLot, tmonAsk, tmonBuyAmount));
            }
        }

        if (tmonTargetWeight > 0) {
            analyses.add(new InstrumentAnalysis(
                new RebalanceTarget("ETF", "TMON@", tmonTargetWeight), tmonInstrument,
                tmonPosition != null ? tmonPosition.quantity : 0.0, tmonAsk, tmonPositionValue,
                tmonTargetValue, tmonDiffValue, tmonDiffQty));
        }

        return new Object[]{analyses, actions};
    }

    // ── Report ───────────────────────────────────────────────────────

    static void printRebalanceReport(List<InstrumentAnalysis> analyses, List<RebalanceAction> actions) {
        System.out.println();
        System.out.println("================================================================");
        System.out.println("  ОТЧЕТ ПО РЕБАЛАНСИРОВКЕ ПОРТФЕЛЯ");
        System.out.println("================================================================");
        System.out.println();

        System.out.printf("  %-8s  %-10s  %15s  %15s  %15s  %12s  %6s\n", "ТИП", "ТИКЕР", "ТЕКУЩАЯ", "ЦЕЛЕВАЯ", "РАЗНИЦА", "ЦЕНА", "ВЕС%");
        System.out.println("  " + "-".repeat(80));

        for (InstrumentAnalysis a : analyses) {
            String sign = a.diffValue > 0 ? "+" : "";
            System.out.printf("  %-8s  %-10s  %15s  %15s  %s%14s  %12s  %5.1f%%\n",
                a.target.instrumentType, a.target.ticker,
                fmt(a.currentValue) + " р.", fmt(a.targetValue) + " р.",
                sign, fmt(a.diffValue) + " р.",
                a.currentPrice > 0 ? fmt(a.currentPrice, 2) + " р." : "—",
                a.target.weightPercent);
        }
        System.out.println();

        double totalCurrent = 0.0, totalTarget = 0.0;
        for (InstrumentAnalysis a : analyses) { totalCurrent += a.currentValue; totalTarget += a.targetValue; }
        System.out.println("  ИТОГО:  текущая=" + fmt(totalCurrent) + " р.  целевая=" + fmt(totalTarget) + " р.");

        if (actions.isEmpty()) {
            System.out.println();
            boolean incomplete = analyses.stream().anyMatch(a -> a.instrument == null || a.currentPrice <= 0);
            if (incomplete) System.out.println("  [ERROR] Недостаточно рыночных данных — ребалансировка не рассчитана.");
            else System.out.println("  [INFO] Торговые действия отсутствуют. Это не гарантирует точного совпадения долей.");
        } else {
            System.out.println();
            System.out.println("================================================================");
            System.out.println("  ДЕЙСТВИЯ ДЛЯ РЕБАЛАНСИРОВКИ");
            System.out.println("================================================================");
            System.out.println();

            List<RebalanceAction> sells = new ArrayList<>(), buys = new ArrayList<>();
            for (RebalanceAction a : actions) { if (a.type.equals("SELL")) sells.add(a); else buys.add(a); }

            if (!sells.isEmpty()) {
                System.out.println("  ПРОДАЖА:");
                for (RebalanceAction a : sells) {
                    System.out.printf("    %-6s  %-10s  %5d шт  x  %12s р.  =  %12s р.\n",
                        a.type, a.ticker, a.quantity, fmt(a.price, 2), fmt(a.amount));
                }
                double totalSell = 0.0; for (RebalanceAction a : sells) totalSell += a.amount;
                System.out.println("  Итого продажа: " + fmt(totalSell) + " руб.");
                System.out.println();
            }

            if (!buys.isEmpty()) {
                System.out.println("  ПОКУПКА:");
                for (RebalanceAction a : buys) {
                    System.out.printf("    %-6s  %-10s  %5d шт  x  %12s р.  =  %12s р.\n",
                        a.type, a.ticker, a.quantity, fmt(a.price, 2), fmt(a.amount));
                }
                double totalBuy = 0.0; for (RebalanceAction a : buys) totalBuy += a.amount;
                System.out.println("  Итого покупка: " + fmt(totalBuy) + " руб.");
            }

            System.out.println();
            System.out.println("  [!] Бумаги не продаются. Для покупок продается TMON@ (денежный буфер)");
            System.out.println("================================================================");
        }
    }

    // ── Order state polling ──────────────────────────────────────────

    static String getOrderState(String accountId, String orderId) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OrdersService/GetOrderState",
            "{\"accountId\": \"" + accountId + "\", \"orderId\": \"" + orderId + "\"}", 2, false);
        if (json == null) return null;
        return extractString(json, "executionReportStatus");
    }

    /** True only for a confirmed full fill. Partial/unknown orders stop the run. */
    static boolean waitForOrderComplete(String accountId, String orderId, String ticker) {
        System.out.println("  [WAIT] Проверка исполнения " + ticker + "...");
        for (int i = 0; i < 15; i++) {
            String status = getOrderState(accountId, orderId);
            if ("EXECUTION_REPORT_STATUS_FILL".equals(status)) {
                System.out.println("  [OK] Исполнен полностью: " + ticker);
                return true;
            }
            if ("EXECUTION_REPORT_STATUS_REJECTED".equals(status) ||
                "EXECUTION_REPORT_STATUS_CANCELLED".equals(status)) {
                System.out.println("  [ERROR] Заявка " + ticker + ": " + status);
                return false;
            }
            try { Thread.sleep(2000L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        System.out.println("  [ERROR] Не подтверждено полное исполнение " + ticker + "; требуется сверка заявок.");
        return false;
    }

    // ── Execute rebalancing ──────────────────────────────────────────

    static List<String> getActiveOrders(String accountId) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OrdersService/GetOrders",
            "{\"accountId\": \"" + accountId + "\"}", 2, false);
        if (json == null) return null;
        List<String> orderIds = new ArrayList<>();
        for (String order : extractNestedArray(json, "orders")) {
            String orderId = extractString(order, "orderId");
            if (!orderId.isEmpty()) orderIds.add(orderId);
        }
        return orderIds;
    }

    static boolean cancelOrder(String accountId, String orderId) {
        String json = post("https://invest-public-api.tbank.ru/rest/tinkoff.public.invest.api.contract.v1.OrdersService/CancelOrder",
            "{\"accountId\": \"" + accountId + "\", \"orderId\": \"" + orderId + "\"}", 2, true);
        return json != null && json.contains("canceled");
    }

    /** Execution uses only a live bid/ask, never a stale last price/candle. */
    static double[] fetchPrices(RebalanceAction action) {
        String id = !action.uid.isEmpty() ? action.uid : (!action.figi.isEmpty() ? action.figi :
            action.ticker + "_" + action.classCode);
        return getOrderBookBestPrices(id);
    }

    /** Number of whole lots affordable (cannot be negative or exceed Integer.MAX_VALUE). */
    static int calcLots(double amount, double price, int lotSize) {
        if (!Double.isFinite(amount) || !Double.isFinite(price) || amount <= 0 || price <= 0 || lotSize <= 0) return 0;
        return (int)Math.min(Integer.MAX_VALUE, Math.floor(amount / price / lotSize));
    }

    /** Pure planner: 2% buffer, never buy more lots than requested by target deficits. */
    static List<RebalanceAction> planBuys(List<RebalanceAction> actions, double availableCash) {
        List<RebalanceAction> stocks = new ArrayList<>();
        RebalanceAction tmon = null;
        for (RebalanceAction a : actions) {
            if (a.quantity <= 0 || a.price <= 0) continue;
            if ("TMON@".equals(a.ticker)) tmon = a;
            else stocks.add(a);
        }
        double remaining = Math.max(0.0, availableCash * 0.98);
        // Protect the cash-fund allocation before sizing stock orders.
        int reservedTmon = tmon == null ? 0 :
            Math.min(tmon.quantity, calcLots(remaining, tmon.price, tmon.lot));
        remaining -= tmon == null ? 0.0 : reservedTmon * (double)tmon.lot * tmon.price;
        double total = 0.0;
        for (RebalanceAction a : stocks) total += a.quantity * (double)a.lot * a.price;
        double factor = total > remaining ? remaining / total : 1.0;
        Map<RebalanceAction, Integer> quantities = new LinkedHashMap<>();
        for (RebalanceAction a : stocks) {
            int lots = Math.min(a.quantity, Math.min((int)Math.floor(a.quantity * factor),
                calcLots(remaining, a.price, a.lot)));
            quantities.put(a, lots);
            remaining -= lots * a.lot * a.price;
        }
        // Redistribute affordable residue without ever exceeding a target quantity.
        for (RebalanceAction a : stocks) {
            int already = quantities.get(a);
            int extra = Math.min(a.quantity - already, calcLots(remaining, a.price, a.lot));
            quantities.put(a, already + extra);
            remaining -= extra * a.lot * a.price;
        }
        List<RebalanceAction> plan = new ArrayList<>();
        for (RebalanceAction a : stocks) {
            int lots = quantities.get(a);
            if (lots > 0) plan.add(new RebalanceAction("BUY", a.ticker, a.figi, a.classCode, a.uid,
                lots, a.lot, a.price, lots * a.lot * a.price));
        }
        if (tmon != null && reservedTmon > 0) {
            plan.add(new RebalanceAction("BUY", tmon.ticker, tmon.figi, tmon.classCode,
                tmon.uid, reservedTmon, tmon.lot, tmon.price,
                reservedTmon * (double)tmon.lot * tmon.price));
        }
        return plan;
    }

    static void executeRebalancing(String accountId, List<RebalanceAction> sellActions, List<RebalanceAction> buyActions) {
        System.out.println("\\n================================================================");
        System.out.println("  ВЫПОЛНЕНИЕ РЕБАЛАНСИРОВКИ");
        System.out.println("================================================================");

        Double initialCash = getWithdrawLimits(accountId);
        List<String> pending = getActiveOrders(accountId);
        if (initialCash == null || pending == null || !pending.isEmpty()) {
            System.out.println("  [ERROR] Нет подтверждённых данных о кэше или есть активные заявки. Торговля остановлена.");
            return;
        }
        System.out.println("  Свободный кэш: " + fmt(initialCash, 2) + " руб.");

        // Resolve all required quotes before selling the monetary fund.
        for (RebalanceAction a : sellActions) {
            if (fetchPrices(a) == null) {
                System.out.println("  [ERROR] Нет актуального стакана для продажи " + a.ticker + ". Торговля остановлена.");
                return;
            }
        }
        List<RebalanceAction> pricedBuys = new ArrayList<>();
        for (RebalanceAction a : buyActions) {
            double[] book = fetchPrices(a);
            if (book == null) {
                System.out.println("  [ERROR] Нет актуального стакана для покупки " + a.ticker + ". Торговля остановлена.");
                return;
            }
            if (a.price <= 0 || Math.abs(book[1] / a.price - 1.0) > 0.05) {
                System.out.println("  [ERROR] Аномальное изменение цены " + a.ticker + ": план=" +
                    fmt(a.price, 2) + ", стакан=" + fmt(book[1], 2) +
                    ". Возможна ошибка идентификации инструмента. Торговля остановлена.");
                return;
            }
            pricedBuys.add(new RebalanceAction("BUY", a.ticker, a.figi, a.classCode, a.uid,
                a.quantity, a.lot, book[1], a.quantity * (double)a.lot * book[1]));
        }

        for (RebalanceAction a : sellActions) {
            String orderId = postOrder(accountId, a.figi, a.quantity, "ORDER_DIRECTION_SELL",
                a.ticker, a.classCode, a.uid);
            if (orderId == null || !waitForOrderComplete(accountId, orderId, a.ticker)) {
                System.out.println("  [ERROR] Продажа не подтверждена; последующие операции отменены.");
                return;
            }
        }

        Double freshCash = getWithdrawLimits(accountId);
        if (freshCash == null) {
            System.out.println("  [ERROR] Невозможно получить остаток после продаж. Покупки отменены.");
            return;
        }

        List<RebalanceAction> plan = planBuys(pricedBuys, freshCash);
        for (RebalanceAction a : plan) {
            Double liveCash = getWithdrawLimits(accountId);
            double[] book = fetchPrices(a);
            if (liveCash == null || book == null) {
                System.out.println("  [ERROR] Цена или кэш недоступны; дальнейшая торговля остановлена.");
                return;
            }
            if (Math.abs(book[1] / a.price - 1.0) > 0.05) {
                System.out.println("  [ERROR] Цена " + a.ticker + " отклонилась от проверенной более чем на 5%. Останавливаю торговлю.");
                return;
            }
            int affordable = calcLots(liveCash * 0.98, book[1], a.lot);
            int qty = Math.min(a.quantity, affordable);
            if (qty <= 0) {
                System.out.println("  [SKIP] Недостаточно средств на " + a.ticker);
                continue;
            }
            System.out.printf("  [BUY] %s: %d лот(ов), %d шт, ask=%s р.\\n",
                a.ticker, qty, qty * a.lot, fmt(book[1], 2));
            String orderId = postOrder(accountId, a.figi, qty, "ORDER_DIRECTION_BUY",
                a.ticker, a.classCode, a.uid);
            if (orderId == null || !waitForOrderComplete(accountId, orderId, a.ticker)) {
                System.out.println("  [ERROR] Покупка не подтверждена; дальнейшая торговля остановлена.");
                return;
            }
        }
        System.out.println("  [OK] Все подтверждённые операции завершены.");
    }



    // ── Main ─────────────────────────────────────────────────────────

    public static void main(String[] args) {
        boolean autoMode = Arrays.asList(args).contains("--auto");
        String overrideAccountId = null;
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("--account")) overrideAccountId = args[++i];
        }

        System.out.println("================================================================");
        System.out.println("  REBALANCE SCANNER (Ребалансировка портфеля)");
        System.out.println("  Дата: " + LocalDate.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy")));
        if (autoMode) System.out.println("  РЕЖИМ: АВТОМАТИЧЕСКАЯ РЕБАЛАНСИРОВКА");
        System.out.println("================================================================");
        System.out.println();

        if (TCS_API_KEY.isEmpty()) {
            System.out.println("  [ERROR] Не настроен T-Invest API ключ в application.properties");
            System.exit(1);
        }

        // Determine account
        String accountId = overrideAccountId != null ? overrideAccountId : props.getProperty("tcs.accountId", "");
        if (accountId.isEmpty()) {
            System.out.println("  [WARN] Аккаунт не указан. Загрузка списка счетов...");
            List<TcsAccount> accounts = getAccounts();
            if (accounts.isEmpty()) {
                System.out.println("  [ERROR] Нет доступных счетов");
                System.exit(1);
            }
            System.out.println();
            System.out.println("  Доступные счета:");
            for (int i = 0; i < accounts.size(); i++) {
                TcsAccount acc = accounts.get(i);
                System.out.println("    " + (i + 1) + ". " + acc.name + " [" + acc.type + "] (" + acc.id + ")");
            }
            System.out.print("\n  Выберите номер счета: ");
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                int choice = Integer.parseInt(reader.readLine().trim());
                if (choice < 1 || choice > accounts.size()) { System.out.println("  [ERROR] Неверный выбор"); System.exit(1); }
                accountId = accounts.get(choice - 1).id;
                System.out.println("  Выбран: " + accounts.get(choice - 1).name + " (" + accountId + ")");
            } catch (Exception e) { System.out.println("  [ERROR] Неверный ввод"); System.exit(1); }
        }
        System.out.println("  Аккаунт: " + accountId);
        if (overrideAccountId != null) System.out.println("  [INFO] Используется аккаунт из параметров командной строки (--account)");

        // Load rebalance config
        String rebalanceConfig = props.getProperty("tcs.rebalance", "");
        if (rebalanceConfig.isEmpty()) {
            System.out.println("  [ERROR] tcs.rebalance не настроен в application.properties");
            System.out.println("  Формат: TYPE:TICKER:WEIGHT;TYPE:TICKER:WEIGHT;...");
            System.exit(1);
        }

        List<RebalanceTarget> targets;
        try { targets = parseRebalanceConfig(rebalanceConfig); }
        catch (IllegalArgumentException ex) {
            System.out.println("  [ERROR] Ошибка конфигурации: " + ex.getMessage());
            return;
        }
        if (targets.isEmpty()) {
            System.out.println("  [ERROR] Нет валидных целей в tcs.rebalance");
            System.exit(1);
        }

        System.out.println();
        System.out.println("  Цели ребалансировки:");
        for (RebalanceTarget t : targets) System.out.printf("    %s  %s  →  %.1f%%\n", t.instrumentType, t.ticker, t.weightPercent);

        // Load portfolio
        System.out.println();
        System.out.println("  Загрузка портфеля...");
        List<TcsPortfolioPosition> positions = getPortfolio(accountId);
        if (!portfolioLoaded) {
            System.out.println("  [ERROR] API портфеля недоступен. Торговля и расчёт отменены.");
            return;
        }
        Double cashResult = getWithdrawLimits(accountId);
        if (cashResult == null) {
            System.out.println("  [ERROR] Не удалось получить доступный кэш. Торговля и расчёт отменены.");
            return;
        }
        double cash = cashResult;

        System.out.println("  Позиций в портфеле: " + positions.size());
        System.out.println("  Свободный кэш: " + fmt(cash, 2) + " руб.");

        if (!positions.isEmpty()) {
            System.out.println();
            System.out.println("  Состав портфеля:");
            for (TcsPortfolioPosition pos : positions) {
                if (pos.quantity <= 0) continue;
                double value = pos.quantity * (pos.curPrice > 0 ? pos.curPrice : 0.0);
                System.out.printf("    %s (%s): %.0f шт x %s р. = %s р.\n",
                    pos.ticker.isEmpty() ? pos.figi : pos.ticker, pos.instrumentType,
                    pos.quantity, fmt(pos.curPrice > 0 ? pos.curPrice : 0.0, 2), fmt(value));
            }
        }

        // Find TMON@
        System.out.println();
        System.out.println("  Поиск TMON@ (фонд денежного рынка)...");
        List<InstrumentInfo> tmonAll = findAllInstruments("TMON@");
        InstrumentInfo tmonInstrument = null;
        for (InstrumentInfo inst : tmonAll) { if (inst.classCode.equals("SPBRU")) { tmonInstrument = inst; break; } }
        if (tmonInstrument == null && !tmonAll.isEmpty()) tmonInstrument = tmonAll.get(0);
        if (tmonInstrument != null) {
            System.out.println("  TMON@: ticker=" + tmonInstrument.ticker + ", figi=" + tmonInstrument.figi + ", classCode=" + tmonInstrument.classCode);
        } else {
            System.out.println("  [WARN] TMON@ не найден через API, используются значения по умолчанию");
        }

        // Calculate rebalance
        System.out.println();
        System.out.println("  Анализ портфеля и расчет ребалансировки...");
        Object[] result = calculateRebalance(targets, positions, cash, tmonInstrument);
        @SuppressWarnings("unchecked")
        List<InstrumentAnalysis> analyses = (List<InstrumentAnalysis>) result[0];
        @SuppressWarnings("unchecked")
        List<RebalanceAction> actions = (List<RebalanceAction>) result[1];

        // Print report
        printRebalanceReport(analyses, actions);

        // Execute if auto mode
        if (autoMode && positions.stream().anyMatch(p -> "futures".equalsIgnoreCase(p.instrumentType)
            && p.quantity != 0.0)) {
            System.out.println("  [ERROR] --auto заблокирован: в портфеле есть открытые фьючерсы. "
                + "Гарантийное обеспечение и свободные средства требуют отдельной проверки.");
            return;
        }
        if (autoMode && !actions.isEmpty()) {
            List<RebalanceAction> sellActions = new ArrayList<>();
            List<RebalanceAction> buyActions = new ArrayList<>();
            for (RebalanceAction a : actions) {
                if (a.type.equals("SELL")) sellActions.add(a);
                else buyActions.add(a);
            }
            executeRebalancing(accountId, sellActions, buyActions);
        }
    }
}
