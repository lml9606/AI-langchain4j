package com.example.langchain4j.config;

import com.alibaba.dashscope.protocol.ConnectionConfigurations;
import com.alibaba.dashscope.utils.Constants;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DashScope 连接超时配置单测：验证配置值被写进 SDK 的全局连接配置。
 *
 * 这是千问侧唯一可用的超时入口：langchain4j builder 不暴露 timeout，
 * 只能通过 SDK 的 Constants.connectionConfigurations 统一设置。
 */
class DashScopeTimeoutConfigTest {

    /** 配置值应覆盖 SDK 默认的连接/读/写超时；用完后恢复原值，避免污染其他测试。 */
    @Test
    void appliesConnectionTimeoutsToSdk() {
        ConnectionConfigurations previous = Constants.connectionConfigurations;
        try {
            MockEnvironment environment = new MockEnvironment()
                    .withProperty("agent.qwen.timeout-seconds", "20")
                    .withProperty("agent.qwen.connect-timeout-seconds", "10")
                    .withProperty("agent.qwen.write-timeout-seconds", "60");
            DashScopeTimeoutConfig config = new DashScopeTimeoutConfig();
            config.setEnvironment(environment);

            config.postProcessBeanFactory(null);

            assertThat(Constants.connectionConfigurations.getReadTimeout())
                    .isEqualTo(Duration.ofSeconds(20));
            assertThat(Constants.connectionConfigurations.getConnectTimeout())
                    .isEqualTo(Duration.ofSeconds(10));
            assertThat(Constants.connectionConfigurations.getWriteTimeout())
                    .isEqualTo(Duration.ofSeconds(60));
        } finally {
            Constants.connectionConfigurations = previous;
        }
    }
}
