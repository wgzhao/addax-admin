package com.wgzhao.addax.admin.security;

import com.wgzhao.addax.admin.exception.ApiException;
import lombok.Getter;

/**
 * Structured failure raised by {@link SecretCipher} and {@link CredentialCipherService}.
 *
 * <p>Messages are safe to surface in HTTP responses, logs, audit rows, and CLI output: they carry
 * only the error code, resource identity, ciphertext version/fingerprint, and operator guidance,
 * never raw keys, plaintext passwords, or ciphertext bodies.</p>
 */
@Getter
public class SecretCryptoException
    extends ApiException
{
    private final SecretErrorCode errorCode;
    private final SecretResourceContext resource;
    private final String ciphertextVersion;
    private final String ciphertextKeyFp;
    private final String guidance;

    public SecretCryptoException(
        SecretErrorCode errorCode,
        SecretResourceContext resource,
        String ciphertextVersion,
        String ciphertextKeyFp,
        String guidance,
        String message)
    {
        super(500, message);
        this.errorCode = errorCode;
        this.resource = resource;
        this.ciphertextVersion = ciphertextVersion;
        this.ciphertextKeyFp = ciphertextKeyFp;
        this.guidance = guidance;
    }

    public SecretCryptoException(
        SecretErrorCode errorCode,
        SecretResourceContext resource,
        String ciphertextVersion,
        String ciphertextKeyFp,
        String guidance,
        String message,
        Throwable cause)
    {
        super(500, message);
        if (cause != null) {
            initCause(cause);
        }
        this.errorCode = errorCode;
        this.resource = resource;
        this.ciphertextVersion = ciphertextVersion;
        this.ciphertextKeyFp = ciphertextKeyFp;
        this.guidance = guidance;
    }
}
