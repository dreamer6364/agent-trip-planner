package com.tripplanner.plan.dto.response;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 澄清问题。预设选项是为了让人点一下就能答，{@code allowFreeText} 恒为 true ——
 * 用户想说选项以外的话时必须能说，否则"补充"这个诉求就落空了。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClarifyQuestion {

    /** 题目标识，用于多轮回填（前端把答案按此 id 送回） */
    private String id;

    /** 问题文本 */
    private String prompt;

    /** 预设选项（2~4 条） */
    private List<String> options = new ArrayList<>();

    /** 允许自由补充；本项目恒为 true，保留字段便于前端渲染判断 */
    private boolean allowFreeText = true;
}
