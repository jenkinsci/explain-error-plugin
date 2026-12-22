package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Whether the cause of a failure is among the lines sent to the AI, for real logs. See {@code logs/README.md}. */
class RealLogsTest {

    /** The fewest lines sent by default: what an automatic explanation gets. */
    private static final int LIMIT = 100;

    /**
     * @param logs        the logs there are for the language
     * @param sent        how many of their causes are sent
     * @param inLastLines how many of them the last lines of the log alone would contain
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"cpp, 4, 4, 1", "go, 5, 5, 0", "java, 2, 2, 2", "javascript, 10, 9, 4", "python, 3, 3, 2",
        "rust, 2, 2, 2"})
    void theCauseIsSent(String language, int logs, int sent, int inLastLines) throws IOException {
        List<String[]> causes = causes(language);
        List<String> missing = causes.stream().filter(log -> !sends(log, true)).map(log -> log[0]).toList();

        assertEquals(logs, causes.size());
        assertEquals(sent, logs - missing.size(), "not sent: " + missing);
        assertEquals(inLastLines, causes.stream().filter(log -> sends(log, false)).count());
    }

    private static boolean sends(String[] log, boolean aroundErrors) {
        LogExcerpt excerpt = new LogExcerpt(LIMIT, aroundErrors);
        try (BufferedReader reader = open(log[0] + ".log.gz")) {
            reader.lines().map(LogLines::clean).forEach(excerpt::add);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> sent = excerpt.take(LIMIT);
        assertTrue(sent.size() <= LIMIT, log[0]);
        return sent.stream().anyMatch(line -> line.contains(log[1]));
    }

    private static List<String[]> causes(String language) throws IOException {
        try (InputStream in = RealLogsTest.class.getResourceAsStream("logs/causes.tsv")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.startsWith(language + "/"))
                    .map(line -> line.split("\t", 2))
                    .toList();
        }
    }

    private static BufferedReader open(String name) throws IOException {
        return new BufferedReader(new InputStreamReader(
                new GZIPInputStream(RealLogsTest.class.getResourceAsStream("logs/" + name)), StandardCharsets.UTF_8));
    }
}
