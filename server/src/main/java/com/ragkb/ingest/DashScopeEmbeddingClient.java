package com.ragkb.ingest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

/**
 * 百炼兼容接口的嵌入实现（text-embedding-v4，1024 维）。
 *
 * 只做"一次批量调用"，不在这里重试：重试策略属于入库流程，放在 IngestionWorker 里，
 * 便于把"重试了几次"写进审计与测试断言。
 */
@Service
public class DashScopeEmbeddingClient implements EmbeddingClient {

    /** 兼容接口基址（含 /v1），来自环境变量。 */
    private final String base;
    /** API Key；只在内存，不打印。 */
    private final String key;
    /** 模型 ID，默认 text-embedding-v4。 */
    private final String model;
    /** 复用连接池的 HTTP 客户端。 */
    private final RestTemplate http;
    /** 解析响应。 */
    private final ObjectMapper om = new ObjectMapper();

    public DashScopeEmbeddingClient(@Value("${ragkb.bailian.base:}") String base,
                                    @Value("${ragkb.bailian.key:}") String key,
                                    @Value("${ragkb.bailian.embedding-model:text-embedding-v4}") String model,
                                    RestTemplateBuilder builder) {
        this.base = base;
        this.key = key;
        this.model = model;
        this.http = builder.setConnectTimeout(Duration.ofSeconds(5))
                .setReadTimeout(Duration.ofSeconds(30)).build();
    }

    @Override
    public List<float[]> embed(List<String> texts) throws EmbeddingException {
        if (base.isBlank() || key.isBlank()) {
            throw new EmbeddingException("百炼配置缺失（base/key）", null);
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(key);
            String body = om.writeValueAsString(Map.of("model", model, "input", texts, "dimensions", 1024));
            ResponseEntity<String> res = http.postForEntity(base.replaceAll("/$", "") + "/embeddings",
                    new HttpEntity<>(body, headers), String.class);
            if (!res.getStatusCode().is2xxSuccessful() || res.getBody() == null) {
                throw new EmbeddingException("HTTP " + res.getStatusCode(), null);
            }
            JsonNode data = om.readTree(res.getBody()).get("data");
            List<float[]> out = new ArrayList<>(texts.size());
            for (JsonNode item : data) {
                JsonNode emb = item.get("embedding");
                float[] v = new float[emb.size()];
                for (int i = 0; i < emb.size(); i++) {
                    v[i] = (float) emb.get(i).asDouble();
                }
                out.add(v);
            }
            if (out.size() != texts.size()) {
                throw new EmbeddingException("返回向量数与输入不一致", null);
            }
            return out;
        } catch (EmbeddingException e) {
            throw e;
        } catch (Exception e) {
            throw new EmbeddingException("调用失败: " + e.getMessage(), e);
        }
    }
}
