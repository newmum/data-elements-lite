package com.linewell.dataelement.magic.module;

import com.linewell.dataelement.platform.persistence.jdbc.JdbcValueNormalizer;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcMetadataScope;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.magicapi.modules.db.BoundSql;
import org.ssssssss.magicapi.modules.db.dialect.Dialect;
import org.ssssssss.magicapi.modules.db.dialect.DialectAdapter;
import org.ssssssss.script.annotation.Comment;

/** Magic 单表接口不支持的单库联查与分页。查询形态由结构化运算构成，值统一绑定。 */
@Component
@MagicModule("tableRead")
public class StructuredTableReadMagicModule {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final int MAX_IN_VALUES = 1000;
    private static final int MAX_TEXT_PREFIX_LENGTH = 1000;
    private static final int DAMENG_SEARCH_CHUNK_SIZE = 8000;
    private static final String JSON_STRING = "\"(?:[^\"\\\\\\x01-\\x1f]|\\\\[\"\\\\/bfnrt])*\"";
    private static final String JSON_SPACE = "\\x09\\x0a\\x0d ";
    private static final String STRICT_JSON_TOKENS = "(?c)^(?:[" + JSON_SPACE + "{}\\[\\]:]|,(?![" + JSON_SPACE
            + "]*[}\\]])|" + JSON_STRING + "|(?:true|false|null|-?(?:0|[1-9][0-9]{0,17})(?:[.][0-9]{1,18})?)"
            + "(?=$|[" + JSON_SPACE + ",}\\]]))*$";
    private static final String JAVA_TRIM_CHARACTERS = java.util.stream.IntStream.rangeClosed(1, 32)
            .mapToObj(value -> "CHR(" + value + ")").collect(Collectors.joining(" || "));
    private static final DialectAdapter DIALECTS = new DialectAdapter();
    private final JdbcTemplate jdbc;

