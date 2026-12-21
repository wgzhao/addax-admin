package com.wgzhao.addax.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.wgzhao.addax.admin.model.EtlTarget;

/**
 * Read/write response projection of a target endpoint.
 *
 * <p>Per ADR-0020 and ADR-0025, {@code connectConfig} never contains {@code password} (not even for
 * admins). {@code hasStoredPassword} is included only for {@code admin} and omitted for non-admin
 * callers.</p>
 */
public record EtlTargetView(
    Long id,
    String code,
    String name,
    String targetType,
    String connectConfig,
    String writerTemplateKey,
    Boolean enabled,
    Boolean isDefault,
    String remark,
    @JsonInclude(JsonInclude.Include.NON_NULL)
    Boolean hasStoredPassword)
{
    public static EtlTargetView from(EtlTarget target, String connectConfig, Boolean hasStoredPassword)
    {
        return new EtlTargetView(
            target.getId(),
            target.getCode(),
            target.getName(),
            target.getTargetType(),
            connectConfig,
            target.getWriterTemplateKey(),
            target.getEnabled(),
            target.getIsDefault(),
            target.getRemark(),
            hasStoredPassword);
    }
}
