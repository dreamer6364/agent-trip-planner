package com.tripplanner.plan.agent.tool;

/**
 * 工具允许被调用的业务场景。
 */
public enum ToolScope {

    /** ReAct 规划循环 */
    REACT_PLAN,

    /** 对话助手 */
    CHAT,

    /** 改稿意图解析 */
    EDIT
}
