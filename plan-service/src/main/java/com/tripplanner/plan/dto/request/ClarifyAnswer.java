package com.tripplanner.plan.dto.request;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 澄清问题中某一题的作答。
 *
 * <p>用户既可以点预设选项（{@code choice}），也可以自己补充（{@code freeText}）；
 * 两者都给时以 {@code freeText} 为准 —— "进一步补充"本来就是为了说出选项里没有的话。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ClarifyAnswer {

    /** 对应 {@link ClarifyQuestion#getId()}；前端自补充（round 内新增）时可为 null */
    private String questionId;

    /** 题目文本（questionId 缺失时用它做上下文回填） */
    private String prompt;

    /** 选中的预设选项 */
    private String choice;

    /** 用户自由补充的内容 */
    private String freeText;
}
