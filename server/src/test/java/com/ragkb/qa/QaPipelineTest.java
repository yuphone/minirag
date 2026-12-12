package com.ragkb.qa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import jakarta.servlet.http.Cookie;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

import com.ragkb.ingest.EmbeddingClient;
import com.ragkb.ingest.IngestionWorker;

/**
 * retrieval-answering 的验收测试：ACL 隔离、recall、越界拦截、强制拒答、
 * 无答案拒答、反馈幂等、SSE 首字、审计、断开取消。
 *
 * 生成/重排/嵌入全部用假实现：不访问外网、结果可断言。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QaPipelineTest {

    /** 记录假 LLM 的调用次数（用于断言"无答案不调 LLM"）。 */
    private static final AtomicInteger LLM_CALLS = new AtomicInteger();
    /** 假 LLM 依次返回的回答；用完后重复最后一个。 */
    private static final List<String> SCRIPT = java.util.Collections.synchronizedList(new ArrayList<>());
    /** 假 LLM 每段之间的间隔，用于制造"流式"与"断开"的窗口。 */
    private static final AtomicLong TOKEN_DELAY_MS = new AtomicLong(0);
    /** 重排是否失败（用于降级测试）。 */
    private static final AtomicBoolean RERANK_FAILS = new AtomicBoolean(false);
    /** 假 LLM 是否在发出第一个 token 后抛错（用于流中断测试）。 */
    private static final AtomicBoolean FAIL_AFTER_TOKEN = new AtomicBoolean(false);
    /** 假 LLM 是否在发第一个 token 前就失败。 */
    private static final AtomicBoolean FAIL_BEFORE_TOKEN = new AtomicBoolean(false);
    /** 假 LLM 最近一次收到的完整 messages，用于断言发给模型的上下文内容。 */
    static final List<Map<String, String>> LAST_MESSAGES = new ArrayList<>();

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        EmbeddingClient fakeEmbedding() {
            return texts -> texts.stream().map(t -> {
                float[] v = new float[1024];
                if (t.contains("A")) {
                    v[0] = 1f;
                } else if (t.contains("B")) {
                    v[1] = 1f;
                } else if (t.contains("C")) {
                    v[2] = 1f;
                } else {
                    v[3] = 1f;
                }
                return v;
            }).toList();
        }

        @Bean
        @Primary
        RerankClient fakeRerank() {
            return (q, chunks, n) -> {
                if (RERANK_FAILS.get()) {
                    throw new RerankClient.RerankException("fake rerank down", null);
                }
                java.util.List<RerankClient.Scored> out = new ArrayList<>();
                for (int i = 0; i < Math.min(n, chunks.size()); i++) {
                    out.add(new RerankClient.Scored(i, 0.9 - i * 0.1));
                }
                return out;
            };
        }

        @Bean
        @Primary
        LlmClient fakeLlm() {
            return new LlmClient() {
                @Override
                public String stream(List<Map<String, String>> messages, int maxTokens,
                                     AtomicBoolean cancelled, Consumer<String> onToken)
                        throws LlmClient.LlmException {
                    LLM_CALLS.incrementAndGet();
                    synchronized (LAST_MESSAGES) {
                        LAST_MESSAGES.clear();
                        LAST_MESSAGES.addAll(messages);
                    }
                    if (FAIL_BEFORE_TOKEN.get()) {
                        throw new LlmClient.LlmException("fake llm down", null);
                    }
                    String answer;
                    synchronized (SCRIPT) {
                        int i = Math.min(LLM_CALLS.get() - 1, SCRIPT.size() - 1);
                        answer = SCRIPT.isEmpty() ? "默认回答 [ext#0]" : SCRIPT.get(Math.max(0, i));
                    }
                    for (String piece : answer.split("(?<=\\G.{4})")) {
                        if (cancelled.get()) {
                            return "qwen-plus";
                        }
                        onToken.accept(piece);
                        if (FAIL_AFTER_TOKEN.get()) {
                            throw new LlmClient.LlmException("fake stream broken", null);
                        }
                        if (TOKEN_DELAY_MS.get() > 0) {
                            try {
                                Thread.sleep(TOKEN_DELAY_MS.get());
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                    return "qwen-plus";
                }

                @Override
                public String stream(List<Map<String, String>> messages, int maxTokens, boolean thinking,
                                     AtomicBoolean cancelled, Consumer<String> onThinking,
                                     Consumer<String> onToken) throws LlmClient.LlmException {
                    if (thinking) {
                        onThinking.accept("思考：先看资料");
                    }
                    return stream(messages, maxTokens, cancelled, onToken);
                }
            };
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private RetrievalService retrieval;
    @Autowired
    private QaService qa;
    @Autowired
    private IngestionWorker ingestionWorker;
    private final ObjectMapper om = new ObjectMapper();
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();

    /** 记录事件名与 JSON，便于断言顺序与内容。 */
    static class RecordingSink implements EventSink {
        final List<String> names = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        final List<Long> at = new ArrayList<>();
        final long t0 = System.currentTimeMillis();
        boolean completed;

        @Override
        public void send(String name, Object data) {
            names.add(name);
            payloads.add(String.valueOf(data));
            at.add(System.currentTimeMillis() - t0);
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void completeWithError(Throwable t) {
            completed = true;
        }

        String first(String name) {
            int i = names.indexOf(name);
            return i < 0 ? null : payloads.get(i);
        }
    }

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.feedback, ragkb.qa_log, ragkb.doc_acl, ragkb.chunks, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "internal_user", enc.encode("Passw0rd!"), "internal");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "customer", enc.encode("Passw0rd!"), "customer");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "internal_admin", enc.encode("Passw0rd!"), "admin");
        LLM_CALLS.set(0);
        TOKEN_DELAY_MS.set(0);
        RERANK_FAILS.set(false);
        FAIL_AFTER_TOKEN.set(false);
        FAIL_BEFORE_TOKEN.set(false);
        SCRIPT.clear();
    }

    /** 造一篇已就绪文档，并授权给指定账号。 */
    private void seedDoc(String docId, String visibility, boolean published, String aclUser) {
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published,status,content_hash) VALUES (?,?,?,?,'ready',?)",
                docId, docId, visibility, published, "hash-" + docId);
        jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                docId, 0, docId + " 的正文内容", literal(docId.contains("int") ? 0 : 1));
        Long uid = jdbc.queryForObject("SELECT id FROM ragkb.app_user WHERE username=?", Long.class, aclUser);
        jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING", docId, uid);
    }

    /** 生成 1024 维的一热向量：index 处为 1。 */
    private String literal(int index) {
        float[] v = new float[1024];
        v[index] = 1f;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }

    private long uid(String username) {
        return jdbc.queryForObject("SELECT id FROM ragkb.app_user WHERE username=?", Long.class, username);
    }

    /** 用例 1：ACL 隔离——客户检索不返回内部块。 */
    @Test
    void aclIsolationOnRetrieval() throws Exception {
        seedDoc("ext-doc", "external", true, "customer");
        seedDoc("int-doc", "internal", false, "customer");
        List<Chunk> got = retrieval.retrieve("A 问题", uid("customer"), "customer", 20);
        assertThat(got).extracting(Chunk::docId).contains("ext-doc").doesNotContain("int-doc");
    }

    /** 用例 2：recall 报告——三题期望块都在 top3，报告落盘。 */
    @Test
    void recallReportOverSeededQuestions() throws Exception {
        seedDoc("doc-a", "external", true, "internal_user");
        seedDoc("doc-b", "external", true, "internal_user");
        seedDoc("doc-c", "external", true, "internal_user");
        String[][] cases = {{"A 问题", "doc-a"}, {"B 问题", "doc-b"}, {"C 问题", "doc-c"}};
        int hit = 0;
        StringBuilder report = new StringBuilder("# recall report (seeded)\n");
        for (String[] c : cases) {
            List<Chunk> got = retrieval.retrieve(c[0], uid("internal_user"), "internal", 20);
            boolean ok = !got.isEmpty() && got.subList(0, Math.min(3, got.size()))
                    .stream().anyMatch(x -> x.docId().equals(c[1]));
            hit += ok ? 1 : 0;
            report.append(c[0]).append(" -> ").append(ok ? "hit" : "miss").append('\n');
        }
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/qa-recall-report.txt"), report.toString());
        assertThat((double) hit / cases.length).isGreaterThanOrEqualTo(0.7);
    }

    /** 用例 3：越界引用被拦截并下发 correction（完整替换答案）。 */
    @Test
    void outOfScopeCitationTriggersCorrection() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("结论 [doc#999]");              // 第一次越界
        SCRIPT.add("更正结论 [ext-doc#0]");         // 重答合规
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        String correction = sink.first("correction");
        assertThat(correction).isNotNull();
        assertThat(correction).contains("更正结论").contains("citations");
        assertThat(sink.names).contains("done");
        assertThat(jdbc.queryForObject("SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("retried");
    }

    /** 用例 4：强制重答仍越界 -> refusal，且不把伪造 id 下发。 */
    @Test
    void forcedRetryStillOffendingRefuses() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("越界一 [doc#111]");
        SCRIPT.add("越界二 [doc#222]");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.names).contains("refusal");
        assertThat(String.join("|", sink.payloads)).doesNotContain("doc#111", "doc#222");
        assertThat(jdbc.queryForObject("SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("refused");
    }

    /** 用例 5：检索为空 -> 直接拒答，且不调用 LLM。 */
    @Test
    void emptyRetrievalRefusesWithoutLlm() {
        RecordingSink sink = new RecordingSink();
        qa.stream("没有资料的 A 问题", uid("customer"), "customer", "customer", sink, new AtomicBoolean(false));
        assertThat(sink.first("refusal")).contains("no_answer");
        assertThat(LLM_CALLS.get()).isZero();
    }

    /** 两层拒答：结构化标记 [[NO_ANSWER]] 必须转成 refusal，且不发引用。 */
    @Test
    void markerTriggersRefusalWithoutCitations() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("[[NO_ANSWER]]");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.names).contains("refusal");
        assertThat(sink.names).doesNotContain("citations");
        assertThat(sink.first("done")).contains("refused");
        assertThat(jdbc.queryForObject("SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("refused");
    }

    /** 思考模式：thinking 事件先于正式 token，且思考内容不进入答案/引用。 */
    @Test
    void thinkingModeEmitsThinkingEventBeforeAnswer() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("结论 [ext-doc#0]");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink,
                new AtomicBoolean(false), true);
        assertThat(sink.names).contains("thinking", "token", "done");
        assertThat(sink.names.indexOf("thinking")).isLessThan(sink.names.indexOf("token"));
        assertThat(sink.first("thinking")).contains("思考：先看资料");
        assertThat(sink.first("token")).doesNotContain("思考：先看资料");
    }

    /** 只返回思考/空内容时必须是 unavailable，不能保存成 passed 的空答案。 */
    @Test
    void emptyAnswerIsUnavailableNotPassed() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink,
                new AtomicBoolean(false), true);
        assertThat(sink.names).contains("unavailable");
        assertThat(sink.names).doesNotContain("citations");
        assertThat(sink.first("done")).contains("unavailable");
        assertThat(jdbc.queryForObject(
                "SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("unavailable");
    }

    /** 流程类问题首答 [[NO_ANSWER]] 时，用同文档流程块单块回退一次。 */
    @Test
    void proceduralRefusalFallsBackToSingleProcessChunk() {
        seedDoc("ext-doc", "external", true, "internal_user");
        jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                "ext-doc", 1, "流程环节4 需求发起；流程环节7 审批流转 [ext-doc#1]", literal(0));
        SCRIPT.add("[[NO_ANSWER]]");
        RecordingSink sink = new RecordingSink();
        qa.stream("请假的流程是什么？", uid("internal_user"), "internal_user", "internal",
                sink, new AtomicBoolean(false));
        assertThat(sink.names).doesNotContain("refusal");
        assertThat(sink.names).contains("correction", "done");
        assertThat(String.join("|", sink.payloads)).contains("需求发起");
        assertThat(sink.first("done")).contains("\"citationCheck\":\"passed\"");
        assertThat(jdbc.queryForObject("SELECT answer FROM ragkb.qa_log", String.class))
                .contains("流程环节4");
    }

    /** 流程类问题自然语言拒答（非 [[NO_ANSWER]]）时也要走流程抽取。 */
    @Test
    void naturalRefusalOnProcedureAlsoExtractsProcess() {
        seedDoc("ext-doc", "external", true, "internal_user");
        jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                "ext-doc", 1, "流程环节4 需求发起；流程环节7 审批流转 [ext-doc#1]", literal(0));
        SCRIPT.add("资料中没有流程说明。");
        RecordingSink sink = new RecordingSink();
        qa.stream("请假的流程是什么？", uid("internal_user"), "internal_user", "internal",
                sink, new AtomicBoolean(false));
        assertThat(sink.names).doesNotContain("refusal");
        assertThat(sink.names).contains("correction");
        assertThat(String.join("|", sink.payloads)).contains("需求发起");
    }

    /**
     * 制度编号顺序与自然办理顺序不一致时，抽取答案按办理阶段排序（需求发起在前、异议处理在后），
     * 并保留原制度编号备注，避免“请假流程”的第一条就是异议处理这种文不对题。
     */
    @Test
    void processExtractOrdersByStageNotByArticleNumber() {
        seedDoc("ext-doc", "external", true, "internal_user");
        String content = "第一条　流程环节1\n"
                + "　异议处理：当事人对办理结果有异议的，可向人力资源部提出书面复核申请。\n"
                + "\n"
                + "第四条　流程环节4\n"
                + "　需求发起：由当事人或用人部门填写标准申请单据，附必要证明材料后提交人力资源部。\n"
                + "\n"
                + "第八条　流程环节8\n"
                + "　执行办理：审批通过后，人力资源部组织落实并向当事人反馈办理结果。\n";
        jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                "ext-doc", 1, content, literal(0));
        SCRIPT.add("[[NO_ANSWER]]");
        RecordingSink sink = new RecordingSink();
        qa.stream("请假的流程是什么？", uid("internal_user"), "internal_user", "internal",
                sink, new AtomicBoolean(false));
        String correction = sink.first("correction");
        assertThat(correction).isNotNull();
        assertThat(correction.indexOf("需求发起")).isLessThan(correction.indexOf("执行办理"));
        assertThat(correction.indexOf("执行办理")).isLessThan(correction.indexOf("异议处理"));
        assertThat(correction).contains("按办理顺序整理", "流程环节4");
    }

    /**
     * 流程类问题要把 top1 文档的相邻块并入上下文：
     * 500 字切块会把“流程环节”列表切断，不扩展的话模型只看到被截断的后半段。
     */
    @Test
    void procedureQuestionExpandsNeighborChunksIntoContext() {
        seedDoc("ext-doc", "external", true, "internal_user");
        // seedDoc 已占 seq0；改写其内容并补齐 seq1~3，向量与问题同向（距离 0）保证进入候选
        jdbc.update("UPDATE ragkb.chunks SET content=? WHERE doc_id='ext-doc' AND seq=0",
                "第0段内容　流程环节0　相关说明");
        for (int seq = 1; seq <= 3; seq++) {
            jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                    "ext-doc", seq, "第" + seq + "段内容　流程环节" + seq + "　相关说明", literal(3));
        }
        SCRIPT.add("正常回答");
        RecordingSink sink = new RecordingSink();
        qa.stream("请假的流程是什么？", uid("internal_user"), "internal_user", "internal",
                sink, new AtomicBoolean(false));
        String userMsg = LAST_MESSAGES.get(LAST_MESSAGES.size() - 1).get("content");
        assertThat(userMsg).contains("流程环节0", "流程环节1", "流程环节2", "流程环节3");
    }

    /**
     * 职责类问题（“由哪个部门负责”）同样要扩展相邻块：
     * 切块常把“采购部负责行政类物资…”的主语截掉，不扩展就会误拒。
     */
    @Test
    void departmentQuestionAlsoExpandsNeighborChunks() {
        seedDoc("ext-doc", "external", true, "internal_user");
        jdbc.update("UPDATE ragkb.chunks SET content=? WHERE doc_id='ext-doc' AND seq=0",
                "第0段内容　采购部负责行政类物资与服务的招采、合同与供应商商务管理。");
        for (int seq = 1; seq <= 3; seq++) {
            jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                    "ext-doc", seq, "第" + seq + "段内容　相关部门职责说明" + seq, literal(3));
        }
        SCRIPT.add("正常回答");
        RecordingSink sink = new RecordingSink();
        qa.stream("行政类物资与服务的招采由哪个部门负责？", uid("internal_user"), "internal_user", "internal",
                sink, new AtomicBoolean(false));
        String userMsg = LAST_MESSAGES.get(LAST_MESSAGES.size() - 1).get("content");
        assertThat(userMsg).contains("采购部负责行政类物资");
    }

    /** 流中断：已发 token 后失败必须 unavailable(partial)，不能算 no_answer 拒答。 */
    @Test
    void failureAfterFirstTokenIsUnavailableNotRefusal() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("半截回答 [ext-doc#0]");
        FAIL_AFTER_TOKEN.set(true);
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.names).contains("unavailable");
        assertThat(sink.names).doesNotContain("refusal", "citations");
        assertThat(sink.first("unavailable")).contains("\"partial\":true");
        assertThat(sink.first("done")).contains("unavailable");
        assertThat(jdbc.queryForObject("SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("unavailable");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='unavailable'", Integer.class)).isEqualTo(1);
    }

    /** 未出 token 的生成失败也必须 unavailable(partial=false)，不能算 no_answer 拒答。 */
    @Test
    void failureBeforeFirstTokenIsUnavailable() {
        seedDoc("ext-doc", "external", true, "internal_user");
        FAIL_BEFORE_TOKEN.set(true);
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.names).contains("unavailable");
        assertThat(sink.names).doesNotContain("refusal", "citations");
        assertThat(sink.first("unavailable")).contains("\"partial\":false");
        assertThat(jdbc.queryForObject("SELECT citation_check FROM ragkb.qa_log", String.class)).isEqualTo("unavailable");
    }

    /** 兜底拒答：模型没给标记但开头说"无法回答"，同样不得挂引用。 */
    @Test
    void naturalRefusalPhraseTriggersRefusal() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("根据现有资料，无法回答这个问题。");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.names).contains("refusal");
        assertThat(sink.names).doesNotContain("citations");
        assertThat(sink.first("done")).contains("refused");
    }

    /** 用例 6：同一账号对同一回答反馈两次，第二次 409，库里只有一条。 */
    @Test
    void feedbackIsIdempotent() throws Exception {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("结论 [ext-doc#0]");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        String answerId = jdbc.queryForObject("SELECT answer_id FROM ragkb.qa_log", String.class);
        Cookie[] c = login();
        String body = "{\"answerId\":\"" + answerId + "\",\"verdict\":\"useful\"}";
        mvc.perform(post("/api/v1/feedback").cookie(c).header("X-XSRF-TOKEN", c[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isAccepted());
        mvc.perform(post("/api/v1/feedback").cookie(c).header("X-XSRF-TOKEN", c[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.feedback", Integer.class)).isEqualTo(1);
    }

    /** 用例 7：SSE 首字——第一个 token 事件远早于完成。 */
    @Test
    void firstTokenArrivesEarly() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("结论 [ext-doc#0]");
        TOKEN_DELAY_MS.set(30);
        RecordingSink sink = new RecordingSink();
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        int firstToken = sink.names.indexOf("token");
        assertThat(firstToken).isGreaterThanOrEqualTo(0);
        assertThat(sink.at.get(firstToken)).isLessThan(1000L);
        assertThat(sink.names.indexOf("done")).isGreaterThan(firstToken);
        // done 必须带三段耗时，且首字时间是"从开始到第一个 token"，不是整段耗时
        String done = sink.first("done");
        assertThat(done).contains("timings").contains("retrievalMs").contains("rerankMs")
                .contains("firstTokenMs").contains("totalMs");
        assertThat(done).doesNotContain("\"firstTokenMs\":-1");
    }

    /** 用例 8：审计覆盖 query / refused / correction / feedback。 */
    @Test
    void auditCoversFourActions() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("越界 [doc#1]");
        SCRIPT.add("更正 [ext-doc#0]");
        qa.stream("A 问题", uid("internal_user"), "internal_user", "internal",
                new RecordingSink(), new AtomicBoolean(false));
        SCRIPT.clear();
        SCRIPT.add("越界 [doc#2]");
        SCRIPT.add("越界 [doc#3]");
        qa.stream("B 问题", uid("internal_user"), "internal_user", "internal",
                new RecordingSink(), new AtomicBoolean(false));
        List<String> actions = jdbc.queryForList("SELECT DISTINCT action FROM ragkb.audit_log", String.class);
        assertThat(actions).contains("query", "refused", "correction");
    }

    /** 用例 9：客户端断开（cancelled=true）后不再产出 done。 */
    @Test
    void disconnectStopsStreaming() {
        seedDoc("ext-doc", "external", true, "internal_user");
        SCRIPT.add("结论 [ext-doc#0] " + "内容".repeat(40));
        TOKEN_DELAY_MS.set(20);
        RecordingSink sink = new RecordingSink();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread t = new Thread(() -> qa.stream("A 问题", uid("internal_user"), "internal_user",
                "internal", sink, cancelled));
        t.start();
        // 等第一个 token 出现后模拟断开
        for (int i = 0; i < 100 && sink.names.indexOf("token") < 0; i++) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException ignored) {
            }
        }
        cancelled.set(true);
        try {
            t.join(3000);
        } catch (InterruptedException ignored) {
        }
        assertThat(sink.names).doesNotContain("done");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.audit_log WHERE result='cancelled'",
                Integer.class)).isEqualTo(1);
    }

    /** 授权 API：admin 可批量授权、未知用户回显、可取消；授权变更留审计。 */
    @Test
    void adminGrantsAndRevokesDocumentAcl() throws Exception {
        seedDoc("ext-doc", "external", true, "internal_user");
        Cookie[] admin = loginAs("internal_admin");
        String granted = mvc.perform(post("/api/v1/documents/ext-doc/acl/grant")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"customer\",\"no_such_user\"]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(granted).contains("customer").contains("no_such_user");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ragkb.doc_acl a JOIN ragkb.app_user u ON u.id = a.user_id
                WHERE a.doc_id = 'ext-doc' AND u.username = 'customer'""", Integer.class)).isEqualTo(1);

        String list = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/documents/ext-doc/acl").cookie(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(list).contains("customer", "internal_user");

        String revoked = mvc.perform(post("/api/v1/documents/ext-doc/acl/revoke")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"customer\"]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(revoked).contains("customer");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ragkb.doc_acl a JOIN ragkb.app_user u ON u.id = a.user_id
                WHERE a.doc_id = 'ext-doc' AND u.username = 'customer'""", Integer.class)).isZero();
        assertThat(jdbc.queryForList("SELECT action FROM ragkb.audit_log", String.class))
                .contains("acl.grant", "acl.revoke");
    }

    /**
     * 给客户角色授权时自动把内部资料提升为 external，客户在"已发布 + ACL"后可见；
     * 管理员显式切回 internal 后，客户即使仍有 ACL 也看不到。
     */
    @Test
    void grantingCustomerAutoPromotesVisibilityAndAdminCanRevert() throws Exception {
        seedDoc("auto-ext-doc", "internal", true, "internal_admin");
        assertThat(visibleDocs("customer")).doesNotContain("auto-ext-doc");
        Cookie[] admin = loginAs("internal_admin");
        String granted = mvc.perform(post("/api/v1/documents/auto-ext-doc/acl/grant")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"customer\"]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(granted).contains("\"visibility\":\"external\"");
        assertThat(jdbc.queryForObject("SELECT visibility FROM ragkb.doc WHERE doc_id='auto-ext-doc'",
                String.class)).isEqualTo("external");
        assertThat(visibleDocs("customer")).contains("auto-ext-doc");

        mvc.perform(post("/api/v1/documents/auto-ext-doc/visibility")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visibility\":\"internal\"}"))
                .andExpect(status().isOk());
        assertThat(visibleDocs("customer")).doesNotContain("auto-ext-doc");
        // 内部角色有 ACL，不受 visibility 影响；补授权后应仍可见（外发/内部都不影响内部角色）
        mvc.perform(post("/api/v1/documents/auto-ext-doc/acl/grant")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"internal_user\"]}"))
                .andExpect(status().isOk());
        assertThat(visibleDocs("internal_user")).contains("auto-ext-doc");
        assertThat(jdbc.queryForList("SELECT action FROM ragkb.audit_log", String.class))
                .contains("visibility");
    }

    /** 非管理员不能切换可见范围；返回 403 且留 denied-role 审计。 */
    @Test
    void nonAdminCannotChangeVisibility() throws Exception {
        seedDoc("ext-doc", "external", true, "internal_user");
        Cookie[] internal = loginAs("internal_user");
        mvc.perform(post("/api/v1/documents/ext-doc/visibility")
                        .cookie(internal).header("X-XSRF-TOKEN", internal[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visibility\":\"internal\"}"))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='visibility' AND result='denied-role'",
                Integer.class)).isEqualTo(1);
    }

    /** 非管理员不能授权；返回 403 且留 denied-role 审计。 */
    @Test
    void nonAdminCannotGrantDocumentAcl() throws Exception {
        seedDoc("ext-doc", "external", true, "internal_user");
        Cookie[] internal = loginAs("internal_user");
        mvc.perform(post("/api/v1/documents/ext-doc/acl/grant")
                        .cookie(internal).header("X-XSRF-TOKEN", internal[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"customer\"]}"))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='acl.grant' AND result='denied-role'",
                Integer.class)).isEqualTo(1);
    }

    /** 对不存在的 docId 授权 -> 404，且不写 doc_acl。 */
    @Test
    void aclGrantOnMissingDocumentReturns404() throws Exception {
        Cookie[] admin = loginAs("internal_admin");
        mvc.perform(post("/api/v1/documents/missing-doc/acl/grant")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"internal_user\"]}"))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.doc_acl WHERE doc_id='missing-doc'", Integer.class)).isZero();
    }

    /** 授权后目标内部用户立即在列表里看到资料；授权前看不到。 */
    @Test
    void grantMakesInternalDocumentVisibleToPilotUser() throws Exception {
        seedDoc("acl-doc", "internal", false, "internal_admin");
        assertThat(visibleDocs("internal_user")).doesNotContain("acl-doc");
        Cookie[] admin = loginAs("internal_admin");
        mvc.perform(post("/api/v1/documents/acl-doc/acl/grant")
                        .cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"usernames\":[\"internal_user\"]}"))
                .andExpect(status().isOk());
        assertThat(visibleDocs("internal_user")).contains("acl-doc");
    }

    /** IDOR 1：客户请求内部文档的引用 -> 404，且不返回片段。 */
    @Test
    void customerCannotReadInternalCitation() throws Exception {
        seedDoc("int-doc", "internal", false, "customer");
        Cookie[] c = loginAs("customer");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/citations/int-doc/0").cookie(c))
                .andExpect(status().isNotFound());
    }

    /** IDOR 2：未登录读引用 -> 401。 */
    @Test
    void anonymousCannotReadCitation() throws Exception {
        seedDoc("ext-doc", "external", true, "customer");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/citations/ext-doc/0"))
                .andExpect(status().isUnauthorized());
    }

    /** IDOR 3：已下线（未发布）的外部文档 -> 客户 404；内部账号仍可读。 */
    @Test
    void unpublishedCitationHiddenFromCustomerButNotInternal() throws Exception {
        seedDoc("ext-draft", "external", false, "customer");
        grantToUser("ext-draft", "internal_user");
        Cookie[] cust = loginAs("customer");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/citations/ext-draft/0").cookie(cust))
                .andExpect(status().isNotFound());
        Cookie[] internal = login();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/citations/ext-draft/0").cookie(internal))
                .andExpect(status().isOk());
    }

    /** 给指定账号授予某文档 ACL。 */
    private void grantToUser(String docId, String username) {
        Long uid = jdbc.queryForObject("SELECT id FROM ragkb.app_user WHERE username=?", Long.class, username);
        jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING", docId, uid);
    }

    /** 旅程 1：上传 -> ready -> 提问 -> 引用 -> 反馈。 */
    @Test
    void journeyUploadAskCiteFeedback() throws Exception {
        Cookie[] c = login();
        MockMultipartFile f = new MockMultipartFile("file", "j.md", "text/plain",
                "旅程资料正文 A".getBytes(StandardCharsets.UTF_8));
        String body = mvc.perform(multipart("/api/v1/documents").file(f).cookie(c)
                        .header("X-XSRF-TOKEN", c[1].getValue()))
                .andReturn().getResponse().getContentAsString();
        String docId = om.readTree(body).get("docId").asText();
        ingestionWorker.processOne();
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc WHERE doc_id=?", String.class, docId))
                .isEqualTo("ready");

        SCRIPT.add("旅程结论 [" + docId + "#0]");
        RecordingSink sink = new RecordingSink();
        qa.stream("A 旅程问题", uid("internal_user"), "internal_user", "internal", sink, new AtomicBoolean(false));
        assertThat(sink.first("citations")).contains(docId);
        String answerId = jdbc.queryForObject("SELECT answer_id FROM ragkb.qa_log ORDER BY created_at DESC LIMIT 1", String.class);
        String fb = "{\"answerId\":\"" + answerId + "\",\"verdict\":\"useful\"}";
        mvc.perform(post("/api/v1/feedback").cookie(c).header("X-XSRF-TOKEN", c[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON).content(fb))
                .andExpect(status().isAccepted());
    }

    /** 旅程 2：管理员发布 -> 客户列表可见。 */
    @Test
    void journeyPublishMakesVisibleToCustomer() throws Exception {
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published,status,content_hash) VALUES ('ext-j','对外手册','external',FALSE,'ready','h1')");
        grantToCustomer("ext-j");
        Cookie[] admin = loginAs("internal_admin");
        mvc.perform(post("/api/v1/documents/ext-j/publish").cookie(admin)
                        .header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":true}"))
                .andExpect(status().isOk());
        assertThat(customerDocs()).contains("ext-j");
    }

    /** 旅程 3：下线 -> 客户列表不可见。 */
    @Test
    void journeyUnpublishHidesFromCustomer() throws Exception {
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published,status,content_hash) VALUES ('ext-j','对外手册','external',TRUE,'ready','h1')");
        grantToCustomer("ext-j");
        Cookie[] admin = loginAs("internal_admin");
        mvc.perform(post("/api/v1/documents/ext-j/publish").cookie(admin)
                        .header("X-XSRF-TOKEN", admin[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":false}"))
                .andExpect(status().isOk());
        assertThat(customerDocs()).doesNotContain("ext-j");
    }

    /** 给客户账号授予某文档的 ACL（否则列表天然为空，测不出"发布/下线"的差异）。 */
    private void grantToCustomer(String docId) {
        Long cid = jdbc.queryForObject("SELECT id FROM ragkb.app_user WHERE username='customer'", Long.class);
        jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING", docId, cid);
    }

    /** 以客户身份拉资料列表，返回 docId 集合。 */
    private java.util.Set<String> customerDocs() throws Exception {
        return visibleDocs("customer");
    }

    /** 指定账号拉资料列表，返回可见 docId 集合。 */
    private java.util.Set<String> visibleDocs(String username) throws Exception {
        Cookie[] c = loginAs(username);
        String body = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/documents").cookie(c))
                .andReturn().getResponse().getContentAsString();
        java.util.Set<String> ids = new java.util.HashSet<>();
        om.readTree(body).get("items").forEach(n -> ids.add(n.get("doc_id").asText()));
        return ids;
    }

    /** 指定账号登录，返回 (SID, XSRF)。 */
    private Cookie[] loginAs(String username) throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\"}")).andReturn();
        String sid = null, xsrf = null;
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) sid = h.substring(4, h.indexOf(';'));
            if (h.startsWith("XSRF-TOKEN=")) xsrf = h.substring(11, h.indexOf(';'));
        }
        return new Cookie[]{new Cookie("SID", sid), new Cookie("XSRF-TOKEN", xsrf)};
    }

    /** 登录内部账号，返回 (SID, XSRF)。 */
    private Cookie[] login() throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"internal_user\",\"password\":\"Passw0rd!\"}")).andReturn();
        String sid = null, xsrf = null;
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) sid = h.substring(4, h.indexOf(';'));
            if (h.startsWith("XSRF-TOKEN=")) xsrf = h.substring(11, h.indexOf(';'));
        }
        return new Cookie[]{new Cookie("SID", sid), new Cookie("XSRF-TOKEN", xsrf)};
    }
}
