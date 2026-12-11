package com.ragkb.qa;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

/** 百炼重排（gte-rerank-v2）：失败由调用方降级，这里不吞异常。 */
@Service
public class DashScopeRerankClient implements RerankClient {

    private final String origin;
    private final String key;
    private final String model;
    private final RestTemplate http;
    private final ObjectMapper om = new ObjectMapper();

    public DashScopeRerankClient(@Value("${ragkb.bailian.base:}") String base,
                                 @Value("${ragkb.bailian.key:}") String key,
                                 @Value("${ragkb.bailian.rerank-model:gte-rerank-v2}") String model,
                                 RestTemplateBuilder builder) {
        this.origin = base.isBlank() ? "" : base.split("/")[0] + "//" + base.split("/")[2];
        this.key = key;
        this.model = model;
        this.http = builder.setConnectTimeout(Duration.ofSeconds(5)).setReadTimeout(Duration.ofSeconds(20)).build();
    }

    @Override
    public List<Scored> rerank(String question, List<Chunk> chunks, int topN) throws RerankException {
        if (origin.isBlank() || key.isBlank()) {
            throw new RerankException("重排配置缺失", null);
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("input", Map.of("query", question,
                    "documents", chunks.stream().map(Chunk::content).toList()));
            body.put("parameters", Map.of("return_documents", false, "top_n", topN));
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            h.setBearerAuth(key);
            ResponseEntity<String> res = http.postForEntity(
                    origin + "/api/v1/services/rerank/text-rerank/text-rerank",
                    new HttpEntity<>(om.writeValueAsString(body), h), String.class);
            if (!res.getStatusCode().is2xxSuccessful() || res.getBody() == null) {
                throw new RerankException("HTTP " + res.getStatusCode(), null);
            }
            JsonNode results = om.readTree(res.getBody()).path("output").path("results");
            List<Scored> scored = new ArrayList<>();
            for (JsonNode r : results) {
                // relevance_score 缺失时按 0 处理，宁可拒答也不假装相关
                scored.add(new Scored(r.path("index").asInt(), r.path("relevance_score").asDouble(0.0)));
            }
            if (scored.isEmpty()) {
                throw new RerankException("重排返回空", null);
            }
            return scored;
        } catch (RerankException e) {
            throw e;
        } catch (Exception e) {
            throw new RerankException("重排调用失败: " + e.getMessage(), e);
        }
    }
}
