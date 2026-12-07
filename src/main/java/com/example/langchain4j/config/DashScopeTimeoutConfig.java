package com.example.langchain4j.config;

import com.alibaba.dashscope.protocol.ConnectionConfigurations;
import com.alibaba.dashscope.utils.Constants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * DashScope SDK 连接超时配置。
 *
 * 背景：langchain4j 的 QwenChatModel builder 不暴露 timeout，但 DashScope SDK 提供了
 * 全局连接配置 {@link Constants#connectionConfigurations}，默认 readTimeout 是 300 秒。
 * 300 秒比本项目的整轮 deadline（240 秒）还长，意味着图超时后千问请求仍可能继续跑。
 *
 * 这里用 BeanFactoryPostProcessor 在单例 Bean 实例化之前写入超时，
 * 保证 Qwen 客户端创建时拿到的就是收紧后的值，而不是默认的 300 秒。
 *
 * 边界：这是 SDK 级全局配置，会同时影响 qwenChatModel 和 qwenEmbeddingModel；
 * 本项目 embedding 走 Ollama，不受影响。
 */
@Slf4j
@Component
public class DashScopeTimeoutConfig implements BeanFactoryPostProcessor, EnvironmentAware {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /**
     * 在 Bean 实例化之前设置连接超时。
     *
     * @param beanFactory 容器工厂；本类不读取 Bean，只做全局静态配置
     */
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory)
            throws BeansException {
        int connectSeconds = readInt("agent.qwen.connect-timeout-seconds", 10);
        int readSeconds = readInt("agent.qwen.timeout-seconds", 20);
        int writeSeconds = readInt("agent.qwen.write-timeout-seconds", 60);

        Constants.connectionConfigurations = ConnectionConfigurations.builder()
                .connectTimeout(Duration.ofSeconds(connectSeconds))
                .readTimeout(Duration.ofSeconds(readSeconds))
                .writeTimeout(Duration.ofSeconds(writeSeconds))
                .build();
        log.info("[llm] DashScope connection timeouts: connect={}s, read={}s, write={}s",
                connectSeconds, readSeconds, writeSeconds);
    }

    /** 读取正整数配置；缺失或非法值时使用默认值，避免启动失败。 */
    private int readInt(String key, int fallback) {
        Integer value = environment == null ? null : environment.getProperty(key, Integer.class);
        return value == null || value < 1 ? fallback : value;
    }
}
