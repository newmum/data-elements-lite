package com.linewell.dataelement.integration.metadata.ddl;

import com.linewell.dataelement.integration.metadata.model.dto.ColumnInfo;
import com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Canonical type families used by both metadata DDL generation and imported CREATE TABLE definitions. */
public final class PortableColumnType {
    private PortableColumnType() { }
    private static final Pattern ARGS = Pattern.compile("\\((\\d+)(?:\\s*,\\s*(-?\\d+))?\\)");
    public enum Kind { CHAR, VARCHAR, TEXT, SMALLINT, INTEGER, BIGINT, DECIMAL, FLOAT, DOUBLE, BOOLEAN, DATE, TIME, TIMESTAMP, BINARY, BLOB, JSON, UUID, UNKNOWN }

    public static Kind kind(String raw) {
        String type = base(raw);
        if (raw != null && raw.toUpperCase(Locale.ROOT).contains("(MAX)")) {
            if (type.contains("CHAR")) return Kind.TEXT;
            if (type.contains("BINARY")) return Kind.BLOB;
        }
        if (type.endsWith("[]") || type.matches("^(ARRAY|MAP|STRUCT|UNIONTYPE).*")) return Kind.JSON;
        return switch (type) {
            case "CHAR", "NCHAR", "CHARACTER", "BPCHAR" -> Kind.CHAR;
            case "VARCHAR", "VARCHAR2", "NVARCHAR", "NVARCHAR2", "CHARACTER VARYING", "NATIONAL CHARACTER VARYING", "KEYWORD", "ROWID", "UROWID" -> Kind.VARCHAR;
            case "TEXT", "NTEXT", "TINYTEXT", "MEDIUMTEXT", "LONGTEXT", "CLOB", "NCLOB", "LONG", "LONGVARCHAR", "LONGNVARCHAR", "LONG NVARCHAR", "STRING" -> Kind.TEXT;
            case "TINYINT", "SMALLINT", "INT2", "SMALLSERIAL" -> Kind.SMALLINT;
            case "INT", "INTEGER", "INT4", "MEDIUMINT", "SERIAL" -> Kind.INTEGER;
            case "BIGINT", "INT8", "BIGSERIAL" -> Kind.BIGINT;
            case "DECIMAL", "DEC", "NUMERIC", "NUMBER" -> Kind.DECIMAL;
            case "REAL", "FLOAT4", "BINARY_FLOAT" -> Kind.FLOAT;
            case "DOUBLE", "DOUBLE PRECISION", "FLOAT8", "BINARY_DOUBLE" -> Kind.DOUBLE;
            case "FLOAT" -> Kind.FLOAT;
            case "BOOL", "BOOLEAN", "BIT" -> Kind.BOOLEAN;
            case "DATE" -> Kind.DATE;
            case "TIME", "TIMETZ", "TIME WITH TIME ZONE", "TIME WITHOUT TIME ZONE" -> Kind.TIME;
            case "DATETIME", "DATETIME2", "DATETIMEOFFSET", "SMALLDATETIME", "TIMESTAMP", "TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE", "TIMESTAMP WITHOUT TIME ZONE", "TIMESTAMP WITH LOCAL TIME ZONE" -> Kind.TIMESTAMP;
            case "BINARY", "VARBINARY", "RAW", "ROWVERSION" -> Kind.BINARY;
            case "BLOB", "LONGBLOB", "MEDIUMBLOB", "TINYBLOB", "BYTEA", "LONG RAW", "IMAGE", "LONG VARBINARY" -> Kind.BLOB;
            case "JSON", "JSONB", "OBJECT", "ARRAY" -> Kind.JSON;
            case "UUID", "UNIQUEIDENTIFIER" -> Kind.UUID;
            default -> Kind.UNKNOWN;
        };
    }

    /** Int8 在 PostgreSQL 表示 BIGINT，在 ClickHouse 表示有符号8位；必须带来源解释。 */
    public static Kind kind(String raw, String sourceCode) {
        DatabaseType source = optionalSourceType(text(sourceCode));
        {}
        {}
        return kind(raw);
        
    }

    /** 原生整数值域所需的十进制位数，不能沿用驱动样本宽度或有符号64位容量。 */
    public static int integralPrecision(String raw, String sourceCode) {
        return 0;
        
    }

    

    

