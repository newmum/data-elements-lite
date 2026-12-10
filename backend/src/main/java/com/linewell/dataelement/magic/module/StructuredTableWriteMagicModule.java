package com.linewell.dataelement.magic.module;

import com.linewell.dataelement.platform.persistence.jdbc.JdbcValueNormalizer;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.ssssssss.magicapi.core.annotation.MagicModule;
import org.ssssssss.script.annotation.Comment;

/** 为 Magic 的现有写事务提供有界行锁和参数化更新。 */
@Component
@MagicModule("tableWrite")
public class StructuredTableWriteMagicModule {
    private static final String TENANT_COLUMN = "tenant_id";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final int MAX_IN_VALUES = 1000;
    private static final Set<Class<?>> BIND_NUMBERS = Set.of(Byte.class, Short.class, Integer.class, Long.class,
            Float.class, Double.class, BigInteger.class, BigDecimal.class);
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;

    public StructuredTableWriteMagicModule(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.dataSource = Objects.requireNonNull(jdbc.getDataSource());
    }

    @Comment("在当前写事务中按租户、主键和附加条件锁定单行，找不到时返回空值")
    public Map<String, Object> lockRow(String table, String keyColumn, Object keyValue,
            List<String> columns, Map<String, ?> conditions) {

        String target = identifier(table);
        String key = identifier(keyColumn);
        var projection = columns(columns);
        var filters = rowFilters(conditions, Set.of(key));
        filters.put(key, keyValue(keyValue));
        var rows = lockMatchingRows(target, projection, filters, null, 1);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Comment("在当前写事务中一次锁定指定租户的有界键集合，并返回现行记录")
    public List<Map<String, Object>> lockRows(String table, String keyColumn, List<?> keyValues,
            List<String> columns, Map<String, ?> conditions) {

        String target = identifier(table);
        String key = identifier(keyColumn);
        var projection = columns(columns);
        var filters = rowFilters(conditions, Set.of(key));
        if (keyValues.size() > MAX_IN_VALUES) {
            throw new IllegalArgumentException("批量行锁最多接受 1000 个行键");
        }
        var keys = keyValues.stream().map(value -> jdbcScalar(keyValue(value))).distinct().toList();
        if (keys.size() != keyValues.size()) {
            throw new IllegalArgumentException("批量行锁行键不能重复");
        }
        if (keys.isEmpty()) return List.of();
        filters.put(key, keys);
        validateJdbcFilters(filters);
        return lockMatchingRows(target, projection, filters, key, keys.size());
    }

    @Comment("在当前事务中按明确条件有界锁定记录，按唯一键排序")
    public List<Map<String, Object>> lockByFilter(String table, String orderColumn,
            List<String> projection, Map<String, ?> conditions, int maximumRows) {

        if (conditions.isEmpty() || maximumRows < 1 || maximumRows > MAX_IN_VALUES) {
            throw new IllegalArgumentException("批量行锁必须指定筛选条件和有效上限");
        }
        var filters = rowFilters(conditions, Set.of());
        validateJdbcFilters(filters);
        return lockMatchingRows(identifier(table), columns(projection), filters,
                identifier(orderColumn), maximumRows);
    }

    @Comment("在当前事务中按唯一键顺序锁定与指定半开时间区间相交的记录")
    public void forEachOverlappingLockedRow(String table, String orderColumn,
            List<String> projection, Map<String, ?> conditions, String startColumn, String endColumn,
            LocalDateTime start, LocalDateTime end, Consumer<Map<String, Object>> consumer) {

        String target = identifier(table);
        String order = identifier(orderColumn);
        String lower = identifier(startColumn);
        String upper = identifier(endColumn);
        if (start == null || end == null || !start.isBefore(end) || lower.equalsIgnoreCase(upper)) {
            throw new IllegalArgumentException("结构化行锁时间区间无效");
        }
        var fields = columns(projection);
        var filters = rowFilters(conditions, Set.of(lower, upper));
        validateJdbcFilters(filters);
        inTransaction((connection, quote) -> {
            var arguments = new ArrayList<Object>();
            String columns = fields.stream().map(field -> quoted(quote, field)).collect(Collectors.joining(", "));
            String sql = "SELECT " + columns + " FROM " + quoted(quote, target) + " WHERE "
                    + where(quote, filters, arguments) + " AND " + quoted(quote, lower) + " < ? AND "
                    + quoted(quote, upper) + " > ? ORDER BY " + quoted(quote, order) + " FOR UPDATE";
            arguments.add(end);
            arguments.add(start);
            try (var statement = connection.prepareStatement(sql)) {
                prepare(statement, arguments);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) consumer.accept(readLockedRow(fields, rows));
                }
            }
            return null;
        });
    }

    private List<Map<String, Object>> lockMatchingRows(String target, List<String> projection,
            Map<String, Object> filters, String orderColumn, int maximumRows) {
        return inTransaction((connection, quote) -> {
            var arguments = new ArrayList<Object>();
            String fields = projection.stream().map(column -> quoted(quote, column)).collect(Collectors.joining(", "));
            String order = orderColumn == null ? "" : " ORDER BY " + quoted(quote, orderColumn);
            String sql = "SELECT " + fields + " FROM " + quoted(quote, target) + " WHERE "
                    + where(quote, filters, arguments) + order + " FOR UPDATE";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setMaxRows(maximumRows + 1);
                prepare(statement, arguments);
                try (var rows = statement.executeQuery()) {
                    var result = new ArrayList<Map<String, Object>>();
                    while (rows.next()) {
                        if (result.size() == maximumRows) {
                            throw new IllegalStateException(orderColumn == null ? "结构化行锁匹配多条记录"
                                    : "批量行锁匹配行数超过指定键数");
                        }
                        result.add(readLockedRow(projection, rows));
                    }
                    return result;
                }
            }
        });
    }

    private static Map<String, Object> readLockedRow(List<String> projection, java.sql.ResultSet rows) throws SQLException {
        var row = new LinkedHashMap<String, Object>();
        for (int index = 0; index < projection.size(); index++) {
            row.put(projection.get(index), JdbcValueNormalizer.normalize(rows.getObject(index + 1)));
        }
        return row;
    }

    @Comment("在当前写事务中按各行键批量更新，返回成功条目数，由调用方处理未匹配记录")
    public int batchUpdate(String table, List<String> valueColumns, List<String> keyColumns,
            Map<String, ?> conditions, List<Map<String, ?>> rows) {

        return batchUpdateRows(table, valueColumns, keyColumns, conditions, rows, null, false);
    }

    @Comment("在当前写事务中严格批量新增最多1000行，唯一键冲突失败，不填充或覆盖调用方审计字段")
    public int insertBatch(String table, List<Map<String, ?>> rows) {

        String target = identifier(table);
        if (rows == null || rows.size() > MAX_IN_VALUES) {
            throw new IllegalArgumentException("结构化批量新增每批最多1000行");
        }
        if (rows.isEmpty()) return 0;
        if (rows.getFirst() == null || rows.getFirst().isEmpty() || rows.getFirst().size() > 128) {
            throw new IllegalArgumentException("结构化批量新增字段无效");
        }
        var fields = columns(new ArrayList<>(rows.getFirst().keySet()));
        var arguments = new ArrayList<List<Object>>(rows.size());
        for (var row : rows) {
            if (row == null || !row.keySet().equals(rows.getFirst().keySet())) {
                throw new IllegalArgumentException("结构化批量新增列或字段不一致");
            }
            var values = new ArrayList<Object>(fields.size());
            for (String field : fields) values.add(jdbcScalar(row.get(field)));
            arguments.add(values);
        }
        return inTransaction((connection, quote) -> {
            String names = fields.stream().map(field -> quoted(quote, field)).collect(Collectors.joining(", "));
            String markers = String.join(", ", Collections.nCopies(fields.size(), "?"));
            String sql = "INSERT INTO " + quoted(quote, target) + " (" + names + ") VALUES (" + markers + ")";
            try (var statement = connection.prepareStatement(sql)) {
                DataSourceUtils.applyTimeout(statement, dataSource, jdbc.getQueryTimeout());
                for (var values : arguments) {
                    bind(statement, values);
                    statement.addBatch();
                }
                int inserted = matchedRows(statement.executeBatch(), arguments.size());
                if (inserted != arguments.size()) throw new IllegalStateException("结构化批量新增未确认全部条目");
                return inserted;
            }
        });
    }

    @Comment("在当前事务中按行键批量更新，并使用数据库当前时间更新指定时间列")
    public int batchUpdateWithDatabaseTimestamp(String table, List<String> valueColumns,
            List<String> keyColumns, Map<String, ?> conditions, List<Map<String, ?>> rows, String timestampColumn) {

        return batchUpdateRows(table, valueColumns, keyColumns, conditions, rows, identifier(timestampColumn), false);
    }

    @Comment("在显式控制库写事务中按有界条件锁定记录；业务层须先核验应用及身份域范围")
    public List<Map<String, Object>> controlLockByFilter(String table, String orderColumn,
            List<String> projection, Map<String, ?> conditions, int maximumRows) {
        if (conditions.isEmpty() || maximumRows < 1 || maximumRows > MAX_IN_VALUES) {
            throw new IllegalArgumentException("控制库行锁必须指定筛选条件和有效上限");
        }
        var filters = controlFilters(conditions, Set.of());
        validateJdbcFilters(filters);
        return lockMatchingRows(identifier(table), columns(projection), filters,
                identifier(orderColumn), maximumRows);
    }

    @Comment("在显式控制库写事务中按已授权行键批量更新，最多1000行，不添加行业租户列")
    public int controlBatchUpdate(String table, List<String> valueColumns, List<String> keyColumns,
            Map<String, ?> conditions, List<Map<String, ?>> rows, String utcTimestampColumn) {
        if (rows.size() > MAX_IN_VALUES || conditions.isEmpty()) {
            throw new IllegalArgumentException("控制库批量更新须指定筛选条件，且每批最多1000行");
        }
        return batchUpdateRows(table, valueColumns, keyColumns, conditions, rows,
                utcTimestampColumn == null ? null : identifier(utcTimestampColumn), true);
    }

    private int batchUpdateRows(String table, List<String> valueColumns, List<String> keyColumns,
            Map<String, ?> conditions, List<Map<String, ?>> rows, String timestampColumn, boolean utcTimestamp) {

        String target = identifier(table);
        var values = columns(valueColumns);
        var keys = columns(keyColumns);
        var fields = new HashSet<>(values);
        fields.addAll(keys);
        if (fields.size() != values.size() + keys.size()) {
            throw new IllegalArgumentException("结构化更新字段与行键重复");
        }
        if (timestampColumn != null && (timestampColumn.equalsIgnoreCase(TENANT_COLUMN)
                || fields.stream().anyMatch(column -> column.equalsIgnoreCase(timestampColumn))
                || conditions.keySet().stream().anyMatch(column -> column.equalsIgnoreCase(timestampColumn)))) {
            throw new IllegalArgumentException("数据库时间列不能重复作为租户、行键、值或筛选条件");
        }
        var filters = rowFilters(conditions, fields);
        validateJdbcFilters(filters);
        var rowIds = new HashSet<Object>();
        var valueArguments = new ArrayList<List<Object>>(rows.size());
        var keyArguments = new ArrayList<List<Object>>(rows.size());
        for (var row : rows) {
            if (!row.keySet().equals(fields) || !rowIds.add(keyValue(row.get(keys.getFirst())))) {
                throw new IllegalArgumentException("结构化更新行的字段或主键无效");
            }
            valueArguments.add(values.stream().map(column -> scalar(row.get(column))).toList());
            keyArguments.add(keys.stream().map(column -> keyValue(row.get(column))).toList());
        }
        if (rows.isEmpty()) return 0;
        return inTransaction((connection, quote) -> {
            var fixed = new ArrayList<Object>();
            String assignments = equalsMarkers(quote, values, ", ");
            if (timestampColumn != null) {
                // The existing industry timestamp entry keeps its original session-time behavior.
                String now = utcTimestamp ? controlUtcTimestamp(connection) : "CURRENT_TIMESTAMP";
                assignments += ", " + quoted(quote, timestampColumn) + " = " + now;
            }
            String fixedCondition = where(quote, filters, fixed);
            String sql = "UPDATE " + quoted(quote, target) + " SET " + assignments + " WHERE "
                    + (fixedCondition.isEmpty() ? "" : fixedCondition + " AND ")
                    + equalsMarkers(quote, keys, " AND ");
            try (var statement = connection.prepareStatement(sql)) {
                DataSourceUtils.applyTimeout(statement, dataSource, jdbc.getQueryTimeout());
                for (int index = 0; index < valueArguments.size(); index++) {
                    var arguments = new ArrayList<>(valueArguments.get(index));
                    arguments.addAll(fixed);
                    arguments.addAll(keyArguments.get(index));
                    bind(statement, arguments);
                    statement.addBatch();
                }
                return matchedRows(statement.executeBatch(), valueArguments.size());
            }
        });
    }

    @Comment("在当前事务中按租户、行键和附加条件更新，使用数据库当前时间写入指定时间列")
    public int updateWithDatabaseTimestamp(String table, String keyColumn, Object keyValue,
            Map<String, ?> values, Map<String, ?> conditions, String timestampColumn) {
        return updateWithTimestampExpression(table, keyColumn, keyValue, values, conditions,
                timestampColumn, "CURRENT_TIMESTAMP");
    }

    @Comment("在当前事务中使用指定小数秒精度的数据库时间，精度范围为 0 至 6")
    public int updateWithDatabaseTimestamp(String table, String keyColumn, Object keyValue,
            Map<String, ?> values, Map<String, ?> conditions, String timestampColumn, int fractionalPrecision) {
        if (fractionalPrecision < 0 || fractionalPrecision > 6) {
            throw new IllegalArgumentException("数据库时间精度必须在 0 至 6 之间");
        }
        return updateWithTimestampExpression(table, keyColumn, keyValue, values, conditions,
                timestampColumn, "CURRENT_TIMESTAMP(" + fractionalPrecision + ")");
    }

    private int updateWithTimestampExpression(String table, String keyColumn, Object keyValue,
            Map<String, ?> values, Map<String, ?> conditions, String timestampColumn, String clockExpression) {

        String target = identifier(table);
        String key = identifier(keyColumn);
        String timestamp = identifier(timestampColumn);
        if (key.equalsIgnoreCase(timestamp)) {
            throw new IllegalArgumentException("数据库时间列不能作为行键");
        }
        var filters = rowFilters(conditions, Set.of(key, timestamp));
        filters.put(key, jdbcScalar(keyValue(keyValue)));
        validateJdbcFilters(filters);

        var fields = columns(new ArrayList<>(values.keySet()));
        if (fields.stream().anyMatch(field -> field.equalsIgnoreCase(TENANT_COLUMN)
                || field.equalsIgnoreCase(key) || field.equalsIgnoreCase(timestamp))) {
            throw new IllegalArgumentException("数据库时间更新不能直接修改租户、行键或时间列");
        }
        var boundValues = fields.stream().map(field -> jdbcScalar(values.get(field))).toList();

        return inTransaction((connection, quote) -> {
            var arguments = new ArrayList<>(boundValues);
            String sql = "UPDATE " + quoted(quote, target) + " SET " + equalsMarkers(quote, fields, ", ")
                    + ", " + quoted(quote, timestamp) + " = " + clockExpression
                    + " WHERE " + where(quote, filters, arguments);
            try (var statement = connection.prepareStatement(sql)) {
                prepare(statement, arguments);
                int count = statement.executeUpdate();
                if (count < 0 || count > 1) {
                    throw new IllegalStateException("数据库时间更新匹配行数无效");
                }
                return count;
            }
        });
    }

    @Comment("在当前事务中按主键更新；仅当同一租户、同一关联键下存在满足条件的行才写入")
    public int updateIfExists(String table, String keyColumn, Object keyValue,
            Map<String, ?> values, Map<String, ?> targetConditions, String relatedTable, String relatedKeyColumn,
            Map<String, ?> relatedConditions) {

        String target = identifier(table);
        String key = identifier(keyColumn);
        String related = identifier(relatedTable);
        String relatedKey = identifier(relatedKeyColumn);
        var fields = columns(new ArrayList<>(values.keySet()));
        if (target.equalsIgnoreCase(related)
                || fields.stream().anyMatch(field -> field.equalsIgnoreCase(TENANT_COLUMN) || field.equalsIgnoreCase(key))) {
            throw new IllegalArgumentException("关联条件更新不能使用同一张表或修改租户及主键");
        }
        Object boundKey = jdbcScalar(keyValue(keyValue));
        var argumentsForValues = fields.stream().map(field -> jdbcScalar(values.get(field))).toList();
        var targetFilters = rowFilters(targetConditions, Set.of(key));
        var relatedFilters = rowFilters(relatedConditions, Set.of(relatedKey));
        targetFilters.put(key, boundKey);
        relatedFilters.put(relatedKey, boundKey);
        validateJdbcFilters(targetFilters);
        validateJdbcFilters(relatedFilters);
        return inTransaction((connection, quote) -> {
            var arguments = new ArrayList<>(argumentsForValues);
            // 两侧绑定同一主键值，避免更新语句使用各数据库不同的目标表别名语法。
            String sql = "UPDATE " + quoted(quote, target) + " SET " + equalsMarkers(quote, fields, ", ")
                    + " WHERE " + where(quote, targetFilters, arguments)
                    + " AND EXISTS (SELECT 1 FROM " + quoted(quote, related)
                    + " WHERE " + where(quote, relatedFilters, arguments) + ")";
            try (var statement = connection.prepareStatement(sql)) {
                prepare(statement, arguments);
                int count = statement.executeUpdate();
                if (count < 0 || count > 1) {
                    throw new IllegalStateException("关联条件更新匹配行数无效");
                }
                return count;
            }
        });
    }

    private <T> T inTransaction(WriteOperation<T> operation) {

        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !TransactionSynchronizationManager.hasResource(dataSource)) {
            throw new IllegalStateException("结构化写入需要当前可写事务");
        }
        return jdbc.execute((ConnectionCallback<T>) connection -> {

            Connection transactionConnection = DataSourceUtils.getTargetConnection(connection);
            if (!DataSourceUtils.isConnectionTransactional(transactionConnection, dataSource)
                    || connection.getAutoCommit() || connection.isReadOnly()) {
                throw new IllegalStateException("结构化写入连接未加入当前可写事务");
            }
            var metadata = connection.getMetaData();
            String quote = metadata.getURL().toLowerCase(Locale.ROOT).startsWith("jdbc:dm:")
                    ? "\"" : metadata.getIdentifierQuoteString().trim();
            if (!"\"".equals(quote) && !"`".equals(quote)) {
                throw new IllegalStateException("当前数据库不支持结构化写入标识符");
            }
            return operation.run(connection, quote);
        });
    }

    private void prepare(PreparedStatement statement, List<Object> arguments) throws SQLException {
        DataSourceUtils.applyTimeout(statement, dataSource, jdbc.getQueryTimeout());
        bind(statement, arguments);
    }

    private static void bind(PreparedStatement statement, List<Object> arguments) throws SQLException {
        new ArgumentPreparedStatementSetter(arguments.toArray()).setValues(statement);
    }

    private static int matchedRows(int[] counts, int expected) {
        if (counts.length != expected) throw new IllegalStateException("结构化更新未返回全部批次结果");
        int matched = 0;
        for (int count : counts) {
            if (count == 1 || count == Statement.SUCCESS_NO_INFO) matched++;
            else if (count != 0) throw new IllegalStateException("结构化更新行数无效");
        }
        return matched;
    }

    private static String where(String quote, Map<String, ?> filters, List<Object> arguments) {
        var predicates = new ArrayList<String>(filters.size());
        filters.forEach((key, value) -> {
            String column = quoted(quote, key);
            if (value instanceof List<?> list) {
                predicates.add(in(column, list, arguments));
            } else if (value == null) {
                predicates.add(column + " IS NULL");
            } else {
                predicates.add(column + " = ?");
                arguments.add(scalar(value));
            }
        });
        return String.join(" AND ", predicates);
    }

    private static String in(String column, List<?> values, List<Object> arguments) {
        if (values.isEmpty()) return "1 = 0";
        var predicates = new ArrayList<String>();
        for (int start = 0; start < values.size(); start += MAX_IN_VALUES) {
            var batch = values.subList(start, Math.min(start + MAX_IN_VALUES, values.size()));
            predicates.add(column + " IN (" + String.join(", ", Collections.nCopies(batch.size(), "?")) + ")");
            batch.forEach(value -> arguments.add(scalar(value)));
        }
        return "(" + String.join(" OR ", predicates) + ")";
    }

    private static String equalsMarkers(String quote, List<String> columns, String separator) {
        return columns.stream().map(column -> quoted(quote, column) + " = ?").collect(Collectors.joining(separator));
    }

    private static String controlUtcTimestamp(Connection connection) throws SQLException {
        String url = connection.getMetaData().getURL().toLowerCase(Locale.ROOT);
        // Central IAM is currently MySQL. Reject unsupported clocks rather than silently use a session timezone.
        if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")) return "UTC_TIMESTAMP(6)";
        throw new IllegalStateException("当前控制库尚未提供结构化UTC时间方言");
    }

    private static Map<String, Object> controlFilters(Map<String, ?> conditions, Set<String> rowFields) {
        var reserved = new HashSet<String>();
        rowFields.forEach(field -> reserved.add(field.toLowerCase(Locale.ROOT)));
        var filters = new LinkedHashMap<String, Object>();
        conditions.forEach((field, value) -> {
            if (!reserved.add(identifier(field).toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("结构化控制库写入条件重复");
            }
            filters.put(field, value);
        });
        return filters;
    }





    private static Map<String, Object> rowFilters(Map<String, ?> conditions, Set<String> rowFields) {
        var reserved = new HashSet<String>();
        reserved.add(TENANT_COLUMN);
        for (String field : rowFields) {
            if (!reserved.add(field.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("结构化写入字段或租户条件重复");
            }
        }
        var filters = new LinkedHashMap<String, Object>();
        conditions.forEach((field, value) -> {
            if (!reserved.add(identifier(field).toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("结构化写入条件重复");
            }
            filters.put(field, value);
        });
        return filters;
    }

    private static List<String> columns(List<String> names) {
        var columns = names.stream().map(StructuredTableWriteMagicModule::identifier).toList();
        if (columns.isEmpty() || columns.stream().map(name -> name.toLowerCase(Locale.ROOT)).distinct().count() != columns.size()) {
            throw new IllegalArgumentException("结构化写入字段不能为空或重复");
        }
        return columns;
    }

    private static Object keyValue(Object value) {
        if (value == null || value instanceof String text && text.isBlank()) {
            throw new IllegalArgumentException("结构化写入行键不能为空");
        }
        return scalar(value);
    }

    private static Object scalar(Object value) {
        if (value instanceof Collection<?> || value instanceof Map<?, ?>
                || value != null && value.getClass().isArray() && !(value instanceof byte[])) {
            throw new IllegalArgumentException("结构化写入值必须为标量");
        }
        return value;
    }

    private static void validateJdbcFilters(Map<String, ?> filters) {
        for (Object value : filters.values()) {
            if (value instanceof List<?> list) {
                list.forEach(StructuredTableWriteMagicModule::jdbcScalar);
            } else {
                jdbcScalar(value);
            }
        }
    }

    private static Object jdbcScalar(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof byte[]
                || value instanceof Date || value instanceof LocalDate || value instanceof LocalDateTime
                || value instanceof LocalTime || value instanceof OffsetDateTime || value instanceof OffsetTime
                || BIND_NUMBERS.contains(value.getClass())) {
            return value;
        }
        throw new IllegalArgumentException("结构化更新只接受 JDBC 标量值");
    }

    private static String identifier(String value) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("结构化写入标识符无效");
        }
        return value;
    }

    private static String quoted(String quote, String identifier) {
        return quote + identifier + quote;
    }



    /**
     * Insert one bounded row only while a same-tenant source record still matches its expected state.
     * The caller owns the commit boundary: join its writable transaction, or retain ordinary auto-commit.
     * Text-column hints select JDBC character streams rather than embedding or truncating large values.
     */
    @Comment("仅当同库关联行仍满足版本等条件时插入一行；沿用调用方提交边界，返回0或1")
    public int insertIfExists(String table, Map<String, ?> row, List<String> textColumns,
            String relatedTable, String relatedKeyColumn, Object relatedKeyValue, Map<String, ?> relatedConditions) {
        return insertIfExists(table, row, textColumns, relatedTable, relatedKeyColumn,
                relatedKeyValue, relatedConditions, List.of());
    }

    @Comment("关联条件插入，并排除最多8组同库记录；每组明确指定table和conditions，返回0或1")
    public int insertIfExists(String table, Map<String, ?> row, List<String> textColumns,
            String relatedTable, String relatedKeyColumn, Object relatedKeyValue, Map<String, ?> relatedConditions,
            List<Map<String, ?>> absentRows) {

        String target = identifier(table);
        String related = identifier(relatedTable);
        String relatedKey = identifier(relatedKeyColumn);
        if (target.equalsIgnoreCase(related) || row == null || row.isEmpty() || row.size() > 128 || textColumns == null) {
            throw new IllegalArgumentException("关联条件插入的表、租户或字段数量无效");
        }
        var fields = columns(new ArrayList<>(row.keySet()));
        var largeFields = new HashSet<String>();
        for (String field : textColumns) {
            String name = identifier(field);
            if (!fields.contains(name) || !largeFields.add(name) || name.equalsIgnoreCase(TENANT_COLUMN)
                    || row.get(name) != null && !(row.get(name) instanceof String)) {
                throw new IllegalArgumentException("关联条件插入的大文本字段无效");
            }
        }
        var values = new ArrayList<Object>();
        for (String field : fields) values.add(jdbcScalar(row.get(field)));
        var filters = rowFilters(relatedConditions, Set.of(relatedKey));
        filters.put(relatedKey, jdbcScalar(keyValue(relatedKeyValue)));
        validateJdbcFilters(filters);
        if (absentRows == null || absentRows.size() > 8) {
            throw new IllegalArgumentException("关联条件插入排除条件数量无效");
        }
        var absentTables = new ArrayList<String>();
        var absentFilters = new ArrayList<Map<String, Object>>();
        for (var absent : absentRows) {
            if (absent == null || !absent.keySet().equals(Set.of("table", "conditions"))
                    || !(absent.get("table") instanceof String name)
                    || !(absent.get("conditions") instanceof Map<?, ?> raw) || raw.isEmpty()) {
                throw new IllegalArgumentException("关联条件插入排除表或条件无效");
            }
            var conditions = new LinkedHashMap<String, Object>();
            for (var entry : raw.entrySet()) {
                if (!(entry.getKey() instanceof String field)) {
                    throw new IllegalArgumentException("关联条件插入排除字段无效");
                }
                conditions.put(field, entry.getValue());
            }
            var scoped = rowFilters(conditions, Set.of());
            validateJdbcFilters(scoped);
            absentTables.add(identifier(name));
            absentFilters.add(scoped);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && (TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    || !TransactionSynchronizationManager.hasResource(dataSource))) {
            throw new IllegalStateException("关联条件插入不能使用只读或无关事务");
        }
        return jdbc.execute((ConnectionCallback<Integer>) connection -> {

            if (connection.isReadOnly()) throw new IllegalStateException("关联条件插入需要可写连接");
            var metadata = connection.getMetaData();
            String url = metadata.getURL().toLowerCase(Locale.ROOT);
            boolean oracle = url.startsWith("jdbc:oracle:") || url.startsWith("jdbc:dm:");
            boolean postgres = url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:kingbase8:");
            String quote = oracle ? "\"" : metadata.getIdentifierQuoteString().trim();
            if (!"\"".equals(quote) && !"`".equals(quote)) {
                throw new IllegalStateException("当前数据库不支持结构化写入标识符");
            }
            var parameters = new ArrayList<>(values);
            var projections = new ArrayList<String>();
            var names = new ArrayList<String>();
            for (String field : fields) {
                names.add(quoted(quote, field));
                projections.add(largeFields.contains(field) ? oracle ? "CAST(? AS CLOB)"
                        : postgres ? "CAST(? AS TEXT)" : "?" : "?");
            }
            String from = oracle || url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")
                    ? " FROM DUAL" : "";
            String sql = "INSERT INTO " + quoted(quote, target) + " (" + String.join(", ", names)
                    + ") SELECT " + String.join(", ", projections) + from
                    + " WHERE EXISTS (SELECT 1 FROM " + quoted(quote, related)
                    + " WHERE " + where(quote, filters, parameters) + ")";
            for (int index = 0; index < absentTables.size(); index++) {
                sql += " AND NOT EXISTS (SELECT 1 FROM " + quoted(quote, absentTables.get(index))
                        + " WHERE " + where(quote, absentFilters.get(index), parameters) + ")";
            }
            try (var statement = connection.prepareStatement(sql)) {
                DataSourceUtils.applyTimeout(statement, dataSource, jdbc.getQueryTimeout());
                // Do not first pass a wide String through a driver's VARCHAR binder.
                var bindings = new ArrayList<>(parameters);
                for (int index = 0; index < fields.size(); index++) {
                    if (largeFields.contains(fields.get(index))) bindings.set(index, null);
                }
                bind(statement, bindings);
                for (int index = 0; index < fields.size(); index++) {
                    if (largeFields.contains(fields.get(index)) && values.get(index) instanceof String value) {
                        statement.setCharacterStream(index + 1, new StringReader(value), value.length());
                    }
                }
                int count = statement.executeUpdate();
                if (count != 0 && count != 1) throw new IllegalStateException("关联条件插入匹配行数无效");
                return count;
            }
        });
    }

    @Comment("在当前可写事务中执行同库同库的结构化条件更新，支持受限表达式与关联存在条件")
    public int updateWhere(StructuredTableReadMagicModule.Query query, Map<String, ?> values) {

        if (query == null) throw new IllegalArgumentException("结构化更新条件不能为空");
        if (values != null) for (Object value : values.values()) {
            if (!(value instanceof StructuredTableReadMagicModule.Expression)) jdbcScalar(value);
        }
        return inTransaction((connection, quote) -> {
            var compiled = query.compileUpdate(connection, dataSource, values);
            try (var statement = connection.prepareStatement(compiled.sql())) {
                prepare(statement, compiled.parameters());
                return statement.executeUpdate();
            }
        });
    }

    @Comment("在当前同库写事务中批量插入最多1000行，按数据库原生唯一键冲突语义忽略重复")
    public int insertBatchIgnoringConflicts(String table, List<Map<String, ?>> rows,
            List<String> matchColumns) {

        String target = identifier(table);
        if (rows == null || rows.isEmpty() || rows.size() > MAX_IN_VALUES || rows.getFirst() == null
                || rows.getFirst().isEmpty() || rows.getFirst().size() > 128) {
            throw new IllegalArgumentException("结构化批量插入行数或字段无效");
        }
        var fields = columns(new ArrayList<>(rows.getFirst().keySet()));
        var keys = columns(matchColumns);
        if (!fields.containsAll(keys)) {
            throw new IllegalArgumentException("结构化冲突键必须包含租户且属于写入列");
        }
        var arguments = new ArrayList<Object>();
        for (var row : rows) {
            if (row == null || !row.keySet().equals(rows.getFirst().keySet())) {
                throw new IllegalArgumentException("结构化批量插入的列或字段不一致");
            }
            for (String field : fields) arguments.add(jdbcScalar(row.get(field)));
        }
        return inTransaction((connection, quote) -> {
            String url = connection.getMetaData().getURL().toLowerCase(Locale.ROOT);
            boolean oracle = url.startsWith("jdbc:oracle:") || url.startsWith("jdbc:dm:");
            boolean mysql = url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:") || url.startsWith("jdbc:h2:");
            boolean postgres = url.startsWith("jdbc:postgresql:") || url.startsWith("jdbc:kingbase8:");
            String names = fields.stream().map(field -> quoted(quote, field)).collect(Collectors.joining(", "));
            String markers = "(" + String.join(", ", Collections.nCopies(fields.size(), "?")) + ")";
            String sql;
            if (oracle) {
                String projection = fields.stream().map(field -> "? " + quoted(quote, field)).collect(Collectors.joining(", "));
                String on = keys.stream().map(field -> "target." + quoted(quote, field) + " = source."
                        + quoted(quote, field)).collect(Collectors.joining(" AND "));
                String sourceValues = fields.stream().map(field -> "source." + quoted(quote, field)).collect(Collectors.joining(", "));
                sql = "MERGE INTO " + quoted(quote, target) + " target USING ("
                        + String.join(" UNION ALL ", Collections.nCopies(rows.size(), "SELECT " + projection + " FROM DUAL"))
                        + ") source ON (" + on + ") WHEN NOT MATCHED THEN INSERT (" + names + ") VALUES (" + sourceValues + ")";
            } else {
                sql = "INSERT " + (mysql ? "IGNORE " : "") + "INTO " + quoted(quote, target) + " (" + names + ") VALUES "
                        + String.join(", ", Collections.nCopies(rows.size(), markers)) + (postgres ? " ON CONFLICT DO NOTHING" : "");
            }
            try (var statement = connection.prepareStatement(sql)) {
                prepare(statement, arguments);
                return statement.executeUpdate();
            }
        });
    }

    @FunctionalInterface
    private interface WriteOperation<T> {
        T run(Connection connection, String quote) throws SQLException;
    }

    @Comment("在显式控制库可写事务中严格新增单行，指定大文本与数据库时间列")
    public int controlInsert(String table, Map<String, ?> values, List<String> textColumns, List<String> timeColumns) {
        return controlChange(table, values, Map.of(), textColumns, timeColumns, true);
    }

    @Comment("在显式控制库可写事务中按绑定条件集合更新，支持大文本与数据库时间列")
    public int controlUpdate(String table, Map<String, ?> values, Map<String, ?> conditions,
            List<String> textColumns, List<String> timeColumns) {
        return controlChange(table, values, conditions, textColumns, timeColumns, false);
    }

    private int controlChange(String table, Map<String, ?> values, Map<String, ?> conditions,
            List<String> textColumns, List<String> timeColumns, boolean insert) {
        if (!insert && (conditions == null || conditions.isEmpty() || conditions.size() > 128)) {
            throw new IllegalArgumentException("结构化控制库更新必须提供有界条件");
        }
        String target = identifier(table);
        if (values == null || values.isEmpty() || values.size() > 128) {
            throw new IllegalArgumentException("结构化控制库写入字段无效");
        }
        var fields = columns(new ArrayList<>(values.keySet()));
        var large = textColumns == null || textColumns.isEmpty() ? List.<String>of() : columns(textColumns);
        var times = timeColumns == null || timeColumns.isEmpty() ? List.<String>of() : columns(timeColumns);
        var names = new HashSet<String>();
        for (String field : fields) names.add(field.toLowerCase(Locale.ROOT));
        for (String time : times) if (!names.add(time.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("结构化控制库时间列不能重复");
        }
        if (names.size() > 128 || large.stream().anyMatch(field -> !fields.contains(field))) {
            throw new IllegalArgumentException("结构化控制库大文本字段无效");
        }
        var arguments = new ArrayList<Object>();
        for (String field : fields) arguments.add(jdbcScalar(values.get(field)));
        var filters = insert ? Map.<String, Object>of() : controlFilters(conditions, Set.of());
        validateJdbcFilters(filters);
        return inTransaction((connection, quote) -> {
            var bindings = new ArrayList<>(arguments);
            var columns = new ArrayList<>(fields); columns.addAll(times);
            String sql;
            if (insert) {
                var markers = new ArrayList<>(Collections.nCopies(fields.size(), "?"));
                markers.addAll(Collections.nCopies(times.size(), "CURRENT_TIMESTAMP"));
                sql = "INSERT INTO " + quoted(quote, target) + " (" + columns.stream()
                        .map(field -> quoted(quote, field)).collect(Collectors.joining(", ")) + ") VALUES ("
                        + String.join(", ", markers) + ")";
            } else {
                var assignments = new ArrayList<String>();
                for (String field : fields) assignments.add(quoted(quote, field) + " = ?");
                for (String time : times) assignments.add(quoted(quote, time) + " = CURRENT_TIMESTAMP");
                sql = "UPDATE " + quoted(quote, target) + " SET " + String.join(", ", assignments)
                        + " WHERE " + where(quote, filters, bindings);
            }
            try (var statement = connection.prepareStatement(sql)) {
                prepare(statement, bindings);
                for (int index = 0; index < fields.size(); index++) {
                    Object value = arguments.get(index);
                    if (large.contains(fields.get(index)) && value instanceof String text) {
                        statement.setCharacterStream(index + 1, new StringReader(text), text.length());
                    }
                }
                return statement.executeUpdate();
            }
        });
    }

}
