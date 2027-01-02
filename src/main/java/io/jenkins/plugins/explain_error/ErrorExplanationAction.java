package io.jenkins.plugins.explain_error;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Api;
import hudson.model.Run;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.RunAction2;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

/**
 * Build action to store and display error explanations.
 */
@ExportedBean(defaultVisibility = 999)
public class ErrorExplanationAction implements RunAction2 {

    /** Longest summary shown whole on the build's own page. */
    static final int PREVIEW_LENGTH = 320;

    /** Titles are asked for at 70 characters; anything much longer is not a title. */
    static final int MAX_TITLE_LENGTH = 90;

    private final String explanation;
    private final String urlString;
    private final transient String originalErrorLogs;
    private final int inputLogLineCount;
    private final long timestamp;
    private String providerName = "Unknown";
    private String providerModel = "Unknown";
    private transient Run<?, ?> run;

    // Structured fields of the AI analysis; null for explanations stored by older plugin versions
    private String errorSummary;
    private List<String> resolutionSteps;
    private List<String> bestPractices;
    private String errorSignature;
    private String title;
    /** The language the explanation was asked for in; null means English, as on older builds. */
    private String language;
    /** Identifies the failure, so that a later build failing the same way can reuse this explanation. */
    private String failureFingerprint;
    /** Number of the build this explanation was taken over from, or 0 if it was generated for this build. */
    private int reusedFromBuild;
    /** How many secrets were masked in what was sent; 0 also for explanations of older plugin versions. */
    private int redactedCount;
    /** What to check before acting on the explanation; null for none, and for older plugin versions. */
    private ExplanationReview review;

    public ErrorExplanationAction(String explanation, String urlString, String originalErrorLogs, String providerName) {
        this(explanation, urlString, originalErrorLogs, providerName, null,
                ErrorExplainer.countLines(originalErrorLogs));
    }

    public ErrorExplanationAction(String explanation, String urlString, String originalErrorLogs,
                                  String providerName, String providerModel, int inputLogLineCount) {
        this(explanation, urlString, originalErrorLogs, providerName, providerModel, inputLogLineCount,
                System.currentTimeMillis());
    }

    private ErrorExplanationAction(String explanation, String urlString, String originalErrorLogs,
                                   String providerName, String providerModel, int inputLogLineCount,
                                   long timestamp) {
        this.explanation = explanation;
        this.originalErrorLogs = originalErrorLogs;
        this.timestamp = timestamp;
        this.providerName = providerName;
        this.providerModel = providerModel;
        this.urlString = urlString;
        this.inputLogLineCount = Math.max(0, inputLogLineCount);
    }

    public Object readResolve() {
        if (providerName == null) {
            providerName = "Unknown";
        }
        if (providerModel == null) {
            providerModel = "Unknown";
        }
        return this;
    }

    @Override
    public String getIconFileName() {
        return "symbol-sparkles-outline plugin-ionicons-api";
    }

    @Override
    public String getDisplayName() {
        return "AI Error Explanation";
    }

    @Override
    public String getUrlName() {
        return "error-explanation";
    }

    public Api getApi() {
        return new Api(this);
    }

    @Exported
    public String getExplanation() {
        return explanation;
    }

    public String getOriginalErrorLogs() {
        return originalErrorLogs;
    }

    @Exported(visibility = 1)
    public String getErrorSummary() {
        return errorSummary;
    }

    @Exported(visibility = 1)
    public List<String> getResolutionSteps() {
        return resolutionSteps;
    }

    @Exported(visibility = 1)
    public List<String> getBestPractices() {
        return bestPractices;
    }

    @Exported(visibility = 1)
    public String getErrorSignature() {
        return errorSignature;
    }

    /** How many secrets were masked in the log and context sent to the AI provider for this explanation. */
    @Exported(visibility = 1)
    public int getRedactedCount() {
        return redactedCount;
    }

    void setRedactedCount(int redactedCount) {
        this.redactedCount = Math.max(0, redactedCount);
    }

    void setReview(@CheckForNull ExplanationReview review) {
        this.review = review == null || review.isEmpty() ? null : review;
    }

    /** What to check before acting on this explanation, or {@code null} when nothing was found. */
    @CheckForNull
    public ExplanationReview getReview() {
        return review;
    }

    /** Whether the build log contains text addressed to an AI assistant, which the explanation may follow. */
    @Exported(visibility = 1)
    public boolean isLogAddressesAi() {
        return review != null && review.isLogAddressesAi();
    }

