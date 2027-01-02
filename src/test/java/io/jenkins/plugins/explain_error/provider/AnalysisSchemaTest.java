package io.jenkins.plugins.explain_error.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.output.OutputParsingException;
import hudson.util.Secret;
import io.jenkins.plugins.explain_error.JenkinsLogAnalysis;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AnalysisSchemaTest {

    /** Takes a JSON schema like Gemini does, and answers with {@code reply}. */
    private static final class SchemaModel implements ChatModel {
        private final String reply;
        private ChatRequest request;

        SchemaModel(String reply) {
            this.reply = reply;
        }

        @Override
        public Set<Capability> supportedCapabilities() {
            return Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA);
        }

        @Override
        public ChatResponse doChat(ChatRequest chatRequest) {
            request = chatRequest;
            return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
        }
    }

    @Test
    void schemaRequiresTheSummary() {
        SchemaModel model = new SchemaModel("""
                {"title": "Missing BUILD_VERSION", "errorSummary": "BUILD_VERSION is not defined.",
                 "resolutionSteps": ["Define BUILD_VERSION"], "bestPractices": [], "errorSignature": "x"}""");

        JenkinsLogAnalysis analysis = AiServices.create(BaseAIProvider.Assistant.class, model)
                .analyzeLogs("logs", "English", "");

        JsonObjectSchema schema = (JsonObjectSchema) model.request.parameters().responseFormat().jsonSchema()
                .rootElement();
        assertEquals(List.of("errorSummary"), schema.required());
        assertEquals("BUILD_VERSION is not defined.", analysis.errorSummary());
    }

    @Test
    void aTitleAloneIsNotAnAnswer() {
        BaseAIProvider.Assistant assistant = AiServices.create(BaseAIProvider.Assistant.class,
                new SchemaModel("{\"title\": \"Missing BUILD_VERSION\"}"));

        assertThrows(OutputParsingException.class, () -> assistant.analyzeLogs("logs", "English", ""));
    }

    /** Answers with {@code reply} and takes no schema, as Ollama and other local models do. */
    private static ChatModel plainModel(String reply) {
        return new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest chatRequest) {
                return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
            }
        };
    }

    @Test
    void logLinesAnsweredAsAListAreJoined() {
        // What qwen2.5:1.5b answered through Ollama for a build that failed a test
        ChatModel model = plainModel("""
                {"errorSummary": "test_checkout failed.", "resolutionSteps": ["Fix the item count."],
                 "bestPractices": [], "errorSignature": ["script returned exit code 1",
                 "FAILED: test_checkout (AssertionError: 2 != 3)"], "title": "test_checkout fails"}""");

        JenkinsLogAnalysis analysis = AiServices.create(BaseAIProvider.Assistant.class, model)
                .analyzeLogs("logs", "English", "");

        assertEquals("script returned exit code 1\nFAILED: test_checkout (AssertionError: 2 != 3)",
                analysis.errorSignature());
        assertEquals("test_checkout failed.", analysis.errorSummary());
    }

    @Test
    void anyTextFieldAnsweredAsAListIsJoined() {
        SchemaModel model = new SchemaModel("""
                {"errorSummary": ["The build ran out of memory.", "The heap is 512m."],
                 "title": ["Out of memory"], "errorSignature": "java.lang.OutOfMemoryError"}""");

        JenkinsLogAnalysis analysis = AiServices.create(BaseAIProvider.Assistant.class, model)
                .analyzeLogs("logs", "English", "");

        assertEquals("The build ran out of memory.\nThe heap is 512m.", analysis.errorSummary());
        assertEquals("Out of memory", analysis.title());
        assertEquals("java.lang.OutOfMemoryError", analysis.errorSignature());
    }

    @Test
    void workspaceFileSelectionSchemaRequiresPaths() {
        SchemaModel model = new SchemaModel("{\"paths\": [\"pom.xml\", \"src/main/java/App.java\"]}");

        WorkspaceFileSelection selection = AiServices.create(WorkspaceFileSelector.class, model)
                .selectFiles("ERROR: build failed");

        JsonObjectSchema schema = (JsonObjectSchema) model.request.parameters().responseFormat().jsonSchema()
                .rootElement();
        assertEquals(List.of("paths"), schema.required());
        assertEquals(List.of("pom.xml", "src/main/java/App.java"), selection.paths());
    }

    @Test
    void aSelectionWithoutPathsIsRejected() {
        WorkspaceFileSelector selector = AiServices.create(WorkspaceFileSelector.class,
                new SchemaModel("{\"unexpected\": true}"));

        assertThrows(OutputParsingException.class, () -> selector.selectFiles("logs"));
    }

    @Test
    void geminiIsSentTheSchema() {
        ChatModel gemini = new GeminiProvider(null, "gemini-2.5-flash", Secret.fromString("key"))
                .createChatModel(null, null, null);

        assertTrue(gemini.supportedCapabilities().contains(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
    }
}
