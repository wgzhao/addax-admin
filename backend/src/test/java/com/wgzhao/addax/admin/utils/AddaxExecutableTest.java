package com.wgzhao.addax.admin.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddaxExecutableTest
{
    @Test
    void prefersAddaxBinaryOverScript(@TempDir Path home) throws Exception
    {
        Path bin = Files.createDirectories(home.resolve("bin"));
        Path script = executable(bin.resolve("addax.sh"));
        Path binary = executable(bin.resolve("addax"));

        assertEquals(Optional.of(binary), AddaxExecutable.resolve(home));
        assertFalse(script.equals(binary));
    }

    @Test
    void fallsBackToScriptWhenBinaryMissingOrNotExecutable(@TempDir Path home) throws Exception
    {
        Path bin = Files.createDirectories(home.resolve("bin"));
        Path script = executable(bin.resolve("addax.sh"));

        assertEquals(Optional.of(script), AddaxExecutable.resolve(home));

        Path binary = bin.resolve("addax");
        Files.writeString(binary, "#!/bin/sh\n");
        Files.setPosixFilePermissions(binary, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(Optional.of(script), AddaxExecutable.resolve(home));
    }

    @Test
    void ignoresDirectoryNamedAddax(@TempDir Path home) throws Exception
    {
        Path bin = Files.createDirectories(home.resolve("bin"));
        Files.createDirectory(bin.resolve("addax"));
        Path script = executable(bin.resolve("addax.sh"));

        assertEquals(Optional.of(script), AddaxExecutable.resolve(home));
    }

    @Test
    void failsWhenNeitherCandidateIsRunnable(@TempDir Path home) throws Exception
    {
        Files.createDirectories(home.resolve("bin"));
        assertTrue(AddaxExecutable.resolve(home).isEmpty());

        IOException error = assertThrows(IOException.class, () -> AddaxExecutable.resolveRequired(home));
        assertTrue(error.getMessage().contains("bin/addax"));
        assertTrue(error.getMessage().contains("bin/addax.sh"));
    }

    private static Path executable(Path path) throws IOException
    {
        Files.writeString(path, "#!/bin/sh\nexit 0\n");
        path.toFile().setExecutable(true);
        return path;
    }
}
