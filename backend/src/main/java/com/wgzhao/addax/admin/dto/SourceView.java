package com.wgzhao.addax.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.wgzhao.addax.admin.model.EtlSource;
import lombok.Data;
import org.springframework.beans.BeanUtils;
import tools.jackson.databind.JsonNode;

import java.time.LocalTime;

/**
 * Response shape of {@code /sources}.
 *
 * <p>Per ADR-0020 and ADR-0025, passwords and {@code PASS_SENTINEL} are never returned in any
 * response. {@code hasStoredPassword} is exposed only to {@code admin} or users with {@code OPERATE}
 * permission on this source, and omitted for all other roles.</p>
 */
@Data
public class SourceView
{
    private int id;
    private String name;
    private String url;
    private String username;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean hasStoredPassword;
    private LocalTime startAt;
    private String calendar;
    private String prerequisite;
    private String preScript;
    private String remark;
    private boolean enabled;
    private Integer maxConcurrency;
    private String dbType;
    private JsonNode connectConfig;
    private JsonNode insightConfig;
    private Long tableCount;
    private Long validTableCount;

    public static SourceView of(EtlSource source, boolean operational)
    {
        SourceView view = new SourceView();
        BeanUtils.copyProperties(source, view);
        if (operational) {
            view.setHasStoredPassword(source.getPass() != null && !source.getPass().isEmpty());
        }
        else {
            view.setHasStoredPassword(null);
            view.setUsername(null);
            view.setPrerequisite(null);
            view.setPreScript(null);
            view.setConnectConfig(null);
        }
        return view;
    }
}
