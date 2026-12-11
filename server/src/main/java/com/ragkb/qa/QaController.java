package com.ragkb.qa;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.ragkb.auth.AuditService;

/**
 * 问答入口：SSE 流式 + 反馈。
 *
 * SSE 用独立线程执行（生成是阻塞的），连接断开时把 cancelled 置 true，
 * 生成端每读一段都会检查，从而停止读取上游并释放连接。
 */
@RestController
@RequestMapping("/api/v1")
public class QaController {

    /** 单线程足够：单机演示；生产按并发调大，且需要与百炼限流对齐。 */
    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    private final QaService qa;
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    public QaController(QaService qa, JdbcTemplate jdbc, AuditService audit) {
        this.qa = qa;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /** 请求体：问题与可选的思考模式。 */
    public record AskRequest(String question, Boolean thinking) {}

    /**
     * 流式问答。返回 SseEmitter，事件类型见 api/openapi.yaml。
     *
     * @param body 必须含 question
     * @param req  拦截器已放入 uid/username/role
     */
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@RequestBody AskRequest body, HttpServletRequest req) {
        long uid = (Long) req.getAttribute("uid");
        String username = (String) req.getAttribute("username");
        String role = (String) req.getAttribute("role");
        String question = body == null || body.question() == null ? "" : body.question().trim();
        boolean thinking = body != null && Boolean.TRUE.equals(body.thinking());
        SseEmitter emitter = new SseEmitter(60_000L);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        // 连接结束（正常/超时/异常）都视为取消：生成端据此停止读上游
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        emitter.onError(e -> cancelled.set(true));
        pool.submit(() -> {
            try {
                qa.stream(question, uid, username, role, new SseEventSink(emitter), cancelled, thinking);
            } catch (Exception e) {
                try {
                    emitter.completeWithError(e);
                } catch (Exception ignored) {
                }
            }
        });
        return emitter;
    }

    /** 反馈请求体；verdict 限定三种。 */
    public record FeedbackRequest(String answerId, String verdict, String note) {}

    /**
     * 反馈：同一账号对同一回答只记一次（数据库唯一约束兜底）。
     *
     * @return 202 已记录；409 已反馈过；404 回答不存在
     */
    @PostMapping("/feedback")
    public ResponseEntity<Object> feedback(@RequestBody FeedbackRequest body, HttpServletRequest req) {
        long uid = (Long) req.getAttribute("uid");
        String username = (String) req.getAttribute("username");
        if (body == null || body.answerId() == null || body.verdict() == null
                || !List.of("useful", "not_useful", "wrong_citation").contains(body.verdict())) {
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request"));
        }
        Integer exists = jdbc.queryForObject("SELECT count(*) FROM ragkb.qa_log WHERE answer_id=?",
                Integer.class, body.answerId());
        if (exists == null || exists == 0) {
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        int n = jdbc.update("""
                INSERT INTO ragkb.feedback(answer_id,user_id,verdict,note) VALUES (?,?,?,?)
                ON CONFLICT (user_id, answer_id) DO NOTHING""",
                body.answerId(), uid, body.verdict(), body.note());
        if (n == 0) {
            audit.append(username, "feedback", body.answerId(), "duplicate");
            return ResponseEntity.status(409).body(Map.of("code", "duplicate"));
        }
        audit.append(username, "feedback", body.answerId(), "ok " + body.verdict());
        return ResponseEntity.accepted().build();
    }
}
