package io.jenkins.plugins.explain_error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.explain_error.provider.AzureOpenAIProvider;
import io.jenkins.plugins.explain_error.provider.BaseAIProvider;
import io.jenkins.plugins.explain_error.provider.BedrockProvider;
import io.jenkins.plugins.explain_error.provider.CustomOktaAIProvider;
import io.jenkins.plugins.explain_error.provider.DeepSeekProvider;
import io.jenkins.plugins.explain_error.provider.MicrosoftFoundryProvider;
import io.jenkins.plugins.explain_error.provider.OllamaProvider;
import io.jenkins.plugins.explain_error.provider.OpenAICompatibleProvider;
import io.jenkins.plugins.explain_error.provider.QwenProvider;
import org.junit.jupiter.api.Test;

@WithJenkinsConfiguredWithCode
public class CasCTest {

    @Test
    @ConfiguredWithCode("casc_old.yaml")
    void loadOldConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();
        assertInstanceOf(OllamaProvider.class, provider);
        assertEquals("gemma3:1b", provider.getModel());
        assertEquals("http://localhost:11434", provider.getUrl());
    }

    @Test
    @ConfiguredWithCode("casc_new.yaml")
    void loadNewConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();
        assertInstanceOf(OllamaProvider.class, provider);
        assertEquals("gemma3:1b", provider.getModel());
        assertEquals("http://localhost:11434", provider.getUrl());
    }

    @Test
    @ConfiguredWithCode("casc_custom_okta.yaml")
    void loadCustomOktaProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(CustomOktaAIProvider.class, provider);
        CustomOktaAIProvider customOkta = (CustomOktaAIProvider) provider;
        assertEquals("https://chat-ai.example.com/openai/deployments/{model}/chat/completions", customOkta.getUrl());
        assertEquals("https://id.example.com/oauth2/default/v1/token", customOkta.getTokenUrl());
        assertEquals("gpt-5-nano", customOkta.getModel());
        assertEquals("test-client-id", customOkta.getClientId());
        assertEquals("test-client-secret", customOkta.getClientSecret().getPlainText());
        assertEquals("custom.scope", customOkta.getScope());
        assertEquals("api-key", customOkta.getAccessTokenHeader());
        assertNull(customOkta.getAccessTokenPrefix());
        assertEquals("2025-04-01-preview", customOkta.getApiVersion());
        assertEquals("test-app-key", customOkta.getAppKey().getPlainText());
        assertEquals("cec123", customOkta.getUserId());
        assertEquals(150, customOkta.getTimeoutSeconds());
    }

    @Test
    @ConfiguredWithCode("casc_azure_openai.yaml")
    void loadAzureOpenAiProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(AzureOpenAIProvider.class, provider);
        AzureOpenAIProvider azure = (AzureOpenAIProvider) provider;
        assertEquals("https://my-resource.openai.azure.com", azure.getEndpoint());
        assertEquals("gpt-4o-enterprise", azure.getDeployment());
        assertEquals("2025-01-01-preview", azure.getApiVersion());
        assertEquals("azure-openai-key", azure.getCredentialsId());
        assertEquals(AzureOpenAIProvider.ApiType.CHAT_COMPLETIONS, azure.getApiType());
        assertNull(azure.getReasoningEffort());
        assertNull(azure.getVerbosity());
    }

    @Test
    @ConfiguredWithCode("casc_azure_openai_managed_identity.yaml")
    void loadAzureOpenAiProviderConfigWithManagedIdentity(JenkinsConfiguredWithCodeRule jcwcRule) {
        AzureOpenAIProvider azure =
                assertInstanceOf(AzureOpenAIProvider.class, GlobalConfigurationImpl.get().getAiProvider());

        assertEquals("jenkins-identity", azure.getCredentialsId());
        assertFalse(azure.isNotValid(null));
    }

    @Test
    @ConfiguredWithCode("casc_bedrock.yaml")
    void loadBedrockProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(BedrockProvider.class, provider);
        BedrockProvider bedrock = (BedrockProvider) provider;
        assertEquals(
                "https://vpce-1234567890abcdef.bedrock-runtime.us-east-1.vpce.amazonaws.com",
                bedrock.getUrl());
        assertEquals("anthropic.claude-3-5-sonnet-20240620-v1:0", bedrock.getModel());
        assertEquals("us-east-1", bedrock.getRegion());
        assertEquals("arn:aws:iam::123456789012:role/JenkinsBedrockInvokeRole", bedrock.getRoleArn());
        assertNull(bedrock.getGuardrailIdentifier());
        assertNull(bedrock.getGuardrailVersion());
    }

    @Test
    @ConfiguredWithCode("casc_bedrock_guardrail.yaml")
    void loadBedrockProviderConfigWithGuardrail(JenkinsConfiguredWithCodeRule jcwcRule) {
        BedrockProvider bedrock =
                assertInstanceOf(BedrockProvider.class, GlobalConfigurationImpl.get().getAiProvider());

        assertEquals("arn:aws:bedrock:us-east-1:123456789012:guardrail/abc123", bedrock.getGuardrailIdentifier());
        assertEquals("1", bedrock.getGuardrailVersion());
        assertFalse(bedrock.isNotValid(null));
    }

    @Test
    @ConfiguredWithCode("casc_deepseek.yaml")
    void loadDeepSeekProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(DeepSeekProvider.class, provider);
        DeepSeekProvider deepSeek = (DeepSeekProvider) provider;
        assertEquals("https://api.deepseek.com", deepSeek.getUrl());
        assertEquals("deepseek-v4-flash", deepSeek.getModel());
        assertEquals("test-deepseek-key", deepSeek.getApiKey().getPlainText());
    }

    @Test
    @ConfiguredWithCode("casc_microsoft_foundry.yaml")
    void loadMicrosoftFoundryProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(MicrosoftFoundryProvider.class, provider);
        MicrosoftFoundryProvider foundry = (MicrosoftFoundryProvider) provider;
        assertEquals("https://my-resource.services.ai.azure.com/openai/v1", foundry.getUrl());
        assertEquals("gpt-4o-enterprise", foundry.getModel());
        assertEquals("test-foundry-key", foundry.getApiKey().getPlainText());
    }

    @Test
    @ConfiguredWithCode("casc_qwen.yaml")
    void loadQwenProviderConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        assertInstanceOf(QwenProvider.class, provider);
        QwenProvider qwen = (QwenProvider) provider;
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", qwen.getUrl());
        assertEquals("qwen-plus", qwen.getModel());
        assertEquals("test-qwen-key", qwen.getApiKey().getPlainText());
    }

    @Test
    @ConfiguredWithCode("casc_openai_compatible_responses.yaml")
    void loadOpenAiCompatibleResponsesApiConfig(JenkinsConfiguredWithCodeRule jcwcRule) {
        GlobalConfigurationImpl config = GlobalConfigurationImpl.get();
        BaseAIProvider provider = config.getAiProvider();

        OpenAICompatibleProvider gateway = assertInstanceOf(OpenAICompatibleProvider.class, provider);
        assertEquals("https://gateway.example.com/v1", gateway.getUrl());
        assertEquals("gpt-5.4", gateway.getModel());
        assertEquals("test-gateway-key", gateway.getApiKey().getPlainText());
        assertEquals(OpenAICompatibleProvider.ApiType.RESPONSES, gateway.getApiType());
    }
}
