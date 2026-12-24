package com.example.subscription.spec;

import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.common.tla.TlaConstant;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.common.tla.TlaVariable;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.properties.CanBeAnnotated;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/**
 * 명세, 요구사항, 코드, 테스트의 이름이 서로 대응하는지 확인한다. {@code docs/spec-mapping.md}는 여기서 만든다.
 *
 * <pre>UPDATE_SPEC_MAPPING=1 ./gradlew test --tests '*SpecMappingTest'</pre>
 */
class SpecMappingTest {

    private static final Path DOCUMENT = Path.of("docs/spec-mapping.md");
    private static final Pattern RULE_IN_NAME = Pattern.compile("R\\d\\d_\\d\\d");

    private static final JavaClasses CLASSES = new ClassFileImporter().importPackages("com.example.subscription");

    /** 요구사항 번호({@code R07})별 명세 본문. */
    private final Map<String, String> modules = new TreeMap<>();
    /** 안전한 모델이 검사하는 이름. 타입 검사는 뺀다. */
    private final Set<String> checked = new TreeSet<>();
    /** 잘못된 설계가 깨야 하는 이름. */
    private final Set<String> violated = new TreeSet<>();
    /** 계획에 적은 액션과 맡은 작업. 구현하지 않으면 "구현 없음"과 이유가 있다. */
    private final Map<String, String> planned = new TreeMap<>();
    /** 규칙과 확인 방법. */
    private final Map<String, String> rules = new TreeMap<>();
    private final Set<String> nextRelease = new TreeSet<>();
    private final Map<String, Set<String>> actions = annotated(TlaAction.class, TlaAction::value);
    private final Map<String, Set<String>> variables = annotated(TlaVariable.class, TlaVariable::value);
    private final Map<String, Set<String>> constants = annotated(TlaConstant.class, TlaConstant::value);
    private final Map<String, Set<String>> invariants = annotated(TlaInvariant.class, TlaInvariant::value);
    private final Map<String, Set<String>> testsByRule = new TreeMap<>();

    SpecMappingTest() throws IOException {
        for (Path file : files("spec", ".tla")) {
            modules.put(file.getFileName().toString().substring(0, 3), Files.readString(file));
        }
        for (Path file : files("spec", ".cfg")) {
            String name = file.getFileName().toString();
            String prefix = name.substring(0, 3) + ".";
            String model = Files.readString(file);
            if (name.contains("_safe")) {
                find("(?m)^(?:INVARIANTS|PROPERTIES) (.*)$", model).flatMap(match -> Stream.of(match.group(1).split("\\s+")))
                        .filter(checkedName -> !checkedName.equals("TypeOK")).forEach(checkedName -> checked.add(prefix + checkedName));
            } else if (name.contains("_bad_")) {
                find("EXPECT: violate (\\w+)", model).forEach(match -> violated.add(prefix + match.group(1)));
            }
        }
        String plan = Files.readString(Path.of("docs/plan.md"));
        find("(?m)^\\| (R\\d\\d) \\| `(\\w+)` \\| (.+) \\|$", plan)
                .forEach(match -> planned.put(match.group(1) + "." + match.group(2), match.group(3)));
        find("(?m)^\\| 다음 출시.*$", plan).flatMap(match -> find("R\\d\\d-\\d\\d", match.group()))
                .forEach(match -> nextRelease.add(match.group()));
        find("(?m)^\\| (R\\d\\d-\\d\\d) \\| .* \\| ([^|]+) \\|$", Files.readString(Path.of("docs/requirements.md")))
                .forEach(match -> rules.put(match.group(1), match.group(2)));
        CLASSES.stream().flatMap(type -> type.getMethods().stream()).filter(SpecMappingTest::test)
                .forEach(method -> find(RULE_IN_NAME.pattern(), method.getName()).forEach(match -> testsByRule
                        .computeIfAbsent(match.group().replace('_', '-'), rule -> new TreeSet<>())
                        .add(method.getOwner().getSimpleName() + "." + method.getName())));
    }

