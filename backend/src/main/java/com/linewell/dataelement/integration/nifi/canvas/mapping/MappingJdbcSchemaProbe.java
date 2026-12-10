package com.linewell.dataelement.integration.nifi.canvas.mapping;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.linewell.dataelement.mapping.core.*;
import com.linewell.dataelement.integration.metadata.ddl.DdlDialect;
import com.linewell.dataelement.integration.metadata.ddl.PortableColumnType;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.metadata.jdbc.JdbcMetadataScope;
import java.sql.*;
import java.util.*;

/** Bounded JDBC column probing and sampling. Callers must provide server-authorized descriptors. */
@org.springframework.stereotype.Component
public class MappingJdbcSchemaProbe {
    private static final ObjectMapper JSON=new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    static final int MAX_REFERENCES = 100;
    static final int MAX_DATASOURCES = 8;
    static final int MAX_FIELDS_PER_TABLE = 2000;
    static final int MAX_TOTAL_FIELDS = 20_000;
    static final int MAX_METADATA_SCAN_ROWS = 20_000;
    private static final int METADATA_TIMEOUT_SECONDS = 10;
    private final java.util.Map<String,com.alibaba.druid.pool.DruidDataSource> pools=new java.util.concurrent.ConcurrentHashMap<>();
    private final DictionaryPolicyProvider.Cache dictionaryCache=new DictionaryPolicyProvider.Cache();
    private com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker schemaFunctions;
    
    public MappingJdbcSchemaProbe(@org.springframework.context.annotation.Lazy com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker functions){this.schemaFunctions=functions;}
    
    /** Reuse the existing bounded reader; the caller supplies a server-authorized connection set. */
    public com.linewell.dataelement.mapping.jdbc.BatchDictionaryReader dictionaryReader(Map<String,Map<String,Object>> connections){
        return new com.linewell.dataelement.mapping.jdbc.BatchDictionaryReader(id->pool(id,connections).getConnection());
    }
    /** Cache lifetime belongs to this singleton connection component; values remain keyed by source connection credentials. */
    public DictionaryPolicyProvider.Cache dictionaryCache(){return dictionaryCache;}

