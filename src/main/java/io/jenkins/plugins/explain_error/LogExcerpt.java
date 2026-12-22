package io.jenkins.plugins.explain_error;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The lines of a log that say why it failed: its last lines, and the lines around the errors before them.
 * <p>
 * The end of a log alone often says only that something failed. A Maven or Gradle build ends with
 * {@code There are test failures}, and names the test hundreds or thousands of lines earlier.
 * <p>
 * Lines are added one by one, oldest first, and only as many are kept as could be asked for.
 */
final class LogExcerpt {

    /** Stands for the lines left out between two parts of the log. */
    static final String GAP = "[...]";

    /** The lines kept before and after a line that reports an error. */
    private static final int LINES_BEFORE = 2;
    private static final int LINES_AFTER = 8;

    /** The most errors of a kind that are remembered: the first and the last ones. */
    private static final int MAX_ERRORS = 100;

    /** The part of the lines that is always the end of the log: one in this many. */
    private static final int TAIL_PART = 4;

    /** A date or time that a line starts with, which would hide what the line starts with otherwise. */
    private static final Pattern TIMESTAMP = Pattern.compile(
            "^\\[?(?:\\d{4}-\\d{2}-\\d{2}[T ])?\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?Z?]?\\s+");

    /** What a line needs, in lower case, for the patterns below to be tried on it: they are slow, a log can be long. */
    private static final List<String> CANDIDATES = List.of("error", "exception", "fail", "fatal", "not found",
            "undefined reference", "data race", "no space left", "core dumped", "segmentation fault", "caused by");

    /** Any line that speaks of an error, less often the cause. A file or an option can be named after one. */
    private static final Pattern MENTION = Pattern.compile(
            "(?i)(?<![\\w./-])(?:errors?|exceptions?|failed|failures?|fatal)(?![\\w-]|[./]\\w)|^Caused by: "
                    + "|(?-i:[a-z.](?:Error|Exception)\\b(?![./]))");

    /** What build tools, compilers and test runners write where they name what failed. */
    private static final Pattern FAILURE = Pattern.compile(String.join("|",
            // Maven, Gradle and other JVM tools
            "<<< (?:FAILURE|ERROR)!", "^\\[ERROR]\\s+(?:Failures|Errors):", "COMPILATION ERROR",
            "^\\[ERROR] \\S+:\\[\\d+,\\d+]", "\\bFAILED$", "^\\[ERROR] Failed to execute goal ",
            "Assertion(?:Failed)?Error", "OutOfMemoryError",
            // Compilers and linters
            ":\\d+: (?:fatal )?error\\b", ": error(?: [A-Z]+\\d+)?: ", "^error(?:\\[\\w+])?: ", "^\\[Error] ",
            "\\berror TS\\d+", "^\\s*\\d+:\\d+\\s+error\\s", "undefined reference to",
            // Python, Go, GoogleTest and Mocha
            "^(?:FAILED|ERROR) \\S+::", "^(?:=== )?(?:FAIL|ERROR): \\w", "^\\s*FAIL\\s+\\S", "--- FAIL: ", "DATA RACE",
            "\\[ *FAIL(?:ED)? *]", "^\\s*\\d+ failing\\b",
            // npm, shells, Git and Docker
            "^npm (?:ERR!|error) ", "^ERROR: ", "^fatal: ", "command not found", "failed to (?:solve|build)",
            "No space left on device", "Segmentation fault", "core dumped"));

    /** The same, for lines that need not speak of an error: Gradle, pytest, Python, Go and Jest. */
    private static final Pattern FAILURE_START = Pattern.compile(
            "\\* What went wrong:|E {2,}\\S|Traceback |panic: |\\S+\\.go:\\d+:\\d+: "
                    + "|\\s*[\u25CF\u2715\u2716\u2717\u00D7] ");

    /** Counts of nothing, as in {@code Failures: 0, Errors: 0}. */
    private static final Pattern NO_ERRORS = Pattern.compile(
            "(?i)\\b(?:(?:failures?|errors?|failed)[:=] ?0|(?:0|no) (?:failures?|errors?|failed))\\b");

    private static final Pattern DIGITS = Pattern.compile("\\d+");

    /** What differs between errors of the same kind: names in quotes, files, numbers. */
    private static final Pattern DETAILS = Pattern.compile(
            "'[^']*'|\"[^\"]*\"|(?<!\\S)[^\\s\\d/.]*+[\\d/.]\\S*|\\s+");

    private final int maxLines;
    private final boolean aroundErrors;
    private final Deque<String> tail = new ArrayDeque<>();
    private final Map<String, Part> failures = new LinkedHashMap<>();
    private final Map<String, Part> mentions = new LinkedHashMap<>();
    private final List<Part> open = new ArrayList<>();
    private int count;

    /** Consecutive lines of the log. */
    private record Part(int first, List<String> lines, String kind) {
    }

    /**
     * @param maxLines     the most lines that will be asked for
     * @param aroundErrors whether to take the lines around errors, or else the last lines only
     */
    LogExcerpt(int maxLines, boolean aroundErrors) {
        this.maxLines = maxLines;
        this.aroundErrors = aroundErrors;
    }

