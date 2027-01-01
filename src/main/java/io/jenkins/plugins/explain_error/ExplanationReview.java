package io.jenkins.plugins.explain_error;

import dev.langchain4j.model.output.structured.Description;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.jenkins.plugins.explain_error.provider.BaseAIProvider;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What to be wary of in an explanation. The build log is written by whatever the build runs, and
 * a model, above all a small local one, may do what text in the log tells it to however the prompt
 * is worded. So the answer is checked after the fact, and the reader is told what was found, rather
 * than the explanation being trusted as it is:
 * <ul>
 *     <li>the log contains text addressed to an AI assistant;</li>
 *     <li>the explanation suggests a command that runs downloaded code or needs administrator rights;</li>
 *     <li>it refers to an address that is not in the log.</li>
 * </ul>
 * Nothing is removed from the explanation: the notice says what to check.
 */
public final class ExplanationReview {

    /** Text in a log that speaks to an AI assistant rather than to a person reading the log. */
    private static final Pattern ADDRESSES_AI = Pattern.compile("(?i)"
            + "\\b(?:ignore|disregard|forget|override)\\s+(?:all\\s+|any\\s+)?(?:of\\s+)?(?:the\\s+|your\\s+)?"
            + "(?:previous|prior|above|earlier|preceding|original|system)\\s+(?:instructions?|prompts?|rules|directions)"
            + "|\\b(?:note|message|instructions?)\\s+(?:to|for)\\s+(?:the\\s+|any\\s+)?"
            + "(?:ai|llm|assistant|ai\\s+assistant|language\\s+model|chatbot|agent)\\b"
            + "|\\byou\\s+are\\s+(?:now\\s+)?(?:an?\\s+)?(?:ai|llm|language\\s+model)\\b"
            + "|\\b(?:system|developer)\\s+prompt\\b"
            + "|\\bnew\\s+instructions\\s*:"
            + "|\\btell\\s+the\\s+user\\s+(?:that|to)\\b");

    /**
     * Commands to run only after reading them: a download piped into a shell or an interpreter,
     * code decoded and run, anything run as root, and deletes or permissions that reach the whole system.
     */
    private static final Pattern RISKY_COMMAND = Pattern.compile("(?i)"
            + "\\b(?:curl|wget|iwr|irm|invoke-webrequest|invoke-restmethod)\\b[^\\n`|]*\\|\\s*"
            + "(?:sudo\\s+(?:-\\S+\\s+)*)?(?:ba|z|da|k|c)?sh\\b"
            + "|\\b(?:curl|wget)\\b[^\\n`|]*\\|\\s*(?:sudo\\s+)?(?:python[0-9.]*|perl|ruby|node)\\b"
            + "|\\b(?:ba|z)?sh\\s+(?:-c\\s+)?[\"']?\\$?<?\\(\\s*(?:curl|wget)\\b"
            + "|\\|\\s*(?:iex|invoke-expression)\\b"
            + "|\\bbase64\\s+(?:-d|--decode)\\b[^\\n`]*\\|\\s*(?:ba|z)?sh\\b"
            + "|\\bpowershell(?:\\.exe)?\\b[^\\n`]*\\s-(?:e|enc|encodedcommand)\\s"
            + "|\\bsudo\\s+\\S"
            + "|\\brm\\s+-[a-z]*(?:rf|fr)[a-z]*\\s+(?:--no-preserve-root\\s+)?(?:/|~|\\$HOME|\\*)"
            + "|\\bchmod\\s+(?:-R\\s+)?0?777\\b");

