package com.zhku.knowledge.web.streaming;

import com.zhku.knowledge.web.ZhkuLocalPreviewConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** SSE 必须是本机预览的显式可选能力，不能因普通应用启用而悄悄创建后台工作线程。 */
class ZhkuLocalPreviewStreamingConfigurationTest {

    @Test
    void shouldNotRegisterStreamerWhenStreamingSwitchIsOff() {
        new ApplicationContextRunner()
                .withInitializer(context -> TestPropertyValues.of(
                        "ZHKU_DB_PASSWORD=test-password"
                ).applyTo(context.getEnvironment()))
                .withPropertyValues(
                        "spring.profiles.active=zhku-local-preview",
                        "zhku.local-preview.enabled=true", "server.address=127.0.0.1",
                        "zhku.streaming.enabled=false"
                )
                .withUserConfiguration(
                        ZhkuLocalPreviewConfiguration.class,
                        ZhkuLocalPreviewStreamingConfiguration.class
                )
                .run(context -> assertThat(context)
                        .doesNotHaveBean(SseConversationStreamer.class));
    }

    @Test
    void shouldRegisterBoundedStreamerOnlyWhenAllPreviewSwitchesAreEnabled() {
        new ApplicationContextRunner()
                .withInitializer(context -> TestPropertyValues.of(
                        "ZHKU_DB_PASSWORD=test-password"
                ).applyTo(context.getEnvironment()))
                .withPropertyValues(
                        "spring.profiles.active=zhku-local-preview",
                        "zhku.local-preview.enabled=true", "server.address=127.0.0.1",
                        "zhku.streaming.enabled=true",
                        "zhku.streaming.timeout-millis=30000",
                        "zhku.streaming.worker-threads=2",
                        "zhku.streaming.queue-capacity=16"
                )
                .withUserConfiguration(
                        ZhkuLocalPreviewConfiguration.class,
                        ZhkuLocalPreviewStreamingConfiguration.class
                )
                .run(context -> assertThat(context)
                        .hasSingleBean(SseConversationStreamer.class));
    }

    @Test
    void shouldBindHeartbeatAndSendTimeoutProperties() {
        new ApplicationContextRunner()
                .withInitializer(context -> TestPropertyValues.of(
                        "ZHKU_DB_PASSWORD=test-password"
                ).applyTo(context.getEnvironment()))
                .withPropertyValues(
                        "spring.profiles.active=zhku-local-preview",
                        "zhku.local-preview.enabled=true", "server.address=127.0.0.1",
                        "zhku.streaming.enabled=true",
                        "zhku.streaming.heartbeat-interval-millis=80",
                        "zhku.streaming.send-timeout-millis=150"
                )
                .withUserConfiguration(
                        ZhkuLocalPreviewConfiguration.class,
                        ZhkuLocalPreviewStreamingConfiguration.class
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(SseConversationStreamer.class);
                    var streamer = context.getBean(SseConversationStreamer.class);
                    // 没有这两个可调参数，慢消费者与心跳验收只能等 10s/5s 默认值，无法做低成本回归。
                    assertThat(ReflectionTestUtils.getField(streamer, "heartbeatIntervalMillis")).isEqualTo(80L);
                    assertThat(ReflectionTestUtils.getField(streamer, "sendTimeoutMillis")).isEqualTo(150L);
                });

        new ApplicationContextRunner()
                .withInitializer(context -> TestPropertyValues.of(
                        "ZHKU_DB_PASSWORD=test-password"
                ).applyTo(context.getEnvironment()))
                .withPropertyValues(
                        "spring.profiles.active=zhku-local-preview",
                        "zhku.local-preview.enabled=true", "server.address=127.0.0.1",
                        "zhku.streaming.enabled=true"
                )
                .withUserConfiguration(
                        ZhkuLocalPreviewConfiguration.class,
                        ZhkuLocalPreviewStreamingConfiguration.class
                )
                .run(context -> {
                    var streamer = context.getBean(SseConversationStreamer.class);
                    // 保持既有默认值，避免未显式配置的入口被新参数悄悄改写。
                    assertThat(ReflectionTestUtils.getField(streamer, "heartbeatIntervalMillis"))
                            .isEqualTo(SseConversationStreamer.DEFAULT_HEARTBEAT_INTERVAL_MILLIS);
                    assertThat(ReflectionTestUtils.getField(streamer, "sendTimeoutMillis"))
                            .isEqualTo(SseConversationStreamer.DEFAULT_SEND_TIMEOUT_MILLIS);
                });
    }
}
