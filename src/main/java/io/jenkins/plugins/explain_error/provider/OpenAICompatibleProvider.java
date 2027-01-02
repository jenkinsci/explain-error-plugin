package io.jenkins.plugins.explain_error.provider;

import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.model.TaskListener;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.commons.lang3.StringUtils;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.springframework.security.core.Authentication;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * Generic provider for any OpenAI-compatible endpoint: LiteLLM, OpenWebUI,
 * self-hosted AI proxies and enterprise API gateways.
 *
 * <p>Unlike {@link OpenAIProvider}, the API key is optional so that
 * unauthenticated local gateways and proxies can be used without one.
 * The model name is free text because gateway model names are defined by the
 * gateway (e.g. {@code gpt-6.1-terra}, {@code azure/gpt-5.1}, {@code claude-sonnet-4-6}).
 * Requests use the Chat Completions API by default, or the Responses API for
 * gateways and models that only support that one.
 */
public class OpenAICompatibleProvider extends ChatModelAIProvider {

    private static final Logger LOGGER = Logger.getLogger(OpenAICompatibleProvider.class.getName());

    /**
     * The OpenAI API the gateway is called with.
     */
    public enum ApiType {
        CHAT_COMPLETIONS("Chat Completions API"),
        RESPONSES("Responses API");

        private final String displayName;

        ApiType(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }
    }

    private Secret apiKey;
    private ApiType apiType;

    @DataBoundConstructor
    public OpenAICompatibleProvider(String url, String model, Secret apiKey) {
        super(Util.fixEmptyAndTrim(url), Util.fixEmptyAndTrim(model));
        this.apiKey = apiKey;
    }

    public Secret getApiKey() {
        return apiKey;
    }

    @NonNull
    public ApiType getApiType() {
        return apiType != null ? apiType : ApiType.CHAT_COMPLETIONS;
    }

    @DataBoundSetter
    public void setApiType(@CheckForNull ApiType apiType) {
        this.apiType = apiType;
    }

    @Override
    protected ChatModel createChatModel(@CheckForNull Item item, @CheckForNull Authentication authentication,
                                        @CheckForNull Double temperature) {
        if (getApiType() == ApiType.RESPONSES) {
            return createResponsesChatModel(temperature);
        }
        var builder = OpenAiChatModel.builder()
                .httpClientBuilder(newLangChainHttpClientBuilder())
                .baseUrl(getUrl())
                .modelName(getModel())
                .responseFormat(ResponseFormat.JSON)
                .logRequests(LOGGER.isLoggable(Level.FINE))
                .logResponses(LOGGER.isLoggable(Level.FINE));
        String resolvedApiKey = Util.fixEmptyAndTrim(Secret.toString(apiKey));
        if (resolvedApiKey != null) {
            builder.apiKey(resolvedApiKey);
        }
        if (temperature != null) {
            builder.temperature(temperature);
        }
        return new ErrorMappingChatModel(builder.build());
    }

    /**
     * Creates a model that calls {@code <url>/responses}. {@code store} is disabled so the
     * provider does not keep the build logs sent for analysis.
     */
    private ChatModel createResponsesChatModel(@CheckForNull Double temperature) {
        var builder = OpenAiResponsesChatModel.builder()
                .httpClientBuilder(newLangChainHttpClientBuilder())
                // The Responses client appends "/responses" without normalizing slashes
                .baseUrl(StringUtils.removeEnd(getUrl(), "/"))
                .modelName(getModel())
                .responseFormat(ResponseFormat.JSON)
                .store(false)
                .logRequests(LOGGER.isLoggable(Level.FINE))
                .logResponses(LOGGER.isLoggable(Level.FINE));
        String resolvedApiKey = Util.fixEmptyAndTrim(Secret.toString(apiKey));
        if (resolvedApiKey != null) {
            builder.apiKey(resolvedApiKey);
        }
        if (temperature != null) {
            builder.temperature(temperature);
        }
        return new ErrorMappingChatModel(builder.build());
    }

    @Override
    protected String getNotFoundHint() {
        boolean responses = getApiType() == ApiType.RESPONSES;
        return "The request went to " + StringUtils.removeEnd(getUrl(), "/")
                + (responses ? "/responses" : "/chat/completions")
                + ". Many gateways need a URL that ends with a path such as /v1."
                + (responses ? "" : " If yours only supports the Responses API, change API Type.");
    }

