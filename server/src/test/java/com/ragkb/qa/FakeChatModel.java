package com.ragkb.qa;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * 本地假 Chat Completions 上游：随机端口，不访问外网、不需要百炼 key。
 *
 * 覆盖四种上游形态：正常流式、慢（响应头延迟）、HTTP 失败、流中断；
 * 供熔断测试与 HTTP 冒烟共用，避免每个测试各写一份假实现。
 */
final class FakeChatModel implements AutoCloseable {

    /** 上游形态。 */
    enum Mode {
        /** 正常返回两段文本并以 [DONE] 结束。 */
        NORMAL,
        /** 正常返回，但只输出结构化拒答标记。 */
        REFUSAL,
        /** 迟迟不发响应头，用于触发首字超时。 */
        SLOW_HEADERS,
        /** 直接返回 503。 */
        FAIL_HTTP,
        /** 已发一段事件后强行断开连接。 */
        BREAK_STREAM
    }

    private final HttpServer server;
    private final ExecutorService pool;
    private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.NORMAL);
    private final AtomicInteger hits = new AtomicInteger();

    FakeChatModel() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("fake chat server start failed", e);
        }
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-chat");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/chat/completions", this::handle);
        server.start();
    }

    /** 当前假上游地址（不带尾部斜杠）。 */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 切换形态；切换对后续请求生效。 */
    void mode(Mode next) {
        mode.set(next);
    }

    /** 收到的 HTTP 请求数；熔断快速失败时不应增加。 */
    int hits() {
        return hits.get();
    }

    private void handle(HttpExchange exchange) throws IOException {
        hits.incrementAndGet();
        try {
            Mode current = mode.get();
            switch (current) {
                case SLOW_HEADERS -> {
                    sleep(1500);
                    stream(exchange, "慢回答");
                }
                case FAIL_HTTP -> {
                    byte[] body = "{\"error\":\"fake down\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(503, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                }
                case BREAK_STREAM -> {
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    // 声明比实际发送更多的字节后直接断开，客户端会读到不完整响应
                    exchange.sendResponseHeaders(200, 4096);
                    OutputStream out = exchange.getResponseBody();
                    out.write(sse("半截").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    exchange.close();
                }
                case REFUSAL -> stream(exchange, "[[NO_ANSWER]]");
                default -> stream(exchange, "正常回答");
            }
        } finally {
            exchange.close();
        }
    }

    /** 正常流式：两段内容 + [DONE]。 */
    private void stream(HttpExchange exchange, String text) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(sse(text.substring(0, Math.min(2, text.length()))).getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (text.length() > 2) {
                out.write(sse(text.substring(2)).getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** 一段 OpenAI 兼容的流式事件。 */
    private static String sse(String piece) {
        return "data: {\"choices\":[{\"delta\":{\"content\":\"" + piece + "\"}}]}\n\n";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }
}
