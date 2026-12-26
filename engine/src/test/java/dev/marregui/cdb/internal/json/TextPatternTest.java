package dev.marregui.cdb.internal.json;

import java.time.Duration;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// `LIKE` and `ILIKE` patterns: the answers of a plain backtracking matcher, in time that follows the length of the
/// text, with a check that can end the work. Seed in the output; replay with `-Dcdb.like.seed=<seed>`.
class TextPatternTest {

    private static final int CASES = 1_000_000;
    // few letters, so pieces repeat and overlap: two cases of one, a letter whose lower case is another character's,
    // both halves of a surrogate pair, and the three characters a pattern gives a meaning
    private static final String TEXT_LETTERS = "aaabAB\u0130\uD83D\uDE00%_\\";
    private static final String PATTERN_LETTERS = TEXT_LETTERS + "%%%%__";

    /// Random patterns over random texts, case kept and ignored, answer as the backtracking matcher does.
    @Test
    void randomPatternsMatchTheBacktrackingMatcher() {
        final long seed = Long.getLong("cdb.like.seed", System.nanoTime());
        System.out.println("TextPatternTest seed [cdb.like.seed=" + seed + ']');
        final Random random = new Random(seed);
        final TextPattern pattern = new TextPattern();
        final TextPattern.Work work = new TextPattern.Work(() -> { });
        int matched = 0;
        for (int i = 0; i < CASES; i++) {
            final String like = random(random, PATTERN_LETTERS, 10);
            final String text = random(random, TEXT_LETTERS, 14);
            final boolean ignoreCase = random.nextBoolean();
            final Boolean expected = backtracking(like, text, ignoreCase);
            assertThat(pattern.of(like, ignoreCase)).as("'%s'", like).isEqualTo(expected != null);
            final boolean matches = pattern.matches(text, ignoreCase, work);
            assertThat(matches).as("'%s' like '%s', case ignored: %s", text, like, ignoreCase)
                    .isEqualTo(Boolean.TRUE.equals(expected));
            matched += matches ? 1 : 0;
        }
        assertThat(matched).isBetween(CASES / 20, CASES);
    }

    /// A text of one repeated letter costs its length, not its length times the pattern's: the characters compared,
    /// told by how often the check runs, are at most the text's. The bound on the wait is far above the milliseconds
    /// this takes; comparing the piece at every place would take minutes.
    @Test
    void repeatedTextCostsItsLength() {
        final int length = 1 << 20;
        final AtomicInteger checks = new AtomicInteger();
        final TextPattern pattern = new TextPattern();
        pattern.of('%' + "a".repeat(length / 2) + "b%", false);
        final String text = "a".repeat(length);
        final boolean matches = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> pattern.matches(text, false, new TextPattern.Work(checks::incrementAndGet)));
        assertThat(matches).isFalse();
        assertThat(checks.get()).isBetween(1, length / TextPattern.Work.CHECK_CHARS + 1);
    }

    /// What the check throws ends the work: inside one long text, whether or not its pattern has a `_`, and after
    /// many short ones.
    @Test
    void theCheckEndsTheWork() {
        final TextPattern.Work work = new TextPattern.Work(() -> {
            throw new IllegalStateException();
        });
        final TextPattern pattern = new TextPattern();
        final String text = "a".repeat(1 << 20);
        for (final String like : new String[] {"%ab%", "%_ab%"}) {
            pattern.of(like, false);
            assertThatThrownBy(() -> pattern.matches(text, false, work)).as(like)
                    .isInstanceOf(IllegalStateException.class);
        }
        pattern.of("%b%", false);
        assertThatThrownBy(() -> {
            for (int i = 0; i < TextPattern.Work.CHECK_CHARS; i++) {
                pattern.matches("aa", false, work);
            }
        }).isInstanceOf(IllegalStateException.class);
    }

    private static String random(final Random random, final String letters, final int most) {
        final StringBuilder sink = new StringBuilder();
        for (int i = random.nextInt(most + 1); i > 0; i--) {
            sink.append(letters.charAt(random.nextInt(letters.length())));
        }
        return sink.toString();
    }

    // one pass over the text that goes back to the last `%` on a mismatch; null for a pattern that ends with an escape
    private static Boolean backtracking(final String like, final String text, final boolean ignoreCase) {
        if (like.isEmpty()) {
            return false;
        }
        final char[] chars = new char[like.length()];
        final char[] kinds = new char[like.length()];
        int length = 0;
        for (int i = 0; i < like.length(); i++) {
            char c = like.charAt(i);
            kinds[length] = c == '%' || c == '_' ? c : 'x';
            if (c == '\\') {
                if (++i == like.length()) {
                    return null;
                }
                c = like.charAt(i);
            }
            chars[length++] = ignoreCase ? Character.toLowerCase(c) : c;
        }
        int t = 0;
        int p = 0;
        int star = -1;
        int resume = 0;
        while (t < text.length()) {
            final char c = ignoreCase ? Character.toLowerCase(text.charAt(t)) : text.charAt(t);
            if (p < length && (kinds[p] == '_' || kinds[p] == 'x' && chars[p] == c)) {
                t++;
                p++;
            } else if (p < length && kinds[p] == '%') {
                star = p++;
                resume = t;
            } else if (star >= 0) {
                p = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < length && kinds[p] == '%') {
            p++;
        }
        return p == length;
    }
}