    /** Commands in the explanation that run downloaded code or need administrator rights. */
    @Exported(visibility = 1)
    @NonNull
    public List<String> getRiskyCommands() {
        return review != null ? review.getRiskyCommands() : List.of();
    }

    /** Addresses in the explanation that are not in the build log. */
    @Exported(visibility = 1)
    @NonNull
    public List<String> getUnknownAddresses() {
        return review != null ? review.getUnknownAddresses() : List.of();
    }

    void setLanguage(@CheckForNull String language) {
        this.language = language == null || language.isBlank() ? null : language.strip();
    }

    /** The headings around the explanation, in the explanation's own language. */
    @NonNull
    public ExplanationLabels getLabels() {
        return ExplanationLabels.forLanguage(language);
    }

    /** A one-line title naming the root cause; null when the provider did not return one. */
    @Exported(visibility = 1)
    @CheckForNull
    public String getTitle() {
        return title;
    }

    /** The heading for this explanation: its title when there is one, with the provider's name. */
    public String getHeading() {
        return (title != null ? title : getDisplayName()) + " (" + providerName + ")";
    }

    /**
     * Whether the analysis is available field by field. Explanations stored by older plugin
     * versions, and free-text answers, only have {@link #getExplanation()}.
     */
    public boolean isStructured() {
        return errorSummary != null && !errorSummary.isBlank();
    }

    /** The summary as HTML for the panel: escaped, with backtick spans as {@code <code>}. */
    @NonNull
    public String getSummaryHtml() {
        return ExplanationMarkup.inline(errorSummary);
    }

    @NonNull
    public List<String> getResolutionStepsHtml() {
        return inlineAll(resolutionSteps);
    }

    @NonNull
    public List<String> getBestPracticesHtml() {
        return inlineAll(bestPractices);
    }

    /**
     * The summary for the build's own page: all of it when it is short, otherwise cut at the end
     * of a sentence, or failing that at a word. Escaped like {@link #getSummaryHtml()}.
     */
    @NonNull
    public String getSummaryPreviewHtml() {
        return ExplanationMarkup.inline(preview(errorSummary, PREVIEW_LENGTH));
    }

    @NonNull
    static String preview(@CheckForNull String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String paragraph = text.strip().replaceAll("\\s+", " ");
        if (paragraph.length() <= maxLength) {
            return paragraph;
        }
        String head = paragraph.substring(0, maxLength);
        int sentenceEnd = -1;
        for (String stop : new String[] {". ", "! ", "? ", "。", "！", "？"}) {
            sentenceEnd = Math.max(sentenceEnd, head.lastIndexOf(stop));
        }
        if (sentenceEnd >= maxLength / 2) {
            return head.substring(0, sentenceEnd + 1);
        }
        int space = head.lastIndexOf(' ');
        return (space >= maxLength / 2 ? head.substring(0, space) : head) + "\u2026";
    }

    /** Provider and model for the line under the explanation, leaving out what is not known. */
    @NonNull
    public String getProviderLabel() {
        List<String> parts = new ArrayList<>();
        for (String part : new String[] {providerName, providerModel}) {
            if (part != null && !part.isBlank() && !"Unknown".equals(part)) {
                parts.add(part);
            }
        }
        return String.join(" \u00b7 ", parts);
    }

