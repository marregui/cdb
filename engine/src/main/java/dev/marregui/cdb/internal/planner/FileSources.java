package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.catalog.CsvRows;
import dev.marregui.cdb.internal.catalog.FileCursor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.files.ExternalFiles;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ExternalSchema;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;

/** {@code read_parquet} and {@code read_csv} in a FROM clause: finds the files and settles their columns. */
final class FileSources {

    private FileSources() {
    }

    /** What {@code call} reads from {@code folder}, null when the store has none. */
    static Rel from(final Ast.TableFunction call, final ExternalFiles folder) {
        final String function = call.name();
        final int pos = call.pos();
        if (folder == null) {
            throw new CdbException("cannot read files without a files folder; start cdb with --files-dir DIR, or open"
                    + " it with CdbOptions.filesDir [function=" + function + ']', pos);
        }
        final boolean csv = FileCursor.READ_CSV.equals(function);
        final List<String> args = arguments(call, csv ? 2 : 1);
        final List<ExternalFile> files = folder.find(args.getFirst(), pos);
        final Map<String, CdbType> types = args.size() > 1 ? types(args.get(1), pos) : Map.of();
        // loaded before the first file is opened: without it the refusal is the same whatever the files hold
        final ExternalParquet parquet = csv ? null : ParquetFormats.external();
        ExternalSchema first = null;
        int timestamp = -1;
        long lastKey = Long.MIN_VALUE;
        final CdbCancel cancel = Store.statementCancel();
        for (final ExternalFile file : files) {
            // a pattern may match thousands, each opened here
            if (cancel != null && cancel.cancelled()) {
                throw CdbException.queryCancelled();
            }
            final ExternalSchema schema = csv ? csv(file, types, pos) : parquet.schema(file);
            file.check();
            if (first == null) {
                first = schema;
                timestamp = schema.timestampIndex();
                checkColumns(file, schema, pos);
            } else {
                checkSame(files.getFirst(), first, file, schema, pos);
                final int index = schema.timestampIndex();
                // the files in name order are one ordered table only when each starts where the one before it ended
                if (timestamp >= 0 && (index < 0 || schema.firstKey() < lastKey
                        || !schema.fields().get(index).name().equalsIgnoreCase(first.fields().get(timestamp).name()))) {
                    timestamp = -1;
                }
            }
            lastKey = Math.max(lastKey, schema.lastKey());
        }
        final String qualifier = call.alias() == null ? function : call.alias();
        final Plan plan = new Plan.FileScan(function, files, timestamp, List.of(), first.fields());
        final List<Rel.Unreadable> unreadable = new ArrayList<>();
        first.unreadable().forEach((name, type) -> unreadable.add(new Rel.Unreadable(qualifier, name, type)));
        final Rel columns = Rel.of(plan, qualifier, timestamp);
        return new Rel(plan, columns.cols(), timestamp, List.of(), unreadable);
    }

    static boolean isReader(final String function) {
        return FileCursor.READ_PARQUET.equals(function) || FileCursor.READ_CSV.equals(function);
    }

    private static List<String> arguments(final Ast.TableFunction call, final int most) {
        final int given = call.args().size();
        if (given == 0 || given > most) {
            throw new CdbException("cannot call table function with wrong number of arguments [function=" + call.name()
                    + ", args=" + given + ", most=" + most + ']', call.pos());
        }
        final List<String> texts = new ArrayList<>(given);
        for (final Ast.Expr arg : call.args()) {
            if (!(arg instanceof Ast.Literal(final Object value, final int _)) || !(value instanceof String text)) {
                throw new CdbException("cannot call table function with an argument that is no text constant [function="
                        + call.name() + ']', call.pos());
            }
            texts.add(text);
        }
        return texts;
    }

    private static int blanks(final String list, final int from) {
        int i = from;
        while (i < list.length() && Character.isWhitespace(list.charAt(i))) {
            i++;
        }
        return i;
    }

