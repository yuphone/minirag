package com.ragkb.qa;

import java.util.List;

/** 重排抽象：生产走百炼，失败由上层降级为"已过滤的向量序"，不得退化成无过滤。 */
public interface RerankClient {

    /**
     * 对候选重排。
     *
     * @param question 原问题
     * @param chunks   已做权限过滤的候选
     * @param topN     取前 N
     * @return 按相关性降序的 (下标, 分数)；失败抛异常
     */
    List<Scored> rerank(String question, List<Chunk> chunks, int topN) throws RerankException;

    /**
     * 一条重排结果。
     *
     * @param index 候选下标
     * @param score 相关性分数（百炼为 0–1，越大越相关）
     */
    record Scored(int index, double score) {}

    /** 重排失败。 */
    class RerankException extends Exception {
        public RerankException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
