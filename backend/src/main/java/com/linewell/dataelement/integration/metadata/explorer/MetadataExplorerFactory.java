package com.linewell.dataelement.integration.metadata.explorer;

import java.util.EnumMap;
import java.util.Map;
import com.linewell.dataelement.integration.metadata.explorer.impl.*;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import org.springframework.stereotype.Component;

/**
 * 元数据探查器工厂
 * 
 * @author MetaUtil
 */
@Component
public class MetadataExplorerFactory {

    private final Map<DatabaseType, MetadataExplorer> explorerMap = new EnumMap<>(DatabaseType.class);

    public MetadataExplorerFactory() {
        explorerMap.put(DatabaseType.MYSQL,new MySqlMetadataExplorer());
        explorerMap.put(DatabaseType.ORACLE,new OracleMetadataExplorer());
        explorerMap.put(DatabaseType.DAMENG,new DamengMetadataExplorer());
        explorerMap.put(DatabaseType.GBASE8A,new GBase8aMetadataExplorer());
        explorerMap.put(DatabaseType.GBASE8S,new GenericJdbcMetadataExplorer());
    }

    /**
     * 获取对应数据库类型的探查器
     * 
     * @param databaseType 数据库类型
     * @return 元数据探查器
     */
    public MetadataExplorer getExplorer(DatabaseType databaseType) {
        MetadataExplorer explorer = explorerMap.get(databaseType);
        if (explorer == null) {
            throw new IllegalArgumentException("不支持的数据库类型: " + databaseType);
        }
        return explorer;
    }
}
