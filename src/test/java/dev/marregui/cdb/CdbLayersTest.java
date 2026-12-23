package dev.marregui.cdb;

import java.util.List;
import java.util.Set;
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
    /// The launcher, which keeps the name every start command gives it.
    private static final String LAUNCHER = CDB + ".CdbServe";
    /// Lowest first.
    private static final List<String> LAYERS = List.of("api", "json", "vector", "store.schema", "store.files",
            "store.wal", "store.partition", "parquet", "store", "sql", "plan", "expr", "agg", "exec.pool", "catalog",
            "planner", "exec", "facade", "server.wire", "server.ingest", "server", "launcher");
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
        if (FACADE.contains(outermost)) {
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
