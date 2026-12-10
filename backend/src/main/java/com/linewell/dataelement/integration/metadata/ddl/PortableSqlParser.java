package com.linewell.dataelement.integration.metadata.ddl;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Parse original DDL through the selected datasource dialect, without rewriting SQL text. */
final class PortableSqlParser {
    private PortableSqlParser() { }

    static List<SQLStatement> parse(String sql, DatabaseType type) {
        return SQLUtils.parseStatements(sql, DdlDialect.parser(type));
        
    }

    

    

    
}
