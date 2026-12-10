package com.linewell.dataelement.integration.metadata.ddl;

import com.alibaba.druid.DbType;
import com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Shared SQL capabilities. Conversion is source -> column model -> family, never a source/target matrix. */
public final class DdlDialect {
    private DdlDialect() { }
    public enum Family { MYSQL, ORACLE, ANSI }

    public static Family family(DatabaseType type) {
        if (type == null) return Family.ANSI;
        return switch (type) {
            case MYSQL, GBASE8A -> Family.MYSQL;
            case ORACLE, DAMENG -> Family.ORACLE;
            case GBASE8S -> Family.ANSI;
        };
    }

    public static DbType parser(DatabaseType type) {
        return switch (family(type)) {
            case ORACLE -> DbType.oracle;
            
            
            
            
            
            case MYSQL -> DbType.mysql;
            case ANSI -> DbType.mysql;
        };
    }

    public static String scope(DataSourceConfig config) {
        if (config.getSchema() != null && !config.getSchema().isBlank()) return single(config.getSchema());
        if (config.getResolvedSchema() != null && !config.getResolvedSchema().isBlank()) return single(config.getResolvedSchema());
        return switch (family(config.getEffectiveDatabaseType())) {
            case ORACLE -> {
                // Dameng registrations historically store the business schema in database.
                String owner = config.getEffectiveDatabaseType() == DatabaseType.DAMENG && notBlank(config.getDatabase())
                        ? config.getDatabase() : config.getUsername();
                if (!notBlank(owner)) throw new IllegalArgumentException("请配置目标库 Schema");
                yield single(owner.split("[@#]", 2)[0]).toUpperCase(Locale.ROOT);
            }
            
            
            
            default -> {
                if (!notBlank(config.getDatabase())) throw new IllegalArgumentException("请配置目标数据库名");
                yield single(config.getDatabase());
            }
        };
    }

    public static String quote(DatabaseType type, String identifier) {
        if (identifier == null || identifier.isBlank() || identifier.indexOf('\0') >= 0)
            throw new IllegalArgumentException("表名或字段名不能为空");
        return switch (family(type)) {
            case MYSQL -> "`" + identifier.replace("`", "``") + "`";
            
            default -> "\"" + identifier.replace("\"", "\"\"") + "\"";
        };
    }

    /** Names received from a field model are not SQL expressions. Keep ordinary case folding. */
    public static boolean requiresQuoting(DatabaseType type, String identifier) {
        if (identifier == null || identifier.isBlank()) return true;
        String pattern = family(type) == Family.ORACLE
                ? "[A-Za-z][A-Za-z0-9_$#]*" : "[A-Za-z_][A-Za-z0-9_$#]*";
        if (!identifier.matches(pattern)) return true;
        // Oracle DATE, UID, ACCESS and LEVEL need quoting even though Druid lexes them as identifiers.
        // Apply the same decision to DDL, metadata references and compiled JDBC writers.
        if (family(type) == Family.ORACLE && Set.of("UID", "DATE", "ACCESS", "LEVEL").contains(identifier.toUpperCase(Locale.ROOT))) return true;
        var lexer = com.alibaba.druid.sql.parser.SQLParserUtils.createLexer(identifier, parser(type));
        lexer.nextToken();
        return lexer.token() != com.alibaba.druid.sql.parser.Token.IDENTIFIER;
    }

    /** Handles dots inside quoted identifiers, Unicode, escaped quotes and SQL Server catalog.schema.table. */
    public static List<Identifier> names(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("表名不能为空");
        if (value.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("表名不合法");
        List<Identifier> parts = new ArrayList<>();
        int pos = 0;
        while (pos < value.length()) {
            while (pos < value.length() && Character.isWhitespace(value.charAt(pos))) pos++;
            if (pos == value.length()) throw new IllegalArgumentException("表名缺少名称部分");
            char first = value.charAt(pos);
            boolean quoted = first == '"' || first == '`' || first == '[';
            StringBuilder token = new StringBuilder();
            if (quoted) {
                char end = first == '[' ? ']' : first;
                pos++;
                boolean closed = false;
                while (pos < value.length()) {
                    char c = value.charAt(pos++);
                    if (c == end) {
                        if (pos < value.length() && value.charAt(pos) == end) { token.append(c); pos++; }
                        else { closed = true; break; }
                    } else token.append(c);
                }
                if (!closed) throw new IllegalArgumentException("表名引号未闭合");
                while (pos < value.length() && Character.isWhitespace(value.charAt(pos))) pos++;
            } else {
                while (pos < value.length() && value.charAt(pos) != '.') token.append(value.charAt(pos++));
                String raw = token.toString().trim();
                // 登记元数据可以包含数字开头的库/表名；这里只拆名称，SQL 输出仍由方言逐段引用。
                if (!raw.matches("[\\p{L}\\p{N}_][\\p{L}\\p{N}_$#]*")) throw new IllegalArgumentException("表名不合法");
                token.setLength(0); token.append(raw);
            }
            if (token.isEmpty() || token.toString().codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("表名不合法");
            parts.add(new Identifier(token.toString(), quoted));
            if (parts.size() > 3) throw new IllegalArgumentException("表名最多包含数据库、Schema和表名");
            if (pos < value.length()) {
                if (value.charAt(pos++) != '.' || pos == value.length()) throw new IllegalArgumentException("表名不合法");
            }
        }
        return List.copyOf(parts);
    }

    public static String single(String value) {
        if(value!=null&&value.codePoints().anyMatch(Character::isISOControl))throw new IllegalArgumentException("Schema包含控制字符");
        // 配置里的库/Schema本身是单个名称；点号和连字符不是SQL限定符。
        if(value!=null&&value.trim().matches("[\\p{L}\\p{N}_][\\p{L}\\p{N}_$#]*(?:[.-][\\p{L}\\p{N}_$#]+)*"))return value.trim();
        List<Identifier> names = names(value);
        if (names.size() != 1) throw new IllegalArgumentException("Schema必须是单个名称");
        return names.getFirst().value();
    }

    /** Render an exact name returned by Oracle metadata, preserving quoted lowercase and special characters. */
    public static String oraclePhysicalName(String actual) {
        return requiresQuoting(DatabaseType.ORACLE,actual)||!actual.equals(actual.toUpperCase(Locale.ROOT))
                ?quote(DatabaseType.ORACLE,actual):actual;
    }

    public static String oracleObjectName(String reference) {
        return names(reference).stream().map(part->oraclePhysicalName(part.quoted()?part.value():part.value().toUpperCase(Locale.ROOT)))
                .collect(java.util.stream.Collectors.joining("."));
    }

    /** ASCII hex keys remain distinct even in a case-insensitive platform database collation. */
    public static String oracleObjectKey(String reference) {
        if(reference==null||reference.isBlank())return "";
        return java.util.HexFormat.of().withUpperCase().formatHex(oracleObjectName(reference).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static boolean notBlank(String value) { return value != null && !value.isBlank(); }
    public record Identifier(String value, boolean quoted) { }
}
