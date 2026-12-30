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

        int plannedTmon = 0;
        for (RebalanceScanner.RebalanceAction a : plan) {
            if ("TMON@".equals(a.ticker)) plannedTmon += a.quantity;
        }
        check(plannedTmon == 23, "Money-market target must be reserved before stock orders");

        List<RebalanceScanner.RebalanceAction> cashShortPlan = RebalanceScanner.planBuys(
            Arrays.asList(sberp, phor, tmon), 1000);
        int stockOrders = 0, moneyFundLots = 0;
        for (RebalanceScanner.RebalanceAction a : cashShortPlan) {
            if ("TMON@".equals(a.ticker)) moneyFundLots += a.quantity;
            else stockOrders += a.quantity;
        }
        check(moneyFundLots > 0, "Prioritize affordable money-fund allocation under cash shortage");
        check(stockOrders <= 58 + 1, "Never exceed total stock requirements");
        check(RebalanceScanner.calcLots(0, 100, 1) == 0, "Zero cash");
        check(RebalanceScanner.calcLots(100, 0, 1) == 0, "Missing price");
        check(RebalanceScanner.calcLots(1000, 100, 10) == 1, "Lot sizing");

        boolean duplicateRejected = false;
        try { RebalanceScanner.parseRebalanceConfig("STOCK:SBERP:16;STOCK:SBERP:10"); }
        catch (IllegalArgumentException ex) { duplicateRejected = true; }
        check(duplicateRejected, "Duplicate tickers should fail closed");

        RebalanceScanner.RebalanceTarget tTarget = new RebalanceScanner.RebalanceTarget("STOCK", "T", 5);
        RebalanceScanner.InstrumentInfo russianT = new RebalanceScanner.InstrumentInfo(
            "TCS80A107UL4", "T", "TQBR", "stock", "", "", "russian-uid", 1);
        RebalanceScanner.InstrumentInfo americanT = new RebalanceScanner.InstrumentInfo(
            "BBG000BSJK37", "T", "SPBXM", "share", "", "", "american-uid", 1);
        RebalanceScanner.InstrumentInfo unrelatedT = new RebalanceScanner.InstrumentInfo(
            "another", "TT", "TQBR", "share", "", "", "unrelated-uid", 1);
        check(RebalanceScanner.findBestInstrument(Arrays.asList(americanT, russianT, unrelatedT), tTarget)
                == russianT, "T must resolve to MOEX T-Technologies, not AT&T");
        RebalanceScanner.InstrumentInfo enumT = new RebalanceScanner.InstrumentInfo(
            "TCS80A107UL4", "T", "TQBR", "INSTRUMENT_TYPE_SHARE", "", "", "russian-uid", 1);
        check(RebalanceScanner.findBestInstrument(Arrays.asList(enumT, americanT), tTarget) == enumT,
            "T search must accept API enum type");
        RebalanceScanner.InstrumentInfo emptyTypeT = new RebalanceScanner.InstrumentInfo(
            "TCS80A107UL4", "T", "TQBR", "", "", "", "russian-uid", 1);
        check(RebalanceScanner.findBestInstrument(Arrays.asList(emptyTypeT, americanT), tTarget)
                == emptyTypeT, "T search must accept omitted type on correct venue");
        check(RebalanceScanner.findBestInstrument(Arrays.asList(americanT, unrelatedT), tTarget) == null,
            "Never fall back to US AT&T or an inexact ticker");
        check(RebalanceScanner.findBestInstrument(Arrays.asList(russianT, enumT), tTarget) == null,
            "Ambiguous Russian T results must not auto-select");
        System.out.println("RebalanceScanner regression tests PASSED");
    }
}
