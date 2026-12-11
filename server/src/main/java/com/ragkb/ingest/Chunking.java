package com.ragkb.ingest;

import java.util.ArrayList;
import java.util.List;

/** 切块工具：按字符切，500 字/块、重叠 50（ADR §10.5 定稿）。 */
public final class Chunking {

    /** 每块最大字符数。 */
    public static final int SIZE = 500;
    /** 相邻块重叠字符数。 */
    public static final int OVERLAP = 50;

    private Chunking() {
    }

    /**
     * 切块；空白文本返回空列表（调用方据此判 failed，而不是写入 0 块却标 ready）。
     *
     * @param text 原文（按字符）
     * @return 顺序块列表
     */
    public static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        int i = 0;
        while (i < text.length()) {
            out.add(text.substring(i, Math.min(text.length(), i + SIZE)));
            if (i + SIZE >= text.length()) {
                break;
            }
            i += SIZE - OVERLAP;
        }
        return out;
    }
}
