package dev.marregui.cdb.internal.server.wire;

import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.WireTexts;

/**
 * The parameters of one Bind as SQL literals, and what the engine asks about them while it plans. A parameter sent in
 * the binary format without a type is a text or bytes by its place, which only the planner knows, so it goes in as its
 * text and is found again by its position. Without parameters, how the constants of a simple query read. For one
 * thread at a time.
 */
public final class ParameterTexts implements WireTexts {

    // no text of a client holds a lone surrogate, so a key that starts with one is told from every other text
    private static final char MARK = '\uD800';
    // a value without its bytes: its array, its text, its key and its entry in a map, measured
    private static final int OPEN_BYTES = 128;

    // the constants of the plan being made, by the object that stands for each
    private final Map<String, Constant> constants = new IdentityHashMap<>();
    private final Map<Integer, Open> open = new HashMap<>();
    // the parameters sent as a FLOAT4 or FLOAT8, and the days of those that are a date with a zone, by their index
    private final Set<Integer> doubles = new HashSet<>();
    private final Map<Integer, String> days = new HashMap<>();
    // the offsets of the literals the planner has seen
    private final Set<Integer> seen = new HashSet<>();
    // whether the statement's parameters stand for their values, as they do not while it is only described
    private boolean valued;
    private PgSql.Located sql;
    // what the values in open keep
    private long keptBytes;

    @Override
    public String bound(final int offset) {
        final Open parameter = at(offset);
        if (parameter == null) {
            return null;
        }
        // an object no other text shares, the empty one included
        final String own = new String(parameter.text());
        seen.add(offset);
        constants.put(own, new Constant(parameter));
        return own;
    }

    @Override
    public void compared(final int offset) {
        seen.add(offset);
    }

    @Override
    public String key(final int offset) {
        final Open parameter = at(offset);
        return parameter == null ? null : parameter.key();
    }

    @Override
    public boolean parameter(final int offset) {
        return sql != null && sql.parameterAt(offset) >= 0;
    }

    @Override
    public boolean isDouble(final int offset) {
        return !doubles.isEmpty() && doubles.contains(sql.parameterAround(offset));
    }

    @Override
    public String day(final int offset) {
        return days.isEmpty() ? null : days.get(sql.parameterAt(offset));
    }

    @Override
    public void planned() {
        for (final Constant constant : constants.values()) {
            if (constant.parameter.failure() != null && !constant.bytes) {
                throw constant.parameter.failure();
            }
        }
        constants.clear();
        if (!valued) {
            return;
        }
        // one the planner took no constant of was read as a text: a path, a name, a value in a JSON lambda
        for (int span = 0; span < sql.spans().length; span += 4) {
            final int offset = sql.spans()[span];
            final Open parameter = at(offset);
            if (parameter != null && parameter.failure() != null && !seen.contains(offset)) {
                throw parameter.failure();
            }
        }
    }

    @Override
    public String read(final String text, final CdbType type) {
        final Constant constant = type == CdbType.BINARY ? constants.get(text) : null;
        if (constant == null) {
            return PgTypes.arrayText(text, type);
        }
        constant.bytes = true;
        return hex(constant.parameter.value());
    }

    /** The literal of the parameter {@code index}, counted from 0, as {@link PgTypes#literal} writes it. */
    public String literal(final int index, final int oid, final int format, final byte[] value) {
        if (oid != PgTypes.UNSPECIFIED || format != 1 || value == null) {
            if (oid == PgTypes.FLOAT4 || oid == PgTypes.FLOAT8) {
                doubles.add(index);
            } else if (oid == PgTypes.UNSPECIFIED && value != null) {
                final String day = TimestampTexts.zonedDayOrNull(PgTypes.decodeText(value, 0, value.length));
                if (day != null) {
                    days.put(index, day);
                }
            }
            return PgTypes.literal(oid, format, value);
        }
        Open parameter;
        try {
            final String text = PgTypes.decodeText(value, 0, value.length);
            // a constant is read as bytes by its hex form only, so any other text means what the constant does
            parameter = new Open(value, text, PgTypes.isHexText(text) ? MARK + PgTypes.quoted(text) : null, null);
        } catch (final CdbException e) {
            final String text = hex(value);
            // a second mark: these bytes are not those of the text that spells them
            parameter = new Open(value, text, "" + MARK + MARK + PgTypes.quoted(text), new CdbException(
                    "could not read parameter [parameter=" + (index + 1) + ", error=" + e.getMessage() + ']', e));
        }
        open.put(index, parameter);
        keptBytes += OPEN_BYTES + value.length;
        return PgTypes.quoted(parameter.text());
    }

    /**
     * Before {@code sql}, the statement with each literal in its place, is planned; {@code valued} false when it is
     * only described.
     */
    public void start(final PgSql.Located sql, final boolean valued) {
        this.sql = sql;
        this.valued = valued;
        constants.clear();
        seen.clear();
    }

    /** The bytes of the parameters it keeps, those without a type: their values' and what stands for each. */
    public long keptBytes() {
        return keptBytes;
    }

    private Open at(final int offset) {
        return open.isEmpty() ? null : open.get(sql.parameterAt(offset));
    }

    private static String hex(final byte[] value) {
        return "\\x" + HexFormat.of().formatHex(value);
    }

    /** One constant of a plan, and whether a BINARY took its bytes. */
    private static final class Constant {

        private final Open parameter;
        private boolean bytes;

        Constant(final Open parameter) {
            this.parameter = parameter;
        }
    }

    /**
     * A parameter without a type: the bytes sent, its text, the key it is compared by, null where that is its text
     * as a literal, and why it is no text, null where it is one; its text is then the hex form, which only a
     * column's name shows.
     */
    private record Open(byte[] value, String text, String key, CdbException failure) {
    }
}