    private static String jdbcLogicalType(String physicalType,Map<String,?> config){return JdbcTemporalTypes.logicalType(physicalType,config);}
    
    
    /** Physical connector descriptor; no registration lookup, permission or workflow logic. */
    public record Table(String datasourceId,String tableId,String schema,String table,JsonNode fields,
                        Map<String,Map<String,Object>> connections,boolean schemaQuoted,boolean tableQuoted){
        public Table(String datasourceId,String tableId,String schema,String table,JsonNode fields,Map<String,Map<String,Object>> connections){this(datasourceId,tableId,schema,table,fields,connections,false,false);}
        @SuppressWarnings("unchecked") public static Table of(Map<String,Object> value){
            return new Table((String)value.get("datasourceId"),(String)value.get("tableId"),(String)value.get("schema"),
                    (String)value.get("table"),(JsonNode)value.get("fields"),(Map<String,Map<String,Object>>)value.get("connections"),
                    Boolean.TRUE.equals(value.get("schemaQuoted")),Boolean.TRUE.equals(value.get("tableQuoted")));
        }
    }
    public Map<String,ArrayNode> read(Map<String,Map<String,Object>> descriptors){
        var tables=new LinkedHashMap<String,Table>();descriptors.forEach((key,value)->tables.put(key,Table.of(value)));
        return physicalBatch(tables);
    }
    public List<Map<String,Object>> sample(Map<String,Object> descriptor,int limit){return sample(Table.of(descriptor),limit);}
    public Map<String,ArrayNode> physicalBatch(Map<String,Table> resolved) {
        if (resolved.isEmpty()) return Map.of();
        if (resolved.size()>MAX_REFERENCES) throw new MappingException("BUDGET_EXCEEDED","Schema引用超过100个");
        Map<String,Map<String,Table>> groups=new LinkedHashMap<>();Map<String,ArrayNode> result=new LinkedHashMap<>();Set<String> datasourceIds=new HashSet<>();
        for (var entry:resolved.entrySet()) {
            Table value=entry.getValue();
            if (value==null || value.datasourceId()==null || value.datasourceId().isBlank()
                    || value.tableId()==null || value.tableId().isBlank() || value.table()==null || value.table().isBlank()
                    || value.connections()==null || !value.connections().containsKey(value.datasourceId())) {
                throw new MappingException("RESOURCE_FORBIDDEN","物理Schema须先完成整批登记与权限校验");
            }
            datasourceIds.add(value.datasourceId());if(datasourceIds.size()>MAX_DATASOURCES)throw new MappingException("BUDGET_EXCEEDED","Schema数据源超过8个");
            groups.computeIfAbsent(value.datasourceId(),ignored->new LinkedHashMap<>()).put(entry.getKey(),value);
        }
        if (groups.size()>MAX_DATASOURCES) throw new MappingException("BUDGET_EXCEEDED","Schema数据源超过8个");
        int[] totalFields={0};
        int responseFields=0;
        for (var group:groups.entrySet()) {
            Table first=group.getValue().values().iterator().next();
            String phase="建立认证连接";
            try (Connection connection=openRegistered(group.getKey(),first.connections())) {
                phase="读取数据库信息";
                DatabaseMetaData metadata=connection.getMetaData();
                String product=metadata.getDatabaseProductName().toLowerCase(Locale.ROOT);
                boolean mysql=product.contains("mysql") || product.contains("mariadb")
                        ;
                // MySQL modes 1/2 compare physical table identifiers without case; mode 0 must stay exact.
                boolean mysqlIgnoreCase=mysql&&!metadata.supportsMixedCaseIdentifiers();
                String catalog=JdbcMetadataScope.catalog(connection);
                boolean needsDefault=group.getValue().values().stream().anyMatch(table->table.schema()==null||table.schema().isBlank());
                String fallbackSchema=mysql?catalog:needsDefault?JdbcMetadataScope.schema(connection,first.connections().get(group.getKey()),null):null;
                Map<TableIdentity,ArrayNode> byTable=new LinkedHashMap<>();
                Map<String,TableIdentity> aliases=new LinkedHashMap<>();
                for (var entry:group.getValue().entrySet()) {
                    Table table=entry.getValue();
                    String schema=table.schema()==null || table.schema().isBlank()?fallbackSchema:table.schema();
                    if (schema==null || schema.isBlank()) throw new MappingException("SCHEMA_SCOPE_REQUIRED",
                            "无法确定"+entry.getKey()+"表 "+table.table()+" 的Schema（数据源 "+group.getKey()+"）：登记配置和当前连接均未返回有效Schema，请核对数据源的schema/defaultSchema/currentSchema或连接用户");
                    TableIdentity identity=tableIdentity(schema,table.table(),mysqlIgnoreCase);
                    byTable.computeIfAbsent(identity,ignored->JSON.createArrayNode());
                    aliases.put(entry.getKey(),identity);
                }
                Map<String,Object> temporalConfig=new HashMap<>(first.connections().get(group.getKey()));
                if(product.contains("oracle"))temporalConfig.put("dbType","ORACLE");
                phase="批量读取物理字段";
                if (mysql) readMysqlColumns(connection,byTable,totalFields,mysqlIgnoreCase,temporalConfig);
                else {
                    String registeredType=Objects.toString(temporalConfig.getOrDefault("dbType",temporalConfig.get("databaseType")),"").toLowerCase(Locale.ROOT).replaceAll("[\\s_-]","");
                    boolean oracle=product.contains("oracle")||product.contains("oceanbase")&&(registeredType.contains("oracle")||JdbcTemporalTypes.oracleDateHasTime(temporalConfig));
                    String dialectProduct=oracle?"oracle":product;
                    if(oracle)temporalConfig.put("dbType","ORACLE");
                    readPhysicalColumns(connection,metadata,catalog,byTable,totalFields,temporalConfig,dialectProduct);
                    if(oracle||product.equals("dm")||product.contains("dameng"))
                        readFoldedColumns(connection,metadata,catalog,byTable,aliases,group.getValue(),totalFields,temporalConfig,dialectProduct);
                }
                // Do not expose a partial batch when any requested physical table disappeared.
                for (var identity:byTable.keySet()) {
                    if (byTable.get(identity).isEmpty()) throw new MappingException("SCHEMA_UNAVAILABLE",
                            "无法核验表 "+identity.schema()+"."+identity.table()+" 的字段（数据源 "+group.getKey()+"）：未获取到匹配的JDBC元数据，请核对当前数据库、Schema、表名及驱动；不代表物理表一定不存在");
                }
                for (var alias:aliases.entrySet()) {
                    ArrayNode fields=byTable.get(alias.getValue());
                    responseFields+=fields.size();
                    if (responseFields>MAX_TOTAL_FIELDS) throw new MappingException("BUDGET_EXCEEDED","物理Schema响应字段总数超过20000个");
                    result.put(alias.getKey(),fields.deepCopy());
                }
            } catch (MappingException error) {
                throw error;
            } catch (SQLException error) {
                String state=Objects.toString(error.getSQLState(),"");
                String reason=state.startsWith("08")?"连接中断或网络不可达":state.startsWith("28")?"认证失败"
                        :state.equals("42501")?"元数据读取权限不足":state.startsWith("42")?"元数据查询或目录权限不兼容":"请检查连接、驱动与元数据权限";
                // Vendor messages can contain URLs, users or credentials. Expose only protocol codes.
                String safeState=state.matches("[A-Za-z0-9]{5}")?state:"未知";
                throw new MappingException("SCHEMA_UNAVAILABLE","数据源 "+group.getKey()+" 在“"+phase+"”阶段失败："+reason
                        +"（SQLState="+safeState+", 错误码="+error.getErrorCode()+"）");
            }
        }
        return result;
    }

