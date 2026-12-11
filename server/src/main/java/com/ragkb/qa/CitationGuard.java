package com.ragkb.qa;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * 引用校验（Python Spike 规则的 Java 移植）。
 *
 * 只做三件事：抽取、比对白名单、给出结论。重答流程由 QaService 编排，
 * 因为"要不要重答"与 SSE 事件顺序绑在一起。
 *
 * 能力边界：能拦不存在的 id 与格式错乱；**拦不住"引用真实但不支持结论"**。
 */
@Component
public class CitationGuard {

    /** 合规引用：[doc_id#seq]。 */
    private static final Pattern CITE = Pattern.compile("\\[([A-Za-z0-9\\-_]+)#(\\d+)]");

    /** 抽取合规引用，保持出现顺序并去重。 */
    public List<String> extract(String answer) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = CITE.matcher(answer == null ? "" : answer);
        while (m.find()) {
            out.add(m.group(1) + "#" + m.group(2));
        }
        return new ArrayList<>(out);
    }

    /** 返回越界的引用（不在白名单内）；空列表表示通过。 */
    public List<String> offending(String answer, Set<String> whitelist) {
        List<String> bad = new ArrayList<>();
        for (String c : extract(answer)) {
            if (!whitelist.contains(c)) {
                bad.add(c);
            }
        }
        return bad;
    }

    /** 重答时的系统提示：把白名单写死，禁止自造。 */
    public String retrySystemPrompt(Set<String> whitelist) {
        return "你只依据给定资料回答；只允许引用以下片段：" + String.join("、", whitelist)
                + "。不得引用列表之外的 id，不得自造 id。资料不足时明确说明缺少什么。";
    }
}
