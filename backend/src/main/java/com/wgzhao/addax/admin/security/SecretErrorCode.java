package com.wgzhao.addax.admin.security;

/**
 * Structured error categories for platform credential encryption and key lifecycle.
 */
public enum SecretErrorCode
{
    KEY_NOT_CONFIGURED,
    KEY_INVALID,
    KEY_MISMATCH,
    CIPHERTEXT_CORRUPTED
}
