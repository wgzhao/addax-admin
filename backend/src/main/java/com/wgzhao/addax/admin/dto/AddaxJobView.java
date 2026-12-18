package com.wgzhao.addax.admin.dto;

/**
 * Structured response for {@code GET /tables/{tableId}/addax-job}.
 *
 * <p>{@code kind} explicitly distinguishes an immutable redacted execution snapshot
 * ({@code "snapshot"}) from a placeholder-only collection template ({@code "template"}).</p>
 */
public record AddaxJobView(String kind, String job)
{
    public static final String KIND_SNAPSHOT = "snapshot";
    public static final String KIND_TEMPLATE = "template";

    public static AddaxJobView snapshot(String job)
    {
        return new AddaxJobView(KIND_SNAPSHOT, job);
    }

    public static AddaxJobView template(String job)
    {
        return new AddaxJobView(KIND_TEMPLATE, job);
    }
}