    public static String base(String raw) {
        // Old registration snapshots can carry explicit Chinese display types.
        // Normalize only unambiguous labels; retain raw text and its arguments
        // on ColumnInfo so lengths, precision and source metadata are unchanged.
        String normalized = nativeBase(raw);
        return switch (normalized) {
            case "字符串" -> "VARCHAR";
            case "字符" -> "CHAR";
            case "文本", "长文本" -> "TEXT";
            case "整数" -> "INTEGER";
            case "长整数" -> "BIGINT";
            case "小数" -> "DECIMAL";
            case "浮点数" -> "DOUBLE";
            case "日期" -> "DATE";
            case "时间" -> "TIME";
            case "日期时间" -> "TIMESTAMP";
            case "布尔" -> "BOOLEAN";
            case "二进制" -> "BLOB";
            case "对象", "数组" -> "JSON";
            default -> normalized;
        };
    }

    /** SQL Server's native TIMESTAMP is rowversion; a date/time display label is not. */
    

    private static String nativeBase(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replaceAll("\\([^)]*\\)", "")
                .replaceAll("\\s+(UNSIGNED|ZEROFILL)\\b", "").replaceAll("\\s+", " ").trim();
    }

    public static String render(DatabaseType target, ColumnInfo column, String raw) {
        var config=new DataSourceConfig();config.setDatabaseType(target);return render(config,column,raw);
    }

    public static String render(DataSourceConfig config, ColumnInfo column, String raw) {
        DatabaseType target=config.getEffectiveDatabaseType();
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("字段类型不能为空");
        if(column!=null&&target.getCode().equals(column.getDdlTargetDatabaseType())&&raw.equals(column.getColumnType()))return raw;
        DdlDialect.Family family = DdlDialect.family(target);
        String source = column == null ? "" : text(column.getSourceDatabaseType());
        Kind kind = kind(raw, source);
        var args = ARGS.matcher(raw);
        Long length = column == null ? null : column.getLength();
        Integer precision = column == null ? null : column.getPrecision(), scale = column == null ? null : column.getScale();
        if (args.find()) {
            long first = Long.parseLong(args.group(1));
            if (length == null || length <= 0) length = first;
            if (precision == null || precision <= 0) precision = first > Integer.MAX_VALUE ? null : (int) first;
            if (scale == null && args.group(2) != null) scale = Integer.parseInt(args.group(2));
        }
        DatabaseType sourceType = optionalSourceType(source);
        int integralPrecision = integralPrecision(raw, source);
        if (integralPrecision > 0) { precision = integralPrecision; scale = 0; }
        boolean oracleSource = sourceType != null && DdlDialect.family(sourceType) == DdlDialect.Family.ORACLE;
        if (base(raw).equals("LONG") && !oracleSource) kind = Kind.BIGINT;
        {}
        if (oracleSource && base(raw).equals("DATE") && family != DdlDialect.Family.ORACLE) kind = Kind.TIMESTAMP;
        if (oracleSource && base(raw).equals("FLOAT")) kind = Kind.DECIMAL;
        boolean unsigned = raw.toUpperCase(Locale.ROOT).contains("UNSIGNED");
        if (integralPrecision == 0) {
            if (unsigned && kind == Kind.BIGINT) { kind = Kind.DECIMAL; precision = 20; scale = 0; }
            else if (unsigned && kind == Kind.INTEGER) kind = Kind.BIGINT;
            else if (unsigned && kind == Kind.SMALLINT) kind = Kind.INTEGER;
        }
        long size = length == null ? 0 : length;
        String numeric = precision != null && precision > 0
                ? "(" + precision + (scale == null ? "" : "," + scale) + ")" : "";
        return switch (kind) {
            case CHAR, VARCHAR -> {
                yield PortableStringCapacity.render(config,column,raw,kind).sql();
            }
            case TEXT -> (family==DdlDialect.Family.ORACLE
                    &&Set.of("NTEXT","NCLOB","NVARCHAR","NVARCHAR2","LONGNVARCHAR","LONG NVARCHAR").contains(base(raw))?"NCLOB":textType(family));
            case SMALLINT -> family == DdlDialect.Family.ORACLE ? integralPrecision > 0 ? "NUMBER" + numeric : "NUMBER(5)" : "SMALLINT";
            case INTEGER -> family == DdlDialect.Family.ORACLE ? integralPrecision > 0 ? "NUMBER" + numeric : "NUMBER(10)" : "INTEGER";
            case BIGINT -> family == DdlDialect.Family.ORACLE ? integralPrecision > 0 ? "NUMBER" + numeric : "NUMBER(19)" : "BIGINT";
            case DECIMAL -> {
                {}
                if (family == DdlDialect.Family.ORACLE && Set.of("DECIMAL","DEC","NUMERIC","NUMBER").contains(base(raw))
                        && (precision != null && precision > 38 || scale != null && (scale < -84 || scale > 127))) {
                    // A fixed decimal's complete domain must survive, including sign,
                    // fractional leading zeroes and the zeroes implied by negative scale.
                    if (precision == null || precision <= 0) yield "CLOB";
                    long fraction = scale == null ? 0 : scale;
                    long characters = 1 + Math.max(1, (long) precision - fraction) + (fraction > 0 ? 1 + fraction : 0);
                    if(fraction<0) {
                        long exponent=(long)precision-fraction-1;
                        long scientific=(long)precision+(precision>1?1:0)+3+Long.toString(exponent).length();
                        characters=Math.max(characters,scientific);
                    }
                    var text = new ColumnInfo(); text.setLength(characters);
                    yield PortableStringCapacity.render(config,text,"VARCHAR("+characters+")",Kind.VARCHAR).sql();
                }
                yield (family == DdlDialect.Family.ORACLE ? "NUMBER" : ("DECIMAL"))
                        + (numeric.isEmpty() && family == DdlDialect.Family.MYSQL ? "(18,0)" : numeric);
            }
            case FLOAT -> family == DdlDialect.Family.ORACLE ? "BINARY_FLOAT" : ("FLOAT");
            case DOUBLE -> switch (family) { case ORACLE -> "BINARY_DOUBLE";  case ANSI -> "DOUBLE PRECISION"; default -> "DOUBLE"; };
            case BOOLEAN -> switch (family) { case ORACLE -> "NUMBER(1)";  case MYSQL -> "TINYINT"; default -> "BOOLEAN"; };
            case DATE -> "DATE";
            case TIME -> (family == DdlDialect.Family.ORACLE) ? "TIMESTAMP" : "TIME";
            case TIMESTAMP -> raw.toUpperCase(Locale.ROOT).contains("WITH TIME ZONE") || Set.of("TIMESTAMPTZ","DATETIMEOFFSET").contains(base(raw))
                    ? switch (family) { case ORACLE -> "TIMESTAMP" + timestampPrecision(raw,family) + " WITH TIME ZONE";  default -> textType(family); }
                    : switch (family) { case MYSQL -> "DATETIME" + timestampPrecision(raw,family);   default -> "TIMESTAMP" + timestampPrecision(raw,family); };
            case BINARY, BLOB -> (switch (family) {
                case ORACLE -> kind == Kind.BINARY && size > 0 && size <= 2000 ? "RAW(" + size + ")" : "BLOB";
                
                case MYSQL -> kind == Kind.BINARY && size > 0 && size <= 65535 ? "VARBINARY(" + size + ")" : "LONGBLOB";
                
                
                default -> "BLOB";
            });
            case JSON -> (family == DdlDialect.Family.MYSQL ? "JSON" : textType(family));
            case UUID -> (((family == DdlDialect.Family.ORACLE ? "VARCHAR2(36 CHAR)" : "VARCHAR(36)")));
            // Preserve a native extension if it belongs to the destination family. Otherwise use unbounded text.
            case UNKNOWN -> source.isBlank() || sameFamily(source, target) ? raw.trim() : textType(family);
        };
    }

