package com.tripplanner.auth.exception;

import com.tripplanner.common.exception.BizException;

/**
 * 认证相关业务异常
 */
public class AuthException extends BizException {

    public AuthException(String code, String message) {
        super(code, message, 401);
    }

    public AuthException(String code, String message, java.util.Map<String, Object> details) {
        super(code, message, details, 401);
    }

    /**
     * 指定 HTTP 状态码的认证异常。
     * ISSUE-024（1.38.24）：登录/密码接口被限流或锁定时需要 429，而不是沿用 401。
     */
    public AuthException(String code, String message, java.util.Map<String, Object> details, int httpStatus) {
        super(code, message, details, httpStatus);
    }

    /**
     * 登录尝试过于频繁 / 账号被临时锁定（ISSUE-024, 1.38.24）。
     *
     * @param retryAfterSeconds 解锁剩余秒数（用于响应 details，也让前端能给出倒计时）
     */
    public static AuthException tooManyAttempts(long retryAfterSeconds) {
        return new AuthException(
                "TOO_MANY_ATTEMPTS",
                "登录失败次数过多，账号已被临时锁定，请稍后再试",
                java.util.Map.of("retryAfterSeconds", Math.max(retryAfterSeconds, 0L)),
                429
        );
    }

    public static AuthException invalidCredentials() {
        return new AuthException("INVALID_CREDENTIALS", "邮箱或密码错误");
    }

    public static AuthException accountDisabled() {
        return new AuthException("ACCOUNT_DISABLED", "账号已被禁用");
    }

    public static AuthException accountNotFound() {
        return new AuthException("ACCOUNT_NOT_FOUND", "账号不存在");
    }

    public static AuthException emailAlreadyExists() {
        return new AuthException("EMAIL_ALREADY_EXISTS", "邮箱已被注册");
    }

    public static AuthException passwordMismatch() {
        return new AuthException("PASSWORD_MISMATCH", "两次输入的密码不一致");
    }

    public static AuthException currentPasswordIncorrect() {
        return new AuthException("CURRENT_PASSWORD_INCORRECT", "当前密码错误");
    }
}