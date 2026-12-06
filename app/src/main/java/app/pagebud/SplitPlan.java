package app.pagebud;

import java.util.ArrayList;
import java.util.List;

/** One inclusive, zero-based interval per output file. */
final class SplitPlan {
    final int first;
    final int last;

    SplitPlan(int first, int last) {
        this.first = first;
        this.last = last;
    }

    String label() {
        return first == last ? "Page " + (first + 1) : "Pages " + (first + 1) + "–" + (last + 1);
    }

    static List<SplitPlan> parse(String spec, int count) {
        if (count < 1 || spec == null || spec.length() > 16384)
            throw new IllegalArgumentException("Enter page numbers within this document.");
        List<SplitPlan> groups = new ArrayList<>();
        long total = 0;
        for (String token : spec.trim().replace('–', '-').split(",", -1)) {
            String[] limits = token.trim().split("\\s*-\\s*", -1);
            if (limits.length > 2 || !limits[0].matches("[0-9]{1,8}") ||
                    (limits.length == 2 && !limits[1].matches("[0-9]{1,8}")))
                throw new IllegalArgumentException("Use a comma between ranges, for example 1–3, 5.");
            int start = Integer.parseInt(limits[0]);
            int end = limits.length == 1 ? start : Integer.parseInt(limits[1]);
            if (start < 1 || end < start || end > count)
                throw new IllegalArgumentException("Use ascending ranges between 1 and " + count + ".");
            total += end - start + 1;
            if (total > 10000)
                throw new IllegalArgumentException("Split up to 10,000 output pages at a time.");
            groups.add(new SplitPlan(start - 1, end - 1));
        }
        return groups;
    }
}
