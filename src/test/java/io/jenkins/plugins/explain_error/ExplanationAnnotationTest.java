package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.FreeStyleBuild;
import java.util.List;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlAnchor;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * The explanation in the annotations card of the new build page.
 */
@WithJenkins
class ExplanationAnnotationTest {

    private static final String NEW_BUILD_PAGE_DEFAULT = "new-build-page.flag.defaultValue";

    @BeforeEach
    void turnOnTheNewBuildPage() {
        System.setProperty(NEW_BUILD_PAGE_DEFAULT, "true");
    }

    @AfterEach
    void turnOffTheNewBuildPage() {
        System.clearProperty(NEW_BUILD_PAGE_DEFAULT);
    }

    @Test
    void theExplanationIsAnAnnotationLinkingToTheRestOfIt(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        ErrorExplanationAction action = new ErrorExplanationAction(
                "plain text", "", "line 1\nline 2", "DeepSeek", "deepseek-v4-flash", 2);
        action.setStructuredData(new JenkinsLogAnalysis(
                "`npm ci` failed: <b>package-lock.json</b> is out of sync.", List.of("Run `npm install`."), null,
                "npm error code EUSAGE", "Lock file is out of sync"));
        build.addAction(action);
        build.save();

        try (JenkinsRule.WebClient wc = jenkins.createWebClient().withJavaScriptEnabled(false)) {
            HtmlPage page = wc.getPage(build);

            DomNode annotation = page.querySelector(".app-annotations .app-annotations__item");
            assertNotNull(annotation, "the explanation should be in the annotations card");
            HtmlAnchor title = annotation.querySelector(".app-annotations__title a");
            assertEquals("Lock file is out of sync (DeepSeek)", title.getTextContent().trim());
            assertTrue(title.getHrefAttribute().endsWith(build.getUrl() + "error-explanation/"),
                    title.getHrefAttribute());
            DomNode text = annotation.querySelector(".eep-build-summary__text");
            assertEquals("npm ci failed: <b>package-lock.json</b> is out of sync.", text.getTextContent().trim());
            assertNull(text.querySelector("b"), "markup written by the model must stay text");
            HtmlAnchor more = annotation.querySelector("a.eep-build-summary__more");
            assertEquals(title.getHrefAttribute(), more.getHrefAttribute());
            assertEquals(1, page.querySelectorAll(".eep-build-summary").size(),
                    "the classic summary should not also show in the Legacy card");

            HtmlPage explanation = more.click();
            assertTrue(explanation.getUrl().getPath().endsWith("/error-explanation/"),
                    explanation.getUrl().toString());
        }
    }

    @Test
    void theExplanationPageIsAPageOfTheBuild(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        ErrorExplanationAction action = new ErrorExplanationAction("plain text", "", "line 1", "Ollama");
        action.setStructuredData(new JenkinsLogAnalysis("summary", null, null, null, "Lock file is out of sync"));
        build.addAction(action);
        build.save();

        HtmlPage page = jenkins.createWebClient().withJavaScriptEnabled(false).getPage(build, "error-explanation");

        DomNode bar = page.querySelector(".app-build-bar");
        assertNotNull(bar, "the page should have the bar of the build, with its tabs");
        assertEquals(build.getDisplayName(), bar.querySelector("h1").getTextContent().trim());
        assertNull(page.querySelector("#side-panel .task"), "the side panel of the classic build page");
        assertEquals("Lock file is out of sync (Ollama)",
                page.querySelector(".app-build-content .jenkins-app-bar h1").getTextContent().trim());
        assertNotNull(page.getElementById("explain-error-url"));
    }

    @Test
    void aReusedExplanationSaysWhichBuildItCameFrom(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        ErrorExplanationAction first = new ErrorExplanationAction("free text from the model", "", "line 1", "Ollama");
        build.addAction(first.reuseFor(7, "", "line 1"));
        build.save();

        DomNode annotation = page(jenkins, build).querySelector(".app-annotations .app-annotations__item");

        assertEquals("AI Error Explanation (Ollama)",
                annotation.querySelector(".app-annotations__title").getTextContent().trim());
        assertNull(annotation.querySelector(".eep-build-summary__text"));
        assertTrue(annotation.querySelector(".eep-build-summary__reused").getTextContent().contains("7"));
    }

    @Test
    void anExplanationOnItsWayIsAnAnnotationThatWaitsForIt(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        PendingExplanations.add(build);
        try {
            HtmlPage page = page(jenkins, build);

            DomNode annotation = page.querySelector(".app-annotations .app-annotations__item");
            assertEquals("Explaining this failure…",
                    annotation.querySelector(".app-annotations__title").getTextContent().trim());
            DomNode pending = annotation.querySelector("#explain-error-pending");
            assertNotNull(pending);
            assertTrue(((DomElement) pending).getAttribute("data-status-url")
                    .endsWith(build.getUrl() + "console-explain-error/checkBuildStatus"));
            assertEquals(1, page.querySelectorAll("#explain-error-pending").size(),
                    "the classic spinner should not also show in the Legacy card");
        } finally {
            PendingExplanations.remove(build);
        }
    }

    @Test
    void aBuildWithoutAnExplanationHasNoAnnotation(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        build.addAction(new ErrorExplanationAction("  ", "", "line 1", "Ollama"));
        build.save();

        HtmlPage page = page(jenkins, build);

        assertNull(page.querySelector(".app-annotations"));
        assertFalse(page.asNormalizedText().contains("View full explanation"));
    }

    private static HtmlPage page(JenkinsRule jenkins, FreeStyleBuild build) throws Exception {
        try (JenkinsRule.WebClient wc = jenkins.createWebClient().withJavaScriptEnabled(false)) {
            return wc.getPage(build);
        }
    }
}
