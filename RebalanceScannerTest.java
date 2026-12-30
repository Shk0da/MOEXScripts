/** Regression tests for the ONLY modified behaviour: final stock BUY quantities.
 * No API calls or trading orders are made. */
public class RebalanceScannerTest {
    static void assertEquals(int expected, int actual, String label) {
        if (expected != actual)
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) {
        assertEquals(58, RebalanceScanner.limitPurchaseLots(58, 70), "SBERP not 70");
        assertEquals(1, RebalanceScanner.limitPurchaseLots(1, 8), "PHOR not 8");
        assertEquals(4, RebalanceScanner.limitPurchaseLots(4, 8), "T not 8");
        assertEquals(6, RebalanceScanner.limitPurchaseLots(7, 6), "CHMF affordable quantity");
        assertEquals(0, RebalanceScanner.limitPurchaseLots(0, 100), "No unplanned purchase");
        assertEquals(0, RebalanceScanner.limitPurchaseLots(1, 0), "No cash");
        assertEquals(1, RebalanceScanner.limitPurchaseLots(1, 100), "Skip retry max PHOR");
        assertEquals(58, RebalanceScanner.limitPurchaseLots(58,
            RebalanceScanner.calcLots(20000, 275.72, 1)), "SBERP original cap");

        String quotes = "{\"lastPrices\":[{\"figi\":\"TCS03A108X38\",\"instrumentUid\":\"uid-x5\","
            + "\"ticker\":\"X5\",\"classCode\":\"TQBR\",\"price\":{\"units\":\"1912\",\"nano\":0}}]}";
        java.util.Map<String, Double> parsed = RebalanceScanner.parseLastPrices(quotes);
        if (!Double.valueOf(1912.0).equals(parsed.get("uid-x5"))
            || !Double.valueOf(1912.0).equals(parsed.get("TCS03A108X38"))
            || !Double.valueOf(1912.0).equals(parsed.get("X5_TQBR")))
            throw new AssertionError("X5 returned identifiers must map to the last price");

        RebalanceScanner.InstrumentInfo historical = new RebalanceScanner.InstrumentInfo(
            "TCS78A108X38", "X5", "TQBR", "share", "", "", "oldUid", 1);
        RebalanceScanner.InstrumentInfo verified = new RebalanceScanner.InstrumentInfo(
            "TCS03A108X38", "X5", "TQBR", "share", "", "RU000A108X38", "newUid", 1);
        if (RebalanceScanner.selectX5FromSearch(java.util.Arrays.asList(historical, verified),
                historical) != verified)
            throw new AssertionError("Must prefer verified X5 candidate to legacy FIGI");

        if (RebalanceScanner.quoteConsistentWithHolding(1125.20, 267.66))
            throw new AssertionError("Wrong T price must fail validation");
        if (!RebalanceScanner.quoteConsistentWithHolding(270.34, 267.66))
            throw new AssertionError("Valid T price must pass validation");
        if (RebalanceScanner.quoteConsistentWithHolding(0, 267.66))
            throw new AssertionError("Missing quote must be rejected");

        java.util.List<RebalanceScanner.RebalanceAction> targets = java.util.Arrays.asList(
            new RebalanceScanner.RebalanceAction("BUY","LSNGP","figi","TQBR","uid",1,10,351.90,3519.0),
            new RebalanceScanner.RebalanceAction("BUY","SNGSP","figi","TQBR","uid",4,10,42.77,1710.80),
            new RebalanceScanner.RebalanceAction("BUY","X5","figi","TQBR","uid",1,1,0,0));
        if (RebalanceScanner.wouldFundAnyBuy(47.94, 170.70, targets))
            throw new AssertionError("One TMON unit cannot fund any planned target lot");
        if (!RebalanceScanner.wouldFundAnyBuy(47.94, 4000, targets))
            throw new AssertionError("Sufficient TMON proceeds should allow a stock purchase");
        if (RebalanceScanner.wouldFundAnyBuy(47.94, 100000,
            java.util.Collections.singletonList(
              new RebalanceScanner.RebalanceAction("BUY","X5","figi","TQBR","uid",1,1,0,0))))
            throw new AssertionError("Zero-price X5 cannot justify selling TMON");
        System.out.println("RebalanceScanner BUY quantity regression tests passed");
    }
}