    @Override
    public boolean isNotValid(@CheckForNull TaskListener listener) {
        if (listener != null) {
            if (Util.fixEmptyAndTrim(getUrl()) == null) {
                listener.getLogger().println("No URL configured for OpenAI Compatible.");
            } else if (Util.fixEmptyAndTrim(getModel()) == null) {
                listener.getLogger().println("No model configured for OpenAI Compatible.");
            }
        }
        return Util.fixEmptyAndTrim(getUrl()) == null
                || Util.fixEmptyAndTrim(getModel()) == null;
    }

    /**
     * Wraps a {@link ChatModel} to translate low-level HTTP failures — including
     * non-standard error responses returned by AI gateways and proxies — into
     * clear, actionable messages.
     */
    private static class ErrorMappingChatModel implements ChatModel {

        private final ChatModel delegate;

        ErrorMappingChatModel(ChatModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public ChatResponse chat(ChatRequest chatRequest) {
            try {
                return delegate.chat(chatRequest);
            } catch (AuthenticationException e) {
                // langchain4j maps HTTP 401/403 to AuthenticationException; the message
                // is the raw gateway response body, which is unhelpful on its own.
                throw new RuntimeException(buildAuthErrorMessage(e), e);
            } catch (HttpException e) {
                throw new RuntimeException(buildHttpErrorMessage(e), e);
            }
        }

        @Override
        public Set<Capability> supportedCapabilities() {
            return delegate.supportedCapabilities();
        }

        private static String buildAuthErrorMessage(AuthenticationException e) {
            String body = e.getMessage();
            int statusCode = findHttpStatusCode(e);
            String statusPart = statusCode > 0 ? " (HTTP " + statusCode + ")" : "";
            return "Authentication failed" + statusPart + ". "
                    + "Verify that the API key is correct and that the endpoint accepts Bearer token authentication."
                    + (StringUtils.isBlank(body) ? "" : " Gateway response: " + body);
        }

        private static String buildHttpErrorMessage(HttpException e) {
            String body = e.getMessage();
            return "Request to the AI endpoint failed with HTTP " + e.statusCode()
                    + (StringUtils.isBlank(body) ? "." : ": " + body);
        }

        private static int findHttpStatusCode(Throwable throwable) {
            Throwable current = throwable;
            while (current != null) {
                if (current instanceof HttpException httpException) {
                    return httpException.statusCode();
                }
                current = current.getCause();
            }
            return -1;
        }
    }

    @Extension
    @Symbol("openaiCompatible")
    public static class DescriptorImpl extends BaseProviderDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return "OpenAI Compatible";
        }

        @Override
        public String getDefaultModel() {
            return "";
        }

        @Override
        @POST
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        public FormValidation doCheckUrl(@QueryParameter String value) {
            if (value == null || value.isBlank()) {
                return FormValidation.error("URL is required.");
            }
            return super.doCheckUrl(value);
        }

        @POST
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        public FormValidation doCheckModel(@QueryParameter String value) {
            if (value == null || value.isBlank()) {
                return FormValidation.error("Model is required.");
            }
            return FormValidation.ok();
        }

        /**
         * Method to test the AI API configuration.
         * This is called when the "Test Configuration" button is clicked.
         */
        @POST
        public FormValidation doTestConfiguration(@AncestorInPath Item context,
                                                  @QueryParameter("apiKey") Secret apiKey,
                                                  @QueryParameter("url") String url,
                                                  @QueryParameter("model") String model,
                                                  @QueryParameter("apiType") String apiType) {
            OpenAICompatibleProvider provider = new OpenAICompatibleProvider(url, model, apiKey);
            provider.setApiType(parseApiType(apiType));
            return runConfigurationTest(context, provider);
        }

        /**
         * Returns the selectable API types for configuration.
         *
         * @return API type options
         */
        @POST
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        public ListBoxModel doFillApiTypeItems() {
            ListBoxModel items = new ListBoxModel();
            for (ApiType value : ApiType.values()) {
                items.add(value.getDisplayName(), value.name());
            }
            return items;
        }

        @CheckForNull
        private static ApiType parseApiType(@CheckForNull String apiType) {
            String trimmed = Util.fixEmptyAndTrim(apiType);
            if (trimmed == null) {
                return null;
            }
            try {
                return ApiType.valueOf(trimmed);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }
}
