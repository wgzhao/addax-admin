package com.wgzhao.addax.admin.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Resolves the Addax launcher under {@code <ADDAX_HOME>/bin}.
 *
 * <p>The Go rewrite ships a single {@code addax} binary while legacy installs use {@code addax.sh}.
 * Prefer {@code addax} when it is present and runnable, otherwise fall back to {@code addax.sh}.</p>
 */
public final class AddaxExecutable
{
    public static final String BINARY_NAME = "addax";
    public static final String SCRIPT_NAME = "addax.sh";

    private AddaxExecutable()
    {
    }

    public static Optional<Path> resolve(Path addaxHome)
    {
        if (addaxHome == null) {
            return Optional.empty();
        }
        Path binDir = addaxHome.resolve("bin");
        for (String name : new String[]{BINARY_NAME, SCRIPT_NAME}) {
            Path candidate = binDir.resolve(name);
            if (isRunnable(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public static Path resolveRequired(Path addaxHome) throws IOException
    {
        return resolve(addaxHome).orElseThrow(() -> new IOException(missingMessage(addaxHome)));
    }

    public static boolean isRunnable(Path path)
    {
        return Files.isRegularFile(path) && Files.isReadable(path) && Files.isExecutable(path);
    }

    public static String missingMessage(Path addaxHome)
    {
        Path binDir = addaxHome.resolve("bin");
        return "Addax executable not found: expected " + binDir.resolve(BINARY_NAME)
            + " or " + binDir.resolve(SCRIPT_NAME) + " to be readable and executable";
    }
}
