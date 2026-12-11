package com.ragkb.qa;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** SseEmitter 适配器：把事件名与 JSON 包装成 SSE 帧。 */
public class SseEventSink implements EventSink {

    private final SseEmitter emitter;

    public SseEventSink(SseEmitter emitter) {
        this.emitter = emitter;
    }

    @Override
    public void send(String name, Object data) throws Exception {
        emitter.send(SseEmitter.event().name(name).data(data));
    }

    @Override
    public void complete() {
        emitter.complete();
    }

    @Override
    public void completeWithError(Throwable t) {
        emitter.completeWithError(t);
    }
}
