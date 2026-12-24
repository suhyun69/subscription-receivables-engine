package com.example.subscription.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import com.example.subscription.SubscriptionApplication;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;

/** 모듈은 다른 모듈의 {@code application/port}와 {@code common}만 쓴다. */
@AnalyzeClasses(packagesOf = SubscriptionApplication.class,
        importOptions = {ImportOption.DoNotIncludeTests.class, ModuleBoundaryTest.NoFixtures.class})
class ModuleBoundaryTest {

    private static final String ROOT = "com.example.subscription.";
    private static final Set<String> MODULES = Set.of("catalog", "subscription", "billing", "receivables", "collections",
            "payment", "finance", "integration", "reconciliation", "reporting");

    static final class NoFixtures implements ImportOption {
        @Override
        public boolean includes(com.tngtech.archunit.core.importer.Location location) {
            return !location.contains("test-fixtures") && !location.contains("testFixtures");
        }
    }

    @ArchTest
    static final ArchRule 다른_모듈은_포트로만_부른다 = classes().should(useOtherModulesOnlyThroughPorts()).allowEmptyShould(true);

    @ArchTest
    static final ArchRule 공통_코드는_모듈을_모른다 = noClasses().that().resideInAPackage(ROOT + "common..")
            .should().dependOnClassesThat(com.tngtech.archunit.base.DescribedPredicate.describe(
                    "모듈에 있는 클래스", type -> module(type) != null));

    /** 저장된 값을 바꾸는 처리는 거래 실행기를 지난다. integration은 전달 상태만, reporting은 읽기만 한다. */
    @ArchTest
    static final ArchRule 트랜잭션은_거래_실행기가_연다 = noClasses()
            .that().resideOutsideOfPackages(ROOT + "finance.operation..", ROOT + "integration..", ROOT + "reporting..")
            .should().dependOnClassesThat().resideInAPackage("org.springframework.transaction..");

    @ArchTest
    static final ArchRule 현재_시각은_업무_시계로만_얻는다 = noClasses().that().resideOutsideOfPackage(ROOT + "common..")
            .should().callMethod(java.time.Instant.class, "now")
            .orShould().callMethod(java.time.LocalDate.class, "now")
            .orShould().callMethod(java.time.LocalDateTime.class, "now")
            .orShould().callMethod(System.class, "currentTimeMillis");

    @ArchTest
    static final ArchRule 도메인은_어댑터와_프레임워크를_모른다 = noClasses().that().resideInAPackage(ROOT + "*.domain..")
            .should().dependOnClassesThat().resideInAnyPackage(ROOT + "*.adapter..", "org.springframework..", "java.sql..")
            .allowEmptyShould(true);

    /** 규칙이 아무것도 검사하지 않는 일이 없도록, 어기는 클래스를 실제로 잡는지 본다. */
    @Test
    void 어기는_클래스를_잡는다() {
        var violating = new ClassFileImporter().importClasses(
                com.example.subscription.billing.BoundaryViolation.class,
                com.example.subscription.payment.adapter.pg.FakePaymentProvider.class);
        var result = classes().should(useOtherModulesOnlyThroughPorts()).evaluate(violating);
        assertThat(result.getFailureReport().getDetails()).anyMatch(detail -> detail.contains("FakePaymentProvider"));
    }

    private static ArchCondition<JavaClass> useOtherModulesOnlyThroughPorts() {
        return new ArchCondition<>("다른 모듈의 application.port만 쓴다") {
            @Override
            public void check(JavaClass type, ConditionEvents events) {
                String own = module(type);
                if (own == null) {
                    return;
                }
                type.getDirectDependenciesFromSelf().forEach(dependency -> {
                    JavaClass target = dependency.getTargetClass().getBaseComponentType();
                    String other = module(target);
                    if (other != null && !other.equals(own)
                            && !target.getPackageName().equals(ROOT + other + ".application.port")) {
                        events.add(SimpleConditionEvent.violated(type, dependency.getDescription()));
                    }
                });
            }
        };
    }

    /** 모듈 이름. 모듈에 속하지 않으면 {@code null}. */
    private static String module(JavaClass type) {
        String name = type.getPackageName();
        if (!name.startsWith(ROOT)) {
            return null;
        }
        String first = name.substring(ROOT.length()).split("\\.")[0];
        return MODULES.contains(first) ? first : null;
    }
}
