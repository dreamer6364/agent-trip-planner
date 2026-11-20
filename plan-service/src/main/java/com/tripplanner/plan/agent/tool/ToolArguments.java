package com.tripplanner.plan.agent.tool;

import java.util.Map;

/**
 * 工具参数读取工具。
 */
final class ToolArguments {

    private ToolArguments() {
    }

    static String text(Map<String, Object> arguments, String key) {
        if (arguments == null || key == null) {
            return null;
        }
        Object value = arguments.get(key);
        return value == null ? null : String.valueOf(value).trim();
    }

    static String textOrDefault(Map<String, Object> arguments, String key, String defaultValue) {
        String value = text(arguments, key);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    static Double decimal(Map<String, Object> arguments, String key) {
        String value = text(arguments, key);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
