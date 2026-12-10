package com.linewell.dataelement.integration.metadata.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.stereotype.Service;

@Service
public class RegisteredJdbcConnections {

    public Connection open(RegisteredJdbcEndpoint endpoint, int loginTimeoutSeconds)
            throws SQLException {
        try {
            if (!blank(endpoint.driverClassName())) {
                Class.forName(endpoint.driverClassName());
            }
        } catch (ClassNotFoundException exception) {
            throw new SQLException("找不到数据源驱动: " + endpoint.driverClassName(), exception);
        }
        DriverManager.setLoginTimeout(Math.max(1, loginTimeoutSeconds));
        return DriverManager.getConnection(
                endpoint.jdbcUrl(),
                endpoint.username() == null ? "" : endpoint.username(),
                endpoint.password() == null ? "" : endpoint.password()
        );
    }

    /** Read a bounded string matrix from a resolved registered endpoint; business projection stays with the caller. */
    public java.util.List<java.util.List<String>> sampleStrings(RegisteredJdbcEndpoint endpoint,
            java.util.List<String> columns, int limit, int loginTimeoutSeconds, int queryTimeoutSeconds)
            throws SQLException {
        if (columns == null || columns.isEmpty() || columns.size() > 1000 || limit < 1 || limit > 1000
                || queryTimeoutSeconds < 1 || queryTimeoutSeconds > 300) {
            throw new IllegalArgumentException("JDBC 抽样窗口无效");
        }
        var rows = new java.util.ArrayList<java.util.List<String>>();
        try (Connection connection = open(endpoint, loginTimeoutSeconds)) {
            connection.setReadOnly(true);
            String quote = connection.getMetaData().getIdentifierQuoteString().trim();
            var names = new java.util.ArrayList<String>();
            for (String column : columns) names.add(sampleIdentifier(column, quote));
            String table = sampleIdentifier(endpoint.tableName(), quote);
            try (var statement = connection.prepareStatement("SELECT " + String.join(",", names) + " FROM " + table)) {
                statement.setMaxRows(limit);
                statement.setQueryTimeout(queryTimeoutSeconds);
                try (var result = statement.executeQuery()) {
                    while (rows.size() < limit && result.next()) {
                        var row = new java.util.ArrayList<String>();
                        for (int column = 1; column <= columns.size(); column++) row.add(result.getString(column));
                        rows.add(row);
                    }
                }
            }
        }
        return rows;
    }

    private String sampleIdentifier(String value, String quote) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("物理名称为空");
        var parts = new java.util.ArrayList<String>();
        for (String part : value.split("\\.")) {
            if (!part.matches("[\\p{L}\\p{N}_$]{1,128}")) {
                throw new IllegalArgumentException("物理名称包含不允许的字符");
            }
            parts.add(quote.isBlank() ? part : quote + part + quote);
        }
        return String.join(".", parts);
    }

    private boolean blank(String value) {
        return value == null || value.isBlank() || "null".equalsIgnoreCase(value);
    }
}