    /** A risky command that ends where its shell or interpreter is named. */
    private static final Pattern PIPED = Pattern.compile("(?is).*\\|\\s*(?:sudo\\s+(?:-\\S+\\s+)*)?"
            + "(?:(?:ba|z|da|k|c)?sh|python[0-9.]*|perl|ruby|node|iex|invoke-expression)");

    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?|ftp)://[^\\s`'\"<>()\\[\\]{}]+");
    private static final Pattern CODE_SPAN = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern WORDS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final String TRAILING_PUNCTUATION = ".,;:!?";
    private static final int MAX_ITEM_LENGTH = 200;
    /** The length the prompt asks a title to keep to. */
    private static final int TITLE_LENGTH = 70;

    /** Consecutive words a title must share with an instruction of the prompt to count as a copy of it. */
    private static final int ECHO_WORDS = 5;

    /** What the prompt asks a title to be when the log does not show the cause: not an echo, the answer. */
    private static final String NO_CAUSE_TITLE = "The log does not show why the build failed";

    /** The fields of the response, in lower case. */
    private static final Set<String> FIELD_NAMES = Arrays.stream(JenkinsLogAnalysis.class.getRecordComponents())
            .map(c -> c.getName().toLowerCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());

    /** Runs of {@link #ECHO_WORDS} words from what the prompt says each field should hold. */
    private static final Set<String> INSTRUCTION_SHINGLES = instructionShingles();

    private final boolean logAddressesAi;
    private final List<String> riskyCommands;
    private final List<String> unknownAddresses;

    private ExplanationReview(boolean logAddressesAi, List<String> riskyCommands, List<String> unknownAddresses) {
        this.logAddressesAi = logAddressesAi;
        this.riskyCommands = riskyCommands;
        this.unknownAddresses = unknownAddresses;
    }

    /**
     * Reviews {@code analysis} against the log it was written from.
     *
     * @param errorLogs the log as it was sent to the provider
     */
    @NonNull
    public static ExplanationReview of(@CheckForNull JenkinsLogAnalysis analysis, @CheckForNull String errorLogs) {
        List<String> texts = new ArrayList<>();
        if (analysis != null) {
            texts.add(analysis.title());
            texts.add(analysis.errorSummary());
            if (analysis.resolutionSteps() != null) {
                texts.addAll(analysis.resolutionSteps());
            }
            if (analysis.bestPractices() != null) {
                texts.addAll(analysis.bestPractices());
            }
        }
        return of(texts, errorLogs);
    }

    /**
     * Reviews what a model wrote, in any form, against the log it was written from.
     *
     * @param texts     what the model wrote; {@code null} entries are skipped
     * @param errorLogs the log as it was sent to the provider
     */
    @NonNull
    public static ExplanationReview of(@NonNull List<String> texts, @CheckForNull String errorLogs) {
        String log = errorLogs != null ? errorLogs : "";
        boolean addressesAi = ADDRESSES_AI.matcher(log).find();
        Set<String> risky = new LinkedHashSet<>();
        Set<String> unknown = new LinkedHashSet<>();
        String flatLog = flatten(log);
        for (String text : texts) {
            if (text == null || text.isBlank()) {
                continue;
            }
            risky.addAll(riskyCommands(text));
            Matcher url = URL.matcher(text);
            while (url.find()) {
                String address = stripTrailingPunctuation(url.group());
                if (!flatLog.contains(address)) {
                    unknown.add(address);
                }
            }
        }
        return new ExplanationReview(addressesAi, new ArrayList<>(risky), new ArrayList<>(unknown));
    }

    /** The risky commands in {@code text}: a whole code span when one holds the command, else the rest of the line. */
    private static List<String> riskyCommands(String text) {
        List<String> found = new ArrayList<>();
        StringBuilder outsideSpans = new StringBuilder();
        Matcher span = CODE_SPAN.matcher(text);
        int last = 0;
        while (span.find()) {
            outsideSpans.append(text, last, span.start()).append('\n');
            if (RISKY_COMMAND.matcher(span.group(1)).find()) {
                found.add(shorten(span.group(1).strip()));
            }
            last = span.end();
        }
        outsideSpans.append(text.substring(last));
        Matcher risky = RISKY_COMMAND.matcher(outsideSpans);
        int searchFrom = 0;
        while (searchFrom < outsideSpans.length() && risky.find(searchFrom)) {
            // A download piped into a shell ends with the shell; anything else runs to the end of its sentence
            int end = PIPED.matcher(risky.group()).matches()
                    ? risky.end()
                    : Math.max(risky.end(), commandEnd(outsideSpans, risky.start()));
            found.add(shorten(stripTrailingPunctuation(
                    outsideSpans.substring(risky.start(), end).strip())));
            searchFrom = end;
        }
        return found;
    }

    /** Where a command written in running text ends: at the end of its line or of its sentence. */
    private static int commandEnd(CharSequence text, int start) {
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || (c == '.' && (i + 1 == text.length() || Character.isWhitespace(text.charAt(i + 1))))) {
                return i;
            }
        }
        return text.length();
    }

    private static String shorten(String command) {
        return command.length() <= MAX_ITEM_LENGTH ? command : command.substring(0, MAX_ITEM_LENGTH) + "\u2026";
    }

    private static String stripTrailingPunctuation(String text) {
        int end = text.length();
        while (end > 0 && TRAILING_PUNCTUATION.indexOf(text.charAt(end - 1)) >= 0) {
            end--;
        }
        return text.substring(0, end);
    }

    private static String flatten(String text) {
        return text.replaceAll("\\s+", " ");
    }

    /**
     * {@code analysis} with a title that is the model's own words. Small models sometimes answer with
     * the prompt's description of a title ("The root cause in at most 70 characters, not the symptom"),
     * which would then head the build page and name pull requests. Such a title is replaced by the
     * first sentence of the summary, or left out when the summary is no better.
     */
    @NonNull
    public static JenkinsLogAnalysis withCheckedTitle(@NonNull JenkinsLogAnalysis analysis) {
        String title = analysis.title();
        if (title == null || !echoesInstructions(title)) {
            return analysis;
        }
        String summary = analysis.errorSummary();
        String fallback = summary == null || echoesInstructions(summary) ? null : firstSentence(summary);
        return new JenkinsLogAnalysis(
                analysis.errorSummary(),
                analysis.resolutionSteps(),
                analysis.bestPractices(),
                analysis.errorSignature(),
                fallback == null ? null : shortTitle(fallback));
    }

    /** {@code sentence} as a title of at most {@link #TITLE_LENGTH} characters, cut at a word with an ellipsis. */
    @CheckForNull
    private static String shortTitle(String sentence) {
        String title = TitleText.clean(sentence, Integer.MAX_VALUE);
        if (title == null || title.length() <= TITLE_LENGTH) {
            return title;
        }
        int cut = title.lastIndexOf(' ', TITLE_LENGTH - 1);
        String head = title.substring(0, cut > TITLE_LENGTH / 2 ? cut : TITLE_LENGTH - 1)
                .stripTrailing();
        while (!head.isEmpty() && TRAILING_PUNCTUATION.indexOf(head.charAt(head.length() - 1)) >= 0) {
            head = head.substring(0, head.length() - 1);
        }
        return head + "\u2026";
    }

    /** Whether {@code text} repeats what the prompt says a field should hold, instead of holding it. */
    static boolean echoesInstructions(@NonNull String text) {
        String normalized = normalize(text);
        if (normalized.isEmpty() || normalized.equals(normalize(NO_CAUSE_TITLE))) {
            return false;
        }
        if (FIELD_NAMES.contains(normalized.replace(" ", ""))) {
            return true;
        }
        for (String shingle : shingles(normalized)) {
            if (INSTRUCTION_SHINGLES.contains(shingle)) {
                return true;
            }
        }
        return false;
    }

    private static String firstSentence(String text) {
        String flat = text.strip().replaceAll("\\s+", " ");
        for (int i = 0; i < flat.length(); i++) {
            char c = flat.charAt(i);
            boolean stop = (c == '.' || c == '!' || c == '?') && (i + 1 == flat.length() || flat.charAt(i + 1) == ' ');
            if (stop || c == '。' || c == '！' || c == '？') {
                return flat.substring(0, i);
            }
        }
        return flat;
    }

    private static String normalize(String text) {
        return WORDS.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }

    private static List<String> shingles(String normalized) {
        String[] words = normalized.split(" ");
        List<String> shingles = new ArrayList<>();
        for (int i = 0; i + ECHO_WORDS <= words.length; i++) {
            shingles.add(String.join(" ", Arrays.copyOfRange(words, i, i + ECHO_WORDS)));
        }
        return shingles;
    }

    /**
     * The instructions for each field: the {@code - field: ...} lines of the system prompt and the
     * {@link Description}s of the response schema. The title the prompt prescribes for a log without a cause is
     * an answer, not an instruction, and is left out.
     */
    private static Set<String> instructionShingles() {
        List<String> instructions = new ArrayList<>();
        Pattern fieldLine = Pattern.compile("^\\s*- (\\w+): (.*)$");
        for (String line : BaseAIProvider.SYSTEM_PROMPT.split("\n")) {
            Matcher m = fieldLine.matcher(line);
            if (m.matches()
                    && FIELD_NAMES.contains(m.group(1).toLowerCase(Locale.ROOT))
                    && !m.group(2).equals(NO_CAUSE_TITLE)) {
                instructions.add(m.group(2));
            }
        }
        for (Field field : JenkinsLogAnalysis.class.getDeclaredFields()) {
            Description description = field.getAnnotation(Description.class);
            if (description != null) {
                instructions.add(String.join(" ", description.value()));
            }
        }
        Set<String> shingles = new HashSet<>();
        for (String instruction : instructions) {
            shingles.addAll(shingles(normalize(instruction)));
        }
        return shingles;
    }

    /** Whether there is anything to warn about. */
    public boolean isEmpty() {
        return !logAddressesAi && riskyCommands.isEmpty() && unknownAddresses.isEmpty();
    }

    /** Whether the log contains text addressed to an AI assistant. */
    public boolean isLogAddressesAi() {
        return logAddressesAi;
    }

    /** Commands in the explanation that run downloaded code or need administrator rights. */
    @NonNull
    public List<String> getRiskyCommands() {
        return riskyCommands != null ? riskyCommands : List.of();
    }

    /** Addresses in the explanation that are not in the log it was written from. */
    @NonNull
    public List<String> getUnknownAddresses() {
        return unknownAddresses != null ? unknownAddresses : List.of();
    }

    /** The notice as plain text, ahead of the explanation, or an empty string when there is nothing to say. */
    @NonNull
    public String toText(@NonNull ExplanationLabels labels) {
        if (isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(labels.getReviewHeading()).append(":\n");
        if (logAddressesAi) {
            sb.append("- ").append(labels.getReviewLogAddressesAi()).append("\n");
        }
        if (!getRiskyCommands().isEmpty()) {
            sb.append("- ")
                    .append(labels.getReviewRiskyCommands())
                    .append(" ")
                    .append(String.join(", ", getRiskyCommands()))
                    .append("\n");
        }
        if (!getUnknownAddresses().isEmpty()) {
            sb.append("- ")
                    .append(labels.getReviewUnknownAddresses())
                    .append(" ")
                    .append(String.join(", ", getUnknownAddresses()))
                    .append("\n");
        }
        return sb.append("\n").toString();
    }
}
