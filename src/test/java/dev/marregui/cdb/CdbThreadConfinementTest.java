package dev.marregui.cdb;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.parquet.ParquetPartitionCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// Only the classes that own threads create them: the launcher's shutdown hook, the HTTP and PostgreSQL servers'
/// connection and deadline threads, each store's applier, checkpointer, compressor, log forcer, storage walker and
/// view refresher, and the query pool's workers.
/// Read from the bytecode of every main class of the three modules, nested and lambda bodies included: a `new Thread`,
/// a `Thread.ofPlatform`, `Thread.ofVirtual` or `Thread.startVirtualThread` call, or any `Executors.new*` factory,
/// anywhere else fails the test.
class CdbThreadConfinementTest {

    // one class of each module
    private static final List<Class<?>> MODULES = List.of(Cdb.class, ParquetPartitionCodec.class, CdbServe.class);
    // a class and its nested classes, by binary name prefix
    private static final Set<String> OWNERS = Set.of(
            "dev/marregui/cdb/CdbServe",
            "dev/marregui/cdb/server/Admission",
            "dev/marregui/cdb/server/PgServer",
            "dev/marregui/cdb/server/QueryDeadlines",
            "dev/marregui/cdb/internal/store/Applier",
            "dev/marregui/cdb/internal/store/Checkpointer",
            "dev/marregui/cdb/internal/store/Compressor",
            "dev/marregui/cdb/internal/store/LogForcer",
            "dev/marregui/cdb/internal/store/StorageBudget",
            "dev/marregui/cdb/internal/exec/ViewRefresher",
            "dev/marregui/cdb/internal/exec/pool/QueryPool");

    /// No main class outside the eleven owners creates a thread or an executor, and the owners' thread creation is
    /// found.
    @Test
    void onlyTheOwnersCreateThreads() throws IOException, URISyntaxException {
        final List<String> offenders = new ArrayList<>();
        final List<String> creators = new ArrayList<>();
        for (final Class<?> member : MODULES) {
            read(Path.of(member.getProtectionDomain().getCodeSource().getLocation().toURI()), offenders, creators);
        }
        assertThat(offenders).as("threads created outside their owners").isEmpty();
        for (final String owner : OWNERS) {
            assertThat(creators).as("thread creation read from an owner's bytecode")
                    .anyMatch(site -> site.startsWith(owner));
        }
    }

    // a module on the class path is its jar
    private static void read(final Path jar, final List<String> offenders, final List<String> creators)
            throws IOException {
        try (final FileSystem module = FileSystems.newFileSystem(jar);
             final Stream<Path> files = Files.walk(module.getPath("/"))) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                final ClassModel model = ClassFile.of().parse(file);
                final String owner = model.thisClass().asInternalName();
                for (final MethodModel method : model.methods()) {
                    method.code().ifPresent(code -> code.forEach(element -> {
                        final String created = created(element);
                        if (created != null) {
                            final String site = owner + '.' + method.methodName().stringValue() + ": " + created;
                            (isOwner(owner) ? creators : offenders).add(site);
                        }
                    }));
                }
            }
        }
    }

    // the thread or executor an instruction creates, null when none
    private static String created(final Object element) {
        if (element instanceof final NewObjectInstruction create
                && create.className().asInternalName().equals("java/lang/Thread")) {
            return "new Thread";
        }
        if (element instanceof final InvokeInstruction invoke) {
            final String type = invoke.owner().asInternalName();
            final String name = invoke.name().stringValue();
            if (type.equals("java/lang/Thread")
                    && (name.equals("ofPlatform") || name.equals("ofVirtual") || name.equals("startVirtualThread"))) {
                return "Thread." + name;
            }
            if (type.equals("java/util/concurrent/Executors") && name.startsWith("new")) {
                return "Executors." + name;
            }
        }
        return null;
    }

    private static boolean isOwner(final String internalName) {
        for (final String owner : OWNERS) {
            if (internalName.equals(owner) || internalName.startsWith(owner + '$')) {
                return true;
            }
        }
        return false;
    }
}
