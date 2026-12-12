package com.ragkb.qa;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 百炼兼容接口的流式生成（qwen-plus）。
 *
 * 三条硬性参数写死在这里，避免调用方忘记：enable_thinking=false、max_tokens=1024、temperature=0.2。
 * 取消：每读到一段都检查 cancelled；SSE 断开时上层会置 true，这里立刻停止读取。
 */
@Service
public class DashScopeLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeLlmClient.class);

    private final String base;
    private final String key;
    private final String model;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper om = new ObjectMapper();
    /** 连接 2s；首字默认 8s（测试基准值）；生产由 ragkb.bailian.first-byte-timeout 默认 15s 覆盖。 */
    static final Duration FIRST_BYTE_TIMEOUT = Duration.ofSeconds(8);
    static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(60);
    /** 最多尝试两次（首次 + 一次重试）；已下发 token 后不再重试，避免重复文本。 */
    static final int MAX_ATTEMPTS = 2;
    /** 连续失败达到该次数后熔断。 */
    static final int BREAKER_THRESHOLD = 3;
    /** 熔断持续时长；期间快速失败，不排队。 */
    static final Duration BREAKER_OPEN = Duration.ofSeconds(30);
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long openUntil = 0;
    /** 实际生效的超时与熔断参数；生产走默认值，测试可注入短值。 */
    private final Duration firstByteTimeout;
    private final Duration totalTimeout;
    private final Duration breakerOpen;
    private final int breakerThreshold;

    @org.springframework.beans.factory.annotation.Autowired
    public DashScopeLlmClient(@Value("${ragkb.bailian.base:}") String base,
                              @Value("${ragkb.bailian.key:}") String key,
                              @Value("${ragkb.bailian.llm-model:qwen-plus}") String model,
                              @Value("${ragkb.bailian.first-byte-timeout:15s}") String firstByteTimeout) {
        this(base, key, model, parseDuration(firstByteTimeout, Duration.ofSeconds(15)),
                TOTAL_TIMEOUT, BREAKER_OPEN, BREAKER_THRESHOLD);
    }

    /** 把配置里的时长字符串（如 15s）解析为 Duration；非法值回退到默认值，避免启动失败。 */
    private static Duration parseDuration(String value, Duration fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Duration.parse(value.toUpperCase(java.util.Locale.ROOT).startsWith("PT")
                    ? value.toUpperCase(java.util.Locale.ROOT) : "PT" + value.toUpperCase(java.util.Locale.ROOT));
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 测试用构造：只缩短等待时间，语义与生产构造完全一致。 */
    DashScopeLlmClient(String base, String key, String model, Duration firstByteTimeout,
                       Duration totalTimeout, Duration breakerOpen, int breakerThreshold) {
        this.base = base;
        this.key = key;
        this.model = model;
        this.firstByteTimeout = firstByteTimeout;
        this.totalTimeout = totalTimeout;
        this.breakerOpen = breakerOpen;
        this.breakerThreshold = breakerThreshold;
    }

    @Override
    public String stream(List<Map<String, String>> messages, int maxTokens, AtomicBoolean cancelled,
                         Consumer<String> onToken) throws LlmException {
        return stream(messages, maxTokens, false, cancelled, token -> { }, onToken);
    }

    @Override
    public String stream(List<Map<String, String>> messages, int maxTokens, boolean thinking,
                         AtomicBoolean cancelled, Consumer<String> onThinking, Consumer<String> onToken)
            throws LlmException {
        if (base.isBlank() || key.isBlank()) {
            throw new LlmException("生成配置缺失", null);
        }
        if (System.currentTimeMillis() < openUntil) {
            throw new LlmException("生成服务熔断中", null);
        }
        // 熔断到期后的第一次调用是 half-open 试探：成功则恢复，失败立即重新 open
        boolean probing = openUntil > 0 && System.currentTimeMillis() >= openUntil;
        LlmException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            java.util.concurrent.atomic.AtomicInteger emitted = new java.util.concurrent.atomic.AtomicInteger();
            try {
                String used = doStream(messages, maxTokens, thinking, cancelled,
                        reasoning -> {
                            emitted.incrementAndGet();
                            onThinking.accept(reasoning);
                        },
                        token -> {
                            emitted.incrementAndGet();
                            onToken.accept(token);
                        });
                consecutiveFailures.set(0);
                // 试探成功：真正关闭熔断，后续失败重新从阈值累计
                openUntil = 0;
                return used;
            } catch (LlmException e) {
                last = e;
                // 已经下发过思考或 token 时重试会造成重复文本，直接失败
                if (emitted.get() > 0 || attempt == MAX_ATTEMPTS) {
                    break;
                }
                log.warn("llm attempt {} failed, retrying once: {}", attempt, e.getMessage());
            }
        }
        if (probing || consecutiveFailures.incrementAndGet() >= breakerThreshold) {
            openUntil = System.currentTimeMillis() + breakerOpen.toMillis();
            consecutiveFailures.set(0);
            log.warn("llm circuit opened for {}s", breakerOpen.toSeconds());
        }
        throw last == null ? new LlmException("生成失败", null) : last;
    }

    /** 单次请求：流式读取；thinking=true 时把 reasoning_content 与 content 分开回调。 */
    private String doStream(List<Map<String, String>> messages, int maxTokens, boolean thinking,
                            AtomicBoolean cancelled, Consumer<String> onThinking,
                            Consumer<String> onToken) throws LlmException {
        try {
            Map<String, Object> body = Map.of(
                    "model", model,
                    "messages", messages,
                    "enable_thinking", thinking,
                    "max_tokens", maxTokens,
                    "temperature", 0.2,
                    "stream", true);
            HttpRequest req = HttpRequest.newBuilder(URI.create(base.replaceAll("/$", "") + "/chat/completions"))
                    .timeout(totalTimeout)
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)))
                    .build();
            long deadline = System.currentTimeMillis() + totalTimeout.toMillis();
            HttpResponse<java.io.InputStream> res;
            try {
                // 只对"等响应头"施加首字超时，正文读取仍受总时长约束
                res = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                        .get(firstByteTimeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                throw new LlmException("首字超时: " + firstByteTimeout.toMillis() + "ms", te);
            }
            if (res.statusCode() != 200) {
                throw new LlmException("HTTP " + res.statusCode(), null);
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new LlmException("生成总时长超时: " + totalTimeout.toSeconds() + "s", null);
                    }
                    if (cancelled.get()) {
                        break;                                  // 客户端已断开：停止读取，释放连接
                    }
                    if (!line.startsWith("data: ")) {
                        continue;
                    }
                    String data = line.substring(6).trim();
                    if (data.equals("[DONE]")) {
                        break;
                    }
                    JsonNode node = om.readTree(data);
                    JsonNode delta = node.path("choices").path(0).path("delta");
                    JsonNode reasoning = delta.path("reasoning_content");
                    if (!reasoning.isMissingNode() && !reasoning.isNull() && !reasoning.asText().isEmpty()) {
                        onThinking.accept(reasoning.asText());
                    }
                    JsonNode content = delta.path("content");
                    if (!content.isMissingNode() && !content.isNull() && !content.asText().isEmpty()) {
                        onToken.accept(content.asText());
                    }
                }
            }
            return model;
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("生成失败: " + e.getMessage(), e);
        }
    }
}
