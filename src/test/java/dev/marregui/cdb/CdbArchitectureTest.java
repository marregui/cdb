package dev.marregui.cdb;

import java.util.List;
import java.util.stream.Stream;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/// Only the operators that consume each page before they ask for the next call `Cursor.borrow()`, whose page is valid
/// until that next call (ADR 0009). Who may depend on cdb from outside is the embedding application's rule to check.
class CdbArchitectureTest {

    // the operators that may borrow: each reads a lent page whole, or copies what it keeps, before its next call
    private static final List<String> BORROWERS = Stream.of("DistinctCursor", "EachRows", "FilterCursor",
            "GroupByCursor", "JoinCursor", "JsonEachCursor", "LatestOnCursor", "ProjectCursor", "RangedInput",
            "SampleByCursor", "SharedRows", "SortCursor")
            .map(name -> "dev.marregui.cdb.internal.exec." + name)
            .toList();
    private static final DescribedPredicate<JavaClass> BORROWER = DescribedPredicate.describe(
            "are the operators allowed to borrow", c -> CdbArchitectureTest.BORROWERS.stream()
                    .anyMatch(b -> c.getName().equals(b) || c.getName().startsWith(b + '$')));
    private static final String CDB = "dev.marregui.cdb";
    private static final DescribedPredicate<JavaMethodCall> BORROW_CALL = DescribedPredicate.describe(
            "a page borrow", call -> call.getTarget().getName().equals("borrow")
                    && call.getTarget().getRawParameterTypes().isEmpty()
                    && call.getTarget().getOwner().getPackageName().startsWith(CdbArchitectureTest.CDB));
    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(CDB);

    /// A lent page is rewritten on the next call: only the listed operators, which never keep one, borrow.
    @Test
    void onlyTheListedOperatorsBorrowPages() {
        assertThat(MAIN.contain(BORROWERS.getFirst())).isTrue();
        noClasses().that().resideInAPackage(CDB + "..").and(DescribedPredicate.not(BORROWER))
                .should().callMethodWhere(BORROW_CALL)
                .check(MAIN);
    }
}
