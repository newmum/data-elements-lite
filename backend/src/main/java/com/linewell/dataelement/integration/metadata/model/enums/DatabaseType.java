package com.linewell.dataelement.integration.metadata.model.enums;

import lombok.Getter;
import java.util.Locale;

/** Supported relational datasource families for the reduced edition. */
@Getter
public enum DatabaseType {

    MYSQL("mysql", "MySQL", "com.mysql.cj.jdbc.Driver", 3306),
    ORACLE("oracle", "Oracle", "oracle.jdbc.OracleDriver", 1521),
    GBASE8A("gbase8a", "GBase 8a", "com.gbase.jdbc.Driver", 5258),
    DAMENG("dameng", "Dameng", "dm.jdbc.driver.DmDriver", 5236),
    GBASE8S("gbase8s", "GBase 8s", "com.gbasedbt.jdbc.Driver", 9088);

    private final String code;
    private final String displayName;
    private final String driverClass;
    private final int defaultPort;

    DatabaseType(String code, String displayName, String driverClass, int defaultPort) {
        this.code = code;
        this.displayName = displayName;
        this.driverClass = driverClass;
        this.defaultPort = defaultPort;
    }

    /**
     * Resolve current and historical low-code values to a Java enum.
     */
    public static DatabaseType fromCode(String code) {
        if (code == null) {
            return null;
        }
        String normalized = code.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", "");
        normalized = switch (normalized) {
            case "oracle12", "oracle12+" -> "oracle";
            case "dm" -> "dameng";
            default -> normalized;
        };
        for (DatabaseType type : values()) {
            if (type.getCode().equalsIgnoreCase(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("不支持的数据源类型: " + code);
    }

    /**
     * Whether the datasource can be explored through JDBC-style table metadata.
     */
    public boolean isRelational() { return true; }
}
