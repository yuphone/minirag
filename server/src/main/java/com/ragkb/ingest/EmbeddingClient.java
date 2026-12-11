package com.ragkb.ingest;

import java.util.List;

/** 嵌入客户端抽象：生产走百炼，测试注入确定性实现，避免测试依赖外网与费用。 */
public interface EmbeddingClient {

    /**
     * 对一批文本取向量（单次调用，批量与重试由调用方负责）。
     *
     * @param texts 非空文本列表
     * @return 与输入等长的 1024 维向量
     * @throws EmbeddingException 调用失败（网络、限流、返回格式异常）
     */
    List<float[]> embed(List<String> texts) throws EmbeddingException;

    /** 嵌入失败；由上层决定是否重试与是否把文档置 failed。 */
    class EmbeddingException extends Exception {
        public EmbeddingException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
