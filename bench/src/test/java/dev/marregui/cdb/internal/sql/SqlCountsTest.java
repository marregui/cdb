package dev.marregui.cdb.internal.sql;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// What a parse takes under the statements of the benchmarks, in numbers that the speed of a machine does not change.
class SqlCountsTest {

    private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    /// A parse takes heap for its tokens and its tree. Code not yet compiled, as it is here, takes 17,312, 252,896 and
    /// 16,632 bytes, and one object of 16 bytes more per token brings it over each limit. Once compiled it takes less.
    @ParameterizedTest
    @CsvSource({"DASHBOARD, 18500", "INSERT, 270000", "JSON, 16900"})
    void aParseTakesHeapForItsTokensAndItsTree(final SqlLoad statement, final long limitBytes) {
        assertThat(parseHeapBytes(statement.sql)).isLessThanOrEqualTo(limitBytes);
    }

    /// Ten times the rows take about ten times the heap: nothing is copied again for each row.
    @Test
    void heapGrowsWithTheText() {
        final long rows100 = parseHeapBytes(SqlLoad.insert(100));
        assertThat(parseHeapBytes(SqlLoad.insert(1_000))).isLessThan(12 * rows100);
    }

    private static long parseHeapBytes(final String sql) {
        // the first parse loads classes
        Parser.parse(sql);
        final long before = THREADS.getCurrentThreadAllocatedBytes();
        Parser.parse(sql);
        return THREADS.getCurrentThreadAllocatedBytes() - before;
    }
}
