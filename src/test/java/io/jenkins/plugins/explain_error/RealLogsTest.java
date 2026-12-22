package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;

/** Whether the cause of a failure is among the lines sent to the AI, for real logs. See {@code logs/README.md}. */
class RealLogsTest {

    /** The fewest lines sent by default: what an automatic explanation gets. */
    private static final int LIMIT = 100;

    @ParameterizedTest(name = "{0}")
    @CsvFileSource(resources = "logs/causes.tsv", delimiter = '\t')
    void theCauseIsSent(String log, String cause, boolean inLastLines) throws IOException {
        assertTrue(contains(sent(log, true), cause));
        assertEquals(inLastLines, contains(sent(log, false), cause));
    }

    private static List<String> sent(String log, boolean aroundErrors) throws IOException {
        LogExcerpt excerpt = new LogExcerpt(LIMIT, aroundErrors);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                RealLogsTest.class.getResourceAsStream("logs/" + log + ".log"), StandardCharsets.UTF_8))) {
            reader.lines().map(LogLines::clean).forEach(excerpt::add);
        }
        List<String> lines = excerpt.take(LIMIT);
        assertTrue(lines.size() <= LIMIT);
        return lines;
    }

    private static boolean contains(List<String> lines, String text) {
        return lines.stream().anyMatch(line -> line.contains(text));
    }
}
