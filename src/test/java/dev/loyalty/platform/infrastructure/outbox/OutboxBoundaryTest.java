package dev.loyalty.platform.infrastructure.outbox;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

class OutboxBoundaryTest {

    @Test
    void outboxDoesNotDependOnBusinessModulesAndIntroducesNoCycles() {
        var classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.loyalty.platform");
        noClasses()
                .that().resideInAPackage("dev.loyalty.platform.infrastructure.outbox..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.loyalty.platform.identity..",
                        "dev.loyalty.platform.organizations..",
                        "dev.loyalty.platform.customers..",
                        "dev.loyalty.platform.loyalty..",
                        "dev.loyalty.platform.billing..",
                        "dev.loyalty.platform.wallet..",
                        "org.springframework.web..")
                .check(classes);
        slices().matching("dev.loyalty.platform.(*)..")
                .should().beFreeOfCycles()
                .ignoreDependency(
                        resideInAPackage("dev.loyalty.platform.identity.."),
                        resideInAPackage("dev.loyalty.platform.organizations.."))
                .ignoreDependency(
                        resideInAPackage("dev.loyalty.platform.organizations.."),
                        resideInAPackage("dev.loyalty.platform.identity.."))
                .check(classes);
    }
}
