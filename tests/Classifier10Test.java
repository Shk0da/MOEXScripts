import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.net.URLDecoder;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Offline broker fixtures. Never loads application.properties or uses the live HTTP client. */
public class Classifier10Test extends Classifier10 {
  static void check(boolean ok) {
    if (!ok) throw new AssertionError();
  }

  static String symbol(String ticker) {
    return tb() ? ticker : ticker + (ticker.startsWith("FUT") ? "@RTSX" : "@MISX");
  }

  static String ticker(String key) {
    return key.split("@")[0];
  }

  static long size(String key) {
    return key.startsWith("STOCK") ? 10 : 1;
  }

  static int price(String key) {
    return key.startsWith(park) ? 10 : 100;
  }

  static class Exchange extends BrokerIO {
    Map<String, Long> book = new TreeMap<>(), previous;
    Map<String, Object> order;
    int submitted, statusReads, holdingsReads, fill, partialCount, marketChecks, currencyReads;
    double cash = 98000, oldCash, cny;
    Set<String> bondSales = new HashSet<>();
    String kind = "", key, id, client;
    boolean awaiting;

    @Override
    void pause(long millis) {}

    Map<String, Object> submitOrder(Map<String, Object> body) throws IOException {
      check(!awaiting);
      if (!kind.equals("legacy")) check(!Files.exists(file("state.json")));
      order = body;
      submitted++;
      awaiting = true;
      statusReads = holdingsReads = 0;
      key = str(body.get(tb() ? "instrumentId" : "symbol"));
      client = str(body.get(tb() ? "orderId" : "client_order_id"));
      id = "order-" + submitted;
      check("ORDER_TYPE_MARKET".equals(body.get(tb() ? "orderType" : "type")));
      check(
          !body.containsKey("price")
              && !body.containsKey("priceType")
              && !body.containsKey("limit_price"));
      if (tb()) {
        check(
            !body.containsKey("timeInForce")
                && Boolean.FALSE.equals(body.get("confirmMarginTrade")));
      } else {
        check("TIME_IN_FORCE_DAY".equals(body.get("time_in_force")));
      }
      int requested = (int) (qty(body.get("quantity")) * (tb() ? size(key) : 1));
      boolean buy = str(body.get(tb() ? "direction" : "side")).endsWith("BUY");
      check(requested > 0 && requested % size(key) == 0);
      if (key.startsWith("FUT")) check(requested == Math.abs(book.get(key)));
      else if (key.startsWith("BOND")) {
        check(!buy && requested == book.get(key) && bondSales.add(key));
      }
      if (kind.equals("delta") && key.startsWith("STOCK"))
        check(buy && key.equals(symbol("STOCK9")) && requested == 10);
      if (kind.equals("maxlots") && buy && !key.startsWith("FUT"))
        check(requested <= 2 * size(key));
      if (key.startsWith("STOCK") && buy)
        check(book.keySet().stream().noneMatch(k -> k.startsWith("FUT") || k.startsWith("OLD")));
      if (kind.equals("mixed")) check(!key.equals(symbol("STOCK0")));
      if (kind.equals("shortfund") && key.startsWith("STOCK"))
        check(book.getOrDefault(symbol(park), 0L) >= 0);
      previous = new TreeMap<>(book);
      oldCash = cash;
      fill = requested;
      if (kind.equals("stress") && key.startsWith("STOCK")) fill = (int) size(key);
      if (kind.equals("bondpartial")) fill--;
      if (kind.equals("empty") || kind.equals("reject")) fill = 0;
      if (kind.equals("partial") && requested > size(key) && partialCount == 0) {
        fill = (int) size(key);
        partialCount++;
      }
      long q = buy ? fill : -fill;
      if (fill != 0) {
        long held = book.getOrDefault(key, 0L) + q;
        if (!key.startsWith("FUT")) check(held >= 0);
        if (held == 0) book.remove(key);
        else book.put(key, held);
        if (!key.startsWith("FUT")) {
          double cost = kind.equals("slip") && buy ? 1.001 : 1;
          if (kind.equals("jump") && key.startsWith(park)) cost = 1.02;
          if (key.startsWith("BOND_TQOY")) cny -= q * price(key);
          else cash -= q * price(key) * cost;
        }
        check(cash >= 0 || kind.equals("jump"));
      }
      if (kind.equals("lost") && submitted == 1) throw new IOException("lost reply");
      return obj(tb() ? "orderId" : "order_id", id);
    }

