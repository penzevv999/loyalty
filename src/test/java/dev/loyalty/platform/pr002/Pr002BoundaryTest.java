package dev.loyalty.platform.pr002;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import dev.loyalty.platform.customers.application.VerifiedPhoneProvisioning;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

class Pr002BoundaryTest {

    @Test
    void customersDoNotDependOnIdentityAndNobodyImplementsPhoneProvisioning() {
        var classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.loyalty.platform");
        noClasses()
                .that().resideInAPackage("dev.loyalty.platform.customers..")
                .should().dependOnClassesThat().resideInAPackage("dev.loyalty.platform.identity..")
                .check(classes);
        noClasses()
                .should().implement(VerifiedPhoneProvisioning.class)
                .check(classes);
        noClasses()
                .should().beAnnotatedWith("jakarta.persistence.Entity")
                .check(classes);
    }
}
