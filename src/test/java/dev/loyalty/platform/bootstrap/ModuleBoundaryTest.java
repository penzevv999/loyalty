package dev.loyalty.platform.bootstrap;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import dev.loyalty.platform.infrastructure.persistence.IllegalInfrastructureToBootstrapDependency;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModuleBoundaryTest {

    private static final ArchRule BOOTSTRAP_MAY_DEPEND_ON_INFRASTRUCTURE = classes()
            .that().resideInAPackage("dev.loyalty.platform.bootstrap..")
            .and().haveSimpleName("BootstrapBoundary")
            .should(new ArchCondition<>("depend on infrastructure") {
                @Override
                public void check(JavaClass item, ConditionEvents events) {
                    boolean allowed = item.getDirectDependenciesFromSelf().stream()
                            .anyMatch(dependency -> dependency.getTargetClass().getPackageName()
                                    .startsWith("dev.loyalty.platform.infrastructure"));
                    if (!allowed) {
                        events.add(SimpleConditionEvent.violated(
                                item, item.getName() + " does not depend on infrastructure"));
                    }
                }
            });

    private static final ArchRule INFRASTRUCTURE_MUST_NOT_DEPEND_ON_BOOTSTRAP = noClasses()
            .that().resideInAPackage("dev.loyalty.platform.infrastructure..")
            .should().dependOnClassesThat()
            .resideInAPackage("dev.loyalty.platform.bootstrap..");

    @Test
    void bootstrapMayDependOnInfrastructure() {
        BOOTSTRAP_MAY_DEPEND_ON_INFRASTRUCTURE.check(productionClasses());
    }

    @Test
    void infrastructureDoesNotDependOnBootstrap() {
        INFRASTRUCTURE_MUST_NOT_DEPEND_ON_BOOTSTRAP.check(productionClasses());
    }

    @Test
    void forbiddenInfrastructureToBootstrapDependencyIsDetected() {
        JavaClasses violation = new ClassFileImporter()
                .importClasses(IllegalInfrastructureToBootstrapDependency.class);
        assertThatThrownBy(() -> INFRASTRUCTURE_MUST_NOT_DEPEND_ON_BOOTSTRAP.check(violation))
                .isInstanceOf(AssertionError.class);
    }

    private static JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.loyalty.platform");
    }
}
