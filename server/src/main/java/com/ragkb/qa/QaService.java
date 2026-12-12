package com.ragkb.qa;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.ragkb.auth.AuditService;
import com.ragkb.ingest.EmbeddingClient;

/**
 * 问答编排（先发后校）。
 *
 * 顺序：检索(ACL 前置) -> 空则拒答(不调 LLM) -> 重排(失败降级) -> 流式 token
 *       -> 全文校验 -> 通过/更正/拒答 -> qa_log + 审计。
 *
 * 四条护栏：
 * 1) done 之前前端显示"引用校验中"，禁用复制/反馈/导出（契约层约束）；
 * 2) correction 携带完整替换答案 + 新 citations，不是增量；
 * 3) 记录 correction 率（qa_log.citation_check=retried 可统计）；
 * 4) B9 开放前再决定是否改为"校验后发"。
 */
@Service
public class QaService {

    private static final Logger log = LoggerFactory.getLogger(QaService.class);
    /** 检索取多少条候选。 */
    private static final int TOP_K = 20;
    /** 送进生成的块数。 */
    private static final int CONTEXT_N = 3;
    /** 生成上限，与契约一致。 */
    private static final int MAX_TOKENS = 1024;
    /** 思考模式的输出预算：推理也占 max_tokens，1024 会被思考吃光导致没有正式回答。 */
    private static final int MAX_TOKENS_THINKING = 3072;
    private static final String SYSTEM = "你只依据给定资料回答；每个结论后用资料块方括号内的真实片段 id（形如 [真实docId#序号]）标注来源，"
            + "禁止照抄示例中的 doc 字样或自造 id；不要编造。"
            + "用纯文本回答：不要使用 Markdown 语法（**、#、- 列表符等），因为工作台只按纯文本展示。"
            + "回答分两种情况："
            + "（1）资料中有部分相关信息（例如制度的目标、归口部门、职责分工、办理原则），但没有用户要的具体数值或细则时，"
            + "只输出资料原文能确认的信息并逐条标注来源，再说明用户问的具体细则资料中未提供；"
            + "严禁自行举例、推断或编造任何数字、比例、金额、档位、条件（如折扣幅度、台数门槛、奖励金额），"
            + "哪怕这些数字看起来像行业常识也不能写；"
            + "不要因为缺细则就把已知信息全部丢掉；"
            + "（2）资料与问题完全无关、找不到任何可引用的内容时，只输出 [[NO_ANSWER]]，不要输出任何其他内容。";
    /** 结构化拒答标记；服务端检测到即按拒答处理。 */
    private static final String NO_ANSWER_MARKER = "[[NO_ANSWER]]";
    /** 兜底拒答措辞（模型未按约定输出标记时）。 */
    private static final List<String> REFUSAL_HINTS = List.of(
            "无法回答", "无法确定", "无法提供", "没有依据", "资料中没有", "未提及", "缺少相关信息");
    /**
     * 触发相邻块扩展与流程抽取回退的问题特征词。
     * “哪个部门/由谁”这类职责问法也要扩展：切块常把“采购部负责…”的主语截掉，
     * 只看碎片会误拒；扩展相邻块后完整句子就在上下文里。
     */
    private static final List<String> PROCEDURE_HINTS = List.of(
            "流程", "步骤", "怎么", "如何", "办理", "审批",
            "哪个部门", "由谁", "谁来");
    /** 流程块特征：用单块回退时优先选含这些词的块。 */
    private static final List<String> PROCESS_MARKERS = List.of(
            "流程环节", "需求发起", "材料审核", "审批流转", "执行办理", "记录归档");
    /** 从“第X条 流程环节N”里取环节号。 */
    private static final java.util.regex.Pattern FLOW_NUMBER =
            java.util.regex.Pattern.compile("流程环节\\s*(\\d+)");

