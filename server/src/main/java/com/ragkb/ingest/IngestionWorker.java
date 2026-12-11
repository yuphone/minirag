package com.ragkb.ingest;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.ragkb.auth.AuditService;

/**
 * 入库 worker：把 pending 推进到 ready/failed。
 *
 * 单次处理顺序：抢占 -> 读文件 -> 切块 -> 批量嵌入（10/批，退避重试 2 次）-> 事务写块与状态。
 * 嵌入放在事务外：避免长事务占着连接，也避免失败时留下半篇块。
 */
@Component
public class IngestionWorker {

    private static final Logger log = LoggerFactory.getLogger(IngestionWorker.class);
    /** 单批条数：text-embedding-v4 实测上限 10。 */
    private static final int BATCH = 10;

    private final JdbcTemplate jdbc;
    private final StorageService storage;
    private final EmbeddingClient embedding;
    private final AuditService audit;
    private final TransactionTemplate tx;
    /** 定时开关：测试关闭，改用 processOne() 手动推进，避免 flaky。 */
    private final boolean scheduled;
    /** processing 超过该分钟数视为崩溃遗留，重置回 pending（重启恢复）。 */
    private final int staleMinutes;
    /** 单篇最多尝试次数；超过即 failed（死信），不再自动重试。 */
    private final int maxAttempts;

    public IngestionWorker(JdbcTemplate jdbc, StorageService storage, EmbeddingClient embedding,
                           AuditService audit, TransactionTemplate tx,
                           @Value("${ragkb.worker.scheduled:true}") boolean scheduled,
                           @Value("${ragkb.worker.stale-minutes:10}") int staleMinutes,
                           @Value("${ragkb.worker.max-attempts:3}") int maxAttempts) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.embedding = embedding;
        this.audit = audit;
        this.tx = tx;
        this.scheduled = scheduled;
        this.staleMinutes = staleMinutes;
        this.maxAttempts = maxAttempts;
    }

    /** 生产每 2 秒扫一次；测试通过 ragkb.worker.scheduled=false 关掉。 */
    @Scheduled(fixedDelayString = "${ragkb.worker.delay-ms:2000}")
    public void tick() {
        if (!scheduled) {
            return;
        }
        recoverStale();
        for (int i = 0; i < 5; i++) {          // 单次最多处理 5 篇，避免长时间占用线程
            if (!processOne()) {
                return;
            }
        }
    }

    /**
     * 崩溃恢复：把长时间停在 processing 的文档重置。
     *
     * - 未超尝试上限：回到 pending，等下一轮重试；
     * - 已超上限：置 failed（死信），不再自动重试，避免毒消息反复占用 worker。
     *
     * @return 被重置的文档数
     */
    public int recoverStale() {
        return jdbc.update("""
                UPDATE ragkb.doc
                   SET status = CASE WHEN attempts + 1 >= ? THEN 'failed' ELSE 'pending' END,
                       attempts = attempts + 1,
                       processing_started_at = NULL,
                       failed_reason = CASE WHEN attempts + 1 >= ? THEN 'stale processing, attempts exhausted' ELSE failed_reason END
                 WHERE status = 'processing'
                   AND (processing_started_at IS NULL OR processing_started_at < now() - make_interval(mins => ?))""",
                maxAttempts, maxAttempts, staleMinutes);
    }

    /**
     * 处理一篇 pending；没有待处理返回 false。
     *
     * 抢占用 UPDATE ... WHERE status='pending'，单实例足够；多实例需加 SKIP LOCKED。
     */
    public boolean processOne() {
        List<String> claimed = jdbc.queryForList("""
                UPDATE ragkb.doc SET status = 'processing', processing_started_at = now()
                WHERE doc_id = (SELECT doc_id FROM ragkb.doc WHERE status = 'pending'
                                ORDER BY created_at LIMIT 1)
                  AND status = 'pending'
                RETURNING doc_id""", String.class);
        if (claimed.isEmpty()) {
            return false;
        }
        String docId = claimed.get(0);
        try {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT storage_path, original_name FROM ragkb.doc WHERE doc_id = ?", docId);
            String text = storage.readText((String) row.get("storage_path"));
            List<String> chunks = Chunking.split(text);
            if (chunks.isEmpty()) {
                fail(docId, "内容为空或不可解析");
                return true;
            }
            List<float[]> vectors = embedAll(chunks);
            tx.executeWithoutResult(s -> {
                for (int i = 0; i < chunks.size(); i++) {
                    jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                            docId, i, chunks.get(i), literal(vectors.get(i)));
                }
                jdbc.update("UPDATE ragkb.doc SET status='ready', failed_reason=NULL WHERE doc_id=?", docId);
            });
            audit.append("system", "ingest", docId, "ok chunks=" + chunks.size());
        } catch (Exception e) {
            log.warn("ingest failed docId={}: {}", docId, e.getMessage());
            fail(docId, e.getMessage());
        }
        return true;
    }

    /** 批量嵌入：每批 10 条，失败退避重试 2 次（1s、2s）；任一批仍失败即抛错。 */
    private List<float[]> embedAll(List<String> chunks) throws EmbeddingClient.EmbeddingException {
        List<float[]> all = new java.util.ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i += BATCH) {
            List<String> part = chunks.subList(i, Math.min(chunks.size(), i + BATCH));
            EmbeddingClient.EmbeddingException last = null;
            for (int attempt = 0; attempt <= 2; attempt++) {
                try {
                    all.addAll(embedding.embed(part));
                    last = null;
                    break;
                } catch (EmbeddingClient.EmbeddingException e) {
                    last = e;
                    if (attempt < 2) {
                        try {
                            Thread.sleep(attempt == 0 ? 1000L : 2000L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
            if (last != null) {
                throw last;
            }
        }
        return all;
    }

    /**
     * 失败落库：先清块（避免半篇），再按尝试次数决定回到 pending 还是 failed。
     *
     * 这样"临时故障"不会一次就判死，"毒消息"也不会无限重试。
     */
    private void fail(String docId, String reason) {
        Integer attempts = jdbc.queryForObject("SELECT attempts FROM ragkb.doc WHERE doc_id=?", Integer.class, docId);
        int next = (attempts == null ? 0 : attempts) + 1;
        String status = next >= maxAttempts ? "failed" : "pending";
        String msg = reason == null ? "unknown" : reason.substring(0, Math.min(200, reason.length()));
        tx.executeWithoutResult(s -> {
            jdbc.update("DELETE FROM ragkb.chunks WHERE doc_id = ?", docId);
            jdbc.update("UPDATE ragkb.doc SET status=?, attempts=?, failed_reason=?, processing_started_at=NULL WHERE doc_id=?",
                    status, next, msg, docId);
        });
        audit.append("system", "ingest", docId, "failed attempts=" + next + " status=" + status);
    }

    /** pgvector 字面量："[0.1,0.2,...]"；保留 7 位小数足够。 */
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
}
