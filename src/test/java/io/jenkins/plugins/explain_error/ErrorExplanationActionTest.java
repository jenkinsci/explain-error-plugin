package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.*;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Run;
import io.jenkins.plugins.explain_error.provider.FakeAIProvider;
import java.io.StringWriter;
import java.util.List;
import net.sf.json.JSONObject;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.export.ExportedBean;
import org.kohsuke.stapler.export.Flavor;
import org.kohsuke.stapler.export.Model;
import org.kohsuke.stapler.export.ModelBuilder;

@WithJenkins
class ErrorExplanationActionTest {

    private ErrorExplanationAction action;
    private String testExplanation;
    private String testErrorLogs;

    @BeforeEach
    void setUp() {
        testExplanation = "This is a test explanation of the error";
        testErrorLogs = "ERROR: Build failed\nFAILED: Compilation error";
        action = new ErrorExplanationAction(testExplanation, "", testErrorLogs, "Ollama");
    }

    @Test
    void testConstructor() {
        assertNotNull(action);
        assertEquals(testExplanation, action.getExplanation());
        assertEquals(testErrorLogs, action.getOriginalErrorLogs());
        assertTrue(action.getTimestamp() > 0);
        assertTrue(action.getTimestamp() <= System.currentTimeMillis());
    }

    @Test
    void testGetIconFileName() {
        assertEquals("symbol-sparkles-outline plugin-ionicons-api", action.getIconFileName());
    }

    @Test
    void testGetDisplayName() {
        assertEquals("AI Error Explanation", action.getDisplayName());
    }

    @Test
    void testGetUrlName() {
        assertEquals("error-explanation", action.getUrlName());
    }

    @Test
    void testGetExplanation() {
        assertEquals(testExplanation, action.getExplanation());
    }

    @Test
    void testGetOriginalErrorLogs() {
        assertEquals(testErrorLogs, action.getOriginalErrorLogs());
    }

    @Test
    void testGetTimestamp() {
        long timestamp = action.getTimestamp();
        assertTrue(timestamp > 0);
        assertTrue(timestamp <= System.currentTimeMillis());
    }

    @Test
    void testGetFormattedTimestamp() {
        String formatted = action.getFormattedTimestamp();
        assertNotNull(formatted);
        assertFalse(formatted.trim().isEmpty());
    }

    @Test
    void testRunAction2Interface(JenkinsRule jenkins) throws Exception {
        FreeStyleProject project = jenkins.createFreeStyleProject("test");
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(project);

        // Test onAttached
        action.onAttached(build);

        // Test onLoad
        action.onLoad(build);

        // The action should now be associated with the build
        // This doesn't throw an exception, so the interface is properly implemented
        assertTrue(true);
    }

    @Test
    void testRestApiExportModelIncludesExplanationMetadataOnly() throws Exception {
        ErrorExplanationAction apiAction = new ErrorExplanationAction(
                testExplanation,
                "https://example.com/build/1",
                testErrorLogs,
                "Ollama",
                "llama3.2",
                2);
        StringWriter writer = new StringWriter();
        Model<ErrorExplanationAction> model = new ModelBuilder().get(ErrorExplanationAction.class);
        model.writeTo(apiAction, Flavor.JSON.createDataWriter(apiAction, writer));
        JSONObject json = JSONObject.fromObject(writer.toString());

        assertEquals(testExplanation, json.getString("explanation"));
        assertEquals("Ollama", json.getString("providerName"));
        assertEquals("llama3.2", json.getString("providerModel"));
        assertEquals("https://example.com/build/1", json.getString("urlString"));
        assertEquals(2, json.getInt("inputLogLineCount"));
        assertEquals(apiAction.getTimestamp(), json.getLong("timestamp"));
        assertEquals(apiAction.getFormattedTimestamp(), json.getString("formattedTimestamp"));
        assertFalse(json.containsKey("originalErrorLogs"));
        assertFalse(json.containsKey("run"));
    }

    @Test
    void testRestApiExportKeepsNestedExplanationVisibility() {
        ExportedBean exportedBean = ErrorExplanationAction.class.getAnnotation(ExportedBean.class);

        assertNotNull(exportedBean);
        assertEquals(999, exportedBean.defaultVisibility());
    }

    @Test
    void testWithNullExplanation() {
        ErrorExplanationAction nullAction = new ErrorExplanationAction(null, "", testErrorLogs, "Ollama");
        assertNull(nullAction.getExplanation());
        assertEquals(testErrorLogs, nullAction.getOriginalErrorLogs());
    }

    @Test
    void testWithNullErrorLogs() {
        ErrorExplanationAction nullAction = new ErrorExplanationAction(testExplanation, "", null, "Ollama");
        assertEquals(testExplanation, nullAction.getExplanation());
        assertNull(nullAction.getOriginalErrorLogs());
    }

    @Test
    void testWithEmptyStrings() {
        ErrorExplanationAction emptyAction = new ErrorExplanationAction("", "", "", "Ollama");
        assertEquals("", emptyAction.getExplanation());
        assertEquals("", emptyAction.getOriginalErrorLogs());
    }

