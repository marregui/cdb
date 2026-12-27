package dev.marregui.cdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Every property a test reads, a seed or a size, can be given from outside: the build's rule turns an environment
/// variable into it. Without that, the seed a failed test printed cannot be replayed.
class TestPropertiesTest {

    /// The build's answer for the variables `CDB_A`, `CDB_A_B` and so on: the properties each one sets.
    private static final Set<String> FORWARDED = Set.of(System.getProperty("forwarded.samples", "").split(","));
    /// Any literal that starts as the properties do, a name put together from pieces included.
    private static final Pattern LITERAL = Pattern.compile("\"(cdb\\.[^\"\\s]*)\"");
    /// In two pieces, as this file is read too.
    private static final String PREFIX = "cdb" + '.';
    private static final Pattern WORD = Pattern.compile("[A-Z]?[a-z0-9]+");

    /// Every name in the tests of every module, or the seed pair it is the prefix of, is spelled as the rule spells
    /// one. The sources hold more than 40 names, so a scan that finds nothing fails.
    @Test
    void everyPropertyATestReadsIsForwarded() throws IOException {
        final Set<String> names = new TreeSet<>();
        for (final Path source : testSources()) {
            LITERAL.matcher(Files.readString(source)).results().forEach(match -> names.add(match.group(1)));
        }
        assertThat(names).hasSizeGreaterThan(40).contains("cdb.asof", "cdb.powercut.seed", "cdb.timestampNs.seed");
        // a name of one part is the prefix of a seed pair
        assertThat(names.stream().map(name -> name.indexOf('.', PREFIX.length()) < 0 ? name + ".seed0" : name))
                .filteredOn(property -> !FORWARDED.contains(shape(property))).isEmpty();
    }

    /// The check itself refuses a name no variable reaches: a setting of two words, and spellings mixed in one name.
    @Test
    void aNameNoVariableReachesIsNotForwarded() {
        assertThat(FORWARDED).contains(shape(PREFIX + "json.schema.seed"));
        assertThat(FORWARDED).doesNotContain(shape(PREFIX + "json.schema_seed"), shape(PREFIX + "json.sub_query.seed"),
                shape(PREFIX + "json."));
    }

    // the name with its words replaced by a, b, c in turn, its separators and capitals kept: the form of the samples
    private static String shape(final String name) {
        final int[] words = new int[1];
        return PREFIX + WORD.matcher(name.substring(PREFIX.length())).replaceAll(word -> {
            final char first = Character.isUpperCase(word.group().charAt(0)) ? 'A' : 'a';
            return String.valueOf((char) (first + words[0]++));
        });
    }

    private static List<Path> testSources() throws IOException {
        try (final Stream<Path> modules = Files.list(Path.of(""))) {
            final List<Path> sources = modules.map(module -> module.endsWith("src") ? module : module.resolve("src"))
                    .filter(Files::isDirectory).toList();
            assertThat(sources).hasSizeGreaterThanOrEqualTo(4);
            try (final Stream<Path> files = sources.stream().flatMap(TestPropertiesTest::walk)) {
                return files.filter(file -> file.toString().matches(".*src/test.*\\.java")).toList();
            }
        }
    }

    private static Stream<Path> walk(final Path folder) {
        try {
            return Files.walk(folder);
        } catch (final IOException e) {
            throw new AssertionError("cannot read the sources [folder=" + folder + ']', e);
        }
    }
}