    private static void checkColumns(final ExternalFile file, final ExternalSchema schema, final int pos) {
        final int count = schema.fields().size() + schema.unreadable().size();
        if (count > TableDef.MAX_COLUMNS) {
            throw new CdbException("cannot read file with too many columns [file=" + file.name() + ", columns=" + count
                    + ", limit=" + TableDef.MAX_COLUMNS + ']', pos);
        }
        final Set<String> names = new HashSet<>();
        final List<String> all = new ArrayList<>(schema.unreadable().keySet());
        schema.fields().forEach(field -> all.add(field.name()));
        for (final String name : all) {
            if (!names.add(name.toLowerCase(Locale.ROOT))) {
                throw new CdbException("cannot read file with two columns of one name [file=" + file.name()
                        + ", column=" + name + ']', pos);
            }
        }
    }

    // the same columns in any order; each file is read by name
    private static void checkSame(
            final ExternalFile firstFile,
            final ExternalSchema first,
            final ExternalFile file,
            final ExternalSchema schema,
            final int pos
    ) {
        checkColumns(file, schema, pos);
        final Map<String, String> expected = typesByName(first);
        final Map<String, String> found = typesByName(schema);
        expected.forEach((name, type) -> {
            if (!type.equals(found.get(name))) {
                throw differs(firstFile, type, file, found.get(name), name, pos);
            }
        });
        found.forEach((name, type) -> {
            if (!expected.containsKey(name)) {
                throw differs(firstFile, null, file, type, name, pos);
            }
        });
    }

    private static ExternalSchema csv(final ExternalFile file, final Map<String, CdbType> types, final int pos) {
        final List<Field> fields = new ArrayList<>();
        final Set<String> unmatched = new HashSet<>(types.keySet());
        for (final String name : CsvRows.header(file)) {
            final String key = name.toLowerCase(Locale.ROOT);
            unmatched.remove(key);
            fields.add(new Field(name, types.getOrDefault(key, CdbType.VARCHAR)));
        }
        for (final String name : types.keySet()) {
            if (unmatched.contains(name)) {
                throw new CdbException("cannot find listed column in CSV header [file=" + file.name() + ", column="
                        + name + ']', pos);
            }
        }
        return new ExternalSchema(fields, Map.of(), -1, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    private static CdbException differs(
            final ExternalFile firstFile,
            final String firstType,
            final ExternalFile file,
            final String type,
            final String column,
            final int pos
    ) {
        return new CdbException("cannot read files with different columns as one table [file=" + file.name()
                + ", column=" + column + ", type=" + (type == null ? "none" : type) + ", firstFile=" + firstFile.name()
                + ", firstType=" + (firstType == null ? "none" : firstType) + ']', pos);
    }

    /**
     * The types {@code list} gives, {@code name TYPE, ...}, by lower-case name. A name in double quotes may hold any
     * character, a quote doubled.
     */
    private static Map<String, CdbType> types(final String list, final int pos) {
        final Map<String, CdbType> types = new LinkedHashMap<>();
        int i = 0;
        do {
            i = blanks(list, i);
            final StringBuilder name = new StringBuilder();
            if (i < list.length() && list.charAt(i) == '"') {
                i++;
                while (i < list.length() && (list.charAt(i) != '"' || list.startsWith("\"\"", i))) {
                    name.append(list.charAt(i));
                    i += list.charAt(i) == '"' ? 2 : 1;
                }
                i++;
            } else {
                while (i < list.length() && list.charAt(i) != ',' && !Character.isWhitespace(list.charAt(i))) {
                    name.append(list.charAt(i++));
                }
            }
            final int comma = i < list.length() ? list.indexOf(',', i) : -1;
            final int end = comma < 0 ? list.length() : comma;
            final String type = i < end ? list.substring(i, end).strip() : "";
            if (name.isEmpty() || type.isEmpty()) {
                throw new CdbException("cannot read column list; write it as 'name TYPE, name TYPE' [list=" + list
                        + ']', pos);
            }
            final CdbType declared = Ddl.type(type, pos);
            if (types.put(name.toString().toLowerCase(Locale.ROOT), declared) != null) {
                throw new CdbException("cannot give column two types [column=" + name + ']', pos);
            }
            i = end + 1;
        } while (i <= list.length());
        return types;
    }

    private static Map<String, String> typesByName(final ExternalSchema schema) {
        final Map<String, String> types = new LinkedHashMap<>();
        schema.fields().forEach(field -> types.put(field.name().toLowerCase(Locale.ROOT), field.type().sqlName()));
        schema.unreadable().forEach((name, type) -> types.put(name.toLowerCase(Locale.ROOT), type));
        return types;
    }
}
