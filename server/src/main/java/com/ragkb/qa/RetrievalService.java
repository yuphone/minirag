package com.ragkb.qa;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.ragkb.ingest.EmbeddingClient;

/**
 * 检索：ACL 前置过滤 + 向量排序。
 *
 * 关键约束：权限写在 SQL 里（JOIN doc_acl + 可见性），**不做"取回后过滤"**；
 * 返回空列表时上层直接拒答，不调 LLM。
 */
@Service
public class RetrievalService {

    /** 只读查询句柄。 */
    private final JdbcTemplate jdbc;
    /** 查询向量由百炼嵌入提供；测试注入假实现。 */
    private final EmbeddingClient embedding;

    public RetrievalService(JdbcTemplate jdbc, EmbeddingClient embedding) {
        this.jdbc = jdbc;
        this.embedding = embedding;
    }

    /**
     * 取 top-k 候选。
     *
     * @param question 用户问题
     * @param userId   当前账号
     * @param role     admin / internal / customer
     * @param k        取多少条（默认 20）
     * @return 按距离升序的块；无权限或库空时为空列表
     */
    public List<Chunk> retrieve(String question, long userId, String role, int k) throws EmbeddingClient.EmbeddingException {
        List<float[]> vec = embedding.embed(List.of(question));
        String lit = literal(vec.get(0));
        String sql = """
                SELECT c.doc_id, c.seq, c.content, c.embedding <=> CAST(? AS vector) AS distance
                FROM ragkb.chunks c
                JOIN ragkb.doc d ON d.doc_id = c.doc_id
                JOIN ragkb.doc_acl a ON a.doc_id = c.doc_id AND a.user_id = ?
                WHERE d.status = 'ready'
                  AND ( (? IN ('admin','internal')) OR (d.visibility = 'external' AND d.published = TRUE) )
                ORDER BY distance
                LIMIT ?
                """;
        return jdbc.query(sql, (rs, i) -> new Chunk(rs.getString("doc_id"), rs.getInt("seq"),
                rs.getString("content"), rs.getDouble("distance")), lit, userId, role, k);
    }

    /** pgvector 字面量。 */
    private String literal(float[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(java.util.Locale.ROOT, "%.7f", v[i]));
        }
        return sb.append(']').toString();
    }

    /**
     * 取同一文档的相邻块，用于流程类问题的“单块回退”。
     *
     * 调用方已经通过 ACL 检索拿到该文档，故这里不再重复鉴权；只按 docId/seq 取邻近块。
     *
     * @param docId  文档 id
     * @param seq    当前块序号
     * @param radius 前后各取多少块
     * @return 按 seq 升序的邻近块（含当前块）
     */
    public List<Chunk> neighbors(String docId, int seq, int radius) {
        return jdbc.query("""
                SELECT doc_id, seq, content, 0 AS distance
                FROM ragkb.chunks
                WHERE doc_id = ? AND seq BETWEEN ? AND ?
                ORDER BY seq
                """, (rs, i) -> new Chunk(rs.getString("doc_id"), rs.getInt("seq"),
                rs.getString("content"), 0.0), docId, Math.max(0, seq - radius), seq + radius);
    }
}