    /**
     * 常见办理阶段到自然顺序的映射（数组下标即顺序）。
     *
     * 合成制度里“流程环节N”的编号顺序不是自然办理顺序（例如 T07 环节1 是异议处理、
     * 环节4 才是需求发起），按编号输出会显得文不对题。抽取后按这里定义的
     * 办理顺序重新排列：发起 -> 审核 -> 核定 -> 审批 -> 执行 -> 归档 ->
     * 抽查/反馈 -> 统计 -> 异议 -> 宣贯/收尾。
     */
    private static final List<String> STAGE_ORDER = List.of(
            "需求发起", "申请提交", "需求提报",
            "材料审核",
            "标准核定",
            "审批流转",
            "执行办理", "过程跟踪", "资源调配", "订单跟踪",
            "记录归档", "费用登记",
            "复核抽查", "回访评价", "投诉处理",
            "统计分析", "月度复盘", "过程复盘", "计划汇总",
            "异议处理",
            "宣贯更新", "年度预算", "闭环销项");

    private final RetrievalService retrieval;
    private final RerankClient rerank;
    private final LlmClient llm;
    private final CitationGuard guard;
    private final JdbcTemplate jdbc;
    private final AuditService audit;
    /** 是否在 done 中回传候选与重排文档 id；仅评测环境开启，默认关闭。 */
    private final boolean exposeCandidates;
    /** 检索门阈值：top1 重排分数低于该值直接拒答；0 表示关闭。 */
    private final double minRerankScore;
    private final ObjectMapper om = new ObjectMapper();

    public QaService(RetrievalService retrieval, RerankClient rerank, LlmClient llm,
                     CitationGuard guard, JdbcTemplate jdbc, AuditService audit,
                     @Value("${ragkb.eval.expose-candidates:false}") boolean exposeCandidates,
                     @Value("${ragkb.qa.min-rerank-score:0.0}") double minRerankScore) {
        this.retrieval = retrieval;
        this.rerank = rerank;
        this.llm = llm;
        this.guard = guard;
        this.jdbc = jdbc;
        this.audit = audit;
        this.exposeCandidates = exposeCandidates;
        this.minRerankScore = minRerankScore;
    }

    /**
     * 执行一次问答并把 SSE 事件写给前端。
     *
     * @param question 问题
     * @param userId   账号 id
     * @param username 账号名（审计用）
     * @param role     角色（决定可见范围）
     * @param sink   事件出口；客户端断开时由控制器把 cancelled 置 true（见 controller）
     */
    public void stream(String question, long userId, String username, String role, EventSink sink,
                       AtomicBoolean cancelled) {
        stream(question, userId, username, role, sink, cancelled, false);
    }

