package dev.marregui.cdb.exec.agg;

import java.util.Arrays;

import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.exec.expr.Functions;

/**
 * {@code json_array_agg}: a group's values as one JSON array, in input order, a SQL NULL as JSON {@code null}; NULL
 * over no rows. It holds every group's text until the group is written.
 */
final class JsonArrayAccumulator implements Accumulator {

    // per group: the array without its closing bracket, null before its first value
    private StringBuilder[] arrays = new StringBuilder[16];

    @Override
    public void ensure(final int groups) {
        if (groups > arrays.length) {
            arrays = Arrays.copyOf(arrays, Values.grownCapacity(arrays.length, groups));
        }
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        Functions.appendJson(next(group), value, row);
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            add(groups[i], value, i);
        }
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final StringBuilder later = ((JsonArrayAccumulator) from).arrays[fromGroup];
        if (later != null) {
            next(group).append(later, 1, later.length());
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final StringBuilder array = arrays[group];
        if (array == null) {
            out.setNull(row);
        } else {
            out.setText(row, array + "]");
        }
    }

    // the group's text, ready for a value after it
    private StringBuilder next(final int group) {
        StringBuilder array = arrays[group];
        if (array == null) {
            array = new StringBuilder("[");
            arrays[group] = array;
        } else {
            array.append(',');
        }
        return array;
    }
}
