package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The logs are shortened from failed builds of public projects. */
class LogExcerptTest {

    private static final int LIMIT = 100;

    /** What a tool prints where it names the failure, and the line that has to be sent. */
    static Stream<List<String>> failures() {
        return Stream.of(
                // Maven, a test
                List.of("[ERROR] Tests run: 276, Failures: 0, Errors: 1, Skipped: 0 <<< FAILURE! -- in DialogTest",
                        "[ERROR] DialogTest.opens(String)[1] -- Time elapsed: 42.97 s <<< ERROR!",
                        "Expected condition failed: the context dialog did not open"),
                // Maven, the compiler
                List.of("[ERROR] COMPILATION ERROR : ",
                        "[ERROR] /src/main/java/Foo.java:[42,17] cannot find symbol",
                        "  symbol:   class Bar"),
                // Gradle
                List.of("RelToSqlConverterTest > testLimit() FAILED",
                        "    java.lang.AssertionError: ",
                        "    Expected: is \"SELECT 1\""),
                // pytest
                List.of("    def test_total():",
                        ">       assert total([1, 2]) == 4",
                        "E       assert 3 == 4"),
                // Go
                List.of("--- FAIL: TestPrompter (5.19s)",
                        "    prompter_test.go:478: form.Run() did not complete in time"),
                // Jest
                List.of("  \u25CF cart \u203A adds an item",
                        "    expect(received).toBe(expected)",
                        "    Received: 2"),
                // Go, the compiler
                List.of("internal/cart/cart_test.go:7:13: undefined: Totals"),
                // Jest and Vitest, the file
                List.of("FAIL src/cart.test.js", "", "  Cannot find module './cart'"),
                // Mocha
                List.of("  1 failing", "", "  1) cart", "       adds an item:", "      -50 !== 85"),
                // ESLint
                List.of("  4:14  error    'rate' is not defined  no-undef"),
                // Ginkgo
                List.of("  [FAIL] Probing container [It] should be restarted"),
                // C
                List.of("src/main.c:12:5: error: 'foo' undeclared (first use in this function)"),
                // TypeScript
                List.of("src/app.ts(3,7): error TS2322: Type 'string' is not assignable to type 'number'."),
                // npm
                List.of("npm error code ERESOLVE",
                        "npm error Could not resolve dependency: peer react@18"),
                // A shell, with the time in front as Timestamper puts it
                List.of("[2026-12-22T07:10:00.123Z] ./build.sh: line 3: cmake: command not found"));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void theLinesThatNameTheFailureAreSent(List<String> failure) {
        List<String> log = new ArrayList<>(noise("before", 2000));
        log.addAll(failure);
        log.addAll(noise("after", 2000));
        log.add("Finished with exit code 1");

        List<String> lines = take(log, LIMIT);

        assertTrue(Collections.indexOfSubList(lines, failure) >= 0, lines.toString());
        assertEquals("Finished with exit code 1", lines.get(lines.size() - 1));
        assertEquals(LIMIT, lines.size());
    }

    @Test
    void whatIsLeftOutIsMarked() {
        List<String> log = new ArrayList<>(noise("before", 100));
        log.add("ERROR: no such image");
        log.addAll(noise("after", 100));

        List<String> expected = new ArrayList<>(List.of("before 99", "before 100", "ERROR: no such image"));
        expected.addAll(noise("after", 8));
        expected.add(LogExcerpt.GAP);
        IntStream.rangeClosed(93, 100).forEach(i -> expected.add("after " + i));
        assertEquals(expected, take(log, 20));
    }

    @Test
    void aShortLogIsSentWhole() {
        List<String> log = new ArrayList<>(List.of("ERROR: first"));
        log.addAll(noise("line", LIMIT - 1));

        assertEquals(log, take(log, LIMIT));
    }

    @Test
    void aLogWithoutErrorsIsCutToItsEnd() {
        List<String> log = noise("line", 500);

        assertEquals(log.subList(400, 500), take(log, LIMIT));
    }

    @Test
    void countsOfNothingAreNoErrors() {
        List<String> log = new ArrayList<>(List.of("Tests run: 12, Failures: 0, Errors: 0, Skipped: 0",
                "0 errors, 2 warnings"));
        log.addAll(noise("line", 500));

        assertEquals(log.subList(402, 502), take(log, LIMIT));
    }

    @Test
    void theLimitIsNeverExceeded() {
        List<String> log = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            log.addAll(noise("test", i % 23));
            log.add("--- FAIL: Test" + "x".repeat(i));
            log.add("Caused by: exception " + "y".repeat(i));
        }

        LogExcerpt excerpt = new LogExcerpt(200, true);
        log.forEach(excerpt::add);
        for (int limit = 0; limit <= 200; limit++) {
            List<String> lines = excerpt.take(limit);
            assertTrue(lines.size() <= limit, lines.size() + " lines, " + limit + " allowed");
            assertTrue(limit == 0 || lines.get(lines.size() - 1).equals(log.get(log.size() - 1)));
        }
    }

    @Test
    void aRepeatedErrorDoesNotCrowdOutTheOthers() {
        List<String> log = new ArrayList<>(List.of("--- FAIL: TestLogin (0.01s)", "    login_test.go:7: wrong user"));
        for (int i = 1; i <= 50; i++) {
            log.addAll(noise("retry", 20));
            log.add("--- FAIL: TestFlaky (" + i + ".00s)");
        }
        log.addAll(noise("after", 200));

        List<String> lines = take(log, 50);

        assertTrue(lines.contains("    login_test.go:7: wrong user"), lines.toString());
        assertTrue(lines.contains("--- FAIL: TestFlaky (50.00s)"), "the last report counts: " + lines);
        assertFalse(lines.contains("--- FAIL: TestFlaky (49.00s)"), lines.toString());
    }

    @Test
    void aNamedFailureGoesBeforeAMereMention() {
        List<String> log = new ArrayList<>(List.of("--- FAIL: TestLogin (0.01s)", "    login_test.go:7: wrong user"));
        for (int i = 0; i < 90; i++) {
            log.add("WARN connection failed, trying again " + "x".repeat(i));
            log.addAll(noise("line", 20));
        }

        assertTrue(take(log, 30).contains("    login_test.go:7: wrong user"));
    }

    private static List<String> noise(String name, int lines) {
        return IntStream.rangeClosed(1, lines).mapToObj(i -> name + " " + i).toList();
    }

    private static List<String> take(List<String> log, int limit) {
        LogExcerpt excerpt = new LogExcerpt(limit, true);
        log.forEach(excerpt::add);
        return excerpt.take(limit);
    }

    @Test
    void filesAndOptionsNamedAfterErrorsAreNotErrors() {
        List<String> log = new ArrayList<>(List.of("cart.js:4 Error: no such item"));
        for (int i = 0; i < 300; i++) {
            log.add("cc --error-on-warn -c src/lib" + i + "/error.c lib.error.d.ts");
        }

        assertTrue(take(log, LIMIT).contains("cart.js:4 Error: no such item"));
        assertFalse(take(log, LIMIT).contains(log.get(20)));
    }

    @Test
    void manyErrorsOfOneKindDoNotHideAnother() {
        List<String> log = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            log.add(i == 100 ? "--- FAIL: TestCart (0.01s)" : "src/a" + i + ".c:3:1: error: 'x" + i + "' undeclared");
        }
        log.addAll(Collections.nCopies(200, "done"));

        assertTrue(take(log, LIMIT).contains("--- FAIL: TestCart (0.01s)"));
    }
}
