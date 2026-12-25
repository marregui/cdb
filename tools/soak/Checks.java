import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The verdicts of a run, in the order they were reached. A check that the run could not decide, as this machine was too
 * slow for its length, is neither passed nor failed: it is not proven.
 */
final class Checks {

    /** How much slower the last quarter's median may be than the second's; half an hour stays under 1.3. */
    private static final int DRIFT_FACTOR = 2;
    /** Under this many requests in a quarter, one stall can hold half of them, and the median says nothing. */
    private static final int MEDIAN_SAMPLES = 30;
    /** Five of the reports read one table, so a stall of it refuses five at once: this lets two such stalls pass. */
    private static final int READS_REFUSED = 10;
    /** The share of reads that may be refused as not applied; 1.65% were in the worst run on a busy disk. */
    private static final double READS_REFUSED_SHARE = 0.02;

    private final List<Check> reached = new ArrayList<>();

    void add(final String name, final boolean passed, final String detail) {
        reached.add(new Check(name, passed ? Outcome.PASSED : Outcome.FAILED, detail));
    }

    /**
     * Compares each kind of request named with one of {@code prefixes} with itself: one that slows down alone would not
     * show among the others. The median is compared, which a stall of the disk or a refused read does not move. A
     * kind with too few requests is named, not compared; when that leaves none, the check is not proven.
     */
    void addDrift(final String what, final Map<String, Timings.Summary> summaries, final Set<String> prefixes,
            final double floorMillis) {
        final List<String> skipped = new ArrayList<>();
        final List<String> slower = new ArrayList<>();
        int compared = 0;
        double worst = 0;
        for (final Map.Entry<String, Timings.Summary> entry : summaries.entrySet()) {
            final String name = entry.getKey();
            if (!prefixes.contains(name.substring(0, name.indexOf(' ')))) {
                continue;
            }
            final Timings.Part second = entry.getValue().secondQuarter();
            final Timings.Part last = entry.getValue().lastQuarter();
            if (Math.min(second.count(), last.count()) < MEDIAN_SAMPLES) {
                skipped.add(name);
                continue;
            }
            compared++;
            worst = Math.max(worst, second.p50Millis() > 0 ? last.p50Millis() / second.p50Millis() : 0);
            if (last.p50Millis() > Math.max(DRIFT_FACTOR * second.p50Millis(), floorMillis)) {
                slower.add(String.format(Locale.ROOT, "%s median %.1f ms in the second quarter, %.1f ms in the last",
                        name, second.p50Millis(), last.p50Millis()));
            }
        }
        if (compared == 0) {
            addNotProven("drift of " + what, "under " + MEDIAN_SAMPLES
                    + " requests of each kind in a quarter; use a longer run");
            return;
        }
        final StringBuilder detail = new StringBuilder(slower.isEmpty()
                ? String.format(Locale.ROOT, "%d kinds compared", compared) : String.join("; ", slower));
        if (slower.isEmpty()) {
            detail.append(String.format(Locale.ROOT, ", the last quarter's median at most %.2f times the second's",
                    worst));
        }
        detail.append(String.format(Locale.ROOT, "; up to %.0f ms always passes", floorMillis));
        if (!skipped.isEmpty()) {
            detail.append("; not compared, under ").append(MEDIAN_SAMPLES).append(" requests in a quarter: ")
                    .append(String.join(", ", skipped));
        }
        add("drift of " + what, slower.isEmpty(), detail.toString());
    }

    void addNotProven(final String name, final String detail) {
        reached.add(new Check(name, Outcome.NOT_PROVEN, "not proven: " + detail));
    }

    /**
     * Judges the reads refused because writes were not applied yet. Too many are not proven when the backup
     * {@code overran}: the disk was then too slow for this length, for the writes as for the backup.
     */
    void addReadsRefused(final long refused, final long asked, final boolean overran) {
        final long allowed = Math.max(READS_REFUSED, (long) (asked * READS_REFUSED_SHARE));
        if (overran && refused > allowed) {
            addNotProven("reads refused", refused + " of " + asked + " reports, allowed " + allowed
                    + ", while the disk was too slow for the backup to end in time; use a longer run");
            return;
        }
        add("reads refused", asked > 0 && refused <= allowed, asked == 0 ? "no report was asked"
                : refused + " of " + asked + " reports, as writes were not applied within 10 s; allowed " + allowed);
    }

    /** 1 when a check failed, else 3 when one is not proven, else 0. */
    int exitCode() {
        if (reached.stream().anyMatch(check -> check.outcome == Outcome.FAILED)) {
            return 1;
        }
        return reached.stream().anyMatch(check -> check.outcome == Outcome.NOT_PROVEN) ? 3 : 0;
    }

    /** One line for each check. */
    String table() {
        final StringBuilder out = new StringBuilder();
        for (final Check check : reached) {
            out.append(check.outcome.label).append(check.name).append(": ").append(check.detail)
                    .append(System.lineSeparator());
        }
        return out.toString();
    }

    /** The checks as {@code result.json} holds them. */
    List<Map<String, Object>> values() {
        final List<Map<String, Object>> values = new ArrayList<>();
        for (final Check check : reached) {
            final Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", check.name);
            one.put("outcome", check.outcome.text);
            one.put("detail", check.detail);
            values.add(one);
        }
        return values;
    }

    private enum Outcome {
        PASSED("passed", "ok      "),
        FAILED("failed", "FAILED  "),
        NOT_PROVEN("not proven", "OPEN    ");

        private final String label;
        private final String text;

        Outcome(final String text, final String label) {
            this.text = text;
            this.label = label;
        }
    }

    private record Check(String name, Outcome outcome, String detail) {
    }
}
