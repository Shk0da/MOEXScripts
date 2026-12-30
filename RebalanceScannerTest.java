import java.util.*;

public class RebalanceScannerTest {
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        check(Math.abs(RebalanceScanner.extractMoney(
            "{\"price\":{\"units\":\"-3\",\"nano\":-250000000}}", "price") + 3.25) < 1e-8,
            "Signed MoneyValue must be parsed correctly");
        check(Math.abs(RebalanceScanner.extractMoney(
            "{\"price\":{\"units\":\"5\",\"nano\":250000000},\"other\":{\"units\":\"100\"}}", "price") - 5.25) < 1e-8,
            "MoneyValue must not borrow a neighbouring field");

        String cash = "{\"money\":[{\"currency\":\"rub\",\"units\":\"100\",\"nano\":700000000},"
            + "{\"currency\":\"usd\",\"units\":\"50\",\"nano\":0}],"
            + "\"blocked\":[{\"currency\":\"rub\",\"units\":\"20\",\"nano\":250000000}]}";
        check(Math.abs(RebalanceScanner.extractCashTotal(cash) - 100.7) < 1e-8, "Rubles only");
        check(Math.abs(RebalanceScanner.extractBlockedMargin(cash) - 20.25) < 1e-8, "Blocked rubles");

        RebalanceScanner.RebalanceAction phor = new RebalanceScanner.RebalanceAction(
            "BUY", "PHOR", "figi1", "TQBR", "uid1", 1, 1, 4700, 4700);
        RebalanceScanner.RebalanceAction sberp = new RebalanceScanner.RebalanceAction(
            "BUY", "SBERP", "figi2", "TQBR", "uid2", 58, 1, 275.72, 58 * 275.72);
        RebalanceScanner.RebalanceAction tmon = new RebalanceScanner.RebalanceAction(
            "BUY", "TMON@", "figi3", "SPBRU", "uid3", 23, 1, 170.5, 23 * 170.5);

        List<RebalanceScanner.RebalanceAction> plan = RebalanceScanner.planBuys(
            Arrays.asList(sberp, phor, tmon), 10000);
        double total = 0;
        for (RebalanceScanner.RebalanceAction action : plan) {
            total += action.amount;
            if (action.ticker.equals("PHOR")) check(action.quantity <= 1, "PHOR must never be expanded to 8 lots");
            if (action.ticker.equals("SBERP")) check(action.quantity <= 58, "SBERP cannot exceed target deficit");
            if (action.ticker.equals("TMON@")) check(action.quantity <= 23, "TMON cannot exceed target deficit");
        }
        check(total <= 9800.01, "Must preserve 2% cash buffer");
        check(RebalanceScanner.calcLots(0, 100, 1) == 0, "Zero cash");
        check(RebalanceScanner.calcLots(100, 0, 1) == 0, "Missing price");
        check(RebalanceScanner.calcLots(1000, 100, 10) == 1, "Lot sizing");

        boolean duplicateRejected = false;
        try { RebalanceScanner.parseRebalanceConfig("STOCK:SBERP:16;STOCK:SBERP:10"); }
        catch (IllegalArgumentException ex) { duplicateRejected = true; }
        check(duplicateRejected, "Duplicate tickers should fail closed");

        System.out.println("RebalanceScanner regression tests PASSED");
    }
}