    private record TableIdentity(String schema,String table) {}
    /** One additional bounded query for all misses, preserving explicitly quoted names. */
    private static void readFoldedColumns(Connection connection,DatabaseMetaData metadata,String catalog,Map<TableIdentity,ArrayNode> tables,
            Map<String,TableIdentity> aliases,Map<String,Table> requested,int[] totalFields,Map<String,Object> config,String product)throws SQLException {
        Map<TableIdentity,TableIdentity> folded=new LinkedHashMap<>();Map<TableIdentity,ArrayNode> batch=new LinkedHashMap<>();
        requested.forEach((key,table)->{TableIdentity original=aliases.get(key);if(!tables.get(original).isEmpty())return;
            TableIdentity candidate=new TableIdentity(table.schemaQuoted()?original.schema():original.schema().toUpperCase(Locale.ROOT),table.tableQuoted()?original.table():original.table().toUpperCase(Locale.ROOT));
            if(!candidate.equals(original)){folded.put(original,candidate);batch.computeIfAbsent(candidate,ignored->JSON.createArrayNode());}
        });
        if(batch.isEmpty())return;
        readPhysicalColumns(connection,metadata,catalog,batch,totalFields,config,product);
        folded.forEach((original,candidate)->tables.get(original).addAll(batch.get(candidate)));
    }
    private static String jdbcUrl(DatabaseMetaData metadata,Map<String,Object> config)throws SQLException {
        String value;
        try{value=metadata.getURL();}catch(SQLFeatureNotSupportedException|AbstractMethodError|UnsupportedOperationException error){value=null;}
        return value==null||value.isBlank()?Objects.toString(config.getOrDefault("jdbcURL",config.get("jdbcUrl")),""):value;
    }
    private static void readPhysicalColumns(Connection connection,DatabaseMetaData metadata,String catalog,Map<TableIdentity,ArrayNode> tables,int[] totalFields,Map<String,Object> config,String product)throws SQLException {
        String url=jdbcUrl(metadata,config);
        
        String sql=com.linewell.dataelement.integration.metadata.jdbc.JdbcColumnBatchQuery.sql(url,product,tables.size());
        if(sql!=null){
            try{readCatalogColumns(connection,sql,tables,totalFields,config);return;}
            catch(SQLFeatureNotSupportedException unsupported){
                // Old drivers may support getColumns but not prepared catalog SQL; never mask connection/permission errors.
                if(tables.values().stream().anyMatch(fields->!fields.isEmpty()))throw unsupported;
            }
        }
        readJdbcColumns(metadata,catalog,tables,totalFields,config);
    }

    /** 登记和画布使用同一套 GaussDB 回退；不会在一批表中逐表探查。 */
    
    private static TableIdentity tableIdentity(String schema,String table,boolean ignoreCase){
        return new TableIdentity(ignoreCase?schema.toLowerCase(Locale.ROOT):schema,ignoreCase?table.toLowerCase(Locale.ROOT):table);
    }