    Map<String, Object> result() {
      statusReads++;
      boolean pending = kind.equals("timeout") || statusReads == 1;
      boolean reject = kind.equals("reject");
      boolean filled = fill == qty(order.get("quantity")) * (tb() ? size(key) : 1);
      String reported = kind.equals("wrong") ? "wrong-id" : client;
      String type =
          kind.equals("wrongtype")
              ? "ORDER_TYPE_LIMIT"
              : str(order.get(tb() ? "orderType" : "type"));
      if (tb())
        return obj(
            "orderRequestId",
            reported,
            "orderId",
            id,
            "orderType",
            type,
            "instrumentUid",
            key,
            "direction",
            order.get("direction"),
            "lotsRequested",
            order.get("quantity"),
            "lotsExecuted",
            kind.equals("wrongfill") ? 0 : fill / size(key),
            "executionReportStatus",
            "EXECUTION_REPORT_STATUS_"
                + (pending
                    ? (kind.equals("partial") ? "PARTIALLYFILL" : "NEW")
                    : reject ? "REJECTED" : filled ? "FILL" : "CANCELLED"));
      Map<String, Object> original = new LinkedHashMap<>(order);
      original.put("account_id", account);
      original.put("type", type);
      original.put("client_order_id", reported);
      return obj(
          "order_id",
          id,
          "order",
          original,
          "executed_quantity",
          obj("value", kind.equals("wrongfill") ? 0 : fill),
          "status",
          "ORDER_STATUS_"
              + (pending
                  ? (kind.equals("partial") ? "PARTIALLY_FILLED" : "NEW")
                  : reject
                      ? "REJECTED"
                      : filled ? (kind.equals("executed") ? "EXECUTED" : "FILLED") : "CANCELED"));
    }

    Map<String, Object> portfolio() {
      boolean stale = awaiting && ++holdingsReads == 1;
      Map<String, Long> actual = stale ? previous : book;
      double available = awaiting && holdingsReads <= 2 ? oldCash : cash;
      if (awaiting && !stale && available == cash) awaiting = false;
      if (kind.equals("drift") && submitted > 0) actual = Map.of("extra", 1L);
      List<Object> securities = new ArrayList<>(), futures = new ArrayList<>();
      actual.forEach(
          (s, q) -> {
            if (tb())
              (s.startsWith("FUT") ? futures : securities)
                  .add(obj("instrumentUid", s, "balance", q));
            else securities.add(obj("symbol", s, "quantity", obj("value", q)));
          });
      return tb()
          ? obj(
              "securities",
              securities,
              "futures",
              futures,
              "money",
              List.of(
                  obj("units", available, "currency", "rub"),
                  obj(
                      "currency",
                      "cny",
                      "units",
                      (long) cny,
                      "nano",
                      Math.round((cny - (long) cny) * 1e9))))
          : obj(
              "account_id",
              account,
              "positions",
              securities,
              "cash",
              List.of(
                  obj("currency_code", "RUB", "value", available),
                  obj("currency_code", "CNY", "value", cny)));
    }