    @Test
    void 읽은_것이_비어_있지_않다() {
        assertThat(modules).hasSize(9);
        assertThat(checked).hasSizeGreaterThan(50);
        assertThat(violated).isNotEmpty();
        assertThat(planned).hasSizeGreaterThan(100);
        assertThat(rules).hasSizeGreaterThan(70);
        assertThat(nextRelease).isNotEmpty();
    }

    @Test
    void 애너테이션의_이름은_모두_명세에_있다() {
        var unknown = Stream.of(actions, variables, constants, invariants).flatMap(names -> names.keySet().stream())
                .filter(name -> !inSpec(name)).toList();
        assertThat(unknown).isEmpty();
    }

    @Test
    void 명세의_불변식과_속성마다_테스트가_있다() {
        assertThat(invariants.keySet()).containsAll(checked);
        assertThat(checked).as("잘못된 설계가 깨는 규칙은 안전한 설계에서도 검사한다").containsAll(violated);
    }

    @Test
    void 구현하기로_한_액션마다_코드가_있고_구현하지_않는_액션에는_없다() {
        assertThat(planned.keySet()).allMatch(this::inSpec);
        assertThat(actions.keySet()).containsExactlyInAnyOrderElementsOf(
                planned.keySet().stream().filter(name -> !skipped(name)).toList());
    }

    @Test
    void 이번에_구현하는_규칙마다_이름이_대응하는_테스트가_있다() {
        assertThat(testsByRule.keySet()).isSubsetOf(rules.keySet());
        var missing = new TreeSet<>(rules.keySet());
        missing.removeAll(testsByRule.keySet());
        assertThat(missing).isEqualTo(nextRelease);
    }

    @Test
    void 대응_문서가_명세와_코드와_같다() throws IOException {
        String expected = document();
        if (System.getenv("UPDATE_SPEC_MAPPING") != null) {
            Files.writeString(DOCUMENT, expected);
        }
        assertThat(DOCUMENT).as("UPDATE_SPEC_MAPPING=1로 다시 만든다").hasContent(expected);
    }

    private String document() {
        var text = new StringBuilder("""
                # 명세와 코드의 대응

                `SpecMappingTest`가 명세(`spec/`), [요구사항](requirements.md), [계획](plan.md), 코드의 애너테이션을 읽어 만든다. 직접 고치지 않는다.
                어긋나면 테스트가 실패한다. 다시 만드는 명령은 `UPDATE_SPEC_MAPPING=1 ./gradlew test --tests '*SpecMappingTest'`다.

                - 액션: `@TlaAction`을 붙인 메서드. 하나가 메서드 하나나 DB 트랜잭션 하나다.
                - 변수와 상수: `@TlaVariable`, `@TlaConstant`를 붙인 필드, 메서드, 타입. 명세에만 필요한 것은 싣지 않는다.
                - 불변식과 속성: 안전한 모델이 검사하는 것과 `@TlaInvariant`를 붙인 테스트.
                """);
        modules.forEach((module, body) -> {
            String title = find("(?m)^\\(\\* R\\d\\d: ([^\\n]*?)\\.?\\s*(?:\\*\\))?$", body).findFirst().map(match -> match.group(1)).orElseThrow();
            text.append("\n## ").append(module).append(' ').append(title).append('\n');
            table(text, "액션", "코드", of(module, planned.keySet()), name -> skipped(name) ? planned.get(name) : code(actions.get(name)));
            table(text, "변수", "코드", of(module, variables.keySet()), name -> code(variables.get(name)));
            table(text, "상수", "코드", of(module, constants.keySet()), name -> code(constants.get(name)));
            table(text, "불변식과 속성", "테스트", of(module, checked), name -> code(invariants.get(name)));
        });
        text.append("\n## 테스트로만 확인하는 규칙\n\n화면, 조회, 산식처럼 명세에서 뺀 규칙이다.\n\n| 규칙 | 테스트 |\n|---|---|\n");
        rules.forEach((rule, method) -> {
            if (!method.startsWith("명세")) {
                text.append("| ").append(rule).append(" | ")
                        .append(nextRelease.contains(rule) ? "다음 출시" : code(testsByRule.getOrDefault(rule, Set.of()))).append(" |\n");
            }
        });
        return text.toString();
    }

