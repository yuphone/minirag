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
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper om = new ObjectMapper();
    /** 单次生成请求超时；60s 会把首字延迟拖到不可用，这里收紧到 10s。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    /** 最多尝试两次（首次 + 一次重试）；已下发 token 后不再重试，避免重复文本。 */
    private static final int MAX_ATTEMPTS = 2;
    /** 连续失败达到该次数后熔断。 */
    private static final int BREAKER_THRESHOLD = 3;
    /** 熔断持续时长；期间快速失败，不排队。 */
    private static final Duration BREAKER_OPEN = Duration.ofSeconds(30);
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long openUntil = 0;

    public DashScopeLlmClient(@Value("${ragkb.bailian.base:}") String base,
                              @Value("${ragkb.bailian.key:}") String key,
                              @Value("${ragkb.bailian.llm-model:qwen-plus}") String model) {
        this.base = base;
        this.key = key;
        this.model = model;
    }

    @Override
    public String stream(List<Map<String, String>> messages, int maxTokens, AtomicBoolean cancelled,
                         Consumer<String> onToken) throws LlmException {
        if (base.isBlank() || key.isBlank()) {
            throw new LlmException("生成配置缺失", null);
        }
        if (System.currentTimeMillis() < openUntil) {
            throw new LlmException("生成服务熔断中", null);
        }
        LlmException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            java.util.concurrent.atomic.AtomicInteger emitted = new java.util.concurrent.atomic.AtomicInteger();
            try {
                String used = doStream(messages, maxTokens, cancelled, token -> {
                    emitted.incrementAndGet();
                    onToken.accept(token);
                });
                consecutiveFailures.set(0);
                return used;
            } catch (LlmException e) {
                last = e;
                // 已经下发过 token 时重试会造成重复文本，直接失败
                if (emitted.get() > 0 || attempt == MAX_ATTEMPTS) {
                    break;
                }
                log.warn("llm attempt {} failed, retrying once: {}", attempt, e.getMessage());
            }
        }
        if (consecutiveFailures.incrementAndGet() >= BREAKER_THRESHOLD) {
            openUntil = System.currentTimeMillis() + BREAKER_OPEN.toMillis();
            consecutiveFailures.set(0);
            log.warn("llm circuit opened for {}s", BREAKER_OPEN.toSeconds());
        }
        throw last == null ? new LlmException("生成失败", null) : last;
    }

    /** 单次请求：10s 超时，流式读取。 */
    private String doStream(List<Map<String, String>> messages, int maxTokens, AtomicBoolean cancelled,
                            Consumer<String> onToken) throws LlmException {
        try {
            Map<String, Object> body = Map.of(
                    "model", model,
                    "messages", messages,
                    "enable_thinking", false,
                    "max_tokens", maxTokens,
                    "temperature", 0.2,
                    "stream", true);
            HttpRequest req = HttpRequest.newBuilder(URI.create(base.replaceAll("/$", "") + "/chat/completions"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)))
                    .build();
            HttpResponse<java.io.InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() != 200) {
                throw new LlmException("HTTP " + res.statusCode(), null);
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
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
                    JsonNode delta = node.path("choices").path(0).path("delta").path("content");
                    if (!delta.isMissingNode() && !delta.isNull() && !delta.asText().isEmpty()) {
                        onToken.accept(delta.asText());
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