    /**
     * 执行一次问答并把 SSE 事件写给前端。
     *
     * @param question 问题
     * @param userId   账号 id
     * @param username 账号名（审计用）
     * @param role     角色（决定可见范围）
     * @param sink   事件出口；客户端断开时由控制器把 cancelled 置 true（见 controller）
     * @param thinking 是否开启模型思考；思考内容作为独立 thinking 事件下发，不计入答案与 TTFT
     */
    public void stream(String question, long userId, String username, String role, EventSink sink,
                       AtomicBoolean cancelled, boolean thinking) {
        long t0 = System.currentTimeMillis();
        long retrievalMs = 0;
        long rerankMs = 0;
        // 首个 token 的时间戳必须由回调写入；此前只声明未赋值，导致 TTFT 实际等于整段生成耗时
        java.util.concurrent.atomic.AtomicLong firstTokenAt = new java.util.concurrent.atomic.AtomicLong(-1);
        String answerId = UUID.randomUUID().toString();
        List<Chunk> candidates;
        try {
            candidates = retrieval.retrieve(question, userId, role, TOP_K);
            retrievalMs = System.currentTimeMillis() - t0;
        } catch (EmbeddingClient.EmbeddingException e) {
            // 检索/嵌入是基础设施失败，统一走 unavailable(partial=false)，不能算 no_answer 拒答
            unavailable(sink, answerId, userId, username, question, "", t0,
                    System.currentTimeMillis() - t0, 0, false, -1, "embedding_unavailable");
            return;
        }
        if (candidates.isEmpty()) {
            // 空结果直接拒答，不调用 LLM（省成本，也避免模型拿空上下文编造）
            refuse(sink, answerId, userId, username, question, "no_answer", t0, "refused",
                    retrievalMs, 0, false, -1);
            return;
        }
        boolean degraded = false;
        double topScore = -1;
        List<Chunk> context = candidates.subList(0, Math.min(CONTEXT_N, candidates.size()));
        long rerankStart = System.currentTimeMillis();
        try {
            List<RerankClient.Scored> scored = rerank.rerank(question, candidates, CONTEXT_N);
            List<Chunk> reranked = new ArrayList<>();
            for (RerankClient.Scored s : scored) {
                int i = s.index();
                if (i >= 0 && i < candidates.size()) {
                    reranked.add(candidates.get(i));
                }
            }
            if (!scored.isEmpty()) {
                // 百炼按相关性降序返回；取第一条作为 top1 分数
                topScore = scored.get(0).score();
            }
            if (!reranked.isEmpty()) {
                context = reranked.subList(0, Math.min(CONTEXT_N, reranked.size()));
            }
        } catch (RerankClient.RerankException e) {
            degraded = true;                       // 降级为"已过滤的向量序"，绝不无过滤
            log.warn("rerank degraded: {}", e.getMessage());
        } finally {
            rerankMs = System.currentTimeMillis() - rerankStart;
        }

        // 第一层：检索门。重排可用且 top1 分数低于阈值时直接拒答，不调用 LLM。
        // 重排降级时没有可信分数，跳过该门（宁可尝试回答，也不凭缺失分数误拒）。
        if (!degraded && minRerankScore > 0 && topScore < minRerankScore) {
            refuse(sink, answerId, userId, username, question, "no_answer", t0, "refused",
                    retrievalMs, rerankMs, false, topScore);
            return;
        }

        // 流程类问题：把 top1 所在文档的相邻块并入上下文（±3）。
        // 500 字切块常把“流程环节”列表切断，模型只看到后半段就会答非所问或整体拒答；
        // 扩展后即使仍拒答，也有确定性流程抽取兜底。失败不影响主流程。
        if (PROCEDURE_HINTS.stream().anyMatch(question::contains) && !context.isEmpty()) {
            try {
                Chunk top = context.get(0);
                java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                for (Chunk c : context) {
                    seen.add(c.id());
                }
                List<Chunk> expanded = new ArrayList<>(context);
                for (Chunk n : retrieval.neighbors(top.docId(), top.seq(), 3)) {
                    if (seen.add(n.id())) {
                        expanded.add(n);
                    }
                }
                context = expanded;
            } catch (Exception e) {
                log.warn("neighbor expansion failed: {}", e.getMessage());
            }
        }

        String blocks = context.stream()
                .map(c -> "[" + c.id() + "] " + c.content())
                .reduce((a, b) -> a + "\n\n" + b).orElse("");
        List<Map<String, String>> messages = List.of(
                Map.of("role", "system", "content", SYSTEM),
                Map.of("role", "user", "content", "资料：\n" + blocks + "\n\n问题：" + question));

        StringBuilder full = new StringBuilder();
        long generationStart = System.currentTimeMillis();
        try {
            int maxTokens = thinking ? MAX_TOKENS_THINKING : MAX_TOKENS;
            String model = llm.stream(messages, maxTokens, thinking, cancelled,
                    reasoning -> send(sink, "thinking", Map.of("text", reasoning)),
                    token -> {
                        firstTokenAt.compareAndSet(-1, System.currentTimeMillis());
                        full.append(token);
                        send(sink, "token", Map.of("text", token));
                    });
            // LLM 首字只算生成段，不含检索与重排；整段耗时另由 totalMs 表达
            long firstMs = firstTokenAt.get() < 0 ? -1 : firstTokenAt.get() - generationStart;
            if (cancelled.get()) {
                audit.append(username, "query", question, "cancelled");
                sink.complete();
                return;
            }
            // 只有思考、没有正式回答时不能当 passed：空答案会挂反馈，但用户什么也没看到
            if (full.length() == 0) {
                log.warn("llm returned empty content (thinking={})", thinking);
                unavailable(sink, answerId, userId, username, question, "", t0,
                        retrievalMs, rerankMs, degraded, topScore, "模型未返回回答内容");
                return;
            }
            // 多块上下文有时会让模型整体拒答；流程类问题直接从同文档流程块抽取答案，避免误判为没有
            String generated = full.toString();
            if (generated.contains(NO_ANSWER_MARKER)
                    || looksLikeRefusal(generated, guard.extract(generated))) {
                ProcessExtract extract = extractProcess(question, context);
                if (extract != null) {
                    log.info("process extract fallback: {} chunks", extract.chunks().size());
                    full.setLength(0);
                    full.append(extract.answer());
                    context = extract.chunks();
                    // 抽取答案没有经过 token 流，用 correction 整段替换已下发的 [[NO_ANSWER]]
                    send(sink, "correction", Map.of("reason", "process_extract",
                            "answer", extract.answer(), "citations", List.of()));
                }
            }
            finish(sink, answerId, userId, username, question, full.toString(), candidates, context, model,
                    t0, degraded, "passed", retrievalMs, rerankMs, firstMs, topScore);
        } catch (LlmClient.LlmException e) {
            log.warn("llm failed: {}", e.getMessage());
            // 生成失败一律 unavailable；是否已有半截答案由 partial 表达，绝不混入 no_answer
            unavailable(sink, answerId, userId, username, question, full.toString(), t0,
                    retrievalMs, rerankMs, degraded, topScore, e.getMessage());
        }
    }

