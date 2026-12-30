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
        System.out.println("RebalanceScanner BUY quantity regression tests passed");
    }
}
