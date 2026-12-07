package com.wgzhao.addax.admin.utils;

import java.util.Locale;

/**
 * Canonical column type classification shared by {@link RdbmsDdlUtil} and {@link DorisDdlUtil}.
 *
 * <p>Normalizing source SQL/JDBC type spellings into one canonical enum keeps both RDBMS and Doris
 * DDL renderers aligned on aliases and modifiers (such as {@code unsigned} / {@code zerofill} and
 * Doris V2/V3 names).</p>
 */
public enum SqlColumnKind
{
    STRING, TEXT, INTEGER, BIGINT, SMALLINT, TINYINT, BOOLEAN,
    DECIMAL, FLOAT, DOUBLE, DATE, TIME, TIMESTAMP, TIMESTAMPTZ,
    BINARY, JSON, RAW;

    /**
     * Normalize a raw SQL type expression: lowercase, collapse whitespace, strip length/precision
     * parameters and MySQL display modifiers ({@code unsigned} / {@code zerofill}).
     */
    public static String baseName(String sourceType)
    {
        if (sourceType == null) {
            return "";
        }
        String t = sourceType.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+", " ");
        int paren = t.indexOf('(');
        if (paren > 0) {
            t = t.substring(0, paren).trim();
        }
        return t.replace(" unsigned", "").replace(" zerofill", "").trim();
    }

    public static SqlColumnKind of(String sourceType)
    {
        String base = baseName(sourceType);
        if (base.isEmpty()) {
            return TEXT;
        }
        return switch (base) {
            case "char", "nchar", "character", "varchar", "varchar2", "nvarchar", "nvarchar2",
                 "character varying", "char varying", "bpchar", "string", "uuid", "uniqueidentifier",
                 "enum", "set" -> STRING;
            case "text", "tinytext", "mediumtext", "longtext", "clob", "nclob", "ntext",
                 "long", "longvarchar", "long varchar" -> TEXT;
            case "int", "integer", "int4", "mediumint", "serial", "serial4", "year" -> INTEGER;
            case "bigint", "int8", "largeint", "bigserial", "serial8" -> BIGINT;
            case "smallint", "int2", "smallserial", "serial2" -> SMALLINT;
            case "tinyint", "bit" -> TINYINT;
            case "bool", "boolean" -> BOOLEAN;
            case "decimal", "numeric", "number", "dec", "fixed", "money", "smallmoney",
                 "decimalv3" -> DECIMAL;
            case "float", "real", "float4", "binary_float" -> FLOAT;
            case "double", "double precision", "float8", "binary_double" -> DOUBLE;
            case "date", "datev2" -> DATE;
            case "time", "timetz", "time without time zone", "time with time zone" -> TIME;
            case "datetime", "smalldatetime", "timestamp", "timestamp without time zone",
                 "datetimev2" -> TIMESTAMP;
            case "timestamptz", "timestamp with time zone" -> TIMESTAMPTZ;
            case "binary", "varbinary", "blob", "longblob", "mediumblob", "tinyblob", "bytea",
                 "image", "raw" -> BINARY;
            case "json", "jsonb" -> JSON;
            default -> RAW;
        };
    }

    /**
     * Flatten whitespace and escape single quotes for SQL comment string literals.
     */
    public static String escapeSqlLiteral(String value)
    {
        return value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim().replace("'", "''");
    }
}
