package com.ragkb.qa;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** 生成抽象：逐 token 回调，支持外部取消（SSE 断开时置 cancelled）。 */
public interface LlmClient {

    /**
     * 流式生成；阻塞到结束。
     *
     * @param messages  消息体（system + user，含检索上下文）
     * @param maxTokens 输出上限
     * @param cancelled 取消标志：为 true 时应尽快停止读取并返回
     * @param onToken   每收到一段文本回调一次
     * @return 实际使用的模型名
     */
    String stream(List<Map<String, String>> messages, int maxTokens, AtomicBoolean cancelled,
                  Consumer<String> onToken) throws LlmException;

    /** 生成失败（超时、HTTP 错误、限流）。 */
    class LlmException extends Exception {
        public LlmException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
