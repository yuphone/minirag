package com.ragkb.qa;

/** 检索命中的块：引用定位靠 docId + seq，content 用来拼上下文。 */
public record Chunk(String docId, int seq, String content, double distance) {

    /** 供日志与引用使用的短标识。 */
    public String id() {
        return docId + "#" + seq;
    }
}