    @Test
    void testWithLongExplanation() {
        StringBuilder longExplanation = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            longExplanation.append("This is line ").append(i).append(" of a very long explanation.\n");
        }

        ErrorExplanationAction longAction = new ErrorExplanationAction(longExplanation.toString(), "", testErrorLogs, "Ollama");
        assertEquals(longExplanation.toString(), longAction.getExplanation());
    }

    @Test
    void testWithSpecialCharacters() {
        String specialExplanation = "Error with special chars: <>&\"'\nUnicode: ñáéíóú 中文 العربية";
        String specialErrorLogs = "ERROR: File 'test@#$%^&*().txt' not found";

        ErrorExplanationAction specialAction = new ErrorExplanationAction(specialExplanation, "", specialErrorLogs, "Ollama");
        assertEquals(specialExplanation, specialAction.getExplanation());
        assertEquals(specialErrorLogs, specialAction.getOriginalErrorLogs());
    }

    @Test
    void testTimestampConsistency() throws InterruptedException {
        long beforeCreation = System.currentTimeMillis();
        Thread.sleep(10); // Small delay to ensure timestamp difference

        ErrorExplanationAction timedAction = new ErrorExplanationAction("test", "", "test", "Ollama");

        Thread.sleep(10); // Small delay to ensure timestamp difference
        long afterCreation = System.currentTimeMillis();

        long actionTimestamp = timedAction.getTimestamp();
        assertTrue(actionTimestamp >= beforeCreation);
        assertTrue(actionTimestamp <= afterCreation);
    }

    @Test
    void testHasValidExplanation() {
        // Test with valid explanation
        ErrorExplanationAction validAction = new ErrorExplanationAction("Valid explanation", "", "Error logs", "Ollama");
        assertTrue(validAction.hasValidExplanation());

        // Test with null explanation
        ErrorExplanationAction nullAction = new ErrorExplanationAction(null, "", "Error logs", "Ollama");
        assertFalse(nullAction.hasValidExplanation());

        // Test with empty explanation
        ErrorExplanationAction emptyAction = new ErrorExplanationAction("", "", "Error logs", "Ollama");
        assertFalse(emptyAction.hasValidExplanation());

        // Test with whitespace-only explanation
        ErrorExplanationAction whitespaceAction = new ErrorExplanationAction("   \n  \t  ", "", "Error logs", "Ollama");
        assertFalse(whitespaceAction.hasValidExplanation());

        // Test with explanation containing only spaces
        ErrorExplanationAction spacesAction = new ErrorExplanationAction("     ", "", "Error logs", "Ollama");
        assertFalse(spacesAction.hasValidExplanation());

        // Test with valid explanation containing whitespace
        ErrorExplanationAction validWithWhitespaceAction = new ErrorExplanationAction("  Valid explanation  ", "", "Error logs", "Ollama");
        assertTrue(validWithWhitespaceAction.hasValidExplanation());
    }

    // -------------------------------------------------------------------------
    // setStructuredData
    // -------------------------------------------------------------------------

    @Test
    void testSetStructuredDataPopulatesAllFields() {
        JenkinsLogAnalysis analysis = new JenkinsLogAnalysis(
                "Disk is full",
                List.of("Free disk space", "Rotate logs"),
                List.of("Monitor disk usage"),
                "java.io.IOException: No space left");

        action.setStructuredData(analysis);

        assertEquals("Disk is full", action.getErrorSummary());
        assertEquals(List.of("Free disk space", "Rotate logs"), action.getResolutionSteps());
        assertEquals(List.of("Monitor disk usage"), action.getBestPractices());
        assertEquals("java.io.IOException: No space left", action.getErrorSignature());
    }

    @Test
    void testSetStructuredDataWithNullAnalysisDoesNotCrash() {
        action.setStructuredData(null);

        assertNull(action.getErrorSummary());
        assertNull(action.getResolutionSteps());
        assertNull(action.getBestPractices());
        assertNull(action.getErrorSignature());
    }

    @Test
    void testStructuredFieldsExposedViaRestApi() throws Exception {
        ErrorExplanationAction apiAction = new ErrorExplanationAction(
                testExplanation, "https://example.com", testErrorLogs, "Ollama", "llama3.2", 5);
        apiAction.setStructuredData(
                new JenkinsLogAnalysis("NPE in Foo", List.of("Fix null"), null, "NullPointerException"));

        StringWriter writer = new StringWriter();
        Model<ErrorExplanationAction> model = new ModelBuilder().get(ErrorExplanationAction.class);
        model.writeTo(apiAction, Flavor.JSON.createDataWriter(apiAction, writer));
        JSONObject json = JSONObject.fromObject(writer.toString());

        assertEquals("NPE in Foo", json.getString("errorSummary"));
        assertEquals("NullPointerException", json.getString("errorSignature"));
    }

    @Test
    void testStructuredDataSurvivesBuildXmlRoundTrip() {
        action.setStructuredData(new JenkinsLogAnalysis(
                "Disk is full", List.of("Free disk space"), List.of(), "No space left on device"));

        String xml = Run.XSTREAM2.toXML(action);
        ErrorExplanationAction restored = (ErrorExplanationAction) Run.XSTREAM2.fromXML(xml);

        assertFalse(xml.contains("ImmutableCollections"), xml);
        assertEquals("Disk is full", restored.getErrorSummary());
        assertEquals(List.of("Free disk space"), restored.getResolutionSteps());
        assertEquals(List.of(), restored.getBestPractices());
        assertEquals("No space left on device", restored.getErrorSignature());
    }

    @Test
    void legacyActionsWithoutProviderGetDefaultsAndExposeTheirRunAndApi() {
        ErrorExplanationAction legacy = new ErrorExplanationAction("explanation", "", "logs", null);
        assertSame(legacy, legacy.readResolve());
        assertEquals("Unknown", legacy.getProviderName());
        assertEquals("Unknown", legacy.getProviderModel());

        Run<?, ?> run = org.mockito.Mockito.mock(Run.class);
        legacy.onAttached(run);
        assertSame(run, legacy.getRun());
        assertNotNull(legacy.getApi());
    }

    // -----------------------------------------------------------------------
    // The explanation as rendered for the browser
    // -----------------------------------------------------------------------

    @Test
    void pageRendersTheAnalysisAsSections(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = buildWith(jenkins, structuredAction());

        HtmlPage page = jenkins.createWebClient().getPage(build, "error-explanation");

        DomNode summary = page.querySelector(".eep-summary");
        assertEquals("npm ci failed: <b>package-lock.json</b> is out of sync.", summary.getTextContent().trim());
        assertEquals("npm ci", summary.querySelector("code").getTextContent());
        assertNull(summary.querySelector("b"), "markup written by the model must stay text");
        assertEquals(2, page.querySelectorAll("ol.eep-steps > li").size());
        assertEquals("npm install", page.querySelector("ol.eep-steps code").getTextContent());
        assertEquals("npm error code EUSAGE", page.querySelector("pre.eep-snippet").getTextContent());
        assertEquals(1, page.querySelectorAll("ul.eep-practices > li").size());
        String meta = page.querySelector(".eep-meta").getTextContent().replaceAll("\\s+", " ").trim();
        assertEquals("DeepSeek \u00b7 deepseek-v4-flash \u00b7 2 log lines analysed", meta);
    }

    @Test
    void pageHasTheSidePanelOfTheBuild(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = buildWith(jenkins, structuredAction());

        HtmlPage page = jenkins.createWebClient().getPage(build, "error-explanation");

        assertNotNull(page.querySelector("#side-panel a[href$='" + build.getUrl() + "console']"),
                "the side panel should link to the console of the build");
        assertNull(page.querySelector(".app-build-bar"));
    }

    @Test
    void pageFallsBackToPlainTextForExplanationsWithoutFields(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = buildWith(jenkins, action);

        HtmlPage page = jenkins.createWebClient().getPage(build, "error-explanation");

        assertEquals(testExplanation, page.querySelector("pre.eep-plain").getTextContent());
        assertNull(page.querySelector(".eep-explanation"));
    }

    @Test
    void consoleCardShowsAnExistingExplanationAsSections(JenkinsRule jenkins) throws Exception {
        GlobalConfigurationImpl.get().setAiProvider(new FakeAIProvider());
        FreeStyleBuild build = buildWith(jenkins, structuredAction());

        HtmlPage page = jenkins.createWebClient().getPage(build, "console");

        assertEquals(2, page.querySelectorAll("#explain-error-content ol.eep-steps > li").size());
    }

    @Test
    void panelViewServesTheExplanationOnItsOwn(JenkinsRule jenkins) throws Exception {
        FreeStyleBuild build = buildWith(jenkins, structuredAction());

        String html = jenkins.createWebClient().goTo(build.getUrl() + "error-explanation/panel", "text/html")
                .getWebResponse().getContentAsString();

        assertTrue(html.contains("class=\"eep-explanation\""), html);
        assertTrue(html.contains("<code>npm install</code>"), html);
        assertFalse(html.contains("<b>package-lock.json</b>"), html);
        assertFalse(html.contains("page-header"), "the fragment must not carry the page layout");
    }

    @Test
    void providerLabelLeavesOutWhatIsUnknown() {
        assertEquals("Ollama", action.getProviderLabel());
        assertEquals("DeepSeek \u00b7 deepseek-v4-flash", structuredAction().getProviderLabel());
    }

    private static ErrorExplanationAction structuredAction() {
        ErrorExplanationAction structured = new ErrorExplanationAction(
                "plain text", "", "line 1\nline 2", "DeepSeek", "deepseek-v4-flash", 2);
        structured.setStructuredData(new JenkinsLogAnalysis(
                "`npm ci` failed: <b>package-lock.json</b> is out of sync.",
                List.of("Run `npm install`.", "Commit the lock file."),
                List.of("Review lock file changes."),
                "npm error code EUSAGE"));
        return structured;
    }

    private static FreeStyleBuild buildWith(JenkinsRule jenkins, ErrorExplanationAction explanation) throws Exception {
        FreeStyleBuild build = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        build.addAction(explanation);
        build.save();
        return build;
    }
}
