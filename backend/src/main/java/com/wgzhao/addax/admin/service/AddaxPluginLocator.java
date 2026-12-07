package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.exception.ApiException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves Addax reader/writer plugin directories under {@code ADDAX_HOME} and centralizes
 * installation checks and one-time missing-plugin warnings.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AddaxPluginLocator
{
    private final DictService dictService;
    // Report a missing plugin only once per key to avoid log spam on every job build.
    private final Set<String> warnedMissing = ConcurrentHashMap.newKeySet();

    public Path addaxHome()
    {
        try {
            String home = dictService.getAddaxHome();
            if (home == null || home.isBlank()) {
                return null;
            }
            return Path.of(home);
        }
        catch (RuntimeException e) {
            log.debug("Failed to resolve ADDAX_HOME: {}", e.getMessage());
            return null;
        }
    }

    public Path pluginDir(String category, String pluginName)
    {
        if (pluginName == null || pluginName.isBlank()) {
            return null;
        }
        Path home = addaxHome();
        return home == null ? null : home.resolve("plugin").resolve(category).resolve(pluginName);
    }

    public Path readerPluginDir(String pluginName)
    {
        return pluginDir("reader", pluginName);
    }

    public Path writerPluginDir(String pluginName)
    {
        return pluginDir("writer", pluginName);
    }

    /**
     * @return {@code true} if the plugin directory exists, {@code false} if it does not, or
     *         {@code null} when {@code ADDAX_HOME} cannot be resolved.
     */
    public Boolean isPluginInstalled(String category, String pluginName)
    {
        try {
            Path dir = pluginDir(category, pluginName);
            return dir == null ? null : Files.isDirectory(dir);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    public Boolean isReaderInstalled(String pluginName)
    {
        return isPluginInstalled("reader", pluginName);
    }

    /**
     * Fail fast when {@code ADDAX_HOME} is visible on this host and the writer plugin is missing.
     * When {@code ADDAX_HOME} is absent (e.g. a dev host), do not block configuration; the
     * runtime warning still covers missing plugins.
     */
    public void requireWriterInstalled(String pluginName, String detail)
    {
        Path home = addaxHome();
        if (home == null || !Files.isDirectory(home)) {
            return;
        }
        Path dir = home.resolve("plugin").resolve("writer").resolve(pluginName);
        if (!Files.isDirectory(dir)) {
            String suffix = (detail == null || detail.isBlank()) ? "" : " (" + detail + ")";
            throw new ApiException(400, "addax writer plugin '" + pluginName + "' is not installed at "
                + dir + "; install it under ${ADDAX_HOME}/plugin/writer" + suffix);
        }
    }

    /**
     * Warn once per plugin when the writer plugin directory is missing under {@code ADDAX_HOME}.
     */
    public void warnIfWriterMissing(String pluginName, String contextLabel)
    {
        try {
            Path dir = writerPluginDir(pluginName);
            if (dir == null || Files.isDirectory(dir) || !warnedMissing.add(pluginName)) {
                return;
            }
            String context = (contextLabel == null || contextLabel.isBlank()) ? "" : " for " + contextLabel;
            log.warn("addax writer plugin '{}'{} was not found at {}. "
                + "Collection jobs will fail until the plugin is installed.", pluginName, context, dir);
        }
        catch (RuntimeException e) {
            log.debug("Failed to check addax writer plugin dir: {}", e.getMessage());
        }
    }
}
