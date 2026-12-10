package com.tripplanner.plan.agent.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 把一句改稿话拆成按顺序执行的小句（v1.60.0）。
 *
 * <p>用户会把几件事说在一句话里：「第二天太赶了，把故宫删了，再加个咖啡馆」。
 * 解析与落地都以"一句一个动作"为前提，于是整句只解析出第一个动作，后面两句被静默丢掉。
 * 这里只做<b>保守的分句</b>：逗号/分号切开，顿号不切 ——
 * 「把故宫、颐和园删了」用顿号列的是同一个动作的两个对象，切开就变成两句删稿。
 *
 * <p>拆出来的小句还要各自能被规则解析成完整意图，才算多意图；拆不出两个就退回原路径，
 * 避免把「你好，把故宫删了」这种寒暄+指令的句子误拆。
 */
public final class MultiIntentSplitter {

    /** 只有句间逗号/分号才切；顿号、空格都不是分句标志 */
    private static final Pattern CLAUSE = Pattern.compile("[,，;；]");

    /** 小句开头的连接词属于上一句，剥掉它才好在句首定位名字 */
    private static final Pattern LEAD = Pattern.compile(
            "^(?:然后|接着|随后|再|另外|还有|同时|并且|以及|而且|之后|此外)+");

    private MultiIntentSplitter() {
    }

    /**
     * @return 至少两个小句时才返回列表；否则返回空列表（调用方走单意图路径）
     */
    public static List<String> split(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return List.of();
        }
        String[] chunks = CLAUSE.split(rawInput.trim());
        List<String> out = new ArrayList<>();
        for (String chunk : chunks) {
            String seg = LEAD.matcher(chunk.trim()).replaceFirst("").trim();
            if (seg.length() < 2) {
                continue;
            }
            out.add(seg);
        }
        return out.size() >= 2 ? List.copyOf(out) : List.of();
    }
}