    @Override
    Map<String, Object> call(String url, String ignored, Object data) throws Exception {
      Map<String, Object> b = data == null ? obj() : map(data);
      String path = URLDecoder.decode(url, UTF_8).split("\\?")[0];
      if (path.endsWith("/sessions")) {
        check(!tb() && "fake-finam".equals(b.get("secret")));
        return obj("token", "test-session");
      }
      check((tb() ? "fake-tcs" : "test-session").equals(ignored));
      if (path.endsWith("/GetAccounts"))
        return obj(
            "accounts",
            List.of(
                obj(
                    "id",
                    account,
                    "status",
                    "ACCOUNT_STATUS_OPEN",
                    "accessLevel",
                    "ACCOUNT_ACCESS_LEVEL_FULL_ACCESS")));
      if (path.endsWith("/GetPositions") || path.endsWith("/" + base)) return portfolio();
      if (path.endsWith("/Currencies")) {
        check(tb() && ++currencyReads == 1);
        List<Object> instruments = new ArrayList<>();
        for (int lot : new int[] {5000, 1000, 1})
          instruments.add(
              obj(
                  "currency",
                  "rub",
                  "nominal",
                  obj("currency", "cny"),
                  "lot",
                  lot,
                  "apiTradeAvailableFlag",
                  true,
                  "sellAvailableFlag",
                  lot != 1));
        return obj("instruments", kind.equals("cnymissing") ? List.of() : instruments);
      }
      if (path.endsWith("/GetStopOrders")) return obj("stopOrders", List.of());
      if (kind.equals("active")
          && (path.endsWith("/GetOrders") || path.endsWith("/orders") && data == null))
        return obj("orders", List.of(obj("status", "ORDER_STATUS_NEW")));
      if (path.endsWith("/GetOrders")) return obj("orders", List.of());
      if (path.endsWith("/GetMaxLots")) {
        check(tb() && account.equals(b.get("accountId")) && !b.containsKey("price"));
        String s = str(b.get("instrumentId"));
        check(!s.startsWith("FUT") && !s.startsWith("OLD"));
        marketChecks++;
        if (kind.equals("missinglimit")) return obj("buyLimits", obj());
        int max =
            kind.equals("maxlots") ? 2 : kind.equals("zero") && s.startsWith(park) ? 0 : 100000;
        return obj(
            "buyLimits",
            obj("buyMaxMarketLots", str(max)),
            "buyMarginLimits",
            obj("buyMaxMarketLots", "900000"));
      }
      if (path.endsWith("/PostOrder") || path.endsWith("/orders") && data != null)
        return submitOrder(b);
      if (path.endsWith("/GetOrderState")) {
        boolean lost = kind.equals("lost") && submitted == 1;
        check((lost ? client : id).equals(b.get("orderId")));
        check(
            (lost ? "ORDER_ID_TYPE_REQUEST" : "ORDER_ID_TYPE_EXCHANGE")
                .equals(b.get("orderIdType")));
        return result();
      }
      if (path.endsWith("/orders"))
        return obj(
            "orders",
            awaiting && kind.equals("lost") && submitted == 1 ? List.of(result()) : List.of());
      if (path.endsWith("/orders/" + id)) return result();
      if (path.endsWith("/GetInstrumentBy") || path.contains("/assets/")) {
        String k = tb() ? str(b.get("id")) : path.split("/assets/")[1].split("/")[0];
        boolean future = k.startsWith("FUT");
        boolean bond = k.startsWith("BOND_");
        if (path.endsWith("/params"))
          return obj(
              "account_id", account, "symbol", k, "trade_lot_size", size(k), "is_tradable", true);
        Map<String, Object> a =
            obj(
                "ticker",
                ticker(k),
                "uid",
                k,
                "lot",
                size(k),
                "apiTradeAvailableFlag",
                true,
                "instrumentType",
                future ? "futures" : "share",
                "currency",
                "rub",
                "classCode",
                "TQBR",
                "type",
                future ? "FUT" : bond ? "BONDS" : "EQUITY",
                "mic",
                future ? "RTSX" : "MISX",
                "board",
                future ? "RFUD" : bond ? ticker(k).substring(5) : "TQBR",
                "quote_currency",
                k.startsWith("BOND_TQOY") ? "CNY" : "RUB");
        return tb() ? obj("instrument", a) : a;
      }
      if (path.endsWith("/GetTradingStatus"))
        return obj(
            "tradingStatus",
            "SECURITY_TRADING_STATUS_NORMAL_TRADING",
            "marketOrderAvailableFlag",
            !kind.equals("unavailable"),
            "limitOrderAvailableFlag",
            kind.equals("unavailable"),
            "apiTradeAvailableFlag",
            true);
      if (path.endsWith("/GetOrderBook")) {
        String k = str(b.get("instrumentId"));
        List<Object> quote = List.of(obj("price", price(k)));
        return obj(
            "instrumentUid",
            k,
            "orderbookTs",
            Instant.now(),
            "bids",
            quote,
            "asks",
            kind.equals("wide") ? List.of(obj("price", price(k) * 1.01)) : quote);
      }
      if (path.endsWith("/quotes/latest")) {
        String k = path.split("/instruments/")[1].split("/")[0];
        return obj(
            "quote",
            obj(
                "symbol",
                k,
                "timestamp",
                Instant.now(),
                "bid",
                price(k),
                "ask",
                kind.equals("wide") ? price(k) * 1.01 : price(k)));
      }
      throw new AssertionError("Unexpected call");
    }
  }

