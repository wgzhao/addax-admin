package com.wgzhao.addax.admin.service.source;

import java.util.List;

/**
 * UI-facing description of a registered source engine.
 */
public record SourceDescriptor(
    String type,
    String label,
    String description,
    String connectionMode,
    List<String> fields,
    SourceCapabilities capabilities,
    String defaultFilter
)
{
}
