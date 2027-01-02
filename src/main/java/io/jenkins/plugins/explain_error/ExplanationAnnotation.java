package io.jenkins.plugins.explain_error;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Actionable;
import hudson.model.Run;
import java.util.List;
import jenkins.management.Badge;
import jenkins.model.annotations.Annotation;
import jenkins.model.annotations.AnnotationFactory;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * The explanation of a failed build, shown in the annotations card of the new build page: its conclusion, with a link
 * to the rest of it. The classic build page shows the same in the build's summary.
 */
@Restricted(NoExternalUse.class)
public class ExplanationAnnotation extends Annotation {

    static final String ICON = "symbol-sparkles-outline plugin-ionicons-api";

    private final ErrorExplanationAction explanation;
    private final String link;

    ExplanationAnnotation(@NonNull Actionable object, @NonNull ErrorExplanationAction explanation,
                          @NonNull String link) {
        super(object);
        this.explanation = explanation;
        this.link = link;
    }

    /** The explanation this annotation shows. */
    @NonNull
    public ErrorExplanationAction getExplanation() {
        return explanation;
    }

    @NonNull
    @Override
    public String getDisplayName() {
        return explanation.getHeading();
    }

    @NonNull
    @Override
    public String getLink() {
        return link;
    }

    /** Advice about a failure the build page already shows, rather than a problem of its own. */
    @NonNull
    @Override
    public Badge.Severity getSeverity() {
        return Badge.Severity.INFO;
    }

    @NonNull
    @Override
    public String getIconClassName() {
        return ICON;
    }

    /**
     * Shows that a failure is being explained, until the explanation is in and takes its place.
     */
    @Restricted(NoExternalUse.class)
    public static final class Pending extends Annotation {

        private final String statusUrl;

        Pending(@NonNull Actionable object, @NonNull String statusUrl) {
            super(object);
            this.statusUrl = statusUrl;
        }

        /** Where the page asks whether the explanation is in. */
        @NonNull
        public String getStatusUrl() {
            return statusUrl;
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Explaining this failure\u2026";
        }

        @NonNull
        @Override
        public Badge.Severity getSeverity() {
            return Badge.Severity.INFO;
        }

        @NonNull
        @Override
        public String getIconClassName() {
            return ICON;
        }
    }

    /**
     * Shows the explanation of a build, or that one is being generated, on the new build page.
     */
    @Extension
    public static final class RunFactory extends AnnotationFactory<Run> {
        @Override
        public Class<Run> type() {
            return Run.class;
        }

        @NonNull
        @Override
        public List<? extends Annotation> createFor(@NonNull Run target) {
            Run<?, ?> run = target;
            String buildUrl = contextPath() + "/" + run.getUrl();
            ErrorExplanationAction explanation = run.getAction(ErrorExplanationAction.class);
            if (explanation != null && explanation.hasValidExplanation()) {
                return List.of(new ExplanationAnnotation(run, explanation,
                        buildUrl + explanation.getUrlName() + "/"));
            }
            if (PendingExplanations.contains(run)) {
                return List.of(new Pending(run, buildUrl + ConsoleExplainErrorAction.URL_NAME + "/checkBuildStatus"));
            }
            return List.of();
        }

        private static String contextPath() {
            StaplerRequest2 request = Stapler.getCurrentRequest2();
            return request == null ? "" : request.getContextPath();
        }
    }
}
