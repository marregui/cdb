package dev.marregui.cdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMember;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The packages form one order, and a class depends only on its own package and those below it. The public packages are
/// `dev.marregui.cdb` and `dev.marregui.cdb.server`; what they offer a caller names no type of
/// `dev.marregui.cdb.internal`.
class CdbLayersTest {

    private static final String CDB = "dev.marregui.cdb";
    private static final String INTERNAL = CDB + ".internal.";
    /// The API's entry points, which stand above the engine; the API's other types are values the engine itself uses.
    private static final Set<String> FACADE = Set.of(CDB + ".Cdb", CDB + ".CdbResult");
    /// The server's door to the engine, one layer with the facade: each of the two names the other.
    private static final String ENTRY = INTERNAL + "entry";
    /// The launcher, which keeps the name every start command gives it.
    private static final String LAUNCHER = CDB + ".CdbServe";
    /// Lowest first.
    private static final List<String> LAYERS = List.of("api", "json", "request", "vector", "store.schema",
            "store.files", "store.wal", "store.partition", "parquet", "store", "sql", "plan", "expr", "agg",
            "exec.pool", "catalog", "planner", "exec", "facade", "server.wire", "server.ingest", "server", "launcher");
    /// What the server names of the engine, beside the API.
    private static final Set<String> OPEN_TO_SERVER = Set.of(INTERNAL + "json", INTERNAL + "request", ENTRY);
    /// The package of an internal class that a source imports.
    private static final Pattern IMPORT =
            Pattern.compile("^import (?:static )?(dev\\.marregui\\.cdb\\.internal\\.[a-z.]+)\\.[A-Z]",
                    Pattern.MULTILINE);
    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(CDB);

    /// No class depends on a package above its own.
    @Test
    void dependenciesPointDown() {
        final List<String> upward = MAIN.stream()
                .flatMap(c -> c.getDirectDependenciesFromSelf().stream())
                .filter(d -> isOurs(d.getTargetClass()) && layer(d.getOriginClass()) < layer(d.getTargetClass()))
                .map(Dependency::getDescription)
                .toList();
        assertThat(upward).isEmpty();
    }

    /// The server and the launcher reach the engine through its API and the packages made for them: none of their
    /// classes names one of the parser, the store or the query memory.
    @Test
    void theServerNamesOnlyTheEntry() {
        final int facade = LAYERS.indexOf("facade");
        final List<String> past = MAIN.stream()
                .filter(c -> layer(c) > facade)
                .flatMap(c -> c.getDirectDependenciesFromSelf().stream())
                .filter(d -> isOurs(d.getTargetClass()) && layer(d.getTargetClass()) <= facade)
                .filter(d -> !d.getTargetClass().getPackageName().equals(CDB)
                        && !OPEN_TO_SERVER.contains(d.getTargetClass().getPackageName()))
                .map(Dependency::getDescription)
                .toList();
        assertThat(past).isEmpty();
    }

    /// Nor does an import of theirs: the compiler leaves no trace of a constant taken from another class.
    @Test
    void theServerImportsOnlyTheEntry() throws IOException {
        final List<String> imports = new ArrayList<>();
        try (final Stream<Path> sources = Files.walk(Path.of("server/src/main/java"))) {
            for (final Path source : sources.filter(file -> file.toString().endsWith(".java")).toList()) {
                IMPORT.matcher(Files.readString(source)).results().forEach(match -> imports.add(match.group(1)));
            }
        }
        assertThat(imports).contains(ENTRY).filteredOn(name -> !name.startsWith(INTERNAL + "server."))
                .allMatch(OPEN_TO_SERVER::contains);
    }

    /// Every layer has classes, so a renamed package cannot leave the order unchecked.
    @Test
    void everyLayerHasClasses() {
        assertThat(MAIN.stream().map(CdbLayersTest::layer).distinct().sorted())
                .containsExactlyElementsOf(Stream.iterate(0, i -> i + 1).limit(LAYERS.size()).toList());
    }

    /// No public or protected method, constructor or field of a public type names an internal type.
    @Test
    void publicSignaturesNameNoInternalType() {
        final List<String> leaks = MAIN.stream()
                .filter(c -> !c.getPackageName().startsWith(CDB + ".internal") && isOffered(c.getModifiers()))
                .flatMap(c -> c.getMembers().stream())
                .filter(m -> isOffered(m.getModifiers()))
                .filter(m -> m.getAllInvolvedRawTypes().stream().anyMatch(t -> t.getName().startsWith(INTERNAL)))
                .map(JavaMember::getFullName)
                .toList();
        assertThat(leaks).isEmpty();
    }

    private static boolean isOffered(final Set<JavaModifier> modifiers) {
        return modifiers.contains(JavaModifier.PUBLIC) || modifiers.contains(JavaModifier.PROTECTED);
    }

    private static boolean isOurs(final JavaClass type) {
        return type.getPackageName().equals(CDB) || type.getPackageName().startsWith(CDB + '.');
    }

    private static int layer(final JavaClass type) {
        final String outermost = type.getName().replaceFirst("\\$.*", "");
        final String name;
        if (FACADE.contains(outermost) || type.getPackageName().equals(ENTRY)) {
            name = "facade";
        } else if (outermost.equals(LAUNCHER)) {
            name = "launcher";
        } else if (type.getPackageName().equals(CDB)) {
            name = "api";
        } else {
            name = type.getPackageName().replace(INTERNAL, "").replace(CDB + '.', "");
        }
        final int layer = LAYERS.indexOf(name);
        assertThat(layer).as("a package no layer names: %s", type.getName()).isNotNegative();
        return layer;
    }
}