    private static void table(StringBuilder text, String first, String second, List<String> names,
            java.util.function.UnaryOperator<String> value) {
        if (names.isEmpty()) {
            return;
        }
        text.append("\n| ").append(first).append(" | ").append(second).append(" |\n|---|---|\n");
        names.forEach(name -> text.append("| `").append(name.substring(4)).append("` | ").append(value.apply(name)).append(" |\n"));
    }

    private static List<String> of(String module, Set<String> names) {
        return names.stream().filter(name -> name.startsWith(module + ".")).toList();
    }

    private static String code(Set<String> places) {
        return places.stream().map(place -> "`" + place + "`").collect(joining("<br>"));
    }

    private boolean skipped(String action) {
        return planned.get(action).startsWith("구현 없음");
    }

    /** 이름은 {@code R07.RunCredit}처럼 요구사항 번호와 명세의 이름이다. */
    private boolean inSpec(String name) {
        String module = modules.get(name.substring(0, 3));
        return module != null && name.charAt(3) == '.' && Pattern.compile("\\b" + name.substring(4) + "\\b").matcher(module).find();
    }

    private static boolean test(CanBeAnnotated method) {
        return method.isAnnotatedWith(Test.class) || method.isMetaAnnotatedWith(org.junit.jupiter.api.TestTemplate.class);
    }

    private interface Names<A> {
        String[] of(A annotation);
    }

    private static <A extends java.lang.annotation.Annotation> Map<String, Set<String>> annotated(Class<A> type, Names<A> names) {
        var found = new TreeMap<String, Set<String>>();
        for (JavaClass owner : CLASSES) {
            String simple = owner.getSimpleName();
            collect(found, owner, simple, type, names);
            owner.getFields().forEach(field -> collect(found, field, simple + "." + field.getName(), type, names));
            owner.getMethods().forEach(method -> collect(found, method, simple + "." + method.getName(), type, names));
            owner.getCodeUnits().forEach(unit -> unit.getParameters().forEach(parameter -> {
                // 레코드의 값은 필드로 이미 셌다.
                if (!unit.isConstructor()) {
                    collect(found, parameter, simple + "." + unit.getName(), type, names);
                }
            }));
        }
        return found;
    }

    private static <A extends java.lang.annotation.Annotation> void collect(Map<String, Set<String>> found, CanBeAnnotated element,
            String place, Class<A> type, Names<A> names) {
        if (element.isAnnotatedWith(type)) {
            A annotation = switch (element) {
                case JavaClass owner -> owner.getAnnotationOfType(type);
                case com.tngtech.archunit.core.domain.JavaMember member -> member.getAnnotationOfType(type);
                case com.tngtech.archunit.core.domain.JavaParameter parameter -> parameter.getAnnotationOfType(type);
                default -> throw new IllegalStateException(place);
            };
            for (String name : names.of(annotation)) {
                found.computeIfAbsent(name, key -> new TreeSet<>()).add(place);
            }
        }
    }

    private static List<Path> files(String directory, String suffix) throws IOException {
        try (var paths = Files.list(Path.of(directory))) {
            return paths.filter(path -> path.toString().endsWith(suffix)).collect(toCollection(TreeSet::new)).stream().toList();
        }
    }

    private static Stream<MatchResult> find(String pattern, String text) {
        return Pattern.compile(pattern).matcher(text).results();
    }
}