    @NonNull
    private static List<String> inlineAll(@CheckForNull List<String> values) {
        List<String> html = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    html.add(ExplanationMarkup.inline(value));
                }
            }
        }
        return html;
    }

    /**
     * Stores the structured AI analysis alongside the rendered explanation.
     * Lists are copied so the persisted build XML never references immutable JDK collections.
     */
    void setStructuredData(@CheckForNull JenkinsLogAnalysis analysis) {
        if (analysis == null) {
            return;
        }
        this.errorSummary = analysis.errorSummary();
        this.resolutionSteps = copyOf(analysis.resolutionSteps());
        this.bestPractices = copyOf(analysis.bestPractices());
        this.errorSignature = analysis.errorSignature();
        this.title = TitleText.clean(analysis.title(), MAX_TITLE_LENGTH);
    }

    @CheckForNull
    private static List<String> copyOf(@CheckForNull List<String> values) {
        return values == null ? null : new ArrayList<>(values);
    }

    @CheckForNull
    String getFailureFingerprint() {
        return failureFingerprint;
    }

    void setFailureFingerprint(@CheckForNull String failureFingerprint) {
        this.failureFingerprint = failureFingerprint;
    }

    /**
     * Returns the number of the earlier build whose explanation was reused for this build
     * because it failed the same way, or {@code 0} if the explanation was generated for this build.
     */
    @Exported(visibility = 1)
    public int getReusedFromBuild() {
        return reusedFromBuild;
    }

    /**
     * The address of the explanation this one was taken over from, relative to the Jenkins root,
     * or {@code null} when it was not reused or that build no longer exists.
     */
    @CheckForNull
    public String getReusedFromBuildUrl() {
        if (reusedFromBuild <= 0 || run == null) {
            return null;
        }
        Run<?, ?> source = run.getParent().getBuildByNumber(reusedFromBuild);
        return source != null ? source.getUrl() + getUrlName() + "/" : null;
    }

    /**
     * Creates an explanation for another build that failed the same way as the build of this action,
     * without calling the AI provider again. The copy keeps the time this explanation was generated,
     * and names the build it was first generated for, however many builds have passed it on since.
     *
     * @param sourceBuildNumber the number of the build this action belongs to
     * @param urlString         the link to the failure output of the other build
     * @param errorLogs         the failure log of the other build
     */
    ErrorExplanationAction reuseFor(int sourceBuildNumber, String urlString, String errorLogs) {
        return reuseFor(sourceBuildNumber, urlString, errorLogs, null);
    }

    /**
     * As {@link #reuseFor(int, String, String)}, with the custom context the explanation was written with,
     * whose addresses the notice does not flag.
     */
    ErrorExplanationAction reuseFor(int sourceBuildNumber, String urlString, String errorLogs,
                                    @CheckForNull String customContext) {
        // Checked against the new build's log, which also gives the notice to an explanation saved before the check
        JenkinsLogAnalysis analysis = errorSummary != null
                ? new JenkinsLogAnalysis(errorSummary, resolutionSteps, bestPractices, errorSignature, title)
                : null;
        ExplanationReview checked = analysis != null ? ExplanationReview.of(analysis, errorLogs, customContext) : review;
        // The text starts with the notice of the build it was written for: it gets the new build's instead
        ExplanationLabels labels = ExplanationLabels.forLanguage(language);
        String oldNotice = review != null ? review.toText(labels) : "";
        String body = explanation != null && explanation.startsWith(oldNotice)
                ? explanation.substring(oldNotice.length())
                : explanation;
        String text = checked != null && body != null ? checked.toText(labels) + body : body;
        ErrorExplanationAction reused = new ErrorExplanationAction(text, urlString, errorLogs,
                providerName, providerModel, inputLogLineCount, timestamp);
        reused.errorSummary = errorSummary;
        reused.resolutionSteps = copyOf(resolutionSteps);
        reused.bestPractices = copyOf(bestPractices);
        reused.errorSignature = errorSignature;
        reused.title = title;
        reused.language = language;
        reused.failureFingerprint = failureFingerprint;
        reused.setReview(checked);
        reused.reusedFromBuild = reusedFromBuild > 0 ? reusedFromBuild : sourceBuildNumber;
        return reused;
    }

    @Exported(visibility = 1)
    public long getTimestamp() {
        return timestamp;
    }

    @Exported(visibility = 1)
    public String getFormattedTimestamp() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss z").format(new java.util.Date(timestamp));
    }

    @Exported(visibility = 1)
    public String getProviderName() {
        return providerName;
    }

    @Exported(visibility = 1)
    public String getProviderModel() {
        return providerModel;
    }

    @Exported(visibility = 1)
    public String getUrlString() {
        // Saved without a Jenkins root URL, the link starts at the root: put the context path Jenkins is
        // served under in front of it
        if (urlString != null && urlString.startsWith("/")) {
            StaplerRequest2 request = Stapler.getCurrentRequest2();
            if (request != null) {
                return request.getContextPath() + urlString;
            }
        }
        return urlString;
    }

    @Exported(visibility = 1)
    public int getInputLogLineCount() {
        return inputLogLineCount;
    }

    @Override
    public void onAttached(Run<?, ?> r) {
        this.run = r;
    }

    @Override
    public void onLoad(Run<?, ?> r) {
        this.run = r;
    }

    /**
     * Get the associated run.
     * @return the run this action is attached to
     */
    public Run<?, ?> getRun() {
        return run;
    }

    /**
     * Check if this action has a valid explanation.
     * @return true if explanation is not null, not empty, and not just whitespace
     */
    public boolean hasValidExplanation() {
        return explanation != null && !explanation.isBlank();
    }
}
