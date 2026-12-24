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
    int submitted, statusReads, holdingsReads, fill, partialCount;
    double cash = 98000, oldCash;
    String kind = "", key, id, client;
    boolean awaiting;

    @Override
    boolean tradingWindow() {
      return true;
    }

    @Override
    void pause(long millis) {}

    Map<String, Object> submitOrder(Map<String, Object> body) throws IOException {
      check(!awaiting);
      try {
        check(read("state.json").get("pending") != null);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      order = body;
      submitted++;
      awaiting = true;
      statusReads = holdingsReads = 0;
      key = str(body.get(tb() ? "instrumentId" : "symbol"));
      client = str(body.get(tb() ? "orderId" : "client_order_id"));
      id = "order-" + submitted;
      check(
          (tb() ? "TIME_IN_FORCE_FILL_AND_KILL" : "TIME_IN_FORCE_IOC")
              .equals(body.get(tb() ? "timeInForce" : "time_in_force")));
      int requested = (int) (qty(body.get("quantity")) * (tb() ? size(key) : 1));
      boolean buy = str(body.get(tb() ? "direction" : "side")).endsWith("BUY");
      check(requested > 0 && requested % size(key) == 0);
      if (key.startsWith("FUT")) check(requested == 1);
      else check(requested * price(key) <= n(cfg.getProperty("MAX_ORDER_RUB")));
      if (key.startsWith("STOCK") && buy)
        check(book.keySet().stream().noneMatch(k -> k.startsWith("FUT") || k.startsWith("OLD")));
      previous = new TreeMap<>(book);
      oldCash = cash;
      fill = requested;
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
        if (!key.startsWith("FUT")) cash -= q * price(key);
        check(cash >= 0);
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
      if (tb())
        return obj(
            "orderRequestId",
            reported,
            "orderId",
            id,
            "instrumentUid",
            key,
            "direction",
            order.get("direction"),
            "lotsRequested",
            order.get("quantity"),
            "lotsExecuted",
            fill / size(key),
            "executionReportStatus",
            "EXECUTION_REPORT_STATUS_"
                + (pending ? "NEW" : reject ? "REJECTED" : filled ? "FILL" : "CANCELLED"));
      Map<String, Object> original = new LinkedHashMap<>(order);
      original.put("account_id", account);
      original.put("client_order_id", reported);
      return obj(
          "order_id",
          id,
          "order",
          original,
          "executed_quantity",
          obj("value", fill),
          "status",
          "ORDER_STATUS_"
              + (pending ? "NEW" : reject ? "REJECTED" : filled ? "FILLED" : "CANCELED"));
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
              List.of(obj("units", available, "currency", "rub")))
          : obj(
              "account_id",
              account,
              "positions",
              securities,
              "cash",
              List.of(obj("currency_code", "RUB", "value", available)));
    }

    @Override
    Map<String, Object> call(String url, String ignored, Object data) throws Exception {
      Map<String, Object> b = data == null ? obj() : map(data);
      String path = URLDecoder.decode(url, UTF_8).split("\\?")[0];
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
      if (path.endsWith("/GetStopOrders")) return obj("stopOrders", List.of());
      if (path.endsWith("/GetOrders")) return obj("orders", List.of());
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
                future ? "FUT" : "EQUITY",
                "mic",
                future ? "RTSX" : "MISX",
                "board",
                future ? "RFUD" : "TQBR",
                "quote_currency",
                "RUB");
        return tb() ? obj("instrument", a) : a;
      }
      if (path.endsWith("/GetTradingStatus"))
        return obj(
            "tradingStatus",
            "SECURITY_TRADING_STATUS_NORMAL_TRADING",
            "limitOrderAvailableFlag",
            true,
            "apiTradeAvailableFlag",
            true);
      if (path.endsWith("/GetOrderBook")) {
        String k = str(b.get("instrumentId"));
        List<Object> quote = List.of(obj("price", price(k)));
        return obj("instrumentUid", k, "orderbookTs", Instant.now(), "bids", quote, "asks", quote);
      }
      if (path.endsWith("/quotes/latest")) {
        String k = path.split("/instruments/")[1].split("/")[0];
        return obj(
            "quote",
            obj("symbol", k, "timestamp", Instant.now(), "bid", price(k), "ask", price(k)));
      }
      throw new AssertionError("Unexpected call");
    }
  }

  static void scenario(String mode) throws Exception {
    home = Files.createTempDirectory("c10-offline-");
    Exchange ex = new Exchange();
    io = ex;
    ex.kind = mode;
    account = "test";
    base = "accounts/test";
    park = tb() ? "TMON" : "FMMM";
    cfg.setProperty("LIVE_ACCOUNT", broker + ":test");
    cfg.setProperty("MAX_ORDER_RUB", mode.equals("stress") ? "1000" : "5000");
    cfg.setProperty("MAX_FUTURES", "1");
    TradingLimits limits = new TradingLimits(broker + ":test");
    finamSessionStart = System.nanoTime();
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
    Map<String, Object> st =
        obj("migration", initial, "positions", new TreeMap<>(ex.book), "misses", 0);
    save("state.json", st);
    if (mode.equals("stop")) Files.createFile(file("STOP"));
    boolean success = Set.of("partial", "rotate", "lost", "stress", "down").contains(mode);
    try {
      executePlan(st, new Account(), top, fund, !mode.equals("down"), limits);
      check(success);
    } catch (IllegalStateException e) {
      if (success) throw e;
      check(!read("state.json").containsKey("done"));
      if (mode.equals("stop")) check(ex.submitted == 0);
      if (mode.equals("empty")) check(ex.submitted == 3 && st.get("pending") == null);
      if (mode.equals("reject")) check(ex.submitted == 1 && st.get("pending") == null);
      if (mode.equals("timeout") || mode.equals("drift") || mode.equals("wrong")) {
        check(ex.submitted == 1 && read("state.json").get("pending") != null);
        check(ex.book.getOrDefault(symbol("FUT1"), 0L) == 0);
        ex.kind = "normal";
        st = read("state.json");
        Account settled = reconcile(st);
        executePlan(st, settled, top, fund, true, limits);
        success = true;
      }
    }
    if (success) {
      check(!ex.awaiting && week(today).toString().equals(read("state.json").get("done")));
      check(st.get("pending") == null && matches(map(st.get("positions")), ex.book));
      check(ex.book.containsKey(fund.key));
      if (mode.equals("down")) check(ex.book.size() == 1);
      else {
        for (int i = 0; i < 10; i++)
          check(ex.book.get(symbol("STOCK" + i)) == (i == 9 ? 90L : 100L));
        check(ex.book.size() == 11 && ex.cash < 11);
      }
      if (mode.equals("partial")) check(ex.partialCount == 1);
      if (mode.equals("stress")) check(ex.submitted >= 100);
    }
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(home)) {
      int logged = 0;
      for (Path v : entries) {
        if (v.getFileName().toString().startsWith("order-")) logged++;
        Files.delete(v);
      }
      check(logged == ex.submitted);
    }
    Files.delete(home);
    System.out.println("PASS " + broker + " " + mode + " orders=" + ex.submitted);
  }

  public static void main(String[] argv) {
    try {
      Classifier10.args = List.of("--run");
      for (String b : List.of("tbank", "finam")) {
        broker = b;
        for (String mode :
            List.of(
                "partial", "rotate", "lost", "empty", "reject", "timeout", "drift", "wrong", "stop",
                "down", "stress")) scenario(mode);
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
