import java.util.concurrent.TimeUnit;

/**
 * When the disturbances of a run of {@code runMillis} happen, in milliseconds after its start: all in the third
 * quarter, so the second and the last see the same load. In a run longer than {@link #SPAN_MILLIS} they happen as long
 * before the end as in a run of that length: the rows sent around them are then within their time to live at the end,
 * whatever the length.
 */
record Timeline(long runMillis) {

    /** Half of it, from the first disturbance to the end, is 40 minutes: 40 of the 48 hours the rows are kept. */
    private static final long SPAN_MILLIS = TimeUnit.MINUTES.toMillis(80);

    /** When the backup starts and the first gateway loses its connection. */
    long backupMillis() {
        return beforeEnd(50);
    }

    /** Whether the first gateway has no connection at {@code millis}. */
    boolean disconnected(final long millis) {
        return millis >= backupMillis() && millis < reconnectMillis();
    }

    /** When the server is killed, once the gateway has sent its late rows and a backup had time to end. */
    long killMillis() {
        return beforeEnd(30);
    }

    /** The start of the last quarter, which is never longer than a quarter of {@link #SPAN_MILLIS}. */
    long lastQuarterMillis() {
        return beforeEnd(25);
    }

    long reconnectMillis() {
        return beforeEnd(40);
    }

    private long beforeEnd(final int percent) {
        return runMillis - Math.min(runMillis, SPAN_MILLIS) * percent / 100;
    }
}
