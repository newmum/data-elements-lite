package com.linewell.dataelement.integration.metadata;

import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig;
import com.linewell.dataelement.integration.metadata.model.dto.TableInfo;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.metadata.service.MetadataExplorerService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 以已登记的连接配置探查物理表，返回用于识别历史名称的连接所有者。 */
@Component
public class TableInventoryProbe {
    private static final String COLLECT_ALL_VISIBLE_OWNERS = "metadataCollectAllVisibleOwners";

    private final MetadataExplorerService explorer;
    private final RegisteredMagicFunctionInvoker connections;
    

    public TableInventoryProbe(MetadataExplorerService explorer, RegisteredMagicFunctionInvoker connections) {
        this.explorer=explorer;this.connections=connections;
    }

    public void validate(String datasourceId) {
        loadConfig(datasourceId);
    }

    public Inventory scan(String datasourceId) throws Exception {
        var config = loadConfig(datasourceId);
        var tables = collectPhysicalTables(config);
        // Vertica search_path may start with a user schema. Only an explicitly configured
        // schema can authorize renaming a legacy bare table; never assume it meant public.
        String legacyOwner = (alwaysOwnerQualifiedSnapshot(config.getDatabaseType()) ? currentOwner(config) : "");
        return new Inventory(tables == null ? List.of() : tables, legacyOwner,config.getDatabaseType());
    }

    public record Inventory(List<TableInfo> tables, String legacyOwner,DatabaseType databaseType) { }

    private List<TableInfo> collectPhysicalTables(DataSourceConfig config) {
        return usesOwnerQualifiedSnapshot(config.getDatabaseType())
                ? collectVisibleOwnerTables(config) : explorer.getTables(config);
    }

    /**
     * Collects every object the registered account can read for the database
     * families that expose objects from several users/schemas.  This method is
     * intentionally used only by the asynchronous collector: opening step 2
     * continues to read the durable local snapshot and never opens a physical
     * database connection.
     */
    private List<TableInfo> collectVisibleOwnerTables(DataSourceConfig config) {
        DatabaseType type = config.getDatabaseType();
        if ((type == DatabaseType.ORACLE)) {
            // Oracle explorers interpret a blank schema as ALL_* metadata for
            // the current account.  A configured default schema must not turn
            // an all-access collection back into a one-owner scan.
            String originalSchema = config.getSchema();
            try {
                config.setSchema(null);
                return qualifyOwnerTables(config, explorer.getTables(config));
            } finally {
                config.setSchema(originalSchema);
            }
        }

        Map<String, Object> originalProperties = config.getConnectorProperties();
        Map<String, Object> collectionProperties = new LinkedHashMap<>();
        if (originalProperties != null) collectionProperties.putAll(originalProperties);
        collectionProperties.put(COLLECT_ALL_VISIBLE_OWNERS, true);
        try {
            config.setConnectorProperties(collectionProperties);
            return qualifyOwnerTables(config, explorer.getTables(config));
        } finally {
            config.setConnectorProperties(originalProperties);
        }
    }

    private boolean usesOwnerQualifiedSnapshot(DatabaseType type) {
        return ((((type == DatabaseType.ORACLE))));
    }

    /**
     * Persist a qualified table name whenever a visible-owner database can
     * expose more than one user/schema.  Oracle, Kingbase, and OceanBase in
     * Oracle mode intentionally qualify even the registered account's own
     * tables.  That makes the name unambiguous in the snapshot and lets the
     * table search work consistently for every owner.
     */
    private List<TableInfo> qualifyOwnerTables(DataSourceConfig config, List<TableInfo> tables) {
        if (tables == null || tables.isEmpty()) return List.of();
        DatabaseType type = config.getDatabaseType();
        boolean alwaysQualify = alwaysOwnerQualifiedSnapshot(type);
        String currentOwner = currentOwner(config);
        for (TableInfo table : tables) {
            if (table == null || blank(table.getTableName())) continue;
            String tableName = table.getTableName().trim();
            String owner = text(table.getSchemaName());
            boolean oracle=(type==DatabaseType.ORACLE);
            boolean unqualified=oracle?com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(tableName).size()==1:tableName.indexOf('.')<0;
            if (!blank(owner) && (alwaysQualify || !owner.equalsIgnoreCase(currentOwner)) && unqualified) {
                String qualifiedOwner=(type==DatabaseType.ORACLE)
                        ?com.linewell.dataelement.integration.metadata.ddl.DdlDialect.oraclePhysicalName(owner):owner;
                table.setTableName(qualifiedOwner + "." + tableName);
            }
        }
        return tables;
    }

    private boolean alwaysOwnerQualifiedSnapshot(DatabaseType type) {
        return (((type == DatabaseType.ORACLE)));
    }

    private String currentOwner(DataSourceConfig config) {
        if((config.getDatabaseType()==DatabaseType.ORACLE)) {
            String raw=blank(config.getSchema())?text(config.getUsername()):text(config.getSchema());
            if(!raw.startsWith("\""))raw=raw.split("[@#]",2)[0];
            var name=com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(raw).getFirst();
            return name.quoted()?name.value():name.value().toUpperCase(java.util.Locale.ROOT);
        }
        {}
        {}
        return text(config.getUsername());
    }

    

    private DataSourceConfig loadConfig(String datasourceId) {
        return connections.invokeOrThrow("datasource_connection_v1", cn.hutool.core.lang.Dict.of(
                "operation", "inventoryConfig", "input", cn.hutool.core.lang.Dict.of(
                        "datasourceId", datasourceId), "javaBoundary", true));
    }

    private static String text(Object value) { return value == null ? "" : String.valueOf(value).trim(); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    
}
