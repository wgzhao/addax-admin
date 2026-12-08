package com.wgzhao.addax.admin.service.impl;

import com.wgzhao.addax.admin.common.TargetOptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HdfsTargetAdapterTest
{
    @Test
    void removesPartitionColumnRepeatedInTheDescribeColumnSection()
    {
        var description = HdfsTargetAdapter.parseHiveDescription(List.of(
            row("id", "decimal(19,0)", ""),
            row("update_time", "string", "更新时间"),
            // Hive's JDBC driver repeats partition columns before the separator row.
            row("logdate", "string", ""),
            row("", null, null),
            row("# Partition Information", null, null),
            row("# col_name", "data_type", "comment"),
            row("logdate", "string", "")
        ));

        assertEquals(List.of("id", "update_time"), List.copyOf(description.columns().keySet()));
        assertEquals(List.of("logdate"), description.partitions().stream()
            .map(partition -> partition.name())
            .toList());
    }

    @Test
    void escapesQuotesBackslashesBracesNewlinesAndNullInCreateTableComment()
    {
        String ddl = HdfsTargetAdapter.buildCreateTableSql(
            "ods",
            "orders",
            List.of("`id` bigint"),
            "O'Reilly \\ {0}\nline2",
            List.of(new TargetOptions.HdfsPartitionBinding("logdate", "BIZ_DATE", "yyyyMMdd", null)),
            "ORC",
            "/ods",
            "ZLIB"
        );

        assertTrue(ddl.contains(") comment 'O\\'Reilly \\\\ {0} line2'"));
        assertTrue(ddl.contains("partitioned by ( `logdate` string )"));
        assertTrue(ddl.contains("location '/ods/ods/orders'"));

        String nullCommentDdl = HdfsTargetAdapter.buildCreateTableSql(
            "ods", "orders", List.of("`id` bigint"), null, List.of(), "ORC", "/ods", "ZLIB");
        assertTrue(nullCommentDdl.contains(") comment ''"));
        assertFalse(nullCommentDdl.contains("comment 'null'"));
    }

    private static HdfsTargetAdapter.HiveDescriptionRow row(
        String name, String type, String comment)
    {
        return new HdfsTargetAdapter.HiveDescriptionRow(name, type, comment);
    }
}