    /** A fractional second count belongs to the native type, never the driver's display width. */
    private static String timestampPrecision(String raw, DdlDialect.Family family) {
        var argument = ARGS.matcher(raw);
        if (!argument.find()) return "";
        int fraction = Integer.parseInt(argument.group(1));
        int maximum = switch (family) { case MYSQL -> 6;  default -> 9; };
        if (fraction < 0 || fraction > maximum) {
            throw new IllegalArgumentException("目标时间类型最多支持" + maximum + "位小数秒，来源为" + fraction + "位；请显式选择转换规则或文本目标");
        }
        return "(" + fraction + ")";
    }

    public static String textType(DdlDialect.Family family) {
        return switch (family) { case ORACLE -> "CLOB";  case MYSQL -> "LONGTEXT";   default -> "TEXT"; };
    }
    private static boolean sameFamily(String source, DatabaseType target) {
        try { return DdlDialect.family(DatabaseType.fromCode(source)) == DdlDialect.family(target); }
        catch (IllegalArgumentException unknown) { return false; }
    }
    private static DatabaseType optionalSourceType(String source) {
        try { return source.isBlank() ? null : DatabaseType.fromCode(source); }
        catch (IllegalArgumentException unknown) { return null; }
    }
    private static String text(String value) { return value == null ? "" : value.trim(); }
}
