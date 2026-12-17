package com.wgzhao.addax.admin.utils;

import com.wgzhao.addax.admin.common.DorisTableOptions;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.DorisDdlException;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.PlannedColumn;
import com.wgzhao.addax.admin.utils.DorisDdlUtil.TablePlan;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DorisDdlUtilTest
{
    @Test
    void renderTypeWidensUnsignedIntegersHandlesVarcharCapAndRejectsUnsupportedTypes()
    {
        assertEquals("bigint", DorisDdlUtil.renderType("int unsigned", 0, 0, 0));
        assertEquals("largeint", DorisDdlUtil.renderType("bigint unsigned", 0, 0, 0));
        assertEquals("int", DorisDdlUtil.renderType("smallint unsigned", 0, 0, 0));
        assertEquals("smallint", DorisDdlUtil.renderType("tinyint unsigned", 0, 0, 0));

        assertEquals("varchar(16383)", DorisDdlUtil.renderType("varchar", 16383, 0, 0));
        assertEquals("string", DorisDdlUtil.renderType("varchar", 16384, 0, 0));
        assertEquals("string", DorisDdlUtil.renderType("text", 0, 0, 0));
        assertEquals("datetime(6)", DorisDdlUtil.renderType("timestamp", 0, 0, 9));
        assertEquals("datetime", DorisDdlUtil.renderType("timestamp", 0, 0, 0));
        assertEquals("decimal(18,4)", DorisDdlUtil.renderType("decimal", 0, 18, 4));

        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.renderType("decimal", 0, 39, 2));
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.renderType("time", 0, 0, 0));
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.renderType("blob", 0, 0, 0));
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.renderType("geometry", 0, 0, 0));
    }

    @Test
    void normalizeProvidedTypeAndCanonicalTypeStripDisplayWidthsAndMapV2Aliases()
    {
        assertEquals("int", DorisDdlUtil.normalizeProvidedType("INT(11)"));
        assertEquals("tinyint", DorisDdlUtil.normalizeProvidedType("tinyint(1)"));
        assertEquals("boolean", DorisDdlUtil.normalizeProvidedType("bool"));
        assertEquals("datetime(3)", DorisDdlUtil.normalizeProvidedType("timestamp(3)"));
        assertEquals("string", DorisDdlUtil.normalizeProvidedType("longtext"));
        assertNull(DorisDdlUtil.normalizeProvidedType("int; drop table x"));
        assertNull(DorisDdlUtil.normalizeProvidedType("varbinary(64)"));

        assertEquals("datetime", DorisDdlUtil.canonicalType("DATETIMEV2(0)"));
        assertEquals("datetime(3)", DorisDdlUtil.canonicalType("datetimev2(3)"));
        assertEquals("date", DorisDdlUtil.canonicalType("datev2"));
        assertEquals("decimal(18,2)", DorisDdlUtil.canonicalType("DECIMALV3(18, 2)"));
        assertEquals("string", DorisDdlUtil.canonicalType("text"));
        assertEquals("int", DorisDdlUtil.canonicalType("int(11)"));
    }

    @Test
    void planTableAutoSelectsUniqueForSourceKeysAndOrdersKeysFirst()
    {
        List<PlannedColumn> cols = List.of(
            new PlannedColumn("amount", "decimal(12,2)", true, false, "order's amount", null),
            new PlannedColumn("id", "bigint", false, true, "pk", null),
            new PlannedColumn("biz_date", "date", false, false, null, null)
        );
        DorisTableOptions options = new DorisTableOptions(
            DorisTableOptions.AUTO, List.of(), DorisTableOptions.HASH, List.of(), "8",
            3, DorisTableOptions.DYNAMIC, "biz_date", -30, 3, "p");

        TablePlan plan = DorisDdlUtil.planTable("ods", "orders", cols, options, "daily's orders");

        assertEquals(DorisTableOptions.UNIQUE, plan.keyModel());
        // Dynamic partition column is prepended to key columns when not already a key.
        assertEquals(List.of("biz_date", "id"), plan.keyColumns());
        assertEquals(List.of("biz_date", "id", "amount"),
            plan.orderedColumns().stream().map(PlannedColumn::name).toList());
        assertTrue(plan.ddl().contains("UNIQUE KEY(`biz_date`, `id`)"));
        assertTrue(plan.ddl().contains("PARTITION BY RANGE(`biz_date`) ()"));
        assertTrue(plan.ddl().contains("DISTRIBUTED BY HASH(`biz_date`, `id`) BUCKETS 8"));
        assertTrue(plan.ddl().contains("\"replication_num\" = \"3\""));
        assertTrue(plan.ddl().contains("\"dynamic_partition.create_history_partition\" = \"true\""));
        assertTrue(plan.ddl().contains("COMMENT 'daily''s orders'"));
        assertTrue(plan.ddl().contains("COMMENT 'order''s amount'"));
    }

    @Test
    void planTableAutoWithPartitionOnlyFallsBackToDuplicateInsteadOfCollapsingRows()
    {
        List<PlannedColumn> cols = List.of(
            new PlannedColumn("biz_date", "date", false, false, null, null),
            new PlannedColumn("payload", "string", true, false, null, null)
        );
        DorisTableOptions options = new DorisTableOptions(
            DorisTableOptions.AUTO, List.of(), DorisTableOptions.HASH, List.of(), "4",
            null, DorisTableOptions.DYNAMIC, "biz_date", -7, 1, "p");

        TablePlan plan = DorisDdlUtil.planTable("ods", "events", cols, options, null);

        assertEquals(DorisTableOptions.DUPLICATE, plan.keyModel());
        assertEquals(List.of("biz_date"), plan.keyColumns());
    }

    @Test
    void planTableRandomDistributionConvertsAutoBucketsAndWarnsOnNullableKey()
    {
        List<PlannedColumn> cols = List.of(
            new PlannedColumn("event_id", "bigint", true, false, null, null),
            new PlannedColumn("msg", "string", true, false, null, null)
        );
        DorisTableOptions options = new DorisTableOptions(
            DorisTableOptions.DUPLICATE, List.of(), DorisTableOptions.RANDOM, List.of(), DorisTableOptions.AUTO,
            null, DorisTableOptions.NONE, null, -30, 3, "p");

        TablePlan plan = DorisDdlUtil.planTable("ods", "logs", cols, options, null);

        assertTrue(plan.ddl().contains("DISTRIBUTED BY RANDOM BUCKETS 10"));
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("RANDOM 分桶不支持 AUTO")));
        assertTrue(plan.warnings().stream().anyMatch(w -> w.contains("按 NOT NULL 创建")));
    }

    @Test
    void planTableRejectsInvalidModelsKeyTypesDuplicateNamesAndDistributionMismatches()
    {
        List<PlannedColumn> noSourceKey = List.of(
            new PlannedColumn("id", "bigint", false, false, null, null),
            new PlannedColumn("body", "string", true, false, null, null)
        );

        // AGGREGATE is unsupported for managed tables.
        DorisTableOptions aggOpts = new DorisTableOptions(
            DorisTableOptions.AGGREGATE, List.of(), DorisTableOptions.HASH, List.of(), "4",
            null, DorisTableOptions.NONE, null, -30, 3, "p");
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.planTable("ods", "t", noSourceKey, aggOpts, null));

        // UNIQUE without source or explicit keys is rejected.
        DorisTableOptions uniqueNoKey = new DorisTableOptions(
            DorisTableOptions.UNIQUE, List.of(), DorisTableOptions.HASH, List.of(), "4",
            null, DorisTableOptions.NONE, null, -30, 3, "p");
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.planTable("ods", "t", noSourceKey, uniqueNoKey, null));

        // STRING cannot be a Doris key column.
        DorisTableOptions stringKey = new DorisTableOptions(
            DorisTableOptions.UNIQUE, List.of("body"), DorisTableOptions.HASH, List.of(), "4",
            null, DorisTableOptions.NONE, null, -30, 3, "p");
        DorisDdlException badKeyEx = assertThrows(DorisDdlException.class,
            () -> DorisDdlUtil.planTable("ods", "t", noSourceKey, stringKey, null));
        assertEquals("body", badKeyEx.column());
        assertFalse(DorisDdlUtil.isKeyType("string"));
        assertFalse(DorisDdlUtil.isKeyType("double"));
        assertFalse(DorisDdlUtil.isKeyType("json"));

        // Case-insensitive duplicate column names are rejected.
        List<PlannedColumn> dupCols = List.of(
            new PlannedColumn("Id", "bigint", false, true, null, null),
            new PlannedColumn("id", "bigint", false, false, null, null)
        );
        assertThrows(DorisDdlException.class,
            () -> DorisDdlUtil.planTable("ods", "t", dupCols, DorisTableOptions.defaults(), null));

        // HASH distribution column must be a key column.
        DorisTableOptions badHash = new DorisTableOptions(
            DorisTableOptions.UNIQUE, List.of("id"), DorisTableOptions.HASH, List.of("body"), "4",
            null, DorisTableOptions.NONE, null, -30, 3, "p");
        assertThrows(DorisDdlException.class, () -> DorisDdlUtil.planTable("ods", "t", noSourceKey, badHash, null));
    }
}
