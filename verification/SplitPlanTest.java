package app.pagebud;

import java.util.List;

/** Standalone JVM checks with no external test dependencies. */
public final class SplitPlanTest {
    public static void main(String[] args) {
        List<SplitPlan> parsed = SplitPlan.parse("5,  01 – 3 ,2-2", 5);
        if (parsed.size() != 3 || parsed.get(0).first != 4 || parsed.get(1).first != 0 ||
                parsed.get(1).last != 2 || !parsed.get(2).label().equals("Page 2"))
            throw new AssertionError("Range order, zero-based indexing or inclusive limits incorrect");
        for (String invalid : new String[]{"", "0", "-2", "1-", "1,2,", "6", "3-1", "a", "9.5", "1-1-1", "9999999999"}) {
            try {
                SplitPlan.parse(invalid, 5);
                throw new AssertionError("Accepted invalid range " + invalid);
            } catch (IllegalArgumentException expected) { }
        }
        try {
            SplitPlan.parse("1-10000,1", 10000);
            throw new AssertionError("Repeated ranges exceeded the output bound");
        } catch (IllegalArgumentException expected) { }
        System.out.println("PASS: split order, whitespace, inclusive ranges, individual pages, 11 invalid inputs, output bound.");
    }
}
