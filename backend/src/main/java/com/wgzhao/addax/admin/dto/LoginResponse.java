package com.wgzhao.addax.admin.dto;

/**
 * Response payload for {@code POST /auth/login}. Keeps the raw JWT string in {@code data} to
 * preserve compatibility with existing clients while exposing {@code mustChangePassword}.
 */
public record LoginResponse(int code, String message, String data, boolean mustChangePassword)
{
    public static LoginResponse success(String token, boolean mustChangePassword)
    {
        return new LoginResponse(0, "success", token, mustChangePassword);
    }

    public static LoginResponse error(int code, String message)
    {
        return new LoginResponse(code, message, null, false);
    }
}
