package com.wgzhao.addax.admin.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Creates ephemeral Addax execution job files with {@code 0600} POSIX permissions so temporary
 * plaintext credentials are never world- or group-readable on the host filesystem.
 */
public final class SecureTempFiles
{
    public static final Set<PosixFilePermission> OWNER_READ_WRITE =
        PosixFilePermissions.fromString("rw-------");
    private static final boolean POSIX_SUPPORTED =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private SecureTempFiles()
    {
    }

    public static Path createRestrictedTempFile(String prefix, String suffix) throws IOException
    {
        if (POSIX_SUPPORTED) {
            FileAttribute<Set<PosixFilePermission>> attrs = PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE);
            return Files.createTempFile(prefix, suffix, attrs);
        }
        return Files.createTempFile(prefix, suffix);
    }

    public static Path writeRestrictedFile(Path targetFile, String content) throws IOException
    {
        Files.deleteIfExists(targetFile);
        if (POSIX_SUPPORTED) {
            FileAttribute<Set<PosixFilePermission>> attrs = PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE);
            Files.createFile(targetFile, attrs);
        }
        else {
            Files.createFile(targetFile);
        }
        Files.writeString(targetFile, content, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
        return targetFile;
    }
}
