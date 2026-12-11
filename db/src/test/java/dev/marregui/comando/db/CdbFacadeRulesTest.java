package dev.marregui.comando.db;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/// cdb, a library of its own (record 158, amended by its extraction), is reached through its facade only, by the cdb
/// adapter only: `app` starts its server by class name and does not compile against it.
/// - No comando class but the `Cdb*` classes of this package depends on cdb.
/// - Those classes use only the types of the package `dev.marregui.cdb` itself, none of its subpackages.
class CdbFacadeRulesTest {

    private static final String CDB = "dev.marregui.cdb";
    private static final String ADAPTER_CLASSES = "dev.marregui.comando.db.Cdb";
    private static final DescribedPredicate<JavaClass> ADAPTER_CLASS = DescribedPredicate.describe(
            "are the Cdb* classes of dev.marregui.comando.db",
            c -> c.getName().startsWith(CdbFacadeRulesTest.ADAPTER_CLASSES));
    private static final DescribedPredicate<JavaClass> BELOW_CDB = DescribedPredicate.describe(
            "reside in a subpackage of dev.marregui.cdb",
            c -> c.getPackageName().startsWith(CdbFacadeRulesTest.CDB + '.'));
    private static final JavaClasses MAIN = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_JARS)
            .importPackages("dev.marregui.comando");

    /// The import holds the adapter, so the rules cannot pass by holding nothing.
    @Test
    void theClassesHoldTheAdapter() {
        assertThat(MAIN.contain(CdbAdapter.class)).isTrue();
    }

    /// Only the adapter's classes reach into cdb.
    @Test
    void onlyTheAdaptersClassesDependOnCdb() {
        noClasses().that(DescribedPredicate.not(ADAPTER_CLASS))
                .should().dependOnClassesThat().resideInAPackage(CDB + "..")
                .check(MAIN);
    }

    /// The adapter's classes use the facade's package and nothing below it.
    @Test
    void theAdaptersClassesUseOnlyTheFacadesPackage() {
        noClasses().that(ADAPTER_CLASS)
                .should().dependOnClassesThat(BELOW_CDB)
                .check(MAIN);
    }
}
