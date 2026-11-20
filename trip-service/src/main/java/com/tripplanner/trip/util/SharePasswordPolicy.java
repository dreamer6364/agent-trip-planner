package com.tripplanner.trip.util;

import com.tripplanner.common.exception.BizException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * 分享密码强度策略（ISSUE-059, 1.53.0）。
 *
 * <p>此前分享密码是「有啥用啥」：{@code createShare} 只判断非空就写库。
 * 而分享链接是免登录可达的（{@code /api/trips/shared/**} 在 SecurityConfig 里 permitAll），
 * 密码强度就是这条链路上唯一的门槛 —— 一个 3 位数的密码（{@code "pwd"}）等于没有门槛。
 * 这里给出可执行的强度规则：</p>
 *
 * <ul>
 *   <li><b>长度 ≥ {@value #MIN_LENGTH}</b>：与注册密码的最低要求一致；</li>
 *   <li><b>UTF-8 字节数 ≤ {@value #MAX_BYTES}</b>：BCrypt 只取前 72 字节，
 *       超长部分会被静默丢弃（Spring Security 6.5 直接抛
 *       {@code IllegalArgumentException: password cannot be more than 72 bytes}）。
 *       中文密码 3 字节/字，因此「72 字节」比「72 字符」更早触顶，必须按字节卡；</li>
 *   <li><b>至少一个字母 + 一个数字</b>：排除纯字母/纯数字的极低熵组合；</li>
 *   <li><b>不在常见弱口令表里</b>：{@code 12345678} 这类字典词挡在前面。</li>
 * </ul>
 *
 * <p><b>只作用于新建分享</b>：存量链接里已有的弱密码（历史数据）仍然可以正常访问 ——
 * 改规则不应把已经发出去的链接作废。校验入口因此是 {@code createShare}，
 * 而不是访问路径。</p>
 *
 * @author TripForge Team
 * @since 1.53.0
 */
public final class SharePasswordPolicy {

    /** 最低字符数 */
    public static final int MIN_LENGTH = 8;

    /** BCrypt 的字节上限（超过部分不参与哈希） */
    public static final int MAX_BYTES = 72;

    /** 常见弱口令（大小写无关） */
    private static final Set<String> WEAK_PASSWORDS = Set.of(
            "12345678", "123456789", "1234567890", "password", "password1",
            "qwertyui", "qwerty12", "abc12345", "11111111", "88888888",
            "admin123", "letmein1", "iloveyou", "asdfghjk", "zxcvbnm1",
            "00000000", "66666666", "5201314", "woaini11", "a1234567");

    private SharePasswordPolicy() {
    }

    /**
     * 校验分享密码强度，不合格时抛 400。
     *
     * @param rawPassword 用户提交的分享密码（{@code null} / 空白视为「不设密码」，直接放过）
     * @throws BizException 密码不满足强度要求时抛出（HTTP 400）
     */
    public static void validate(String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank()) {
            return;
        }
        String password = rawPassword.trim();
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH) {
            throw BizException.validationError(
                    "分享密码至少 " + MIN_LENGTH + " 位", null);
        }
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_BYTES) {
            throw BizException.validationError(
                    "分享密码最长 " + MAX_BYTES + " 字节（中文按 3 字节/字计算）", null);
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < password.length(); ) {
            int cp = password.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetter(cp)) {
                hasLetter = true;
            } else if (Character.isDigit(cp)) {
                hasDigit = true;
            }
        }
        if (!hasLetter || !hasDigit) {
            throw BizException.validationError(
                    "分享密码需同时包含字母和数字", null);
        }
        if (WEAK_PASSWORDS.contains(password.toLowerCase(Locale.ROOT))) {
            throw BizException.validationError(
                    "分享密码过于常见，请换一个", null);
        }
    }
}
