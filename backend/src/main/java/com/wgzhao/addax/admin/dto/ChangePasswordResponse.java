package com.wgzhao.addax.admin.dto;

/**
 * Response payload for {@code POST /auth/change-password}. Keeps the legacy status text in
 * {@code data} and provides a refreshed JWT in {@code token} so forced first-login password
 * rotation can continue straight into the application without re-authenticating.
 */
public record ChangePasswordResponse(
    int code,
    String message,
    String data,
    String token,
    boolean mustChangePassword)
{
    public static ChangePasswordResponse success(String token)
    {
        return new ChangePasswordResponse(0, "success", "password changed", token, false);
    }

    public static ChangePasswordResponse error(int code, String message)
    {
        return new ChangePasswordResponse(code, message, null, null, false);
    }
}
