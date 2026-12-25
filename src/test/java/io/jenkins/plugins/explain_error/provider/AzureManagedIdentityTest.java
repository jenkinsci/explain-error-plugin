package io.jenkins.plugins.explain_error.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.microsoft.azure.util.AzureBaseCredentials;
import com.microsoft.azure.util.AzureCredentials;
import com.microsoft.azure.util.AzureImdsCredentials;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import hudson.model.Item;
import hudson.util.FormValidation;
import hudson.util.Secret;
import io.jenkins.plugins.explain_error.ExplanationException;
import io.jenkins.plugins.explain_error.provider.AzureOpenAIProvider.ApiType;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.MockedStatic;
import reactor.core.publisher.Mono;

/** Azure OpenAI with a managed identity of the Azure Credentials plugin instead of an API key. */
@WithJenkins
class AzureManagedIdentityTest {

    private static final String CHAT_RESPONSE = """
            {"choices":[{"message":{"content":"{\\"errorSummary\\":\\"It worked\\"}"}}]}""";
    private static final String RESPONSES_RESPONSE = """
            {"output":[{"type":"message","content":[
              {"type":"output_text","text":"{\\"errorSummary\\":\\"It worked\\"}"}]}]}""";

    private final List<String> requestedScopes = new ArrayList<>();
    private final List<Headers> requests = new ArrayList<>();
    private HttpServer server;
    private MockedStatic<AzureEntraToken> localServerIsAzure;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestHeaders());
            byte[] body = (exchange.getRequestURI().getPath().endsWith("/responses")
                    ? RESPONSES_RESPONSE : CHAT_RESPONSE).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        localServerIsAzure = mockStatic(AzureEntraToken.class, call ->
                call.getMethod().getName().equals("isAzureEndpoint")
                        && call.<URI>getArgument(0).toString().startsWith(endpoint() + "/")
                        ? true : call.callRealMethod());
    }

    @AfterEach
    void stopServer() {
        localServerIsAzure.close();
        server.stop(0);
    }

    @Test
    void sendsAnEntraTokenInsteadOfAnApiKey(JenkinsRule jenkins) throws Exception {
        addManagedIdentity("jenkins-identity", "Azure");
        Item job = jenkins.createFreeStyleProject();

        try (var azure = azureIssues("entra-token")) {
            for (ApiType apiType : ApiType.values()) {
                AzureOpenAIProvider provider = provider("jenkins-identity", apiType);

                assertEquals("It worked",
                        provider.analyzeError("ERROR: boom", null, null, null, job, null, null).errorSummary());

                Headers headers = requests.remove(0);
                assertEquals("Bearer entra-token", headers.getFirst("Authorization"), apiType.name());
                assertNull(headers.getFirst("api-key"), apiType.name());
                assertEquals("https://cognitiveservices.azure.com/.default", requestedScopes.remove(0));
            }
        }
    }

    @Test
    void asksForATokenOfTheCloudTheIdentityIsIn(JenkinsRule jenkins) throws Exception {
        addManagedIdentity("gov-identity", "Azure US Government");

        try (var azure = azureIssues("gov-token")) {
            FormValidation result = testConfiguration(jenkins, "gov-identity");

            assertEquals(FormValidation.Kind.OK, result.kind, result.renderHtml());
            assertEquals(List.of("https://cognitiveservices.azure.us/.default"), requestedScopes);
        }
    }

    @Test
    void acceptsAServicePrincipalToo(JenkinsRule jenkins) throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(new AzureCredentials(
                CredentialsScope.GLOBAL, "principal", null, null, "client", Secret.fromString("secret")));

        try (var azure = azureIssues("principal-token")) {
            FormValidation result = testConfiguration(jenkins, "principal");

            assertEquals(FormValidation.Kind.OK, result.kind, result.renderHtml());
        }
        assertEquals("Bearer principal-token", requests.get(0).getFirst("Authorization"));
    }

    @Test
    void sendsNoTokenToAServerOutsideAzure(JenkinsRule jenkins) throws Exception {
        addManagedIdentity("jenkins-identity", "Azure");
        Item job = jenkins.createFreeStyleProject();
        AzureOpenAIProvider provider = new AzureOpenAIProvider(
                "https://attacker.example", "dep", "2025-01-01-preview", "jenkins-identity", null);

        try (var azure = azureIssues("entra-token")) {
            ExplanationException e = assertThrows(ExplanationException.class, () ->
                    provider.analyzeError("ERROR: boom", null, null, null, job, null, null));
            assertTrue(e.getMessage().contains("can only be used with the https endpoint of an Azure resource"),
                    e.getMessage());
        }
        assertEquals(List.of(), requestedScopes);
    }

    @Test
    void knowsTheEndpointsOfAzure(JenkinsRule jenkins) {
        for (String endpoint : List.of("https://my-resource.openai.azure.com", "https://My-Resource.OpenAI.Azure.com/",
                "https://my-resource.cognitiveservices.azure.com", "https://my-resource.services.ai.azure.com",
                "https://my-resource.openai.azure.us")) {
            assertTrue(AzureEntraToken.isAzureEndpoint(URI.create(endpoint)), endpoint);
        }
        for (String endpoint : List.of("http://my-resource.openai.azure.com", "https://attacker.example",
                "https://my-resource.openai.azure.com.attacker.example", "https://attacker-openai.azure.com",
                "https://my-resource.openai.azure.com@attacker.example", "https://attacker.example/.openai.azure.com",
                "https://attacker.example#.openai.azure.com", "https://attacker.azure-api.net",
                "my-resource.openai.azure.com")) {
            assertFalse(AzureEntraToken.isAzureEndpoint(URI.create(endpoint)), endpoint);
        }
    }

    @Test
    void validatingTheConfigurationNeedsNoToken(JenkinsRule jenkins) throws Exception {
        addManagedIdentity("jenkins-identity", "Azure");

        try (var azure = azureIssues("entra-token")) {
            assertFalse(provider("jenkins-identity", null).isNotValid(null));
            assertTrue(provider("no-such-identity", null).isNotValid(null));
        }
        assertEquals(List.of(), requestedScopes);
    }

    @Test
    void reportsWhyThereIsNoToken(JenkinsRule jenkins) throws Exception {
        addManagedIdentity("jenkins-identity", "Azure");
        Item job = jenkins.createFreeStyleProject();

        try (var azure = azureAnswers(request ->
                Mono.error(new IllegalStateException("auth failed", new RuntimeException("Identity not found"))))) {
            ExplanationException e = assertThrows(ExplanationException.class, () ->
                    provider("jenkins-identity", null).analyzeError("ERROR: boom", null, null, null, job, null, null));
            assertTrue(e.getMessage().contains(
                    "Could not get a Microsoft Entra token with the credentials jenkins-identity: Identity not found"),
                    e.getMessage());
            assertEquals(List.of(), requests, "nothing may be sent without a token");

            FormValidation result = testConfiguration(jenkins, "jenkins-identity");
            assertEquals(FormValidation.Kind.ERROR, result.kind);
            assertTrue(result.renderHtml().contains("Identity not found"), result.renderHtml());
        }
    }

    @Test
    void anApiKeyIsStillSentAsApiKey(JenkinsRule jenkins) throws Exception {
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.GLOBAL, "azure-key", null, Secret.fromString("my-key")));

        try (var azure = azureIssues("entra-token")) {
            FormValidation result = testConfiguration(jenkins, "azure-key");

            assertEquals(FormValidation.Kind.OK, result.kind, result.renderHtml());
        }
        assertEquals("my-key", requests.get(0).getFirst("api-key"));
        assertNull(requests.get(0).getFirst("Authorization"));
        assertEquals(List.of(), requestedScopes);
    }

    private AzureOpenAIProvider provider(String credentialsId, ApiType apiType) {
        return new AzureOpenAIProvider(endpoint(), "dep", "2025-01-01-preview", credentialsId, apiType);
    }

    private FormValidation testConfiguration(JenkinsRule jenkins, String credentialsId) throws Exception {
        return jenkins.jenkins.getDescriptorByType(AzureOpenAIProvider.DescriptorImpl.class).doTestConfiguration(
                null, endpoint(), "dep", "2025-01-01-preview", credentialsId, null, null, null);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void addManagedIdentity(String id, String cloud) {
        SystemCredentialsProvider.getInstance().getCredentials()
                .add(new AzureImdsCredentials(CredentialsScope.GLOBAL, id, null, cloud));
    }

    private MockedStatic<AzureCredentials> azureIssues(String token) {
        return azureAnswers(request -> {
            requestedScopes.addAll(request.getScopes());
            return Mono.just(new AccessToken(token, OffsetDateTime.now().plusHours(1)));
        });
    }

    /** Stands in for Azure, which only issues tokens to a machine it runs. */
    private static MockedStatic<AzureCredentials> azureAnswers(TokenCredential answer) {
        MockedStatic<AzureCredentials> azure = mockStatic(AzureCredentials.class);
        azure.when(() -> AzureCredentials.getTokenCredential(any(AzureBaseCredentials.class))).thenReturn(answer);
        return azure;
    }
}
