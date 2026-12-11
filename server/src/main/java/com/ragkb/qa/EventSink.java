package com.ragkb.qa;

/**
 * 事件出口：生产是 SSE，测试是记录器。
 *
 * 之所以抽象：SseEmitter 的 send 不好在单测里断言，抽出接口后
 * "事件顺序、是否替换、是否取消"都能被直接验证。
 */
public interface EventSink {

    /** 发一个命名事件；失败视为客户端断开。 */
    void send(String name, Object data) throws Exception;

    /** 正常结束。 */
    void complete();

    /** 异常结束。 */
    void completeWithError(Throwable t);
}
