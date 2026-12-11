package com.ragkb.qa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * FakeChatModel 驱动的上游形态与熔断测试：正常 / 慢 / 失败，以及
 * open → 试探（半开）→ 恢复 / 再次 open。
 *
 * 生产等待时间（首字 8s、熔断 30s）不缩短无法测试；这里用同一构造注入短值，
 * 默认值由 {@link #defaultWindowsStayFrozen()} 断言，避免测试改变线上口径。
 */
class ChatModelBreakerTest {

    private FakeChatModel fake;

    @BeforeEach
    void setUp() {
        fake = new FakeChatModel();
    }

    @AfterEach
    void tearDown() {
        fake.close();
    }

    /** 客户端：首字 300ms、总时长 3s、熔断窗口 200ms，阈值由用例决定。 */
    private DashScopeLlmClient client(int breakerThreshold) {
        return new DashScopeLlmClient(fake.url(), "test-key", "fake-chat",
                Duration.ofMillis(300), Duration.ofSeconds(3), Duration.ofMillis(200), breakerThreshold);
    }

    /** 调一次生成，返回收到的 tokens。 */
    private List<String> call(DashScopeLlmClient client) throws LlmClient.LlmException {
        List<String> tokens = new ArrayList<>();
        client.stream(List.of(Map.of("role", "user", "content", "测试")), 64,
                new AtomicBoolean(false), tokens::add);
        return tokens;
    }

    @Test
    void normalModeStreamsTokens() throws Exception {
        List<String> tokens = call(client(3));
        assertThat(String.join("", tokens)).isEqualTo("正常回答");
        assertThat(fake.hits()).isEqualTo(1);
    }

    @Test
    void slowFirstByteTimesOutAfterOneRetry() {
        fake.mode(FakeChatModel.Mode.SLOW_HEADERS);
        long started = System.currentTimeMillis();
        assertThatThrownBy(() -> call(client(3)))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("首字超时");
        long elapsed = System.currentTimeMillis() - started;
        // 两次尝试各等 300ms；不等到 1500ms 的完整响应
        assertThat(elapsed).isBetween(500L, 1400L);
        assertThat(fake.hits()).isEqualTo(2);
    }

    @Test
    void failuresOpenBreakerAndFastFail() throws Exception {
        fake.mode(FakeChatModel.Mode.FAIL_HTTP);
        DashScopeLlmClient client = client(3);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");
        }
        int hitsAfterOpen = fake.hits();
        long started = System.currentTimeMillis();
        assertThatThrownBy(() -> call(client)).hasMessageContaining("熔断中");
        assertThat(System.currentTimeMillis() - started).isLessThan(100L);
        assertThat(fake.hits()).isEqualTo(hitsAfterOpen);
    }

    @Test
    void halfOpenProbeRecoversThenCountsFromZero() throws Exception {
        fake.mode(FakeChatModel.Mode.FAIL_HTTP);
        DashScopeLlmClient client = client(3);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");
        }
        assertThatThrownBy(() -> call(client)).hasMessageContaining("熔断中");

        Thread.sleep(250);                       // 让熔断窗口到期，下一次是半开试探
        fake.mode(FakeChatModel.Mode.NORMAL);
        assertThat(String.join("", call(client))).isEqualTo("正常回答");

        // 恢复后失败要重新累计：单次失败不应立刻再次熔断
        fake.mode(FakeChatModel.Mode.FAIL_HTTP);
        assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");
        assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");

        // 第三次失败重新 open，之后快速失败
        assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");
        int hitsAfterReopen = fake.hits();
        assertThatThrownBy(() -> call(client)).hasMessageContaining("熔断中");
        assertThat(fake.hits()).isEqualTo(hitsAfterReopen);
    }

    @Test
    void halfOpenProbeFailureReopensImmediately() throws Exception {
        fake.mode(FakeChatModel.Mode.FAIL_HTTP);
        DashScopeLlmClient client = client(5);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");
        }
        assertThatThrownBy(() -> call(client)).hasMessageContaining("熔断中");

        Thread.sleep(250);
        assertThatThrownBy(() -> call(client)).hasMessageContaining("HTTP 503");  // 试探失败
        int hitsAfterProbe = fake.hits();
        assertThatThrownBy(() -> call(client)).hasMessageContaining("熔断中");
        assertThat(fake.hits()).isEqualTo(hitsAfterProbe);
    }

    @Test
    void defaultWindowsStayFrozen() {
        assertThat(DashScopeLlmClient.FIRST_BYTE_TIMEOUT).isEqualTo(Duration.ofSeconds(8));
        assertThat(DashScopeLlmClient.TOTAL_TIMEOUT).isEqualTo(Duration.ofSeconds(60));
        assertThat(DashScopeLlmClient.BREAKER_THRESHOLD).isEqualTo(3);
        assertThat(DashScopeLlmClient.BREAKER_OPEN).isEqualTo(Duration.ofSeconds(30));
    }
}