    public StructuredTableReadMagicModule(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Comment("从当前单库创建只读查询；对象范围由调用方Magic按会话角色校验")
    public Query from(String table, String alias) {

        return new Query(jdbc, name(table), name(alias));
    }



    @Comment("兼容框架查询入口，使用同一连接池；对象授权由调用方Magic校验")
    public Query controlFrom(String table, String alias) {
        return new Query(jdbc, name(table), name(alias));
    }



    @Comment("一次读取当前连接库和模式的列元数据，仅返回声明的至多32张表；不读取业务记录")
    public Map<String, List<String>> schema(List<String> tables) {

        if (tables == null || tables.isEmpty() || tables.size() > 32) {
            throw new IllegalArgumentException("结构化元数据需要1至32张表");
        }
        var requested = new LinkedHashMap<String, List<String>>();
        for (String table : tables) requested.put(name(table).toLowerCase(Locale.ROOT), new ArrayList<>());
        return jdbc.execute((ConnectionCallback<Map<String, List<String>>>) connection -> {

            String catalog = JdbcMetadataScope.catalog(connection);
            String schema = JdbcMetadataScope.schema(connection, Map.of(), null);
            var metadata = connection.getMetaData();
            // Oracle/Dameng expose owners as schemas; a connection's incidental catalog is not a table catalog.
            if (schema != null && !metadata.supportsCatalogsInTableDefinitions()) catalog = null;
            if (catalog == null && schema == null) throw new IllegalStateException("无法确认当前元数据范围");
            String escape = metadata.getSearchStringEscape();
            String schemaPattern = schema;
            if (schema != null && escape != null && !escape.isEmpty()) {
                schemaPattern = schema.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
            }
            try (ResultSet columns = metadata.getColumns(catalog, schemaPattern, "%", "%")) {
                int visited = 0;
                while (columns.next()) {
                    if (++visited > 100_000) throw new IllegalStateException("当前元数据超出安全读取范围");
                    if (catalog != null && !catalog.equals(columns.getString("TABLE_CAT"))
                            || schema != null && !schema.equals(columns.getString("TABLE_SCHEM"))) continue;
                    String table = columns.getString("TABLE_NAME");
                    var selected = table == null ? null : requested.get(table.toLowerCase(Locale.ROOT));
                    if (selected != null) selected.add(columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            var result = new LinkedHashMap<String, List<String>>();
            // MagicScript invokes public collection implementations through reflection on Java 21.
            requested.forEach((table, columns) -> result.put(table, new ArrayList<>(columns)));
            return result;
        });
    }



    @Comment("一次租户绑定的零行查询读取指定列的物理文本容量，不读取记录；容量单位为字节或Unicode字符")
    public Map<String, Object> columnCapacity(String table, String column) {

        String selectedTable = name(table), selectedColumn = name(column);
        return jdbc.execute((ConnectionCallback<Map<String, Object>>) connection -> {

            String quote = connection.getMetaData().getIdentifierQuoteString().trim();
            String sql = "SELECT " + quote + selectedColumn + quote + " FROM " + quote + selectedTable
                    + quote + " WHERE 1 = 0";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(15);
                try (ResultSet rows = statement.executeQuery()) {
                    var metadata = rows.getMetaData();
                    String type = metadata.getColumnTypeName(1).toLowerCase(Locale.ROOT);
                    long capacity = switch (type) {
                        // Connector/J reports TEXT precision in characters, but MySQL enforces native bytes.
                        case "tinytext" -> 255L;
                        case "text" -> 65535L;
                        case "mediumtext" -> 16777215L;
                        case "longtext" -> 4294967295L;
                        default -> metadata.getPrecision(1);
                    };
                    var result = new LinkedHashMap<String, Object>();
                    result.put("type", type);
                    result.put("capacity", capacity);
                    result.put("byteLimited", List.of("tinytext", "text", "mediumtext", "longtext").contains(type));
                    return result;
                }
            }
        });
    }

    public record JsonArrayField(String column, String property, int textWidth) {
        public JsonArrayField {
            name(column);
            name(property);
            if (textWidth < 0 || textWidth > 4000 || "tenant_id".equalsIgnoreCase(column)) {
                throw new IllegalArgumentException("结构化 JSON 投影列无效");
            }
        }
    }

    public JsonArrayField jsonStringField(String column, String property, int width) {
        if (width < 1) throw new IllegalArgumentException("结构化 JSON 文本列需要长度");
        return new JsonArrayField(column, property, width);
    }

    public JsonArrayField jsonLongField(String column, String property) {
        return new JsonArrayField(column, property, 0);
    }

    @Comment("从绑定的 JSON 对象数组读取声明的标量列，支持数据库内过滤、排序和分页")
    public Query fromJsonArray(String document, String alias, List<JsonArrayField> fields) {

        if (fields.isEmpty() || fields.size() > 32 || fields.stream().map(field -> field.column().toLowerCase(Locale.ROOT))
                .distinct().count() != fields.size()) {
            throw new IllegalArgumentException("结构化 JSON 投影列数或列名无效");
        }
        return new Query(jdbc, null, name(alias), null, null, null,
                new JsonRows(document == null ? "[]" : document, List.copyOf(fields)));
    }

    public Expression column(String alias, String column, String type) {
        String relation = name(alias);
        String field = name(column);
        return new Expression(context -> context.column(relation, field), Kind.valueOf(type));
    }

    public Expression currentTimestamp() {
        return new Expression(context -> "CURRENT_TIMESTAMP", Kind.TIME);
    }

    @Comment("生成绑定值或带类型的空值，供同结构投影合并；不接受SQL片段")
    public Expression literal(Object value, String type) {
        Kind kind = Kind.valueOf(type);
        if (kind == Kind.LOB || value != null && !(switch (kind) {
            case TEXT -> value instanceof String;
            case NUMBER -> value instanceof Number;
            case TIME -> value instanceof java.util.Date || value instanceof java.time.temporal.TemporalAccessor;
            default -> false;
        })) throw new IllegalArgumentException("结构化常量类型无效");
        if (value instanceof String text && text.length() > 4000) {
            throw new IllegalArgumentException("结构化文本常量最多4000字符");
        }
        return new Expression(context -> value != null ? switch (kind) {
            case TEXT -> context.mysql ? "CONCAT(" + context.parameter(value) + ", '')"
                    : "CAST(" + context.parameter(value) + " AS " + (context.postgres ? "TEXT" : "VARCHAR(4000)") + ")";
            case TIME -> "CAST(" + context.parameter(value) + " AS " + (context.mysql ? "DATETIME" : "TIMESTAMP") + ")";
            case NUMBER -> "(" + context.parameter(value) + " + 0)";
            default -> throw new IllegalArgumentException("结构化常量类型无效");
        } : switch (kind) {
            case TEXT -> context.asText("NULL");
            case NUMBER -> "CAST(NULL AS DECIMAL(38,10))";
            case TIME -> "CAST(NULL AS " + (context.mysql ? "DATETIME" : "TIMESTAMP") + ")";
            default -> throw new IllegalArgumentException("结构化空值类型无效");
        }, kind);
    }

    @Comment("合并同一当前、同结构且已投影的1至8个查询，保持数据库内筛选、计数和分页")
    public Query unionAll(String unionAlias, List<Query> branches) {
        if (branches == null || branches.isEmpty() || branches.size() > 8) {
            throw new IllegalArgumentException("结构化合并需要1至8个投影查询");
        }
        Query first = branches.get(0);
        if (first == null || first.derived == null) throw new IllegalArgumentException("合并分支必须先声明投影");
        var columns = List.copyOf(first.derived.columns().keySet());
        if (columns.size() > 64) throw new IllegalArgumentException("结构化合并最多64列");
        var captured = new ArrayList<Query>();
        for (Query branch : branches) {
            if (branch == null || branch.jdbc != jdbc
                    || branch.derived == null || !branch.derived.columns().keySet().equals(first.derived.columns().keySet())
                    || columns.stream().anyMatch(key -> branch.derived.columns().get(key).kind == Kind.LOB
                        || branch.derived.columns().get(key).kind != first.derived.columns().get(key).kind)) {
                throw new IllegalArgumentException("合并分支的数据源、租户或投影结构不一致");
            }
            captured.add(branch.snapshot());
        }
        return new Query(jdbc, null, name(unionAlias), null, null, null, null,
                new Union(List.copyOf(captured), columns));
    }

    public Expression blankAsNull(Expression term) {
        return new Expression(context -> context.oracle ? term.sql(context) : "NULLIF(" + term.sql(context) + ", '')",
                term.kind);
    }

    public Expression boundedText(Expression term) {
        return expression(context -> context.oracle ? "CAST(" + term.sql(context) + " AS VARCHAR(4000))"
                : term.sql(context));
    }

    @Comment("用当前连接的字符类型比较跨来源文本，显式保留历史定宽比较契约")
    public Expression fixedWidthText(Expression term, int width) {
        if (width < 1 || width > MAX_TEXT_PREFIX_LENGTH) {
            throw new IllegalArgumentException("结构化字符长度无效");
        }
        return expression(context -> context.asText(term.sql(context), width));
    }

    @Comment("跨表普通文本沿用合并查询的统一MySQL字符规则，兼容历史排序规则差异；其他方言保持原值")
    public Expression comparableText(Expression term) {
        if (term.kind != Kind.TEXT) throw new IllegalArgumentException("连接文本规则只支持普通文本列");
        return expression(context -> context.mysqlTextUnion
                ? "CONVERT(" + term.sql(context) + " USING utf8mb4) COLLATE utf8mb4_unicode_ci" : term.sql(context));
    }

    public Expression coalesce(List<?> values) {
        Kind resultKind = kind(values);
        Expression portable = call("COALESCE", values, resultKind);
        if (resultKind != Kind.LOB) {
            return portable;
        }
        // Dameng otherwise coerces a mixed CLOB/VARCHAR result to VARCHAR before sorting.
        var clobValues = values.stream().map(operand -> operand instanceof Expression term && term.kind == Kind.LOB
                ? term : new Expression(context -> "TO_CLOB(" + value(context, operand) + ")", Kind.LOB)).toList();
        Expression clob = call("COALESCE", clobValues, Kind.LOB);
        return new Expression(context -> (context.dameng ? clob : portable).sql(context), resultKind);
    }

    public Expression greatest(List<?> values) {
        return call("GREATEST", values, kind(values));
    }

    public Expression lower(Expression term) {
        return call("LOWER", List.of(term), term.kind);
    }

    public Expression upper(Expression term) { return call("UPPER",List.of(term),term.kind); }

    @Comment("将有界普通文本转换为精确字节键，避免平台排序规则合并大小写不同的物理标识符")
    public Expression exactTextKey(Expression term) {
        if(term.kind!=Kind.TEXT)throw new IllegalArgumentException("精确文本键只支持普通文本列");
        return new Expression(context->{
            String value=term.sql(context);
            if(context.postgres)return "UPPER(ENCODE(CONVERT_TO(CAST("+value+" AS TEXT), 'UTF8'), 'hex'))";
            if(context.oracle)return "RAWTOHEX(UTL_RAW.CAST_TO_RAW("+value+"))";
            return "HEX("+value+")";
        },Kind.TEXT);
    }

    public Expression trim(Expression term) {
        return call("TRIM", List.of(term), term.kind);
    }

    @Comment("读取当前数据库原生 LENGTH，保留方言对字符与字节的计量差异")
    public Expression textLength(Expression term) {
        if (term.kind != Kind.TEXT && term.kind != Kind.LOB) {
            throw new IllegalArgumentException("结构化长度表达式需要文本或长文本");
        }
        return call("LENGTH", List.of(term), Kind.NUMBER);
    }

    @Comment("截取去除首尾空格后的文本前缀，长文本只转换有界字符缓冲")
    public Expression trimmedTextPrefix(Expression term, int length) {
        if (term.kind != Kind.TEXT && term.kind != Kind.LOB || length < 1 || length > MAX_TEXT_PREFIX_LENGTH) {
            throw new IllegalArgumentException("结构化文本前缀参数无效");
        }
        // Some drivers size CHAR in bytes, so allow up to four bytes per output character.
        int bufferLength = length * 4;
        return expression(context -> {
            String input = term.sql(context);
            String limit = context.parameter(length);
            if (context.oracle && !context.dameng) {
                // Oracle CHAR is limited to 2000 bytes and casting an oversized CLOB raises an error.
                return "CAST(SUBSTR(TRIM(SUBSTR(" + input + ", 1, " + bufferLength
                        + ")), 1, " + limit + ") AS VARCHAR2(" + bufferLength + " BYTE))";
            }
            return "SUBSTR(TRIM(CAST(" + input + " AS CHAR(" + bufferLength + "))), 1, " + limit + ")";
        });
    }

    @Comment("拼接两个值，沿用当前数据库的空值语义并保留长文本")
    public Expression concat(Object left, Object right) {
        List<?> values = Arrays.asList(left, right);
        Kind type = values.stream().anyMatch(value -> value instanceof Expression term && term.kind == Kind.LOB)
                ? Kind.LOB : Kind.TEXT;
        Expression nativeConcat = call("CONCAT", values, type);
        if (type != Kind.LOB) {
            return nativeConcat;
        }
        return new Expression(context -> {
            if (!context.dameng) {
                return nativeConcat.sql(context);
            }
            // Dameng CONCAT can coerce a LOB to VARCHAR; the LOB operator keeps its full value and NULL rules.
            return values.stream().map(operand -> {
                String sql = value(context, operand);
                return operand instanceof Expression term && term.kind == Kind.LOB ? sql : "TO_CLOB(" + sql + ")";
            }).collect(Collectors.joining(" || ", "(", ")"));
        }, Kind.LOB);
    }

    @Comment("用分隔符拼接文本表达式，跳过数据库 NULL，保留非 NULL 空值和长文本")
    public Expression concatWs(String separator, List<Expression> terms) {
        return concatWs(separator, terms, false);
    }

    @Comment("拼接普通文本并保留支持 CONCAT_WS 的数据库的原生分隔符规则")
    public Expression concatWsNative(String separator, List<Expression> terms) {
        if (terms.stream().anyMatch(term -> term.kind != Kind.TEXT)) {
            throw new IllegalArgumentException("原生分隔符拼接必须使用普通文本表达式");
        }
        return concatWs(separator, terms, true);
    }

    private static Expression concatWs(String separator, List<Expression> terms, boolean preserveNative) {
        if (separator == null || terms.isEmpty()) {
            throw new IllegalArgumentException("结构化文本拼接参数无效");
        }
        List<Expression> values = List.copyOf(terms);
        Kind resultKind = values.stream().anyMatch(term -> term.kind == Kind.LOB) ? Kind.LOB : Kind.TEXT;
        var arguments = new ArrayList<Object>();
        arguments.add(separator);
        arguments.addAll(values);
        Expression nativeConcat = call("CONCAT_WS", arguments, resultKind);
        return new Expression(context -> context.oracle && !(preserveNative && context.dameng)
                ? concatOracleText(context, separator, values, resultKind)
                : nativeConcat.sql(context), resultKind, resultKind == Kind.LOB);
    }

    private static String concatOracleText(Render context, String separator, List<Expression> terms, Kind kind) {
        // Use CLOB concatenation from the first operand so wide inputs do not pass through a VARCHAR buffer.
        var parts = new ArrayList<String>();
        if (kind == Kind.LOB) {
            parts.add("EMPTY_CLOB()");
        }
        for (int index = 0; index < terms.size(); index++) {
            Expression term = terms.get(index);
            if (index > 0) {
                String current = term.sql(context);
                String previous = terms.subList(0, index).stream()
                        .map(value -> value.sql(context) + " IS NOT NULL")
                        .collect(Collectors.joining(" OR ", "(", ")"));
                parts.add("CASE WHEN " + current + " IS NOT NULL AND " + previous
                        + " THEN " + context.parameter(separator) + " END");
            }
            parts.add(term.sql(context));
        }
        return parts.stream().collect(Collectors.joining(" || ", "(", ")"));
    }

    public Expression replace(Expression term, String search, String replacement) {
        if (search == null || search.isEmpty() || replacement == null) {
            throw new IllegalArgumentException("结构化文本替换参数无效");
        }
        return call("REPLACE", List.of(term, search, replacement), term.kind);
    }

    @Comment("按数据库正则规则替换全部匹配，模式与替换文本均绑定")
    public Expression regexReplace(Expression term, String pattern, String replacement) {
        List<?> values = List.of(term, pattern, replacement);
        Expression nativeReplace = call("REGEXP_REPLACE", values, term.kind);
        Expression globalReplace = call("REGEXP_REPLACE", List.of(term, pattern, replacement, "g"), term.kind);
        return new Expression(context -> (context.postgres ? globalReplace : nativeReplace).sql(context), term.kind);
    }

    @Comment("将 Unix 毫秒数转换为当前数据库的时间值，保留空值")
    public Expression epochMillis(Expression term) {
        if (term.kind != Kind.NUMBER) {
            throw new IllegalArgumentException("毫秒时间转换必须使用数值表达式");
        }
        return new Expression(context -> {
            var epoch = new Timestamp(0);
            if (context.postgres) {
                return "(CAST(" + context.parameter(epoch) + " AS TIMESTAMP) + "
                        + term.sql(context) + " * INTERVAL '1 millisecond')";
            }
            if (context.oracle) {
                return "(CAST(" + context.parameter(epoch) + " AS TIMESTAMP) + NUMTODSINTERVAL("
                        + term.sql(context) + " / 1000.0, 'SECOND'))";
            }
            if (context.mysql) {
                return "TIMESTAMPADD(MICROSECOND, " + term.sql(context) + " * 1000, CAST("
                        + context.parameter(epoch) + " AS DATETIME(3)))";
            }
            throw new IllegalStateException("当前数据库缺少毫秒时间转换方言");
        }, Kind.TIME);
    }

    @Comment("按整小时调整时间列，保留空值和原精度")
    public Expression shiftHours(Expression term, int hours) {
        if (term.kind != Kind.TIME || hours < -24 || hours > 24) {
            throw new IllegalArgumentException("时间列或小时偏移无效");
        }
        return new Expression(context -> {
            if (context.mysql) {
                return "TIMESTAMPADD(HOUR, " + context.parameter(hours) + ", " + term.sql(context) + ")";
            }
            if (context.postgres) {
                return "(" + term.sql(context) + " + " + context.parameter(hours) + " * INTERVAL '1 hour')";
            }
            if (context.oracle) {
                return "(" + term.sql(context) + " + NUMTODSINTERVAL(" + context.parameter(hours) + ", 'HOUR'))";
            }
            throw new IllegalStateException("当前数据库缺少时间偏移方言");
        }, Kind.TIME);
    }

    @Comment("读取 JSON 根对象中的单个标量属性。文档为空或无效时返回空值")
    public Expression jsonText(Expression term, String key) {
        // Some dialects require a literal JSON path; only a validated single property name may enter it.
        String path = "'$." + name(key) + "'";
        return expression(context -> {
            String column = term.sql(context);
            if (context.oracle) {
                return "JSON_VALUE(" + column + ", " + path + " NULL ON EMPTY NULL ON ERROR)";
            }
            if (context.postgres && !context.legacyPostgresJson) {
                return "CASE WHEN (" + column + ") IS JSON OBJECT THEN (CAST(" + term.sql(context)
                        + " AS JSONB) ->> '" + key + "') END";
            }
            return "JSON_UNQUOTE(JSON_EXTRACT(CASE WHEN JSON_VALID(" + column + ") = 1 THEN "
                    + term.sql(context) + " END, " + path + "))";
        });
    }

    @Comment("统计 JSON 根数组的元素数量，空值、无效文档和非数组按零处理")
    public Expression jsonArrayLength(Expression document) {
        if (document.kind != Kind.TEXT && document.kind != Kind.LOB) {
            throw new IllegalArgumentException("JSON 数组计数需要文本或长文本");
        }
        return new Expression(context -> {
            String valid = document.sql(context);
            if (context.postgres && !context.legacyPostgresJson) {
                return "JSON_ARRAY_LENGTH(CAST(CASE WHEN " + valid + " IS JSON ARRAY AND SUBSTR(TRIM("
                        + document.sql(context) + "), 1, 1) = '[' THEN "
                        + document.sql(context) + " ELSE '[]' END AS JSON))";
            }
            if (context.mysql || context.dameng || context.legacyPostgresJson) {
                return "JSON_LENGTH(CASE WHEN JSON_VALID(" + valid + ") = 1 AND SUBSTR(TRIM("
                        + document.sql(context) + "), 1, 1) = '[' THEN " + document.sql(context)
                        + " ELSE '[]' END)";
            }
            throw new IllegalStateException("当前数据库缺少 JSON 根数组计数方言");
        }, Kind.NUMBER);
    }

    @Comment("精确判断JSON对象指定根属性数组是否包含任一绑定文本，无效JSON、非数组和空集合均不匹配")
    public Condition jsonArrayContainsAny(Expression document, String property, List<String> values) {
        name(property);
        if (document.kind != Kind.TEXT && document.kind != Kind.LOB || values == null || values.size() > MAX_IN_VALUES
                || values.stream().anyMatch(value -> value == null || value.length() > 4000)) {
            throw new IllegalArgumentException("JSON数组成员条件无效");
        }
        List<String> captured = List.copyOf(values);
        if (captured.isEmpty()) return new Condition(context -> "1=0");
        return new Condition(context -> {
            String raw = document.sql(context);
            if (context.legacyPostgresJson) {
                // The provisioned Kingbase compatibility functions return text and boolean.
                // Do not require newer PostgreSQL IS JSON syntax or compare a boolean to 1.
                String safe = "CASE WHEN JSON_VALID(" + raw + ")=1 THEN " + document.sql(context) + " ELSE '{}' END";
                var checks = new ArrayList<String>();
                for (String value : captured) {
                    if (!checks.isEmpty()) safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN "
                            + document.sql(context) + " ELSE '{}' END";
                    String array = "SUBSTR(TRIM(JSON_EXTRACT(" + safe + ", '$." + property + "')),1,1)='['";
                    safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN " + document.sql(context) + " ELSE '{}' END";
                    checks.add("(" + array + " AND JSON_CONTAINS(JSON_EXTRACT(" + safe + ", '$." + property
                            + "'),JSON_QUOTE(" + context.parameter(value) + ")))");
                }
                return "(" + String.join(" OR ", checks) + ")";
            }
            if (context.postgres) {
                String selected = "(CAST(CASE WHEN " + raw + " IS JSON OBJECT THEN " + document.sql(context)
                        + " ELSE '{}' END AS JSONB) -> '" + property + "')";
                String safeArray = "CASE WHEN JSONB_TYPEOF(" + selected + ")='array' THEN "
                        + "(CAST(CASE WHEN " + document.sql(context) + " IS JSON OBJECT THEN " + document.sql(context)
                        + " ELSE '{}' END AS JSONB) -> '" + property + "') ELSE CAST('[]' AS JSONB) END";
                return "EXISTS (SELECT 1 FROM JSONB_ARRAY_ELEMENTS(" + safeArray + ") member(value) WHERE "
                        + captured.stream().map(value -> "member.value = TO_JSONB(CAST(" + context.parameter(value)
                            + " AS TEXT))").collect(Collectors.joining(" OR ")) + ")";
            }
            if (context.mysql || context.dameng) {
                String safe = "CASE WHEN JSON_VALID(" + raw + ")=1 THEN " + document.sql(context) + " ELSE '{}' END";
                // Render the document separately for every occurrence so expression bindings retain SQL order.
                var checks = new ArrayList<String>();
                for (String value : captured) {
                    if (!checks.isEmpty()) safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN "
                            + document.sql(context) + " ELSE '{}' END";
                    String type = "JSON_TYPE(JSON_EXTRACT(" + safe + ", '$." + property + "')) = 'ARRAY'";
                    safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN "
                            + document.sql(context) + " ELSE '{}' END";
                    checks.add("(" + type + " AND JSON_CONTAINS(JSON_EXTRACT(" + safe + ", '$." + property
                            + "'), JSON_QUOTE(" + context.parameter(value) + ")) = 1)");
                }
                return "(" + String.join(" OR ", checks) + ")";
            }
            throw new IllegalStateException("当前数据库缺少JSON数组成员判断方言");
        });
    }

    public JsonCheck jsonNonblank(List<String> path) {
        return new JsonCheck(path, JsonTest.NONBLANK, null);
    }

    public JsonCheck jsonTextEquals(List<String> path, String expected) {
        if (expected == null) throw new IllegalArgumentException("JSON 文本比较值不能为空");
        return new JsonCheck(path, JsonTest.TEXT_EQUALS, expected);
    }

    public JsonCheck jsonTrue(List<String> path) {
        return new JsonCheck(path, JsonTest.TRUE, null);
    }

    @Comment("紧凑读取可无损判定的 JSON 对象：P 加标志及计数数组，历史或未适配文档返回 R 加原文")
    public Expression jsonProjection(Expression document, List<JsonCheck> flags, String arrayKey,
            List<List<JsonCheck>> counts) {
        if (document.kind != Kind.TEXT && document.kind != Kind.LOB || flags.isEmpty() || counts.isEmpty()
                || flags.size() + counts.size() > 16 || counts.stream().anyMatch(tests -> tests.isEmpty() || tests.size() > 4)) {
            throw new IllegalArgumentException("JSON 紧凑投影参数无效");
        }
        String array = jsonPath(name(arrayKey));
        var rootFlags = List.copyOf(flags);
        var arrayCounts = counts.stream().map(List::copyOf).toList();
        Expression original = when(isNull(document), null, concat("R", document));
        return new Expression(context -> context.kingbase ? kingbaseJsonProjection(context, document,
                array, rootFlags, arrayCounts) : original.sql(context), Kind.LOB);
    }

    private static String kingbaseJsonProjection(Render context, Expression document, String arrayPath,
            List<JsonCheck> flags, List<List<JsonCheck>> counts) {
        String input = document.sql(context);
        String tokens = context.parameter(STRICT_JSON_TOKENS);
        // Parse only the strict subset. Kingbase compatibility mode also accepts some nonstandard JSON.
        String source = "WITH source_json AS MATERIALIZED (SELECT " + input + " AS raw_json), "
                + "parsed_json AS MATERIALIZED (SELECT raw_json, CAST(CASE WHEN raw_json COLLATE \"C\" ~ " + tokens + " "
                + "THEN CASE WHEN raw_json IS JSON OBJECT WITH UNIQUE KEYS THEN raw_json END END AS JSON) AS payload "
                + "FROM source_json) ";

        String selectedArray = "JSON_EXTRACT_PATH(payload, " + arrayPath + ")";
        String rootChecks = flags.stream().map(check -> check.valid("payload")).collect(Collectors.joining(" AND "));
        String arrayChecks = counts.stream().flatMap(List::stream).map(check -> check.valid("item"))
                .distinct().collect(Collectors.joining(" AND "));
        var values = flags.stream().map(check -> "CASE WHEN " + check.matches(context, "payload")
                + " THEN 1 ELSE 0 END").collect(Collectors.toCollection(ArrayList::new));
        for (int index = 0; index < counts.size(); index++) {
            values.add("summary.count_" + index);
        }
        var aggregates = new ArrayList<String>();
        for (int index = 0; index < counts.size(); index++) {
            String predicate = counts.get(index).stream().map(check -> check.matches(context, "item"))
                    .collect(Collectors.joining(" AND "));
            aggregates.add("COUNT(CASE WHEN " + predicate + " THEN 1 END) AS count_" + index);
        }

        return "(" + source + "SELECT CASE WHEN raw_json IS NULL THEN NULL WHEN payload IS NOT NULL AND " + rootChecks
                + " AND COALESCE(JSON_TYPEOF(" + selectedArray + "), 'null') IN ('null', 'array') AND summary.valid "
                + "THEN 'P' || CAST(JSON_BUILD_ARRAY(" + String.join(", ", values) + ") AS TEXT) ELSE 'R' || raw_json END "
                + "FROM parsed_json CROSS JOIN LATERAL (SELECT COALESCE(BOOL_AND(JSON_TYPEOF(item) = 'object' AND "
                + arrayChecks + "), TRUE) AS valid, " + String.join(", ", aggregates)
                + " FROM JSON_ARRAY_ELEMENTS(CASE WHEN JSON_TYPEOF(" + selectedArray + ") = 'array' THEN "
                + selectedArray + " ELSE CAST('[]' AS JSON) END) AS json_cell(item)) AS summary)";
    }

    private static String jsonPath(String key) {
        return "'" + name(key) + "'";
    }

    private enum JsonTest { NONBLANK, TEXT_EQUALS, TRUE }

    public static final class JsonCheck {
        private final List<String> path;
        private final JsonTest test;
        private final String expected;

        private JsonCheck(List<String> path, JsonTest test, String expected) {
            if (path.isEmpty() || path.size() > 4) throw new IllegalArgumentException("JSON 投影路径无效");
            this.path = path.stream().map(StructuredTableReadMagicModule::jsonPath).toList();
            this.test = test;
            this.expected = expected;
        }

        private String selected(String object, int length, boolean text) {
            return (text ? "JSON_EXTRACT_PATH_TEXT(" : "JSON_EXTRACT_PATH(") + object + ", "
                    + String.join(", ", path.subList(0, length)) + ")";
        }

        private String valid(String object) {
            var checks = new ArrayList<String>();
            for (int length = 1; length < path.size(); length++) {
                checks.add("COALESCE(JSON_TYPEOF(" + selected(object, length, false) + "), 'null') IN ('null', 'object')");
            }
            checks.add("COALESCE(JSON_TYPEOF(" + selected(object, path.size(), false) + "), 'null') IN ('null', '"
                    + (test == JsonTest.TRUE ? "boolean" : "string") + "')");
            return String.join(" AND ", checks);
        }

        private String matches(Render context, String object) {
            String text = selected(object, path.size(), true);
            return switch (test) {
                case NONBLANK -> "LENGTH(BTRIM(" + text + ", " + JAVA_TRIM_CHARACTERS + ")) > 0";
                case TEXT_EQUALS -> "CONVERT_TO(" + text + ", 'UTF8') = CONVERT_TO(CAST("
                        + context.parameter(expected) + " AS TEXT), 'UTF8')";
                case TRUE -> "CONVERT_TO(" + text + ", 'UTF8') = CONVERT_TO('true', 'UTF8')";
            };
        }
    }

    public Expression count() {
        return new Expression(context -> "COUNT(*)", Kind.NUMBER, false, true);
    }

    @Comment("统计表达式的非空记录数，左关联未匹配的行不计入")
    public Expression count(Expression term) {
        return new Expression(context -> "COUNT(" + term.sql(context) + ")", Kind.NUMBER, false, true);
    }

    public Expression countDistinct(Expression term) {
        return new Expression(context -> "COUNT(DISTINCT " + term.sql(context) + ")", Kind.NUMBER);
    }

    public Expression countIf(Condition condition) {
        return new Expression(context -> "COUNT(CASE WHEN " + condition.sql(context) + " THEN 1 END)", Kind.NUMBER);
    }

    public Expression sum(Expression term) {
        return new Expression(context -> "SUM(" + term.sql(context) + ")", Kind.NUMBER, false, true);
    }

    public Expression max(Expression term) {
        return new Expression(context -> "MAX(" + term.sql(context) + ")", term.kind, false, true);
    }

    @Comment("数据库内计算数值表达式的平均值，保留空集合与NULL语义")
    public Expression average(Expression term) {
        if (term == null || term.kind != Kind.NUMBER) {
            throw new IllegalArgumentException("结构化平均值需要数值表达式");
        }
        return new Expression(context -> "AVG(" + term.sql(context) + ")", Kind.NUMBER, false, true);
    }

    @Comment("数值表达式四则运算，仅允许固定运算符；常量通过literal绑定，保留原生NULL与除法语义")
    public Expression numeric(Expression left, String operation, Expression right) {
        if (left == null || right == null || left.kind != Kind.NUMBER || right.kind != Kind.NUMBER) {
            throw new IllegalArgumentException("结构化运算需要两个数值表达式");
        }
        String operator = switch (operation == null ? "" : operation) {
            case "add" -> "+";
            case "subtract" -> "-";
            case "multiply" -> "*";
            case "divide" -> "/";
            default -> throw new IllegalArgumentException("不支持的结构化数值运算");
        };
        return new Expression(context -> "(" + left.sql(context) + " " + operator + " "
                + right.sql(context) + ")", Kind.NUMBER);
    }

    @Comment("数据库内取两个数值表达式最小值，保留原生NULL语义")
    public Expression least(Expression left, Expression right) {
        if (left == null || right == null || left.kind != Kind.NUMBER || right.kind != Kind.NUMBER) {
            throw new IllegalArgumentException("结构化最小值需要两个数值表达式");
        }
        return new Expression(context -> "LEAST(" + left.sql(context) + ", " + right.sql(context) + ")", Kind.NUMBER);
    }

    @Comment("在单次查询的结果行内附加 COUNT、SUM 或 MAX 窗口聚合")
    public Expression overAll(Expression aggregate) {
        if (!aggregate.windowAggregate) {
            throw new IllegalArgumentException("整组窗口仅支持 COUNT、SUM 或 MAX 聚合");
        }
        return new Expression(context -> aggregate.sql(context) + " OVER ()", aggregate.kind);
    }

    @Comment("数值列增加绑定数值，保留NULL传播；不接受SQL表达式文本")
    public Expression add(Expression term, Number value) {
        if (term == null || term.kind != Kind.NUMBER || value == null) {
            throw new IllegalArgumentException("结构化加法需要数值列和数值参数");
        }
        return new Expression(context -> "(" + term.sql(context) + " + " + context.parameter(value) + ")", Kind.NUMBER);
    }

    @Comment("按单个键表达式平面CASE取值，最多1000组；键和值常量绑定，值也可为现有表达式，保留NULL及默认值语义")
    public Expression caseByValue(Expression selector, List<?> keys, List<?> values, Expression fallback) {
        if (selector == null || selector.kind == Kind.LOB || fallback == null || keys == null || values == null
                || keys.size() != values.size() || keys.size() > MAX_IN_VALUES) {
            throw new IllegalArgumentException("结构化CASE需要有效选择键、等长有界分支和默认表达式");
        }
        if (keys.isEmpty()) return fallback;
        var matches = java.util.Collections.unmodifiableList(new ArrayList<>(keys));
        var branches = java.util.Collections.unmodifiableList(new ArrayList<>(values));
        boolean joinedClob = selector.joinedClob || fallback.joinedClob;
        boolean aggregate = selector.windowAggregate || fallback.windowAggregate;
        for (Object value : branches) {
            if (value instanceof Expression term) {
                joinedClob |= term.joinedClob;
                aggregate |= term.windowAggregate;
            }
        }
        return new Expression(context -> {
            var sql = new StringBuilder("CASE ").append(selector.sql(context));
            for (int i = 0; i < matches.size(); i++) {
                sql.append(" WHEN ").append(context.parameter(matches.get(i)))
                        .append(" THEN ").append(caseValue(context, branches.get(i)));
            }
            return sql.append(" ELSE ").append(fallback.sql(context)).append(" END").toString();
        }, fallback.kind, joinedClob, aggregate);
    }

    public Expression when(Condition condition, Object trueValue, Object falseValue) {
        Kind type = trueValue instanceof Expression term ? term.kind
                : falseValue instanceof Expression term ? term.kind
                : trueValue instanceof Number || falseValue instanceof Number ? Kind.NUMBER : Kind.TEXT;
        return new Expression(context -> "CASE WHEN " + condition.sql(context)
                + " THEN " + caseValue(context, trueValue) + " ELSE " + caseValue(context, falseValue) + " END", type);
    }

    public Condition equal(Expression term, Object value) {
        return value == null ? isNull(term) : new Condition(context -> equality(context, term, value));
    }

    public Condition greaterThan(Expression term, Object value) {
        return new Condition(context -> term.sql(context) + " > " + value(context, value));
    }

    public Condition isNull(Expression term) {
        return new Condition(context -> term.sql(context) + " IS NULL");
    }

    public Condition in(Expression term, List<?> values) {
        return new Condition(context -> {
            if (values.isEmpty()) return "1 = 0";
            List<String> batches = new ArrayList<>();
            for (int start = 0; start < values.size(); start += MAX_IN_VALUES) {
                List<?> batch = values.subList(start, Math.min(start + MAX_IN_VALUES, values.size()));
                if (context.oracle && term.kind == Kind.LOB) {
                    batches.add(batch.stream().map(value -> equality(context, term, value))
                            .collect(Collectors.joining(" OR ", "(", ")")));
                } else {
                    String column = term.sql(context);
                    String bound = batch.stream().map(context::parameter).collect(Collectors.joining(", "));
                    batches.add(column + " IN (" + bound + ")");
                }
            }
            return "(" + String.join(" OR ", batches) + ")";
        });
    }

    public record CompiledCondition(String sql, List<Object> parameters) { }

    public Condition contains(Expression term, String value) {
        return new Condition(context -> {
            if (context.dameng && term.joinedClob && (value == null || value.length() <= DAMENG_SEARCH_CHUNK_SIZE)) {
                return containsDamengJoinedClob(context, term, value);
            }
            return substringMatch(context, term, value, true);
        });
    }

    @Comment("在长文本列完整查找字面片段。达梦按有重叠的分段读取，保留跨段命中")
    public Condition containsFullText(Expression term, String value) {
        if (term.kind != Kind.LOB) {
            throw new IllegalArgumentException("完整长文本匹配必须使用长文本列");
        }
        return contains(new Expression(term::sql, Kind.LOB, true), value);
    }

    @Comment("按数据库原生子串查找语义匹配字面值，保留大小写和重音规则")
    public Condition hasSubstring(Expression term, String value) {
        return new Condition(context -> substringMatch(context, term, value, false));
    }

    private static String substringMatch(Render context, Expression term, String value, boolean ignoreCase) {
        String column = searchableText(context, term);
        String parameter = context.parameter(value);
        String function = context.postgres ? "STRPOS" : "INSTR";
        return function + (ignoreCase ? "(LOWER(" + column + "), LOWER(" + parameter + "))"
                : "(" + column + ", " + parameter + ")") + " > 0";
    }

    private static String containsDamengJoinedClob(Render context, Expression term, String value) {
        // Keep the joined CLOB in the same query level as CONNECT BY. ROWNUM bounds its derived row.
        String source = "(SELECT " + term.sql(context) + " AS search_text FROM DUAL WHERE ROWNUM <= 1) joined_text";
        String text = "joined_text.search_text";
        // Overlap the chunks so a keyword split at the boundary can still be found.
        int overlap = value == null || value.isEmpty() ? 0 : value.length() - 1;
        int stride = DAMENG_SEARCH_CHUNK_SIZE - overlap;
        String chunk = "DBMS_LOB.SUBSTR(" + text + ", " + DAMENG_SEARCH_CHUNK_SIZE
                + ", (LEVEL - 1) * " + context.parameter(stride) + " + 1)";
        String chunkMatch = "INSTR(LOWER(" + chunk + "), LOWER(" + context.parameter(value) + ")) > 0";
        String chunkCount = "CEIL(LENGTH(" + text + ") / (" + context.parameter(stride) + " * 1.0))";
        return "EXISTS (SELECT 1 FROM " + source + " WHERE " + chunkMatch + " CONNECT BY LEVEL <= " + chunkCount + ")";
    }

    public Condition like(Expression term, String pattern) {
        return new Condition(context -> searchableText(context, term) + " LIKE " + context.parameter(pattern));
    }

    @Comment("按数据库原生排序规则匹配文本片段，百分号、下划线和感叹号按字面处理")
    public Condition containsLiteral(Expression term, String text) {
        return likeLiteral(term, text, "%");
    }

    @Comment("按数据库原生排序规则匹配字面前缀")
    public Condition startsWithLiteral(Expression term, String text) {
        return likeLiteral(term, text, "");
    }

    @Comment("按数据库原生排序规则匹配字面后缀")
    public Condition endsWithLiteral(Expression term, String text) {
        return likeLiteral(term, text, "%", "");
    }

    private static Condition likeLiteral(Expression term, String text, String prefix) {
        return likeLiteral(term, text, prefix, "%");
    }

    private static Condition likeLiteral(Expression term, String text, String prefix, String suffix) {
        if (text == null) throw new IllegalArgumentException("结构化字面匹配文本不能为空");
        String pattern = prefix + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + suffix;
        return new Condition(context -> searchableText(context, term) + " LIKE " + context.parameter(pattern)
                + " ESCAPE '!'");
    }

    @Comment("判断文本中是否存在符合正则的内容，模式使用绑定参数")
    public Condition regexLike(Expression term, String pattern) {
        return new Condition(context -> {
            String text = searchableText(context, term);
            String boundPattern = context.parameter(pattern);
            if (context.postgres && !context.legacyPostgresJson) {
                return text + " ~ " + boundPattern;
            }
            if (context.mysql) {
                return text + " REGEXP " + boundPattern;
            }
            return "REGEXP_LIKE(" + text + ", " + boundPattern + ")";
        });
    }

    public Condition not(Condition condition) {
        return new Condition(context -> "NOT (" + condition.sql(context) + ")");
    }

    public Condition all(List<Condition> conditions) {
        return combine(conditions, " AND ", "1 = 1");
    }

    public Condition any(List<Condition> conditions) {
        return combine(conditions, " OR ", "1 = 0");
    }

    private static Condition combine(List<Condition> conditions, String operator, String empty) {
        List<Condition> operands = List.copyOf(conditions);
        return new Condition(context -> operands.isEmpty() ? empty : operands.stream()
                .map(condition -> condition.sql(context)).collect(Collectors.joining(operator, "(", ")")));
    }

    private static Expression call(String function, List<?> arguments, Kind kind) {
        List<?> operands = new ArrayList<>(arguments);
        return new Expression(context -> operands.stream().map(operand -> value(context, operand))
                .collect(Collectors.joining(", ", function + "(", ")")), kind);
    }

    private static Kind kind(List<?> values) {
        return values.stream().filter(value -> value != null).findFirst()
                .map(value -> value instanceof Expression term ? term.kind
                        : value instanceof Number ? Kind.NUMBER : Kind.TEXT).orElse(Kind.TEXT);
    }

    private static String searchableText(Render context, Expression term) {
        String column = term.sql(context);
        return term.kind == Kind.NUMBER || term.kind == Kind.TIME ? context.asText(column) : column;
    }

    private static String caseValue(Render context, Object value) {
        return value == null ? "NULL" : value(context, value);
    }

    private static String equality(Render context, Expression term, Object value) {
        String left = term.sql(context);
        String right = value(context, value);
        return context.oracle && term.kind == Kind.LOB ? "DBMS_LOB.COMPARE(" + left + ", TO_CLOB(" + right + ")) = 0"
                : left + " = " + right;
    }

    private static String value(Render context, Object value) {
        return value instanceof Expression term ? term.sql(context) : context.parameter(value);
    }

    private static String name(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("结构化查询标识符无效");
        }
        return value;
    }

    private static Expression expression(Function<Render, String> sql) {
        return new Expression(sql, Kind.TEXT);
    }

    private enum Kind { TEXT, NUMBER, TIME, LOB }

    public static final class Expression {
        private final Function<Render, String> renderer;
        private final Kind kind;
        private final boolean joinedClob;
        private final boolean windowAggregate;

        private Expression(Function<Render, String> renderer, Kind kind) {
            this(renderer, kind, false);
        }

        private Expression(Function<Render, String> renderer, Kind kind, boolean joinedClob) {
            this(renderer, kind, joinedClob, false);
        }

        private Expression(Function<Render, String> renderer, Kind kind, boolean joinedClob, boolean windowAggregate) {
            this.renderer = renderer;
            this.kind = kind;
            this.joinedClob = joinedClob;
            this.windowAggregate = windowAggregate;
        }

        private String sql(Render context) {
            return renderer.apply(context);
        }
    }

    public static final class Condition {
        private final Function<Render, String> renderer;

        private Condition(Function<Render, String> renderer) {
            this.renderer = renderer;
        }

        private String sql(Render context) {
            return renderer.apply(context);
        }
    }

    public static final class Query {
        private static final String RANK_COLUMN = "structured_rank_no";
        private static final String NODE_COLUMN = "node_id";
        private static final String PARENT_COLUMN = "structured_parent_id";
        private static final String DEPTH_COLUMN = "structured_depth";
        private static final String PRIOR_ALIAS = "structured_previous";
        private static final Set<String> WALK_COLUMNS = Set.of(NODE_COLUMN, PARENT_COLUMN, DEPTH_COLUMN);
        private static final int MAX_WALK_DEPTH = 16;
        private static final int MAX_PAGE_SIZE = 100;
        private static final int MAX_READ_ROWS = 1000;
        private static final int MAX_MULTI_SORT_READ_ROWS = 10_001;
        private static final int MAX_CHAINED_JOINS = 32;
        private static final int MAX_QUERY_TIMEOUT_SECONDS = 120;
        private final JdbcTemplate jdbc;
        private final String table;
        private final String alias;
        private final Ranked ranked;
        private final Ancestors ancestors;
        private final Projection derived;
        private final JsonRows jsonRows;
        private final Union union;
        private final List<Join> joins = new ArrayList<>();
        private final List<JsonArrayJoin> jsonArrays = new ArrayList<>();
        private final List<Condition> filters = new ArrayList<>();
        private int timeoutSeconds;

        private Query(JdbcTemplate jdbc, String table, String alias) {
            this(jdbc, table, alias, null, null, null);
        }

        private Query(JdbcTemplate jdbc, String table, String alias,
                Ranked ranked, Ancestors ancestors, Projection derived) {
            this(jdbc, table, alias, ranked, ancestors, derived, null);
        }

        private Query(JdbcTemplate jdbc, String table, String alias,
                Ranked ranked, Ancestors ancestors, Projection derived, JsonRows jsonRows) {
            this(jdbc, table, alias, ranked, ancestors, derived, jsonRows, null);
        }

        private Query(JdbcTemplate jdbc, String table, String alias,
                Ranked ranked, Ancestors ancestors, Projection derived, JsonRows jsonRows, Union union) {
            this.jdbc = jdbc;
            this.table = table;
            this.alias = alias;
            this.ranked = ranked;
            this.ancestors = ancestors;
            this.derived = derived;
            this.jsonRows = jsonRows;
            this.union = union;
        }

        public void leftJoin(String table, String joinAlias, String key, String rootKey, List<Condition> conditions) {
            joins.add(new Join(name(table), name(joinAlias), name(key), name(rootKey), alias,
                    List.copyOf(conditions), null, false, null));
        }

        @Comment("按显式结构化条件左关联，主表及关联表始终绑定同一可信租户")
        public void leftJoinOn(String table, String joinAlias, List<Condition> conditions) {
            String relation = name(joinAlias);
            if (conditions.isEmpty() || alias.equalsIgnoreCase(relation)
                    || joins.stream().anyMatch(join -> join.alias().equalsIgnoreCase(relation))
                    || jsonArrays.stream().anyMatch(join -> join.alias().equalsIgnoreCase(relation))
                    || joins.size() >= MAX_CHAINED_JOINS) {
                throw new IllegalArgumentException("结构化条件关联别名或数量无效");
            }
            joins.add(new Join(name(table), relation, null, null, alias,
                    List.copyOf(conditions), null, false, null));
        }

        @Comment("从已关联的租户表继续左关联，关联表始终受主查询的租户约束")
        public void leftJoinFrom(String parentAlias, String table, String joinAlias, String key, String parentKey,
                List<Condition> conditions) {
            String parent = name(parentAlias);
            String relation = name(joinAlias);
            boolean parentExists = alias.equals(parent) || joins.stream().anyMatch(join -> parent.equals(join.alias())
                    && join.table() != null && !join.projectionOnly());
            boolean duplicate = alias.equalsIgnoreCase(relation)
                    || joins.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()))
                    || jsonArrays.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()));
            if (!parentExists || duplicate || joins.size() >= MAX_CHAINED_JOINS) {
                throw new IllegalArgumentException("结构化连续关联别名或数量无效");
            }
            joins.add(new Join(name(table), relation, name(key), name(parentKey), parent,
                    List.copyOf(conditions), null, false, null));
        }

        @Comment("限制该查询执行时间，单位为秒，保留更短的系统超时")
        public Query withTimeoutSeconds(int seconds) {
            if (seconds < 1 || seconds > MAX_QUERY_TIMEOUT_SECONDS) {
                throw new IllegalArgumentException("结构化查询超时无效");
            }
            timeoutSeconds = seconds;
            return this;
        }

        @Comment("左关联展开主表 JSON 根属性的通配元素，返回从一开始的序号表达式，空或无效文档按空对象处理")
        public Expression leftJoinJsonArray(String documentColumn, String property, String joinAlias) {
            String relation = name(joinAlias);
            if (table == null || relation.equalsIgnoreCase(alias)
                    || joins.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()))
                    || jsonArrays.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()))) {
                throw new IllegalArgumentException("JSON 元素关联必须使用物理主表和独立别名");
            }
            jsonArrays.add(new JsonArrayJoin(name(documentColumn), name(property), relation));
            // The renderer supplies a fixed, unquoted ordinal identifier in every dialect.
            return new Expression(context -> relation + ".ordinal", Kind.NUMBER);
        }

        @Comment("关联每组最近有效记录，以时间、唯一键稳定选择，空时间按旧值处理")
        public void leftJoinLatest(String table, String joinAlias, String key, String rootKey,
                Map<String, ?> fixedValues, String deletionColumn, String timestampColumn, String uniqueColumn,
                boolean projectionOnly) {

            fixedValues.keySet().forEach(StructuredTableReadMagicModule::name);
            Latest latest = new Latest(Map.copyOf(fixedValues), name(deletionColumn), name(timestampColumn), name(uniqueColumn));
            joins.add(new Join(name(table), name(joinAlias), name(key), name(rootKey), alias,
                    List.of(), latest, projectionOnly, null));
        }

        @Comment("关联同一租户内按唯一关联键分组的派生结果")
        public void leftJoinGrouped(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, List<Expression> groups) {
            leftJoinGrouped(child, joinAlias, projectedKey, rootKey, projection, groups, false);
        }

        public void leftJoinGrouped(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, List<Expression> groups, boolean compareKeysAsText) {
            joinGrouped(child, joinAlias, projectedKey, rootKey, projection, groups, compareKeysAsText, 0, false);
        }

        @Comment("使用相同宽度的定长文本比较聚合关联键，保留字段填充和排序规则")
        public void leftJoinGrouped(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, List<Expression> groups, int fixedTextWidth) {
            if (fixedTextWidth < 1 || fixedTextWidth > MAX_TEXT_PREFIX_LENGTH) {
                throw new IllegalArgumentException("结构化关联键文本宽度无效");
            }
            joinGrouped(child, joinAlias, projectedKey, rootKey, projection, groups, true, fixedTextWidth, false);
        }

        @Comment("按唯一键关联仅供投影和排序使用的聚合结果，分页总数不执行该关联")
        public void leftJoinGroupedProjection(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, List<Expression> groups) {
            joinGrouped(child, joinAlias, projectedKey, rootKey, projection, groups, false, 0, true);
        }

        private void joinGrouped(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, List<Expression> groups, boolean compareKeysAsText, int fixedTextWidth,
                boolean projectionOnly) {
            if (child == this || jdbc != child.jdbc) {
                throw new IllegalArgumentException("结构化查询关联租户无效");
            }
            if (groups.size() != 1 || groups.getFirst() == null || groups.getFirst() != projection.get(projectedKey)) {
                throw new IllegalArgumentException("聚合关联必须按已投影的唯一关联键分组");
            }
            Grouped group = new Grouped(child.snapshot(), new LinkedHashMap<>(projection), List.copyOf(groups),
                    compareKeysAsText, fixedTextWidth);
            joins.add(new Join(null, name(joinAlias), name(projectedKey), name(rootKey), alias,
                    List.of(), null, projectionOnly, group));
        }

        @Comment("关联同租户按唯一关联键分区的首行查询；可声明仅供投影排序使用")
        public void leftJoinRanked(Query child, String joinAlias, String projectedKey, String rootKey,
                Map<String, Expression> projection, boolean projectionOnly) {
            String relation = name(joinAlias);
            String key = name(projectedKey);
            if (jdbc != child.jdbc
                    || child.ranked == null || child.ranked.partitions().size() != 1
                    || child.ranked.partitions().getFirst() != child.ranked.projection().get(key)
                    || !projection.containsKey(key) || alias.equalsIgnoreCase(relation)
                    || joins.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()))
                    || jsonArrays.stream().anyMatch(join -> relation.equalsIgnoreCase(join.alias()))
                    || joins.size() >= MAX_CHAINED_JOINS) {
                throw new IllegalArgumentException("首行关联需要同数据源同租户、唯一分区键及独立别名");
            }
            joins.add(new Join(null, relation, key, name(rootKey), alias, List.of(), null, projectionOnly,
                    null, new Projection(child.snapshot(), new LinkedHashMap<>(projection))));
        }

        @Comment("先按分组和明确顺序选择第一行，再以新别名施加外层筛选和分页")
        public Query ranked(String rankedAlias, Map<String, Expression> projection, List<Expression> partitions,
                List<Expression> orders, List<String> directions) {
            return ranked(rankedAlias, projection, partitions, orders, directions, false);
        }

        @Comment("分组首行可沿用数据库原生空值顺序；默认统一将空值排在末尾")
        public Query ranked(String rankedAlias, Map<String, Expression> projection, List<Expression> partitions,
                List<Expression> orders, List<String> directions, boolean nativeNullOrder) {

            if (partitions.isEmpty() || orders.isEmpty() || orders.size() != directions.size()
                    || directions.stream().anyMatch(direction -> !validDirection(direction))) {
                throw new IllegalArgumentException("结构化查询分组排序参数无效");
            }
            var columns = new LinkedHashMap<>(projection);
            if (columns.keySet().stream().anyMatch(key -> key.equalsIgnoreCase(RANK_COLUMN)
                    || key.equalsIgnoreCase("tenant_id") && !key.equals("tenant_id"))) {
                throw new IllegalArgumentException("结构化查询使用了保留列名");
            }

            var rank = new Ranked(snapshot(), columns, List.copyOf(partitions), List.copyOf(orders),
                    List.copyOf(directions), nativeNullOrder);
            return new Query(jdbc, null, name(rankedAlias), rank, null, null);
        }

        @Comment("生成保留当前范围的派生投影，供外层筛选或分页引用计算列")
        public Query projected(String projectedAlias, Map<String, Expression> projection) {
            if (projection.isEmpty()) {
                throw new IllegalArgumentException("结构化派生投影不能为空");
            }
            Set<String> names = new HashSet<>();

            var columns = new LinkedHashMap<String, Expression>();
            projection.forEach((key, term) -> {
                if (!names.add(name(key).toLowerCase(Locale.ROOT)) || term == null) {
                    throw new IllegalArgumentException("结构化派生投影列无效");
                }
                columns.put(key, term);
            });

            var derived = new Projection(snapshot(), columns);
            return new Query(jdbc, null, name(projectedAlias), null, null, derived);
        }

        @Comment("声明受当前约束的聚合派生表，可继续合并、过滤、排序或分页")
        public Query groupedProjection(String projectedAlias, Map<String, Expression> projection, List<Expression> groups) {
            if (groups == null || groups.size() > 32 || groups.stream().anyMatch(java.util.Objects::isNull)) {
                throw new IllegalArgumentException("结构化聚合分组无效");
            }
            Query projected = projected(projectedAlias, projection);
            var scopedGroups = new ArrayList<>(groups);

            return new Query(jdbc, null, name(projectedAlias), null, null,
                    new Projection(projected.derived.child(), projected.derived.columns(), List.copyOf(scopedGroups)));
        }

        @Comment("从种子节点向当前的父节点逐层查询，返回 node_id、tenant_id 与原始负载；父级条件只引用父表别名")
        public Query ancestors(String walkAlias, String nodeTable, String parentAlias, String nodeKey, String parentKey,
                Expression seedNode, Expression seedParent, Map<String, Expression> payload,
                List<Condition> parentConditions, int maxDepth) {

            if (maxDepth < 0 || maxDepth > MAX_WALK_DEPTH || PRIOR_ALIAS.equalsIgnoreCase(parentAlias)
                    || seedNode.kind != seedParent.kind || (seedNode.kind != Kind.TEXT && seedNode.kind != Kind.NUMBER)) {
                throw new IllegalArgumentException("结构化祖先查询参数无效");
            }
            var projectedNames = new HashSet<>(WALK_COLUMNS);
            for (var entry : payload.entrySet()) {
                if (!projectedNames.add(name(entry.getKey()).toLowerCase(Locale.ROOT))
                        || entry.getValue() == null || entry.getValue().kind == Kind.LOB) {
                    throw new IllegalArgumentException("结构化祖先查询负载列无效");
                }
            }
            var walk = new Ancestors(snapshot(), name(nodeTable), name(parentAlias), name(nodeKey), name(parentKey),
                    seedNode, seedParent, new LinkedHashMap<>(payload), List.copyOf(parentConditions), maxDepth);
            return new Query(jdbc, null, name(walkAlias), null, walk, null);
        }

        public void where(Condition condition) {
            filters.add(condition);
        }

        @Comment("按结构化关联条件排除存在匹配行的记录，内外查询使用同一可信租户")
        public void whereNoMatch(Query child, Condition match) {
            if (jdbc != child.jdbc) {
                throw new IllegalArgumentException("结构化排除查询的数据源或作用域不一致");
            }
            if (alias.equalsIgnoreCase(child.alias)) {
                throw new IllegalArgumentException("结构化排除查询的别名须不同");
            }
            var nested = child.snapshot();
            where(new Condition(context -> "NOT EXISTS (SELECT 1" + nested.from(context, true)
                    + " AND " + match.sql(context) + ")"));
        }

        @Comment("仅保留存在同租户关联记录的行，内外查询使用同一物理数据源")
        public void whereMatch(Query child, Condition match) {
            if (jdbc != child.jdbc
                    || alias.equalsIgnoreCase(child.alias)) {
                throw new IllegalArgumentException("结构化关联查询的数据源、作用域或别名不一致");
            }
            var nested = child.snapshot();
            where(new Condition(context -> "EXISTS (SELECT 1" + nested.from(context, true)
                    + " AND " + match.sql(context) + ")"));
        }

        // 仅向同包写入适配器编译安全语法树；不公开原生SQL执行入口。
        CompiledCondition compileUpdate(Connection connection, javax.sql.DataSource expectedSource,
                Map<String, ?> values) throws SQLException {
            if (jdbc.getDataSource() != expectedSource
                    || table == null || ranked != null || ancestors != null || derived != null || jsonRows != null
                    || union != null || !joins.isEmpty() || !jsonArrays.isEmpty() || filters.isEmpty()
                    || values == null || values.isEmpty() || values.size() > 128) {
                throw new IllegalArgumentException("结构化更新要求同库同租户的带条件实体表");
            }
            Render context = new Render(connection);
            var assignments = new ArrayList<String>();
            for (var entry : values.entrySet()) {
                String field = name(entry.getKey());
                if (field.equalsIgnoreCase("tenant_id")) {
                    throw new IllegalArgumentException("结构化更新不能改变租户");
                }
                assignments.add(context.quote(field) + " = " + caseValue(context.restrictTo(alias), entry.getValue()));
            }
            String sql = "UPDATE " + context.table(table, alias) + " SET " + String.join(", ", assignments)
                    + " WHERE 1 = 1";
            for (Condition filter : filters) sql += " AND " + filter.sql(context);
            if (!context.commonTables.definitions.isEmpty()) {
                throw new IllegalArgumentException("结构化更新暂不接受递归公共表");
            }
            return new CompiledCondition(sql, java.util.Collections.unmodifiableList(new ArrayList<>(context.parameters)));
        }

        public List<Map<String, Object>> grouped(Map<String, Expression> projection, List<Expression> groups) {
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = groupedSql(context, projection, groups);
                return JdbcValueNormalizer.maps(reader.queryForList(context.statement(sql), context.boundParameters().toArray()));
            });
        }

        @Comment("数据库内对聚合结果排序并读取有限记录，不在脚本中拉全量分组后截断")
        public List<Map<String, Object>> groupedRows(Map<String, Expression> projection, List<Expression> groups,
                List<Expression> sorts, List<String> directions, int limit) {
            if (limit < 1 || limit > MAX_READ_ROWS || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化聚合读取窗口无效");
            }
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = groupedSql(context, projection, groups);
                var orders = new ArrayList<String>();
                for (int index = 0; index < sorts.size(); index++) {
                    orders.add(orderBy(context, sorts.get(index), directions.get(index), true));
                }
                return queryWindow(connection, reader, context, sql + " ORDER BY " + String.join(", ", orders), 0, limit);
            });
        }

        @Comment("按明确条件读取有限记录，不指定排序或统计总数")
        public List<Map<String, Object>> rows(Map<String, Expression> projection, int maxRows) {
            return rows(projection, maxRows, false);
        }

        @Comment("读取受限结果窗口，可包含当前主表的完整列；不额外计数")
        public List<Map<String, Object>> rows(Map<String, Expression> projection, int maxRows, boolean includeRoot) {
            if (maxRows < 1 || maxRows > MAX_READ_ROWS) {
                throw new IllegalArgumentException("结构化查询读取窗口无效");
            }
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = select(context, projection, includeRoot) + from(context, true);
                return queryWindow(connection, reader, context, sql, 0, maxRows);
            });
        }

        @Comment("以确定的排序读取一个受限窗口，不额外统计总数")
        public List<Map<String, Object>> rows(Map<String, Expression> projection, Expression sort, String direction,
                int limit) {
            if (limit < 1 || limit > MAX_READ_ROWS || !validDirection(direction)) {
                throw new IllegalArgumentException("结构化查询读取窗口无效");
            }
            return readRows(projection, List.of(sort), List.of(direction), limit, true);
        }

        @Comment("按多个排序键读取一个受限窗口，空值排在末尾，无需额外统计总数")
        public List<Map<String, Object>> rows(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, int limit) {
            return rows(projection, sorts, directions, limit, false);
        }

        @Comment("按多个排序键读取有限记录，可沿用数据库原生空值顺序")
        public List<Map<String, Object>> rows(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, int limit, boolean nativeNullOrder) {
            if (limit < 1 || limit > MAX_MULTI_SORT_READ_ROWS || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化查询多键读取窗口无效");
            }
            return readRows(projection, List.copyOf(sorts), List.copyOf(directions), limit, nativeNullOrder);
        }

        @Comment("完整读取分组代表行，按多个排序键排序，可沿用数据库原生空值顺序")
        public List<Map<String, Object>> rankedRows(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, boolean nativeNullOrder) {
            if (ranked == null || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("完整排序读取需要已分组去重的查询和有效排序");
            }
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = orderedRowsSql(context, projection, sorts, directions, nativeNullOrder);
                return JdbcValueNormalizer.maps(reader.queryForList(context.statement(sql), context.boundParameters().toArray()));
            });
        }

        @Comment("按排序逐行交付结构化结果，回调应只处理当前行，适用于必须保留完整结果的兼容接口")
        public void forEachOrderedRow(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, boolean nativeNullOrder, Consumer<Map<String, Object>> consumer) {
            streamOrderedRows(projection, sorts, directions, nativeNullOrder, 0, consumer);
        }

        @Comment("按排序读取最多指定行数，调用方可多取一行检测范围超限")
        public void forEachOrderedRow(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, boolean nativeNullOrder, int maximumRows,
                Consumer<Map<String, Object>> consumer) {
            if (maximumRows < 1) throw new IllegalArgumentException("结构化查询读取窗口无效");
            streamOrderedRows(projection, sorts, directions, nativeNullOrder, maximumRows, consumer);
        }

        private void streamOrderedRows(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, boolean nativeNullOrder, int maximumRows,
                Consumer<Map<String, Object>> consumer) {
            if (!validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化查询排序无效");
            }
            execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = context.statement(orderedRowsSql(context, projection, sorts, directions, nativeNullOrder));
                String url = connection.getMetaData().getURL().toLowerCase(Locale.ROOT);
                int fetchSize = url.startsWith("jdbc:mysql:") ? Integer.MIN_VALUE : 128;
                // PostgreSQL-family drivers use a server cursor only in a transaction.
                boolean startTransaction = context.postgres && connection.getAutoCommit();
                if (startTransaction) connection.setAutoCommit(false);
                try {
                    var arguments = new ArgumentPreparedStatementSetter(context.boundParameters().toArray());
                    var mapper = new ColumnMapRowMapper();
                    reader.query(current -> {
                        var statement = current.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
                        try {
                            if (maximumRows > 0) statement.setMaxRows(maximumRows);
                            statement.setFetchSize(fetchSize);
                            arguments.setValues(statement);
                            return statement;
                        } catch (SQLException error) {
                            try {
                                statement.close();
                            } catch (SQLException closeError) {
                                error.addSuppressed(closeError);
                            }
                            throw error;
                        }
                    }, (RowCallbackHandler) result ->
                            consumer.accept(JdbcValueNormalizer.map(mapper.mapRow(result, 0))));
                } finally {
                    if (startTransaction) {
                        connection.rollback();
                        connection.setAutoCommit(true);
                    }
                }
                return null;
            });
        }

        private List<Map<String, Object>> readRows(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, int limit, boolean nativeNullOrder) {
            return rowsAtOffset(projection, sorts, directions, 0L, limit, nativeNullOrder);
        }

        @Comment("只读取明确的排序窗口，供已单独计算总数的接口使用")
        public List<Map<String, Object>> rowsAtOffset(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, long offset, int limit, boolean nativeNullOrder) {
            if (offset < 0 || limit < 1 || limit > MAX_MULTI_SORT_READ_ROWS || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化查询多键读取窗口无效");
            }
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String sql = orderedRowsSql(context, projection, sorts, directions, nativeNullOrder);
                return queryWindow(connection, reader, context, sql, offset, limit);
            });
        }

        private String orderedRowsSql(Render context, Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, boolean nativeNullOrder) {
            String sql = select(context, projection) + from(context, true);
            var orders = new ArrayList<String>(sorts.size());
            for (int index = 0; index < sorts.size(); index++) {
                orders.add(orderBy(context, sorts.get(index), directions.get(index), nativeNullOrder));
            }
            return sql + " ORDER BY " + String.join(", ", orders);
        }

        private static boolean validSortOrder(List<Expression> sorts, List<String> directions) {
            return !sorts.isEmpty() && sorts.size() == directions.size()
                    && directions.stream().allMatch(Query::validDirection);
        }

        public Map<String, Object> page(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, int pageNum, int pageSize) {
            return page(projection, sort, direction, tieBreaker, "asc", pageNum, pageSize);
        }

        public Map<String, Object> page(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize) {
            return page(projection, sort, direction, tieBreaker, tieDirection, pageNum, pageSize, false);
        }

        @Comment("分页可沿用数据库原生空值顺序；默认统一将空值排在末尾")
        public Map<String, Object> page(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize, boolean nativeNullOrder) {
            return page(projection, sort, direction, tieBreaker, tieDirection, pageNum, pageSize,
                    nativeNullOrder, MAX_PAGE_SIZE);
        }

        @Comment("兼容已发布的分页窗口，由脚本显式指定上限，最多 200 行")
        public Map<String, Object> page(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize, boolean nativeNullOrder,
                int maximumPageSize) {
            if (maximumPageSize < 1 || maximumPageSize > 200) {
                throw new IllegalArgumentException("结构化查询分页窗口无效");
            }
            return readPage(projection, sort, direction, tieBreaker, tieDirection, pageNum, pageSize,
                    false, false, nativeNullOrder, maximumPageSize);
        }

        @Comment("分页保留主表原始列，并增加显式投影的计算列")
        public Map<String, Object> pageRootRows(Map<String, Expression> extra, Expression sort, String direction,
                String tieBreaker, int pageNum, int pageSize) {
            if (table == null) {
                throw new IllegalArgumentException("原始列分页必须使用物理主表");
            }
            return readPage(extra, sort, direction, tieBreaker, "asc", pageNum, pageSize, false, true, false, MAX_PAGE_SIZE);
        }

        @Comment("兼容已发布的原始列分页窗口，由脚本明确指定最多200行")
        public Map<String, Object> pageRootRows(Map<String, Expression> extra, Expression sort, String direction,
                String tieBreaker, int pageNum, int pageSize, int maximumPageSize) {
            if (table == null || maximumPageSize < 1 || maximumPageSize > 200) {
                throw new IllegalArgumentException("结构化原始列分页窗口无效");
            }
            return readPage(extra, sort, direction, tieBreaker, "asc", pageNum, pageSize,
                    false, true, false, maximumPageSize);
        }

        @Comment("请求页超过最后一页时读取最后一页，返回实际页码")
        public Map<String, Object> pageClamped(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize) {
            return readPage(projection, sort, direction, tieBreaker, tieDirection, pageNum, pageSize, true, false, false, MAX_PAGE_SIZE);
        }

        @Comment("按精确偏移读取兼容窗口，每次最多返回 1000 行")
        public Map<String, Object> pageAtOffset(Map<String, Expression> projection, Expression sort,
                String direction, String tieBreaker, long offset, int size) {
            if (offset < 0) throw new IllegalArgumentException("结构化查询偏移无效");
            return readWindow(projection, sort, direction, tieBreaker, "asc", 1, size,
                    false, false, false, MAX_READ_ROWS, offset);
        }

        private Map<String, Object> readPage(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize, boolean clamp, boolean includeRoot,
                boolean nativeNullOrder, int maximumPageSize) {
            return readWindow(projection, sort, direction, tieBreaker, tieDirection, pageNum, pageSize, clamp,
                    includeRoot, nativeNullOrder, maximumPageSize, null);
        }

        private Map<String, Object> readWindow(Map<String, Expression> projection, Expression sort, String direction,
                String tieBreaker, String tieDirection, int pageNum, int pageSize, boolean clamp, boolean includeRoot,
                boolean nativeNullOrder, int maximumPageSize, Long exactOffset) {
            if (pageNum < 1 || pageSize < 1 || pageSize > maximumPageSize || !validDirection(direction)
                    || !validDirection(tieDirection)) {
                throw new IllegalArgumentException("结构化查询分页参数无效");
            }
            name(tieBreaker);
            return execute((connection, reader) -> {
                Render countContext = new Render(connection);
                String countSql = "SELECT COUNT(*)" + from(countContext, false);
                long total = reader.queryForObject(countContext.statement(countSql),
                        Long.class, countContext.boundParameters().toArray());
                int actualPage = clamp ? (int) Math.min(pageNum, total == 0 ? 1 : (total - 1) / pageSize + 1) : pageNum;
                long offset = exactOffset == null ? (long) (actualPage - 1) * pageSize : exactOffset;
                var result = new LinkedHashMap<String, Object>();
                result.put("total", total);
                if (clamp) result.put("pageNum", actualPage);
                if (offset >= total) {
                    result.put("rows", List.of());
                    return result;
                }
                Render context = new Render(connection);
                String ordered = select(context, projection, includeRoot) + from(context, true)
                        + " ORDER BY " + orderBy(context, sort, direction, nativeNullOrder)
                        + ", " + context.column(alias, tieBreaker)
                        + " " + tieDirection;
                result.put("rows", queryWindow(connection, reader, context, ordered, offset, pageSize));
                return result;
            });
        }

        private static List<Map<String, Object>> queryWindow(Connection connection, JdbcTemplate reader,
                Render context, String ordered, long offset, int limit) throws SQLException {
            Dialect dialect = DIALECTS.getDialectFromConnection(connection);
            if (dialect == null && connection.getMetaData().getURL().startsWith("jdbc:h2:")) {
                var arguments = new ArrayList<>(context.boundParameters());
                arguments.add(offset);
                arguments.add(limit);
                return JdbcValueNormalizer.maps(reader.queryForList(context.statement(
                        ordered + " OFFSET ? ROWS FETCH FIRST ? ROWS ONLY"), arguments.toArray()));
            }
            if (dialect == null) throw new IllegalStateException("当前数据库缺少分页方言");
            var args = new BoundSql(null, ordered, context.boundParameters(), null);
            String paged = dialect.getPageSql(ordered, args, offset, limit);
            return JdbcValueNormalizer.maps(reader.queryForList(
                    context.statement(paged), args.getParameters()));
        }

        private static boolean validDirection(String direction) {
            return "asc".equals(direction) || "desc".equals(direction);
        }

        private static String orderBy(Render context, Expression sort, String direction, boolean nativeNullOrder) {
            String nullOrder = nativeNullOrder ? "" : "CASE WHEN " + sort.sql(context) + " IS NULL THEN 1 ELSE 0 END, ";
            return nullOrder + sort.sql(context) + " " + direction;
        }



        private <T> T execute(ReadOperation<T> operation) {
            return jdbc.execute((ConnectionCallback<T>) connection -> {
                var reader = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                int configured = jdbc.getQueryTimeout();
                reader.setQueryTimeout(timeoutSeconds == 0 ? configured
                        : configured > 0 ? Math.min(configured, timeoutSeconds) : timeoutSeconds);
                return operation.run(connection, reader);
            });
        }

        private Query snapshot() {
            Query copy = new Query(jdbc, table, alias, ranked, ancestors, derived, jsonRows, union);
            copy.joins.addAll(joins);
            copy.jsonArrays.addAll(jsonArrays);
            copy.filters.addAll(filters);
            copy.timeoutSeconds = timeoutSeconds;
            return copy;
        }

        private String groupedSql(Render context, Map<String, Expression> projection, List<Expression> groups) {
            String sql = select(context, projection) + from(context, true);
            if (groups.isEmpty()) return sql;
            List<Expression> projected = new ArrayList<>(projection.values());
            return sql + " GROUP BY " + groups.stream().map(group -> {
                // PostgreSQL distinguishes separately bound markers in the same textual expression.
                int index = context.postgres ? projected.indexOf(group) : -1;
                return index < 0 ? group.sql(context) : Integer.toString(index + 1);
            }).collect(Collectors.joining(", "));
        }

        private String select(Render context, Map<String, Expression> projection) {
            return select(context, projection, false);
        }

        private String select(Render context, Map<String, Expression> projection, boolean includeRoot) {
            String columns = projection.entrySet().stream().map(entry -> entry.getValue().sql(context) + " AS "
                    + context.quote(name(entry.getKey()))).collect(Collectors.joining(", "));
            if (includeRoot) {
                columns = alias + ".*" + (columns.isEmpty() ? "" : ", " + columns);
            }
            return "SELECT " + columns;
        }



        private String from(Render context, boolean projectionJoins) {
            StringBuilder sql = new StringBuilder(" FROM ").append(source(context));
            for (Join join : joins) {
                if (!projectionJoins && join.projectionOnly()) continue;
                if (join.rankedProjection() != null) {
                    Projection first = join.rankedProjection();
                    sql.append(" LEFT JOIN (").append(first.child().select(context, first.columns()))
                            .append(first.child().from(context, true)).append(") ").append(join.alias())
                            .append(" ON ").append(context.column(join.alias(), join.key())).append(" = ")
                            .append(context.column(join.parentAlias(), join.rootKey()));
                    continue;
                }
                if (join.grouped() != null) {
                    Grouped group = join.grouped();
                    sql.append(" LEFT JOIN (").append(group.child().groupedSql(context, group.projection(), group.groups()))
                            .append(") ").append(join.alias()).append(" ON ");
                    String left = context.column(join.alias(), join.key());
                    String right = context.column(join.parentAlias(), join.rootKey());
                    if (group.compareKeysAsText()) {
                        left = context.asText(left, group.fixedTextWidth());
                        right = context.asText(right, group.fixedTextWidth());
                    }
                    sql.append(left).append(" = ").append(right);
                    continue;
                }
                sql.append(" LEFT JOIN ").append(context.table(join.table(), join.alias())).append(" ON ");
                sql.append("1 = 1");
                if (join.key() != null) {
                    sql.append(" AND ").append(context.column(join.alias(), join.key())).append(" = ")
                            .append(context.column(join.parentAlias(), join.rootKey()));
                }
                for (Condition condition : join.conditions()) sql.append(" AND ").append(condition.sql(context));
                if (join.latest() != null) sql.append(latest(context, join));
            }
            for (JsonArrayJoin array : jsonArrays) {
                sql.append(" LEFT JOIN ").append(context.jsonArray(alias, array)).append(" ON 1=1");
            }
            sql.append(" WHERE ");
            sql.append("1 = 1");
            if (ranked != null) sql.append(" AND ").append(context.column(alias, RANK_COLUMN)).append(" = 1");
            for (Condition condition : filters) sql.append(" AND ").append(condition.sql(context));
            return sql.toString();
        }

        private String source(Render context) {
            if (union != null) {
                var branches = new ArrayList<String>();
                for (Query branch : union.branches()) {
                    var projection = new LinkedHashMap<String, Expression>();
                    for (String key : union.columns()) {
                        Kind kind = branch.derived.columns().get(key).kind;
                        projection.put(key, new Expression(current -> {
                            String column = current.column(branch.alias, key);
                            // 合并异构表时统一文本编码及排序规则，避免 MySQL UNION 的隐式规则冲突。
                            return kind == Kind.TEXT && current.mysqlTextUnion
                                    ? "CONVERT(" + column + " USING utf8mb4) COLLATE utf8mb4_unicode_ci" : column;
                        }, kind));
                    }
                    branches.add(branch.select(context, projection) + branch.from(context, true));
                }
                return "(" + String.join(" UNION ALL ", branches) + ") " + alias;
            }
            if (ancestors != null) return context.table(context.registerWalk(ancestors), alias);
            if (jsonRows != null) return context.jsonRows(alias, jsonRows);
            if (derived != null) {
                Query child = derived.child();
                if (derived.groups() != null) {
                    return "(" + child.groupedSql(context, derived.columns(), derived.groups()) + ") " + alias;
                }
                return "(" + child.select(context, derived.columns()) + child.from(context, true) + ") " + alias;
            }
            if (ranked == null) return context.table(table, alias);
            Query child = ranked.child();
            String projection = child.select(context, ranked.projection());
            String partitions = ranked.partitions().stream().map(term -> term.sql(context))
                    .collect(Collectors.joining(", "));
            List<String> orders = new ArrayList<>();
            for (int i = 0; i < ranked.orders().size(); i++) {
                orders.add(orderBy(context, ranked.orders().get(i), ranked.directions().get(i), ranked.nativeNullOrder()));
            }
            return "(" + projection + ", ROW_NUMBER() OVER (PARTITION BY " + partitions + " ORDER BY "
                    + String.join(", ", orders) + ") AS " + context.quote(RANK_COLUMN)
                    + child.from(context, true) + ") " + alias;
        }

        private static String walkDefinition(Render context, String cte, Ancestors walk) {
            Query seed = walk.seed();
            var projection = new LinkedHashMap<String, Expression>();
            projection.put(NODE_COLUMN, walk.seedNode());
            projection.put(PARENT_COLUMN, walk.seedParent());
            projection.put(DEPTH_COLUMN, new Expression(render -> "0", Kind.NUMBER));
            projection.putAll(walk.payload());
            String anchor = seed.select(context, projection) + seed.from(context, true)
                    + " AND " + walk.seedNode().sql(context) + " IS NOT NULL";

            String parent = walk.parentAlias();
            String node = context.column(parent, walk.nodeKey());
            String depth = context.column(PRIOR_ALIAS, DEPTH_COLUMN);
            var columns = new ArrayList<>(List.of(node,
                    context.column(parent, walk.parentKey()), depth + " + 1"));
            walk.payload().keySet().forEach(key -> columns.add(context.column(PRIOR_ALIAS, key)));
            StringBuilder recursive = new StringBuilder("SELECT ").append(String.join(", ", columns))
                    .append(" FROM ").append(context.table(cte, PRIOR_ALIAS))
                    .append(" JOIN ").append(context.table(walk.nodeTable(), parent)).append(" ON ")
                    .append(node).append(" = ").append(context.column(PRIOR_ALIAS, PARENT_COLUMN))
                    .append(" WHERE ").append(depth).append(" < ").append(context.parameter(walk.maxDepth()))
                    .append(" AND ").append(node).append(" <> ").append(context.column(PRIOR_ALIAS, NODE_COLUMN));
            Render parentContext = context.restrictTo(parent);
            for (Condition condition : walk.parentConditions()) {
                recursive.append(" AND ").append(condition.sql(parentContext));
            }
            String names = projection.keySet().stream().map(context::quote).collect(Collectors.joining(", "));
            return context.quote(cte) + " (" + names + ") AS (" + anchor + " UNION ALL " + recursive + ")";
        }

        private static String latest(Render context, Join join) {
            Latest rule = join.latest();
            String current = join.alias();
            String other = name("_latest_" + current);
            String time = context.column(current, rule.timestampColumn());
            String next = context.column(other, rule.timestampColumn());
            return " AND " + fixed(context, current, rule) + " AND NOT EXISTS (SELECT 1 FROM "
                    + context.table(join.table(), other) + " WHERE "
                    + context.column(other, join.key()) + " = " + context.column(current, join.key())
                    + " AND " + fixed(context, other, rule)
                    + " AND (" + next + " > " + time + " OR (" + time + " IS NULL AND " + next + " IS NOT NULL)"
                    + " OR ((" + next + " = " + time + " OR (" + next + " IS NULL AND " + time + " IS NULL)) AND "
                    + context.column(other, rule.uniqueColumn()) + " > " + context.column(current, rule.uniqueColumn()) + ")))";
        }

        private static String fixed(Render context, String alias, Latest rule) {
            StringBuilder sql = new StringBuilder("COALESCE(").append(context.column(alias, rule.deletionColumn())).append(", 0) = 0");
            rule.fixedValues().forEach((key, value) -> sql.append(" AND ").append(context.column(alias, key))
                    .append(" = ").append(context.parameter(value)));
            return sql.toString();
        }

        @Comment("多键稳定分页，调用方显式给出最终唯一键；窗口最多200行，不改写原有单键分页")
        public Map<String, Object> page(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, int pageNum, int pageSize, boolean nativeNullOrder,
                int maximumPageSize) {
            if (maximumPageSize < 1 || maximumPageSize > 200 || pageNum < 1 || pageSize < 1
                    || pageSize > maximumPageSize || sorts == null || sorts.size() > 8
                    || directions == null || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化查询多键分页参数无效");
            }
            var orderedSorts = List.copyOf(sorts);
            var orderedDirections = List.copyOf(directions);
            return execute((connection, reader) -> {
                Render countContext = new Render(connection);
                long total = reader.queryForObject(countContext.statement("SELECT COUNT(*)" + from(countContext, false)),
                        Long.class, countContext.boundParameters().toArray());
                var result = new LinkedHashMap<String, Object>();
                result.put("total", total);
                long offset = (long) (pageNum - 1) * pageSize;
                if (offset >= total) {
                    result.put("rows", List.of());
                    return result;
                }
                Render context = new Render(connection);
                String ordered = orderedSelection(context, projection, orderedSorts, orderedDirections, nativeNullOrder);
                result.put("rows", queryWindow(connection, reader, context, ordered, offset, pageSize));
                return result;
            });
        }

        @Comment("多键有限窗口按数据库偏移读取，最多1000行；不额外统计或先全量读取再截断")
        public List<Map<String, Object>> window(Map<String, Expression> projection, List<Expression> sorts,
                List<String> directions, long offset, int limit, boolean nativeNullOrder) {
            if (offset < 0 || limit < 1 || limit > MAX_READ_ROWS || sorts == null || sorts.size() > 8
                    || directions == null || !validSortOrder(sorts, directions)) {
                throw new IllegalArgumentException("结构化查询多键窗口参数无效");
            }
            var orderedSorts = List.copyOf(sorts);
            var orderedDirections = List.copyOf(directions);
            return execute((connection, reader) -> {
                Render context = new Render(connection);
                String ordered = orderedSelection(context, projection, orderedSorts, orderedDirections, nativeNullOrder);
                return queryWindow(connection, reader, context, ordered, offset, limit);
            });
        }

        private String orderedSelection(Render context, Map<String, Expression> projection,
                List<Expression> sorts, List<String> directions, boolean nativeNullOrder) {
            String selected = select(context, projection, false) + from(context, true);
            List<String> orders = new ArrayList<>();
            for (int index = 0; index < sorts.size(); index++) {
                orders.add(orderBy(context, sorts.get(index), directions.get(index), nativeNullOrder));
            }
            return selected + " ORDER BY " + String.join(", ", orders);
        }
    }

    private record Join(String table, String alias, String key, String rootKey, String parentAlias, List<Condition> conditions,
                        Latest latest, boolean projectionOnly, Grouped grouped, Projection rankedProjection) {
        Join(String table, String alias, String key, String rootKey, String parentAlias, List<Condition> conditions,
                Latest latest, boolean projectionOnly, Grouped grouped) {
            this(table, alias, key, rootKey, parentAlias, conditions, latest, projectionOnly, grouped, null);
        }
    }
    private record JsonArrayJoin(String documentColumn, String property, String alias) { }
    private record JsonRows(String document, List<JsonArrayField> fields) { }
    private record Grouped(Query child, Map<String, Expression> projection, List<Expression> groups,
                           boolean compareKeysAsText, int fixedTextWidth) { }
    private record Ranked(Query child, Map<String, Expression> projection, List<Expression> partitions,
                          List<Expression> orders, List<String> directions, boolean nativeNullOrder) { }
    private record Projection(Query child, Map<String, Expression> columns, List<Expression> groups) {
        Projection(Query child, Map<String, Expression> columns) { this(child, columns, null); }
    }
    private record Union(List<Query> branches, List<String> columns) { }
    private record Ancestors(Query seed, String nodeTable, String parentAlias, String nodeKey, String parentKey,
                             Expression seedNode, Expression seedParent, Map<String, Expression> payload,
                             List<Condition> parentConditions, int maxDepth) { }
    private record Latest(Map<String, ?> fixedValues, String deletionColumn, String timestampColumn,
                          String uniqueColumn) { }
    private record CommonTable(String sql, List<Object> parameters) { }

    private static final class CommonTables {
        private final List<CommonTable> definitions = new ArrayList<>();
        private int nextId;
    }

    @FunctionalInterface
    private interface ReadOperation<T> {
        T run(Connection connection, JdbcTemplate reader) throws SQLException;
    }

    private static final class Render {
        private final String quote;
        private final boolean postgres;
        private final boolean kingbase;
        private final boolean legacyPostgresJson;
        private final boolean oracle;
        private final boolean dameng;
        private final boolean mysql;
        private final boolean mysqlTextUnion;
        private final CommonTables commonTables;
        private final List<Object> parameters;
        private final String restrictedAlias;

        private Render(Connection connection) throws SQLException {
            var metadata = connection.getMetaData();
            String url = metadata.getURL().toLowerCase(Locale.ROOT);
            int majorVersion = metadata.getDatabaseMajorVersion();
            kingbase = url.startsWith("jdbc:kingbase8:");
            legacyPostgresJson = kingbase || (url.startsWith("jdbc:postgresql:") && majorVersion > 0 && majorVersion < 16);
            postgres = url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:kingbase8:");
            dameng = url.startsWith("jdbc:dm:");
            oracle = dameng || url.startsWith("jdbc:oracle:");
            mysql = url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:") || url.startsWith("jdbc:h2:");
            mysqlTextUnion = mysql && !"H2".equalsIgnoreCase(metadata.getDatabaseProductName());
            quote = oracle ? "\"" : metadata.getIdentifierQuoteString().trim();
            commonTables = new CommonTables();
            parameters = new ArrayList<>();
            restrictedAlias = null;
        }

        private Render(Render source, List<Object> parameters, String restrictedAlias) {
            quote = source.quote;
            postgres = source.postgres;
            kingbase = source.kingbase;
            legacyPostgresJson = source.legacyPostgresJson;
            oracle = source.oracle;
            dameng = source.dameng;
            mysql = source.mysql;
            mysqlTextUnion = source.mysqlTextUnion;
            commonTables = source.commonTables;
            this.parameters = parameters;
            this.restrictedAlias = restrictedAlias;
        }

        private Render restrictTo(String alias) {
            return new Render(this, parameters, alias);
        }

        private String registerWalk(Ancestors walk) {
            if (!mysql && !postgres && !oracle) {
                throw new IllegalStateException("当前数据库缺少祖先查询方言");
            }
            String cte = "structured_walk_" + commonTables.nextId++;
            // CTE references are discovered while rendering the SELECT. Their bindings still precede SELECT bindings.
            Render definition = new Render(this, new ArrayList<>(), null);
            String sql = Query.walkDefinition(definition, cte, walk);
            commonTables.definitions.add(new CommonTable(sql, definition.parameters));
            return cte;
        }

        private String statement(String sql) {
            if (commonTables.definitions.isEmpty()) return sql;
            String prefix = oracle ? "WITH " : "WITH RECURSIVE ";
            return commonTables.definitions.stream().map(CommonTable::sql)
                    .collect(Collectors.joining(", ", prefix, " " + sql));
        }

        private List<Object> boundParameters() {
            if (commonTables.definitions.isEmpty()) return parameters;
            var bindings = new ArrayList<>();
            commonTables.definitions.forEach(table -> bindings.addAll(table.parameters()));
            bindings.addAll(parameters);
            return bindings;
        }

        private String parameter(Object value) {
            parameters.add(value);
            return "?";
        }

        private String asText(String value) {
            return asText(value, 0);
        }

        private String asText(String value, int fixedWidth) {
            String type = fixedWidth > 0 ? "CHAR(" + fixedWidth + ")" : postgres ? "TEXT" : oracle ? "VARCHAR(128)" : "CHAR";
            return "CAST(" + value + " AS " + type + ")";
        }

        private String quote(String identifier) {
            return quote + identifier + quote;
        }

        private String table(String name, String alias) {
            return quote(name) + " " + alias;
        }

        private String jsonRows(String alias, JsonRows rows) {
            String document = parameter(rows.document());
            if (postgres && !legacyPostgresJson) {
                String fields = rows.fields().stream().map(this::postgresJsonField).collect(Collectors.joining(", "));
                return "(SELECT " + fields + " FROM JSONB_ARRAY_ELEMENTS(CAST(CASE WHEN CAST("
                        + document + " AS TEXT) IS JSON ARRAY THEN " + parameter(rows.document())
                        + " ELSE '[]' END AS JSONB)) json_entry(value)) " + alias;
            }
            if (mysql || legacyPostgresJson || oracle) {
                String valid = oracle && !dameng ? document + " IS JSON" : "JSON_VALID(" + document + ") = 1";
                String fields = rows.fields().stream().map(field -> field.column() + " "
                        + (field.textWidth() == 0 ? "BIGINT" : "VARCHAR(" + field.textWidth() + ")")
                        + " PATH '$." + field.property() + "'").collect(Collectors.joining(", "));
                return "(SELECT json_entry.* FROM JSON_TABLE(CASE WHEN " + valid
                        + " THEN " + parameter(rows.document()) + " ELSE '[]' END, '$[*]' COLUMNS("
                        + fields + ")) json_entry) " + alias;
            }
            throw new IllegalStateException("当前数据库缺少 JSON 对象数组展开方言");
        }

        private String postgresJsonField(JsonArrayField field) {
            String value = "(json_entry.value ->> '" + field.property() + "')";
            String projection;
            if (field.textWidth() > 0) {
                projection = "LEFT(" + value + ", " + field.textWidth() + ")";
            } else {
                String numeric = "ROUND(CAST(" + value + " AS NUMERIC))";
                projection = "CASE WHEN LENGTH(" + value + ") <= 64 AND " + value
                        + " ~ '^[+-]?[0-9]+([.][0-9]+)?$' THEN CASE WHEN " + numeric
                        + " BETWEEN -9223372036854775808 AND 9223372036854775807 THEN CAST(" + numeric
                        + " AS BIGINT) END END";
            }
            return projection + " AS " + quote(field.column());
        }

        private String jsonArray(String sourceAlias, JsonArrayJoin array) {
            String document = column(sourceAlias, array.documentColumn());
            if (postgres && !legacyPostgresJson) {
                String selected = "(CASE WHEN " + document + " IS JSON THEN CAST(" + document + " AS JSONB) END -> "
                        + jsonPath(array.property()) + ")";
                return "LATERAL JSONB_ARRAY_ELEMENTS(CASE WHEN JSONB_TYPEOF(" + selected + ") = 'array' THEN "
                        + selected + " ELSE CAST('[]' AS JSONB) END) WITH ORDINALITY " + array.alias()
                        + "(element, ordinal)";
            }
            if (mysql || legacyPostgresJson || oracle) {
                String valid = oracle && !dameng ? document + " IS JSON" : "JSON_VALID(" + document + ") = 1";
                // Keep native wildcard expansion on Dameng. It preserves duplicate-key branches and scalars.
                // The registered Kingbase connection adapter translates this shape into its lateral table function.
                return "JSON_TABLE(CASE WHEN " + valid + " THEN " + document + " ELSE '{}' END, '$."
                        + array.property() + "[*]' COLUMNS(ordinal FOR ORDINALITY)) " + array.alias();
            }
            throw new IllegalStateException("当前数据库缺少 JSON 元素展开方言");
        }

        private String column(String alias, String name) {
            if (restrictedAlias != null && !restrictedAlias.equals(alias)) {
                throw new IllegalArgumentException("祖先条件只能引用父表别名");
            }
            return alias + "." + quote(name);
        }
    }

    @Comment("判断JSON根属性数组中的对象路径是否命中任一绑定文本，集合在一次元素展开中匹配，无效正文及非数组不匹配")
    public Condition jsonArrayObjectContainsAny(Expression document, String arrayProperty,
            List<List<String>> propertyPaths, List<String> values) {
        name(arrayProperty);
        if (document == null || document.kind != Kind.TEXT && document.kind != Kind.LOB
                || propertyPaths == null || propertyPaths.isEmpty() || propertyPaths.size() > 8
                || propertyPaths.stream().anyMatch(path -> path == null || path.isEmpty() || path.size() > 4)
                || values == null || values.size() > MAX_IN_VALUES
                || values.stream().anyMatch(value -> value == null || value.length() > 4000)) {
            throw new IllegalArgumentException("JSON对象数组集合条件无效");
        }
        List<List<String>> paths = propertyPaths.stream().map(path -> path.stream()
                .map(StructuredTableReadMagicModule::name).toList()).toList();
        List<String> captured = List.copyOf(values);
        if (captured.isEmpty()) return new Condition(context -> "1=0");
        return new Condition(context -> {
            var columns = new ArrayList<String>();
            var matches = new ArrayList<String>();
            String table;
            if (context.dameng) {
                // Use native scalar intersection: JSON_TABLE column correlation depends on a server parameter.
                // Never change that parameter or require table-expression access for this read-only condition.
                var scalars = new ArrayList<Object>(captured);
                for (String text : captured) {
                    // Match the text projection of canonical integer scalars without folding leading zeroes.
                    try { long integer = Long.parseLong(text); if (Long.toString(integer).equals(text)) scalars.add(integer); }
                    catch (NumberFormatException ignored) { /* Noninteger values retain exact JSON string matching. */ }
                }
                String candidate = cn.hutool.json.JSONUtil.toJsonStr(scalars);
                String safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN "
                        + document.sql(context) + " ELSE '{}' END";
                String array = "JSON_TYPE(JSON_EXTRACT(" + safe + ", '$." + arrayProperty + "'))='ARRAY'";
                for (List<String> path : paths) {
                    safe = "CASE WHEN JSON_VALID(" + document.sql(context) + ")=1 THEN "
                            + document.sql(context) + " ELSE '{}' END";
                    matches.add("JSON_OVERLAPS(JSON_EXTRACT(" + safe + ", '$." + arrayProperty + "[*]."
                            + String.join(".", path) + "'), " + context.parameter(candidate) + ")=1");
                }
                return "(" + array + " AND (" + String.join(" OR ", matches) + "))";
            } else if (context.postgres) {
                String valid = document.sql(context);
                String predicate = context.legacyPostgresJson ? "JSON_VALID(" + valid + ")=1" : valid + " IS JSON";
                String selected = "(CAST(CASE WHEN " + predicate + " THEN " + document.sql(context)
                        + " ELSE '{}' END AS JSONB) -> '" + arrayProperty + "')";
                String array = "CASE WHEN JSONB_TYPEOF(" + selected + ")='array' THEN ";
                valid = document.sql(context);
                predicate = context.legacyPostgresJson ? "JSON_VALID(" + valid + ")=1" : valid + " IS JSON";
                array += "(CAST(CASE WHEN " + predicate + " THEN " + document.sql(context)
                        + " ELSE '{}' END AS JSONB) -> '" + arrayProperty + "') ELSE CAST('[]' AS JSONB) END";
                table = "JSONB_ARRAY_ELEMENTS(" + array + ") json_object_member(value)";
                for (List<String> path : paths) {
                    String field = "json_object_member.value #>> '{" + String.join(",", path) + "}'";
                    matches.add(field + " IN (" + captured.stream().map(context::parameter)
                            .collect(java.util.stream.Collectors.joining(", ")) + ")");
                }
            } else if (context.mysql) {
                // The JSON_TABLE input is rendered before member bindings, preserving positional parameter order.
                String raw = document.sql(context);
                String valid = "JSON_VALID(" + raw + ")=1";
                String type = "JSON_TYPE(JSON_EXTRACT(" + document.sql(context) + ", '$." + arrayProperty + "'))='ARRAY'";
                String input = "CASE WHEN " + valid + " THEN CASE WHEN " + type + " THEN "
                        + document.sql(context) + " ELSE '{}' END ELSE '{}' END";
                for (int index = 0; index < paths.size(); index++) {
                    columns.add("value_" + index + " VARCHAR(4000) PATH '$." + String.join(".", paths.get(index))
                            + "'" + (context.dameng ? "" : " NULL ON EMPTY NULL ON ERROR"));
                    matches.add("json_object_member.value_" + index + " IN (" + captured.stream()
                            .map(context::parameter).collect(java.util.stream.Collectors.joining(", ")) + ")");
                }
                table = "JSON_TABLE(" + input + ", '$." + arrayProperty + "[*]' COLUMNS("
                        + String.join(", ", columns) + ")) json_object_member";
            } else {
                throw new IllegalStateException("当前数据库缺少JSON对象数组集合匹配方言");
            }
            return "EXISTS (SELECT 1 FROM " + table + " WHERE " + String.join(" OR ", matches) + ")";
        });
    }
}