    /**
     * 从同文档的流程块里抽取“流程环节”条目，生成可引用的确定性答案。
     *
     * 多块上下文下模型偶尔整体拒答；对流程类问题直接把文档里的流程条目抽出来，
     * 比再次依赖模型更稳，也不会跨文档编造。
     *
     * 输出顺序按 STAGE_ORDER 的办理阶段排序（需求发起在前、异议处理在后），
     * 制度编号只作括号备注；未识别的阶段名保持原编号顺序排在已识别条目之后。
     *
     * @param question 用户问题
     * @param context  当前上下文（首块是重排第一名）
     * @return 抽取结果；没有流程块返回 null
     */
    private ProcessExtract extractProcess(String question, List<Chunk> context) {
        List<Chunk> chunks = processChunks(question, context);
        if (chunks.isEmpty()) {
            return null;
        }
        // 同一环节号在相邻块里可能重复出现（切块边界），按编号去重保序
        Map<Integer, ProcessEntry> byNumber = new java.util.TreeMap<>();
        for (Chunk chunk : chunks) {
            String[] lines = chunk.content().split("\\R");
            for (int i = 0; i < lines.length; i++) {
                // 语料里部分标题带 Markdown 前缀（如 "### 第八条"），展示前剥掉
                String heading = lines[i].trim().replaceAll("^#+\\s*", "");
                java.util.regex.Matcher matcher = FLOW_NUMBER.matcher(heading);
                if (!matcher.find()) {
                    continue;
                }
                int number;
                try {
                    number = Integer.parseInt(matcher.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }
                String description = "";
                for (int j = i + 1; j < lines.length; j++) {
                    String next = lines[j].trim();
                    if (!next.isEmpty()) {
                        description = next.replaceAll("^[\\s\\u3000]+", "");
                        break;
                    }
                }
                byNumber.putIfAbsent(number, new ProcessEntry(number, heading, description, chunk));
            }
        }
        if (byNumber.isEmpty()) {
            return null;
        }
        List<ProcessEntry> entries = new ArrayList<>(byNumber.values());
        // 先按办理阶段排，同阶段（或都未识别）再按制度编号，保证输出稳定
        entries.sort(java.util.Comparator
                .comparingInt((ProcessEntry e) -> stageRank(stageName(e)))
                .thenComparingInt(ProcessEntry::number));
        StringBuilder answer = new StringBuilder("根据资料，办理流程主要环节如下（按办理顺序整理）：\n\n");
        for (ProcessEntry entry : entries) {
            String detail = entry.description();
            String name = stageName(entry);
            answer.append(name);
            if (detail.contains("：")) {
                answer.append('：').append(detail.substring(detail.indexOf('：') + 1));
            }
            // 标题（含制度编号）与展示名不同时才加备注，避免同文重复
            if (!entry.heading().equals(name)) {
                answer.append("（制度编号：").append(entry.heading()).append("）");
            }
            answer.append(" [").append(entry.chunk().id()).append("]\n\n");
        }
        return new ProcessExtract(answer.toString(), chunks);
    }

    /**
     * 环节的展示名称：描述里“阶段名：”的冒号前缀；没有描述或没有冒号时退回原标题。
     * 同时用于展示与阶段排序识别。
     */
    private String stageName(ProcessEntry entry) {
        String detail = entry.description();
        return detail.contains("：") ? detail.substring(0, detail.indexOf('：')) : entry.heading();
    }

    /**
     * 环节名称对应的办理顺序（STAGE_ORDER 下标）；未识别的名称返回大值，
     * 使其排到已识别条目之后并按制度编号保持相对顺序。
     */
    private int stageRank(String name) {
        for (int i = 0; i < STAGE_ORDER.size(); i++) {
            if (name.contains(STAGE_ORDER.get(i))) {
                return i;
            }
        }
        return STAGE_ORDER.size();
    }

    /** 一个流程环节：编号、原文标题、下一行描述、来源块。 */
    private record ProcessEntry(int number, String heading, String description, Chunk chunk) {}

    /** 流程抽取结果：答案文本 + 实际引用的块。 */
    public record ProcessExtract(String answer, List<Chunk> chunks) {}

    /**
     * 为流程类问题挑出最像“流程块”的邻近块，供确定性抽取使用。
     *
     * @param question 用户问题
     * @param context  当前上下文（首块是重排第一名）
     * @return 按流程特征从多到少排序的邻近块（同一文档）
     */
    private List<Chunk> processChunks(String question, List<Chunk> context) {
        if (PROCEDURE_HINTS.stream().noneMatch(question::contains) || context.isEmpty()) {
            return List.of();
        }
        Chunk top = context.get(0);
        List<Chunk> candidates = new ArrayList<>();
        for (Chunk chunk : retrieval.neighbors(top.docId(), top.seq(), 3)) {
            if (processScore(chunk) > 0) {
                candidates.add(chunk);
            }
        }
        candidates.sort((a, b) -> Integer.compare(processScore(b), processScore(a)));
        return candidates;
    }

    /** 流程特征分：命中“流程环节/需求发起/材料审核/审批流转/执行办理/记录归档”越多越靠前。 */
    private int processScore(Chunk chunk) {
        int score = 0;
        for (String marker : PROCESS_MARKERS) {
            if (chunk.content().contains(marker)) {
                score++;
            }
        }
        return score;
    }

    /** 上游失败：发 unavailable(partial)，保留半截答案但不挂引用、禁用反馈；不算拒答。 */
    private void unavailable(EventSink sink, String answerId, long userId, String username,
                             String question, String partialAnswer, long t0,
                             long retrievalMs, long rerankMs, boolean degraded, double topScore, String detail) {
        boolean partial = partialAnswer != null && !partialAnswer.isEmpty();
        send(sink, "unavailable", Map.of("reason", "upstream_failure", "partial", partial));
        save(answerId, userId, question, partialAnswer, List.of(), "none",
                (int) (System.currentTimeMillis() - t0), "unavailable", degraded);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answerId", answerId);
        payload.put("model", "none");
        payload.put("citationCheck", "unavailable");
        payload.put("timings", timings(t0, retrievalMs, rerankMs, -1, degraded));
        if (exposeCandidates) {
            payload.put("retrieval", Map.of("candidates", List.of(), "reranked", List.of(),
                    "topScore", topScore));
        }
        send(sink, "done", payload);
        sink.complete();
        audit.append(username, "query", question, "unavailable");
        audit.append(username, "unavailable", answerId, detail == null ? "-" : detail);
    }

    /** 生成完成后的校验与落库；越界则重答一次（correction）或拒答。 */
    private void finish(EventSink sink, String answerId, long userId, String username, String question,
                        String answer, List<Chunk> candidates, List<Chunk> context, String model, long t0,
                        boolean degraded, String check, long retrievalMs, long rerankMs, long firstTokenMs,
                        double topScore) {
        Set<String> whitelist = new LinkedHashSet<>();
        for (Chunk c : context) {
            whitelist.add(c.id());
        }
        List<String> bad = guard.offending(answer, whitelist);
        List<String> cites = guard.extract(answer);
        // 第二层：结构化拒答标记；第三层：模型仍用自然语言说"无法回答"时兜底
        if (answer.contains(NO_ANSWER_MARKER) || looksLikeRefusal(answer, cites)) {
            refuse(sink, answerId, userId, username, question, "no_answer", t0, "refused",
                    retrievalMs, rerankMs, degraded, topScore);
            return;
        }
        if (bad.isEmpty()) {
            sendCitations(sink, cites, context);
            save(answerId, userId, question, answer, cites, model, (int) (System.currentTimeMillis() - t0),
                    "passed", degraded);
            send(sink, "done", donePayload(answerId, model, "passed", t0, retrievalMs, rerankMs,
                    firstTokenMs, degraded, candidates, context, topScore));
            sink.complete();
            audit.append(username, "query", question, "ok");
            return;
        }
        // 越界：带白名单重答一次；correction 必须携带完整答案（契约要求）
        try {
            List<Map<String, String>> retry = List.of(
                    Map.of("role", "system", "content", guard.retrySystemPrompt(whitelist)),
                    Map.of("role", "user", "content", "问题：" + question));
            StringBuilder again = new StringBuilder();
            llm.stream(retry, MAX_TOKENS, new AtomicBoolean(false), again::append);
            String retryAnswer = again.toString();
            if (retryAnswer.contains(NO_ANSWER_MARKER)
                    || looksLikeRefusal(retryAnswer, guard.extract(retryAnswer))) {
                refuse(sink, answerId, userId, username, question, "no_answer", t0, "refused",
                        retrievalMs, rerankMs, degraded, topScore);
                return;
            }
            List<String> bad2 = guard.offending(retryAnswer, whitelist);
            if (bad2.isEmpty()) {
                List<String> cites2 = guard.extract(retryAnswer);
                send(sink, "correction", Map.of("reason", "citation_out_of_scope",
                        "answer", retryAnswer, "citations", citeRefs(cites2, context)));
                sendCitations(sink, cites2, context);
                save(answerId, userId, question, retryAnswer, cites2, model,
                        (int) (System.currentTimeMillis() - t0), "retried", degraded);
                send(sink, "done", donePayload(answerId, model, "retried", t0, retrievalMs, rerankMs,
                        firstTokenMs, degraded, candidates, context, topScore));
                sink.complete();
                audit.append(username, "query", question, "correction");
                audit.append(username, "correction", answerId, "retried");
                return;
            }
            audit.append(username, "correction", answerId, "still-offending");
        } catch (Exception e) {
            log.warn("retry failed: {}", e.getMessage());
        }
        refuse(sink, answerId, userId, username, question, "guard_failed", t0, "refused",
                retrievalMs, rerankMs, degraded, topScore);
    }

    /**
     * 第三层兜底：模型没用结构化标记，但开头就说"无法回答/没有依据"。
     *
     * 只检查前 120 字，避免把"资料中没有 X，但 Y 是 42"这类部分可答的回答整体拒掉；
     * 没有引用且全文中出现拒答措辞时也判拒答。
     */
    private boolean looksLikeRefusal(String answer, List<String> cites) {
        String head = answer.length() > 120 ? answer.substring(0, 120) : answer;
        // 有引用说明列出了资料中的已知信息，即使措辞里提到"缺少"，也属于部分回答而非整体拒答
        if (!cites.isEmpty()) {
            return false;
        }
        return REFUSAL_HINTS.stream().anyMatch(head::contains)
                || REFUSAL_HINTS.stream().anyMatch(answer::contains);
    }

    /** 写 qa_log；citationCheck 记录 passed/retried/refused，供统计 correction 率。 */
    private void save(String answerId, long userId, String question, String answer, List<String> cites,
                      String model, int totalMs, String check, boolean degraded) {
        try {
            jdbc.update("""
                    INSERT INTO ragkb.qa_log(answer_id,user_id,question,answer,citations,model,total_ms,citation_check)
                    VALUES (?,?,?,?,CAST(? AS jsonb),?,?,?)""",
                    answerId, userId, question, answer, om.writeValueAsString(cites), model, totalMs, check);
        } catch (Exception e) {
            log.warn("qa_log insert failed: {}", e.getMessage());
        }
    }

    /** 拒答：先发 refusal 再落库；reason 说明是无答案、守卫失败还是服务不可用。 */
    private void refuse(EventSink sink, String answerId, long userId, String username,
                        String question, String reason, long t0, String check,
                        long retrievalMs, long rerankMs, boolean degraded, double topScore) {
        send(sink, "refusal", Map.of("reason", reason, "citations", List.of()));
        save(answerId, userId, question, "", List.of(), "none", (int) (System.currentTimeMillis() - t0), check, false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answerId", answerId);
        payload.put("model", "none");
        payload.put("citationCheck", check);
        payload.put("timings", timings(t0, retrievalMs, rerankMs, -1, degraded));
        if (exposeCandidates) {
            payload.put("retrieval", Map.of("candidates", List.of(), "reranked", List.of(),
                    "topScore", topScore));
        }
        send(sink, "done", payload);
        sink.complete();
        audit.append(username, "query", question, "refused:" + reason);
        audit.append(username, "refused", question, reason);
    }

    /**
     * done 事件负载。
     *
     * 评测开关打开时附带 retrieval.candidates（检索前 20 的文档 id）与 reranked（重排 top3），
     * 供 recall@20 / recall@3 / MRR 计算；生产默认关闭，避免把未引用文档暴露给前端。
     */
    private Map<String, Object> donePayload(String answerId, String model, String check, long t0,
                                            long retrievalMs, long rerankMs, long firstTokenMs,
                                            boolean degraded, List<Chunk> candidates, List<Chunk> context,
                                            double topScore) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answerId", answerId);
        payload.put("model", model);
        payload.put("citationCheck", check);
        payload.put("timings", timings(t0, retrievalMs, rerankMs, firstTokenMs, degraded));
        if (exposeCandidates) {
            payload.put("retrieval", Map.of(
                    "candidates", docIds(candidates),
                    "reranked", docIds(context),
                    "topScore", topScore));
        }
        return payload;
    }

    /** 文档 id 去重并保持顺序。 */
    private List<String> docIds(List<Chunk> chunks) {
        return chunks.stream().map(Chunk::docId).distinct().toList();
    }

    /**
     * 三段耗时（毫秒）：检索、重排、LLM 首字；totalMs 为整段耗时。
     *
     * firstTokenMs 从生成开始计时（不含检索/重排）；-1 表示没有生成（拒答）；
     * degraded=true 表示重排降级。
     */
    private Map<String, Object> timings(long t0, long retrievalMs, long rerankMs,
                                        long firstTokenMs, boolean degraded) {
        return Map.of("retrievalMs", retrievalMs, "rerankMs", rerankMs,
                "firstTokenMs", firstTokenMs, "totalMs", System.currentTimeMillis() - t0,
                "degraded", degraded);
    }

    /** 下发 citations（只含实际被引用的块）。 */
    private void sendCitations(EventSink sink, List<String> cites, List<Chunk> context) {
        send(sink, "citations", Map.of("items", citeRefs(cites, context)));
    }

    /** 把 [doc#seq] 映射成带标题的引用对象。 */
    private List<Map<String, Object>> citeRefs(List<String> cites, List<Chunk> context) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String c : cites) {
            for (Chunk ch : context) {
                if (ch.id().equals(c)) {
                    out.add(Map.of("docId", ch.docId(), "seq", ch.seq(), "title", ch.docId(),
                            "url", "/api/v1/citations/" + ch.docId() + "/" + ch.seq()));
                }
            }
        }
        return out;
    }

    /** 发一个 SSE 事件；发送失败视为客户端断开，置取消。 */
    private void send(EventSink sink, String name, Object data) {
        try {
            sink.send(name, om.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("sse send failed", e);
        }
    }
}
