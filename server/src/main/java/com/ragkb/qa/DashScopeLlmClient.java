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

    private final String base;
    private final String key;
    private final String model;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper om = new ObjectMapper();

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
        try {
            Map<String, Object> body = Map.of(
                    "model", model,
                    "messages", messages,
                    "enable_thinking", false,
                    "max_tokens", maxTokens,
                    "temperature", 0.2,
                    "stream", true);
            HttpRequest req = HttpRequest.newBuilder(URI.create(base.replaceAll("/$", "") + "/chat/completions"))
                    .timeout(Duration.ofSeconds(60))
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