    private static void readMysqlColumns(Connection connection,Map<TableIdentity,ArrayNode> byTable,int[] totalFields,boolean ignoreCase,Map<String,Object> temporalConfig)throws SQLException {
        String sql="SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_TYPE AS TYPE_NAME, "
                +"LEAST(COALESCE(CHARACTER_MAXIMUM_LENGTH,NUMERIC_PRECISION,0),2147483647) AS COLUMN_SIZE, "
                +"NUMERIC_SCALE AS DECIMAL_DIGITS, IS_NULLABLE, COLUMN_DEFAULT AS COLUMN_DEF, EXTRA "
                +"FROM information_schema.COLUMNS WHERE "
                +String.join(" OR ",Collections.nCopies(byTable.size(),"(TABLE_SCHEMA=? AND TABLE_NAME=?)"))
                +" ORDER BY TABLE_SCHEMA,TABLE_NAME,ORDINAL_POSITION";
        try (PreparedStatement statement=connection.prepareStatement(sql)) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            statement.setMaxRows(MAX_METADATA_SCAN_ROWS+1);
            statement.setFetchSize(256);
            int parameter=1;
            for (TableIdentity table:byTable.keySet()) {
                statement.setString(parameter++,table.schema());
                statement.setString(parameter++,table.table());
            }
            try (ResultSet columns=statement.executeQuery()) {
                int scanned=0;
                while (columns.next()) {
                    if (++scanned>MAX_METADATA_SCAN_ROWS) throw new MappingException("BUDGET_EXCEEDED","物理Schema批次扫描超过20000列");
                    ArrayNode fields=byTable.get(tableIdentity(columns.getString("TABLE_SCHEMA"),columns.getString("TABLE_NAME"),ignoreCase));
                    if (fields==null) continue;
                    appendPhysicalField(fields,columns,"YES".equalsIgnoreCase(columns.getString("IS_NULLABLE")),
                            columns.getString("COLUMN_DEF")!=null || String.valueOf(columns.getString("EXTRA")).toLowerCase(Locale.ROOT).contains("auto_increment"),totalFields,temporalConfig);
                }
            }
        }
    }

    private static void readJdbcColumns(DatabaseMetaData metadata,String catalog,Map<TableIdentity,ArrayNode> byTable,int[] totalFields,Map<String,Object> temporalConfig)throws SQLException {
        Set<String> schemas=new LinkedHashSet<>();
        byTable.keySet().forEach(table->schemas.add(table.schema()));
        if (schemas.size()!=1) throw new MappingException("UNSUPPORTED_SCHEMA_BATCH","当前JDBC驱动批量Schema读取仅支持同一catalog中的一个schema；跨schema须实现专用批量适配");
        String schema=schemas.iterator().next();
        boolean catalogQualified;
        try { catalogQualified=metadata.supportsCatalogsInTableDefinitions(); }
        catch (SQLFeatureNotSupportedException | AbstractMethodError | UnsupportedOperationException ignored) { catalogQualified=false; }
        String tablePattern=byTable.size()==1?escape(metadata,byTable.keySet().iterator().next().table()):"%";
        try (ResultSet columns=metadata.getColumns(catalog,escape(metadata,schema),tablePattern,"%")) {
            String identityColumn=identityColumn(columns);
            int scanned=0;
            while (columns.next()) {
                if (++scanned>MAX_METADATA_SCAN_ROWS) throw new MappingException("BUDGET_EXCEEDED","驱动元数据扫描包含过多非请求表字段，已停止扫描；这不是当前表的字段数，请检查驱动批量适配");
                // Never match only the table name: identical names in another namespace are unrelated.
                // Kingbase (and other single-database drivers) can return a connection catalog
                // but omit TABLE_CAT. That is absent metadata, not a different database.
                // A concrete foreign catalog must still be rejected, as must any other schema.
                String rowCatalog=columns.getString("TABLE_CAT");
                boolean absentCatalog=rowCatalog==null||rowCatalog.isBlank();
                boolean sameCatalog=Objects.equals(catalog,rowCatalog)
                        || (absentCatalog&&(catalog==null||catalog.isBlank()||!catalogQualified));
                if (!sameCatalog || !schema.equals(columns.getString("TABLE_SCHEM"))) continue;
                ArrayNode fields=byTable.get(new TableIdentity(schema,columns.getString("TABLE_NAME")));
                if (fields==null) continue;
                appendPhysicalField(fields,columns,columns.getInt("NULLABLE")!=DatabaseMetaData.columnNoNulls,
                        columns.getString("COLUMN_DEF")!=null || identityValue(columns,identityColumn),totalFields,temporalConfig);
            }
        }
    }

    private static void readCatalogColumns(Connection connection,String sql,Map<TableIdentity,ArrayNode> byTable,int[] totalFields,Map<String,Object> config)throws SQLException {
        try(PreparedStatement statement=connection.prepareStatement(sql)) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);statement.setFetchSize(256);statement.setMaxRows(MAX_TOTAL_FIELDS+1);
            int parameter=1;for(TableIdentity table:byTable.keySet()){statement.setString(parameter++,table.schema());statement.setString(parameter++,table.table());}
            try(ResultSet columns=statement.executeQuery()) {
                while(columns.next()) {
                    ArrayNode fields=byTable.get(new TableIdentity(columns.getString("TABLE_SCHEM"),columns.getString("TABLE_NAME")));
                    if(fields==null)throw new MappingException("SCHEMA_RESULT_MISMATCH","字段元数据返回了本次请求范围外的表，已停止校验");
                    appendPhysicalField(fields,columns,columns.getInt("NULLABLE")!=DatabaseMetaData.columnNoNulls,
                            columns.getString("COLUMN_DEF")!=null||"YES".equalsIgnoreCase(columns.getString("IS_AUTOINCREMENT")),totalFields,config);
                }
            }
        }
    }

    private static void appendPhysicalField(ArrayNode fields,ResultSet columns,boolean nullable,boolean hasDefault,int[] totalFields,Map<String,Object> temporalConfig)throws SQLException {
        if (fields.size()>=MAX_FIELDS_PER_TABLE) throw new MappingException("BUDGET_EXCEEDED","物理Schema单表字段超过2000个");
        if (++totalFields[0]>MAX_TOTAL_FIELDS) throw new MappingException("BUDGET_EXCEEDED","物理Schema字段总数超过20000个");
        String physicalType=columns.getString("TYPE_NAME"),type=jdbcLogicalType(physicalType,temporalConfig);
        var field=fields.addObject().put("name",columns.getString("COLUMN_NAME")).put("logicalType",type).put("physicalType",physicalType).put("dateContainsTime",ValueTypes.type(physicalType).equals("DATE")&&type.equals("DATETIME")).put("nullable",nullable).put("hasDefault",hasDefault);
        if (type.equals("STRING")) field.put("length",textLength(physicalType,columns.getInt("COLUMN_SIZE")));
        if (type.equals("DECIMAL")) {
            int precision=columns.getInt("COLUMN_SIZE"),scale=columns.getInt("DECIMAL_DIGITS");
            
            if(precision==0||scale==-127){precision=0;scale=0;}
            field.put("precision",precision).put("scale",scale);
        }
    }
    // Hive JDBC reports Integer.MAX_VALUE for native STRING. This is a driver sentinel,
    // not a VARCHAR(n) declaration; only the native physical STRING type is unbounded.
    private static int textLength(String physicalType,int reported){
        return "STRING".equalsIgnoreCase(Objects.toString(physicalType,"").trim())?0:reported;
    }
    /** Resolve optional JDBC metadata labels once per result set; some drivers use IS_AUTO_INCREMENT. */
    private static String identityColumn(ResultSet columns)throws SQLException {
        ResultSetMetaData metadata=columns.getMetaData();
        if(metadata==null)return "IS_AUTOINCREMENT";
        for(int i=1;i<=metadata.getColumnCount();i++){
            String name=metadata.getColumnLabel(i);
            if(name==null||name.isBlank())name=metadata.getColumnName(i);
            if("IS_AUTOINCREMENT".equalsIgnoreCase(name)||"IS_AUTO_INCREMENT".equalsIgnoreCase(name))return name;
        }
        return null;
    }
    private static boolean identityValue(ResultSet columns,String column)throws SQLException {
        if(column==null)return false;String value=columns.getString(column);
        return "YES".equalsIgnoreCase(value)||"TRUE".equalsIgnoreCase(value)||"1".equals(value);
    }
    public List<Map<String,Object>> sample(Table resolved,int limit){
        limit=Math.max(1,Math.min(100,limit));try(Connection connection=openRegistered(resolved.datasourceId(),resolved.connections())){
            String quote=connection.getMetaData().getIdentifierQuoteString().trim();if(quote.isBlank())throw new MappingException("UNSUPPORTED_DATABASE","驱动未提供标识符引用");java.util.function.Function<String,String> q=name->quote.equals("[")?"["+name.replace("]","]]")+"]":quote+name.replace(quote,quote+quote)+quote;List<String> names=new ArrayList<>();resolved.fields().forEach(field->names.add(field.path("name").asText()));String table=(resolved.schema().isBlank()?"":q.apply(resolved.schema())+".")+q.apply(resolved.table());
            try(PreparedStatement statement=connection.prepareStatement("SELECT "+String.join(",",names.stream().map(name->{String quoted=q.apply(name);boolean dateTime=false;for(JsonNode field:resolved.fields())if(field.path("name").asText().equals(name)&&field.path("dateContainsTime").asBoolean())dateTime=true;return dateTime?"CAST("+quoted+" AS TIMESTAMP) AS "+quoted:quoted;}).toList())+" FROM "+table)){
                statement.setMaxRows(limit);statement.setQueryTimeout(10);List<Map<String,Object>> rows=new ArrayList<>();long bytes=0;
                try(ResultSet result=statement.executeQuery()){
                    ResultSetMetaData metadata=result.getMetaData();int[] types=new int[names.size()];
                    for(int i=0;i<types.length;i++)types[i]=metadata==null?Types.OTHER:metadata.getColumnType(i+1);
                    while(result.next()&&rows.size()<limit){
                        Map<String,Object> row=new LinkedHashMap<>();
                        for(int i=0;i<names.size();i++){
                            Object value=sampleValue(result,i+1,types[i]);
                            if(value instanceof Clob clob){if(clob.length()>262144)throw new MappingException("BUDGET_EXCEEDED","样本大文本超限");value=clob.getSubString(1,(int)clob.length());clob.free();}
                            row.put(names.get(i),value);
                        }
                        bytes+=ValueTypes.bytes(row,0);if(bytes>2_097_152)throw new MappingException("BUDGET_EXCEEDED","样本超过2MiB");rows.add(row);
                    }
                }
                return rows;
            }
        }catch(MappingException error){throw error;}catch(SQLException error){throw new MappingException("SAMPLE_UNAVAILABLE","来源取样失败，未回传原始值");}
    }
    /** Normalize JDBC temporal carriers at the driver boundary, without guessing numeric date units. */
    private static Object sampleValue(ResultSet result,int index,int sqlType)throws SQLException {
        return switch(sqlType){
            case Types.TIMESTAMP->result.getTimestamp(index);
            case Types.DATE->result.getDate(index);
            case Types.TIME->result.getTime(index);
            case Types.TIMESTAMP_WITH_TIMEZONE->{
                try{yield result.getObject(index,java.time.OffsetDateTime.class);}
                catch(SQLFeatureNotSupportedException|AbstractMethodError unsupported){yield result.getTimestamp(index);}
            }
            case Types.TIME_WITH_TIMEZONE->{
                try{yield result.getObject(index,java.time.OffsetTime.class);}
                catch(SQLFeatureNotSupportedException|AbstractMethodError unsupported){yield result.getTime(index);}
            }
            default->result.getObject(index);
        };
    }
    private static int number(Object value){return value instanceof Number n?n.intValue():0;}
    private static String escape(DatabaseMetaData metadata,String name)throws SQLException{String token=metadata.getSearchStringEscape();if(token==null||token.isEmpty()){if(name.contains("_")||name.contains("%"))throw new MappingException("UNSUPPORTED_SCHEMA_BATCH","驱动未提供schema通配符转义方式");return name;}return name.replace(token,token+token).replace("_",token+"_").replace("%",token+"%");}
    private <T> T datasourceConfig(String operation, Object... fields) {
        if (schemaFunctions == null) throw new IllegalStateException("数据源连接配置服务未配置");
        var input = new java.util.LinkedHashMap<String,Object>();
        for (int i=0;i<fields.length;i+=2) input.put((String)fields[i],fields[i+1]);
        return schemaFunctions.invokeForJava("nifi_datasource_config_v1", java.util.Map.of("operation",operation,"input",input));
    }

    private com.alibaba.druid.pool.DruidDataSource pool(String id,Map<String,Map<String,Object>> connections){
        Map<String,Object> cfg=connections.get(id);if(cfg==null)throw new MappingException("RESOURCE_FORBIDDEN","字典连接未授权");
        String url=registeredJdbcUrl(cfg),user=text(cfg,"username","dbUser"),password=text(cfg,"password","dbPassword");
        if(url.isBlank())throw new MappingException("DICTIONARY_UNAVAILABLE","已登记字典未配置JDBC连接");
        String driver=text(cfg,"driverClassName","driverClass","driver_class_name");
        Map<String,String> jdbcProperties=com.linewell.dataelement.integration.metadata.jdbc.JdbcDriverPropertyResolver.resolve(cfg);
        String key=MappingEngine.hash(JSON.valueToTree(List.of(id,url,user,password,driver,jdbcProperties)));
        if(!pools.containsKey(key)&&pools.size()>=32)throw new MappingException("BUDGET_EXCEEDED","字典连接池数量超过32");
        return pools.computeIfAbsent(key,k->{
            var ds=new com.alibaba.druid.pool.DruidDataSource();ds.setUrl(url);ds.setUsername(user);ds.setPassword(password);
            if(!driver.isBlank())ds.setDriverClassName(driver);
            Properties properties=new Properties();jdbcProperties.forEach(properties::setProperty);ds.setConnectProperties(properties);
            ds.setMaxActive(4);ds.setMinIdle(0);ds.setMaxWait(10000);ds.setTestOnBorrow(false);ds.setTestWhileIdle(false);
            ds.setConnectionErrorRetryAttempts(0);ds.setBreakAfterAcquireFailure(true);ds.setFailFast(true);return ds;
        });
    }
    /** Assemble host-mode MySQL/SQL Server/Vertica registrations using the metadata connector's URL rules.
     * Explicit JDBC URLs and every other product retain their existing behavior. No registry write or source query. */
    String registeredJdbcUrl(Map<String,Object> cfg) {
        String explicit=text(cfg,"jdbcURL","jdbcUrl","url");if(!explicit.isBlank())return explicit;
        com.linewell.dataelement.integration.metadata.model.enums.DatabaseType type;
        try{type=com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.fromCode(text(cfg,"dbType","databaseType"));}
        catch(IllegalArgumentException unknown){return "";}
        if(((((type!=com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.MYSQL)))))return "";
        String host=text(cfg,"host","dbMetaIp","dbIp","hostname"),database=text(cfg,"database","dbMetaDbName","dbName");
        if(host.isBlank()||database.isBlank())return "";
        String product=type.getDisplayName();
        if(!host.matches("[A-Za-z0-9_.:\\[\\]-]+")||database.matches("(?s).*[;{}\\r\\n].*")
                ||((((type==com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.MYSQL))))&&database.matches("(?s).*[/?#\\\\].*"))
            throw new MappingException("DICTIONARY_UNAVAILABLE",product+"主机或数据库名称不适用于主机模式，请配置明确的JDBC连接地址");
        var connection=new com.linewell.dataelement.integration.metadata.model.dto.DataSourceConfig();connection.setDatabaseType(type);
        connection.setHost(host);connection.setDatabase(database);connection.setConnectorProperties(cfg);
        connection.setExtraParams(text(cfg,"extraParams","extra_params"));
        String port=text(cfg,"port","dbMetaPort","dbPort");
        if(!port.isBlank()){
            try{int number=Integer.parseInt(port);if(number<1||number>65535)throw new NumberFormatException();connection.setPort(number);}
            catch(NumberFormatException invalid){throw new MappingException("DICTIONARY_UNAVAILABLE",product+"登记端口须在1至65535之间");}
        }
        try{
            {}
            return connection.buildJdbcUrl();
        }
        catch(IllegalArgumentException invalid){throw new MappingException("DICTIONARY_UNAVAILABLE",product+"登记连接参数无效，请核对连接设置或明确的JDBC连接地址");}
    }
    java.sql.Connection openRegistered(String id,Map<String,Map<String,Object>> connections)throws java.sql.SQLException{
        if(connections.get(id)==null)throw new MappingException("RESOURCE_FORBIDDEN","连接未授权");return pool(id,connections).getConnection();
    }
    private static String text(Map<String,Object>cfg,String...keys){for(String key:keys){Object value=cfg.get(key);if(value!=null&&!value.toString().isBlank())return value.toString();}return "";}
    @jakarta.annotation.PreDestroy public void close(){pools.values().forEach(com.alibaba.druid.pool.DruidDataSource::close);pools.clear();}
}
