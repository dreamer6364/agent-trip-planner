package com.tripplanner.plan.agent.edit;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 把一句改稿话拆成按顺序执行的小句（v1.60.0 引入，v1.61.0 扩展）。
 *
 * <p>用户会把几件事说在一句话里：「第二天太赶了，把故宫删了，再加个咖啡馆」。
 * 解析与落地都以"一句一个动作"为前提，于是整句只解析出第一个动作，后面几句被静默丢掉。
 *
 * <p>分句口径（v1.61.0）：
 * <ul>
 *   <li>逗号/中文逗号/分号/中文分号永远是句间分隔；</li>
 *   <li>「然后/接着/再/另外/并且/同时/还有」这类连接词，即使<small>没有逗号</small>也能分隔两件事
 *       （「把故宫删了再加个天坛」）；</li>
 *   <li>顿号先按候选分隔切开（「把故宫删了、加个天坛」拆成两步），但<b>不是最终判定</b>：
 *       「把故宫、颐和园删了」切开后只有半句能解析完整，凑不够两个完整意图，
 *       {@code IntentParserService.parseMulti} 会整句退回单意图路径，绝不会落地两次半截删除。</li>
 * </ul>
 *
 * <p>拆出来的小句还要各自能被规则解析成完整意图，才算多意图；拆不出两个就退回原路径，
 * 避免把「你好，把故宫删了」这种寒暄+指令的句子误拆。
 */
public final class MultiIntentSplitter {

    /** 句间标点：逗号/分号一律切；顿号、空格都不是分句标志 */
    private static final Pattern CLAUSE = Pattern.compile("[,，;；]");

    /**
     * 句间连接词：用户常常不用标点，直接「删了故宫再加个天坛」。
     * 长词排在短词前面，避免「另外」被「另」先吃掉。
     */
    private static final Pattern CONNECTOR = Pattern.compile(
            "(?:然后|接着|随后|之后|此外|另外|并且|同时|而且|还有|再有|再)");

    /** 顿号候选分隔：是否真的拆开由“两边能否各自解析成完整意图”决定 */
    private static final Pattern ENUM = Pattern.compile("、");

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
        List<String> out = new ArrayList<>();
        for (String chunk : CLAUSE.split(rawInput.trim())) {
            for (String piece : CONNECTOR.split(chunk)) {
                for (String candidate : ENUM.split(piece)) {
                    String seg = LEAD.matcher(candidate.trim()).replaceFirst("").trim();
                    if (seg.length() < 2) {
                        continue;
                    }
                    out.add(seg);
                }
            }
        }
        return out.size() >= 2 ? List.copyOf(out) : List.of();
    }
}