    void add(String line) {
        if (aroundErrors) {
            findErrors(line);
        }
        tail.addLast(line);
        if (tail.size() > maxLines) {
            tail.removeFirst();
        }
        count++;
    }

    private void findErrors(String line) {
        open.removeIf(part -> count - part.first() > LINES_BEFORE + LINES_AFTER);
        open.forEach(part -> part.lines().add(line));
        String text = TIMESTAMP.matcher(line).replaceFirst("");
        if (FAILURE_START.matcher(text).lookingAt()) {
            remember(failures, text, line);
        } else if (isCandidate(text)) {
            if (FAILURE.matcher(text).find()) {
                remember(failures, text, line);
            } else if (MENTION.matcher(NO_ERRORS.matcher(text).replaceAll("")).find()) {
                remember(mentions, text, line);
            }
        }
    }

    private static boolean isCandidate(String text) {
        String lowerCase = text.toLowerCase(Locale.ROOT);
        return CANDIDATES.stream().anyMatch(lowerCase::contains);
    }

    /** An error that is reported again, as when a test is retried, counts once: where it was reported last. */
    private void remember(Map<String, Part> errors, String text, String line) {
        List<String> lines = new ArrayList<>(LINES_BEFORE + 1 + LINES_AFTER);
        tail.stream().skip(Math.max(0, tail.size() - LINES_BEFORE)).forEach(lines::add);
        Part part = new Part(count - lines.size(), lines, DETAILS.matcher(text).replaceAll(""));
        lines.add(line);
        open.add(part);
        String key = DIGITS.matcher(text).replaceAll("0");
        errors.remove(key);
        errors.put(key, part);
        if (errors.size() > MAX_ERRORS) {
            // The first ones and the last ones say more than those in between
            Iterator<String> middle = errors.keySet().iterator();
            for (int i = 0; i <= MAX_ERRORS / 2; i++) {
                middle.next();
            }
            middle.remove();
        }
    }

    /** How many lines there are to take, at most as many as will be asked for. */
    int size() {
        return tail.size();
    }

    /**
     * @param limit the most lines to return, the marks for what is left out included
     * @return the whole log when it is that short, or else its end and the lines around its errors, in order
     */
    List<String> take(int limit) {
        List<String> end = new ArrayList<>(tail);
        if (count <= limit) {
            return end;
        }
        if (limit <= 0) {
            return List.of();
        }
        TreeMap<Integer, String> taken = new TreeMap<>();
        int firstOfTail = count - end.size();
        int next = count - 1;
        int left = limit;
        for (int reserved = Math.max(1, limit / TAIL_PART); reserved > 0; reserved--, left--, next--) {
            taken.put(next, end.get(next - firstOfTail));
        }
        left = takeErrors(failures, taken, left);
        left = takeErrors(mentions, taken, left);
        for (; left > 0 && next >= firstOfTail; next--) {
            if (taken.putIfAbsent(next, end.get(next - firstOfTail)) == null) {
                left--;
            }
        }
        List<String> lines = new ArrayList<>();
        int expected = taken.firstKey();
        for (Map.Entry<Integer, String> line : taken.entrySet()) {
            if (line.getKey() != expected) {
                lines.add(GAP);
            }
            lines.add(line.getValue());
            expected = line.getKey() + 1;
        }
        return lines;
    }

    /**
     * The order to take errors in: the last, the first, the one before the last, and so on. One of each kind comes
     * before a second one, so that a hundred lint errors do not hide the one test that failed.
     */
    private static List<Part> inOrder(Map<String, Part> errors) {
        Deque<Part> parts = new ArrayDeque<>(errors.values());
        Map<String, Part> ofEachKind = new LinkedHashMap<>();
        List<Part> others = new ArrayList<>();
        for (boolean last = true; !parts.isEmpty(); last = !last) {
            Part part = last ? parts.removeLast() : parts.removeFirst();
            if (ofEachKind.putIfAbsent(part.kind(), part) != null) {
                others.add(part);
            }
        }
        List<Part> ordered = new ArrayList<>(ofEachKind.values());
        ordered.addAll(others);
        return ordered;
    }

    /** Takes errors as long as they fit. */
    private static int takeErrors(Map<String, Part> errors, TreeMap<Integer, String> taken, int budget) {
        int left = budget;
        for (Part part : inOrder(errors)) {
            int missing = 0;
            for (int i = 0; i < part.lines().size(); i++) {
                if (!taken.containsKey(part.first() + i)) {
                    missing++;
                }
            }
            if (missing == 0) {
                continue;
            }
            // One more line for the mark of what is left out, unless the lines join some that are taken
            Integer nearest = taken.ceilingKey(part.first() - 1);
            int needed = nearest != null && nearest <= part.first() + part.lines().size() ? missing : missing + 1;
            if (needed > left) {
                break;
            }
            for (int i = 0; i < part.lines().size(); i++) {
                taken.putIfAbsent(part.first() + i, part.lines().get(i));
            }
            left -= needed;
        }
        return left;
    }
}