  static void scenario(String mode) throws Exception {
    home = Files.createTempDirectory("c10-offline-");
    Exchange ex = new Exchange();
    io = ex;
    ex.kind = mode;
    cnySellLot = 0;
    if (mode.equals("cnydust") || mode.equals("cnymissing")) ex.cny = 0.1;
    if (mode.equals("cnybelow")) ex.cny = 999.999999999;
    if (mode.equals("cnylot")) ex.cny = 1000;
    if (mode.equals("cnynegative")) ex.cny = -0.1;
    park = tb() ? "TMON" : "FMMM";
    Classifier10.args = List.of("--broker", broker, "--account", "test", "--run");
    cfg.clear();
    cfg.setProperty("tcs.apiKey", "fake-tcs");
    if (!tb()) cfg.setProperty("finam.apiKey", "fake-finam");
    cfg.setProperty(tb() ? "tcs.accountId" : "finam.accountId", "different");
    connectBroker();
    check("test".equals(account) && "accounts/test".equals(base));
    cache.clear();
    hist.clear();
    List<Asset> top = new ArrayList<>();
    Asset fund = asset(symbol(park));
    for (int i = 0; i < 10; i++) top.add(asset(symbol("STOCK" + i)));
    for (int d = 1; d <= 63; d++) {
      Map<String, Double> row = new HashMap<>();
      for (Asset x : top) {
        row.put("price_" + x.s, 100.0);
        row.put("amount_" + x.s, 50000000.0);
      }
      hist.put(today.minusDays(d), row);
    }
    universe.clear();
    for (Asset x : top) universe.add(x.s);
    universe.add("STOCK11");
    boolean initial = !mode.equals("rotate");
    if (initial) {
      ex.book.put(symbol("FUT1"), -1L);
      ex.book.put(symbol("FUT2"), 2L);
      ex.book.put(symbol("OLD"), 20L);
    } else {
      ex.cash = 0;
      ex.book.put(fund.key, 9000L);
      ex.book.put(symbol("STOCK11"), 100L);
      hist.values()
          .forEach(
              m -> {
                m.put("price_STOCK11", 100.0);
                m.put("amount_STOCK11", 50000000.0);
              });
    }
    if (mode.equals("legacy")) Files.writeString(file("state.json"), "old file, never read");
    if (mode.startsWith("bond")) {
      ex.book.clear();
      ex.book.put(symbol("BOND_TQRD"), 107L);
      ex.book.put(symbol("BOND_TQOY"), 10L);
      ex.book.put(symbol("BOND_TQCB"), 68L);
      ex.book.put(symbol("BOND_TQOB"), 20L);
      ex.cash = 80500;
    }
    if (mode.equals("shortfund")) {
      ex.book.put(fund.key, -20L);
      ex.cash += 200;
    }
    if (mode.equals("mixed")) {
      ex.book.put(symbol("STOCK0"), 100L);
      ex.cash -= 10000;
    }
    if (mode.equals("delta") || mode.equals("aligned")) {
      ex.book.clear();
      for (int i = 0; i < 9; i++) ex.book.put(symbol("STOCK" + i), 100L);
      if (mode.equals("delta")) {
        ex.book.put(symbol("STOCK9"), 80L);
        ex.cash = 2000;
      } else {
        ex.book.put(symbol("STOCK9"), 90L);
        ex.book.put(fund.key, 99L);
        ex.cash = 10;
      }
    }
    if (mode.equals("stop")) Files.createFile(file("STOP"));
    boolean success =
        Set.of(
                "partial",
                "rotate",
                "lost",
                "stress",
                "down",
                "maxlots",
                "slip",
                "zero",
                "executed",
                "cnydust",
                "cnybelow",
                "bonds",
                "mixed",
                "shortfund",
                "delta",
                "aligned",
                "legacy")
            .contains(mode);
    int unconfirmed = 0;
    try {
      if (mode.equals("preview") || mode.equals("bondpreview")) {
        Classifier10.args = List.of("--preview");
        rebalance(top, fund, true);
        check(ex.submitted == 0);
      } else {
        rebalance(top, fund, !mode.equals("down"));
        check(success);
      }
    } catch (IllegalStateException e) {
      if (success || mode.equals("preview") || mode.equals("bondpreview")) throw e;
      if (mode.startsWith("cny")) check(ex.submitted == 0 && e.getMessage().contains("CNY"));
      if (mode.equals("bondpartial"))
        check(ex.submitted == 1 && e.getMessage().contains("не полностью"));
      if (Set.of("stop", "active", "unavailable", "wide").contains(mode)) check(ex.submitted == 0);
      if (mode.equals("jump"))
        check(ex.cash < 0 && e.getMessage().contains("отрицательный остаток"));
      if (mode.equals("missinglimit"))
        check(ex.submitted == 3 && e.getMessage().contains("Missing market buy limit"));
      if (mode.equals("empty")) check(ex.submitted == 3);
      if (mode.equals("reject")) check(ex.submitted == 1);
      if (Set.of("timeout", "drift", "wrong", "wrongtype", "wrongfill").contains(mode)) {
        if (mode.equals("wrongfill")) check(e.getMessage().contains("Inconsistent full fill"));
        check(ex.submitted == 1 && !ex.book.containsKey(symbol("FUT1")));
        unconfirmed = 1;
        // A new process sees the settled position at the broker after the outage.
        ex.kind = "normal";
        ex.awaiting = false;
        rebalance(top, fund, true);
        success = true;
      }
    } finally {
      Classifier10.args = List.of("--run");
    }
    if (mode.equals("legacy"))
      check(Files.readString(file("state.json")).equals("old file, never read"));
    else check(!Files.exists(file("state.json")));
    if (success) {
      check(!ex.awaiting);
      if (tb() && !mode.equals("aligned")) check(ex.marketChecks > 0);
      check(ex.book.containsKey(fund.key) != mode.equals("zero"));
      if (mode.equals("aligned")) check(ex.submitted == 0);
      if (mode.equals("delta")) check(ex.submitted == 2);
      if (mode.startsWith("cny")) {
        Account verified = new Account();
        check(
            verified.cash == ex.cash
                && verified.cny == ex.cny
                && ex.currencyReads == 1
                && cnySellLot == 1000);
      }
      if (mode.equals("bonds")) check(ex.bondSales.size() == 4 && ex.cny == 1000);
      if (mode.equals("rotate") || mode.equals("partial") || mode.equals("delta")) {
        int previous = ex.submitted;
        rebalance(top, fund, true);
        check(ex.submitted == previous);
      }
      if (mode.equals("down")) check(ex.book.size() == 1);
      else {
        for (int i = 0; i < 10; i++)
          check(ex.book.get(symbol("STOCK" + i)) == (i == 9 ? 90L : 100L));
        if (mode.equals("zero")) check(ex.book.size() == 10 && ex.cash == 1000);
        else check(ex.book.size() == 11 && ex.cash < 11);
      }
      if (mode.equals("partial")) check(ex.partialCount == 1);
      if (mode.equals("stress")) check(ex.submitted >= 100);
    }
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(home)) {
      int logged = 0;
      for (Path v : entries) {
        if (v.getFileName().toString().startsWith("order-")) {
          Map<String, Object> journal = parse(Files.readString(v));
          check("ORDER_TYPE_MARKET".equals(journal.get("orderType")));
          check(n(journal.get("referencePrice")) > 0 && journal.containsKey("cashAfter"));
          logged++;
        }
        Files.delete(v);
      }
      check(logged + unconfirmed == ex.submitted);
    }
    Files.delete(home);
    System.out.println("PASS " + broker + " " + mode + " orders=" + ex.submitted);
  }

  static void propertySelection(String selectedBroker) throws Exception {
    broker = selectedBroker;
    io = new Exchange();
    cfg.clear();
    cfg.load(
        new StringReader(
            "tcs.apiKey=fake-tcs\nfinam.apiKey=fake-finam\n"
                + "tcs.accountId=t-account\nfinam.accountId=f-account\n"));
    Classifier10.args = List.of("--broker", broker, "--preview");
    connectBroker();
    check(account.equals(tb() ? "t-account" : "f-account"));
    Classifier10.args = List.of("--broker", broker, "--account", "chosen", "--run");
    connectBroker();
    check(account.equals("chosen") && base.equals("accounts/chosen"));
    cfg.remove(tb() ? "tcs.apiKey" : "finam.apiKey");
    try {
      connectBroker();
      throw new AssertionError("Missing broker key accepted");
    } catch (IllegalStateException e) {
      check(e.getMessage().contains(tb() ? "tcs.apiKey" : "finam.apiKey"));
    }
    System.out.println("PASS " + broker + " properties and command-line account");
  }

  public static void main(String[] argv) {
    try {
      Classifier10.args = List.of("--run");
      for (String b : List.of("tbank", "finam")) {
        propertySelection(b);
        broker = b;
        for (String mode :
            List.of(
                "partial",
                "rotate",
                "lost",
                "empty",
                "reject",
                "timeout",
                "drift",
                "wrong",
                "stop",
                "down",
                "stress",
                "slip",
                "jump",
                "wide",
                "wrongtype",
                "wrongfill",
                "preview",
                "aligned",
                "delta",
                "active",
                "shortfund",
                "mixed",
                "legacy")) scenario(mode);
        if (tb())
          for (String mode :
              List.of(
                  "unavailable",
                  "maxlots",
                  "missinglimit",
                  "zero",
                  "cnydust",
                  "cnybelow",
                  "cnylot",
                  "cnynegative",
                  "cnymissing")) scenario(mode);
        else
          for (String mode : List.of("executed", "bonds", "bondpartial", "bondpreview"))
            scenario(mode);
      }
      home = Files.createTempDirectory("history-test");
      hist.clear();
      LocalDate last = LocalDate.of(2035, 1, 1);
      for (int i = 0; i < 700; i++) {
        String date = last.minusDays(i).toString();
        Files.writeString(
            file("day-" + date + ".json"), json(obj("date", date, "prices", obj("price_TEST", 1))));
      }
      Files.writeString(file("week-unused.json"), "must not be read");
      loadHistory();
      check(
          weeks.isEmpty()
              && hist.size() == 340
              && hist.firstKey().equals(last.minusDays(339))
              && hist.lastKey().equals(last));
      try (DirectoryStream<Path> entries = Files.newDirectoryStream(home)) {
        for (Path v : entries) Files.delete(v);
      }
      Files.delete(home);
      System.out.println("PASS bounded history");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }
}
