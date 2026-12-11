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
     * @return 按相关性降序的下标；失败抛异常
     */
    List<Integer> rerank(String question, List<Chunk> chunks, int topN) throws RerankException;

    /** 重排失败。 */
    class RerankException extends Exception {
        public RerankException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
