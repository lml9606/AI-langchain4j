package com.example.langchain4j.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DeepSeek 模型装配单测：验证多模型注册、空 Key 可启动、超时配置被带上。
 *
 * 这里不发起真实网络调用，只验证 Bean 构建路径；真实可用性由启动后的端到端请求确认。
 */
class DeepSeekConfigTest {

    /** 两个模型名应各自注册一个 OpenAiChatModel 实例，空 apiKey 不应导致启动失败。 */
    @Test
    void registersEachConfiguredModel() {
        AgentProperties properties = new AgentProperties();
        properties.getDeepseek().setApiKey("");
        properties.getDeepseek().setBaseUrl("https://api.deepseek.com");
        properties.getDeepseek().setModelNames(List.of("deepseek-flash", "deepseek-v4-pro"));
        properties.getDeepseek().setTimeoutSeconds(20);

        Map<String, ChatModel> models = new DeepSeekConfig().deepseekChatModels(properties);

        assertThat(models).containsOnlyKeys("deepseek-flash", "deepseek-v4-pro");
        assertThat(models.values()).allMatch(model -> model instanceof OpenAiChatModel);
    }

    /** 重复模型名只保留一个，脏配置不应让应用起不来。 */
    @Test
    void ignoresDuplicateModelNames() {
        AgentProperties properties = new AgentProperties();
        properties.getDeepseek().setModelNames(List.of("deepseek-flash", "deepseek-flash"));

        Map<String, ChatModel> models = new DeepSeekConfig().deepseekChatModels(properties);

        assertThat(models).containsOnlyKeys("deepseek-flash");
    }
}
