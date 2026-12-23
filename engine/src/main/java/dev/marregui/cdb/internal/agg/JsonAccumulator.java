package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code json_array_agg}: a group's values as one JSON array, in input order, a SQL NULL as JSON {@code null}; and
 * {@code json_object_agg}: a group's members, each the text {@code json_member} gives, as one JSON object. NULL over
 * no rows. It holds every group's text until the group is written.
 */
final class JsonAccumulator implements Accumulator {

    private final boolean object;
    // per group: the container without its closing bracket, null before its first value
    private StringBuilder[] containers = new StringBuilder[16];

    /** Gathers members into an object when {@code object}, else values into an array. */
    JsonAccumulator(final boolean object) {
        this.object = object;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > containers.length) {
            containers = Arrays.copyOf(containers, Values.grownCapacity(containers.length, groups));
        }
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        if (object) {
            next(group).append(value.textAt(row));
        } else {
            Functions.appendJson(next(group), value, row);
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            add(groups[i], value, i);
        }
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final StringBuilder later = ((JsonAccumulator) from).containers[fromGroup];
        if (later != null) {
            next(group).append(later, 1, later.length());
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final StringBuilder container = containers[group];
        if (container == null) {
            out.setNull(row);
        } else {
            out.setText(row, container + (object ? "}" : "]"));
        }
    }

    // the group's text, ready for a value after it
    private StringBuilder next(final int group) {
        StringBuilder container = containers[group];
        if (container == null) {
            container = new StringBuilder(object ? "{" : "[");
            containers[group] = container;
        } else {
            container.append(',');
        }
        return container;
    }
}
