package com.linewell.dataelement.integration.nifi.canvas.compile;

import com.fasterxml.jackson.core.type.TypeReference;

import com.linewell.dataelement.integration.nifi.canvas.manifest.ComponentManifest;
import com.linewell.dataelement.integration.nifi.canvas.manifest.CompileSpec;
import com.linewell.dataelement.integration.nifi.canvas.manifest.ManifestRegistry;
import com.linewell.dataelement.mapping.core.MappingEngine;
import com.linewell.dataelement.integration.nifi.canvas.nifi.NifiClient;

import com.linewell.dataelement.integration.metadata.jdbc.JdbcDriverPropertyResolver;
import com.linewell.dataelement.integration.metadata.model.enums.DatabaseType;
import com.linewell.dataelement.integration.nifi.protocol.NifiEntity;
import com.linewell.dataelement.integration.nifi.canvas.pipeline.Pipeline;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.linewell.dataelement.mapping.core.MappingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 将画布 Pipeline DSL 编译并落地为一个全新的 NiFi Process Group。
 *
 * <p>当前实现布局：
 * <ul>
 *   <li>每条 pipeline 对应一个根 PG。</li>
 *   <li>JSON 编解码统一引用 NiFi Flow 根作用域已配置的公共 Reader / Writer。</li>
 *   <li>每个画布节点按 manifest 生成处理器；完全一致的 DBCP/Kerberos 服务可提升到应用层复用。</li>
 *   <li>边连接通过“源节点 outlet 处理器”直连“目标节点 inlet 处理器”。</li>
 * </ul>
 *
 * <p>普通流程的处理器/服务直接挂在根 PG 下；定时全量将单轮处理放入串行批次子 PG。
 */
@Component
public class DslCompiler {
    private static final String SOURCE_SYNC_RULES="nifi_source_sync_v1";
    private static final String FILE_READ_RULES="nifi_file_read_v1";

    /** Memory-only registered configuration; keep typed failures for node attribution. */
    private <T>T sourceConfiguration(String resource,String operation,Object... fields) {
        if(mappingFunctions==null)throw new IllegalStateException("来源配置规则服务未配置");
        var input=new LinkedHashMap<String,Object>();
        for(int i=0;i<fields.length;i+=2)input.put((String)fields[i],fields[i+1]);
        try{return mappingFunctions.invoke(resource,Map.of("operation",operation,"input",input));}
        catch(RuntimeException failure){
            Throwable cause=failure;
            while((cause instanceof org.ssssssss.script.exception.MagicScriptException
                    ||cause instanceof org.ssssssss.script.exception.MagicScriptRuntimeException)
                    &&cause.getCause()!=null)cause=cause.getCause();
            if(cause instanceof RuntimeException runtime)throw runtime;
            throw failure;
        }
    }


    private static final Logger log = LoggerFactory.getLogger(DslCompiler.class);
    private static final Pattern VAR = Pattern.compile("\\$\\{([^}]+)}");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    /*
     * Native NiFi cards are wider than their editor counterparts, but a
     * topology column must not consume an entire screen width.  The compiler
     * uses two alternating columns (see assignNodeLayouts), so 1,550px leaves
     * enough room for a three-processor sub-chain while keeping ordinary
     * materialization flows readable at NiFi's normal fit-to-screen zoom.
     *
     * A NodeLayout row is a compact 340px vertical unit.  Components with an
     * internal branch/lookup/file chain reserve multiple units dynamically.
     */
    private static final double CANVAS_ORIGIN_X = 160;
    private static final double CANVAS_ORIGIN_Y = 120;
    private static final double NODE_COLUMN_WIDTH = 1_550;
    private static final double NODE_ROW_HEIGHT = 340;
    private static final double PROCESSOR_COLUMN_GAP = 520;
    private static final double PROCESSOR_ROW_GAP = 260;
    private static final String CSV_READER_TYPE = "org.apache.nifi.csv.CSVReader";
    private static final String CSV_WRITER_TYPE = "org.apache.nifi.csv.CSVRecordSetWriter";
    private static final String EXCEL_READER_TYPE = "org.apache.nifi.excel.ExcelReader";
    private static final String CONVERT_RECORD_TYPE = "org.apache.nifi.processors.standard.ConvertRecord";
    private static final String ROUTE_ON_ATTRIBUTE_TYPE = "org.apache.nifi.processors.standard.RouteOnAttribute";
    private static final String SPLIT_RECORD_TYPE = "org.apache.nifi.processors.standard.SplitRecord";
    private static final String EXECUTE_SQL_TYPE = "org.apache.nifi.processors.standard.ExecuteSQL";
    private static final String EVALUATE_JSON_PATH_TYPE = "org.apache.nifi.processors.standard.EvaluateJsonPath";
    private static final String UPDATE_ATTRIBUTE_TYPE = "org.apache.nifi.processors.attributes.UpdateAttribute";
    private static final String MERGE_RECORD_TYPE = "org.apache.nifi.processors.standard.MergeRecord";
    private static final String EXECUTE_SQL_RECORD_TYPE = "org.apache.nifi.processors.standard.ExecuteSQLRecord";
    private static final String PUT_SQL_TYPE = "org.apache.nifi.processors.standard.PutSQL";
    private static final String HIVE_RECORD_PUT_TYPE = "com.linewell.nifi.hive.HiveRecordPut";
    private static final String LINEWELL_DATABASE_RECORD_WRITER = "LinewellPutDatabaseRecord";
    private static final String LINEWELL_DATABASE_RECORD_MODE = "LINEWELL_PUT_DATABASE_RECORD";
    private static final String NATIVE_DATABASE_RECORD_MODE = "NIFI_PUT_DATABASE_RECORD";
    private static final String HIVE_LINEWELL_HDFS_WRITER = "PutHwHDFS";
    private static final String HIVE_LINEWELL_HDFS_MODE = "LINEWELL_HDFS";
    private static final String HIVE_BATCH_LAKE_WRITER = "PutHDFS";
    private static final String HIVE_BATCH_LAKE_MODE = "HDFS_BATCH";
    private static final String HIVE_STANDARD_WRITE_MODE = "HIVE_RECORD_PUT";
    private static final String HIVE_HDFS_CSV_WRITER_NAME_PROPERTY = "nifi.hive.hdfs.csv.writer.name";
    private static final String HIVE_HDFS_CSV_WRITER_DEFAULT_NAME = "PUBLIC-WRITER-CSV-HDFS";
    /**
     * ExecuteSQLRecord enrichment aliases are evaluated by the dictionary
     * database, rather than QueryRecord.  These otherwise-valid field names
     * collide with common Oracle/DM/MySQL SQL keywords and data-type names.
     */
    private static final Set<String> JDBC_RESERVED_ALIASES = Set.of(
            "ACTION", "DATE", "GROUP", "KEY", "LEVEL", "ORDER", "ROWID", "TIME", "TIMESTAMP", "USER", "VALUE");

    private final NifiClient nifi;
    private final boolean configuredRuntime;
    private final ManifestRegistry registry;
    private com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker mappingFunctions;
    public void setMappingFunctions(@org.springframework.context.annotation.Lazy com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker functions){mappingFunctions=functions;}

    /** Shared dictionary business receives only authorized plans and native service identifiers. */
    private <T>T multiValueRule(String operation,Object... fields) {
        if(mappingFunctions==null)throw new IllegalStateException("多值字典规则服务未配置");
        var input=new LinkedHashMap<String,Object>();for(int i=0;i<fields.length;i+=2)input.put((String)fields[i],fields[i+1]);
        return mappingFunctions.invokeForJava("nifi_multi_dictionary_v1",Map.of("operation",operation,"input",input));
    }

    /** Dispatches already-authorized datasource configuration; never logs connection inputs. */
    private <T> T datasourceConfig(String operation, Object... fields) {
        if (mappingFunctions == null) throw new IllegalStateException("数据源连接配置服务未配置");
        var input = new java.util.LinkedHashMap<String,Object>();
        for (int i=0;i<fields.length;i+=2) input.put((String)fields[i],fields[i+1]);
        return mappingFunctions.invokeForJava("nifi_datasource_config_v1", java.util.Map.of("operation",operation,"input",input));
    }

    /** Dispatches graph rules to the registered shared business without resource IO. */
    private <T> T canvasPolicy(String operation,Object... fields) {
        if(mappingFunctions==null)throw new IllegalStateException("画布规范与发布服务未配置");
        var input=new LinkedHashMap<String,Object>();for(int i=0;i<fields.length;i+=2)input.put((String)fields[i],fields[i+1]);
        return mappingFunctions.invoke("nifi_canvas_policy_v1",Map.of("operation",operation,"input",input));
    }

    /** Passes authorized in-process objects to registered codec rules; snapshots carry no credentials. */
    private <T> T jsonCodec(String operation,Object... fields) {
        if(mappingFunctions==null)throw new IllegalStateException("公共JSON编解码服务未配置");
        var input=new LinkedHashMap<String,Object>();input.put("client",nifi);
        for(int i=0;i<fields.length;i+=2)input.put((String)fields[i],fields[i+1]);
        return mappingFunctions.invoke("nifi_json_codec_v1",Map.of("operation",operation,"input",input));
    }

    /** Dispatches already-authorized compiler objects to the shared registered file business. */
    

    

    

    

    public void preflightMapping(Pipeline pipeline){
        pipeline=this.<Pipeline>canvasPolicy("forPublication","value",pipeline);
        Map<String,JsonNode> specs=javaMappingSpecifications(pipeline);
        if(!specs.isEmpty()){if(mappingFunctions==null)throw new IllegalStateException("统一字段规则服务未配置");
            var plans=compileMappingPlans(specs);sharedTargetProjections(pipeline,plans);nifi.requireMappingExtension();
            var textNumbers=Map.<String,List<String>>of();
            {}
        }
    }
    public void preflightGlobalRecordServices(Pipeline pipeline) {
        jsonCodec("resolve","pipeline",pipeline);
    }

    /** Verify the public Writer before a legacy full deployment can replace an existing flow. */
    public void preflightSqlRecordWriter(Pipeline pipeline) {
        if (usesSqlSourceRecordWriter(pipeline)) jsonCodec("resolve","pipeline",pipeline,"needsSqlTimeWriter",true);
    }

    private boolean usesSqlSourceRecordWriter(Pipeline pipeline) {
        return pipeline.dsl().nodes().stream().anyMatch(node -> {
            ComponentManifest manifest = registry.get(effectiveManifestKey(node));
            if (manifest == null || manifest.compile() == null) return false;
            Map<String, Object> config = manifestConfig(manifest, node.config());
            if (isExternalTransformSqlNode(manifest, config)) return true;
            if (!"source".equals(manifest.category()) || manifest.compile().processors() == null) return false;
            if (currentMaximumSource(config) && manifest.compile().processors().stream()
                    .anyMatch(spec -> NifiClient.isTableFetchProcessor(spec.type()))) return false;
            return manifest.compile().processors().stream().anyMatch(spec -> EXECUTE_SQL_RECORD_TYPE.equals(spec.type()));
        });
    }

    /** Validate all source configurations in memory, then query installed extensions once per publication. */
    public void preflightSources(Pipeline pipeline) {
        validateSourceReadConfigurations(pipeline);
        if (validateDateFetchConfigurations(pipeline)) nifi.requireDateFetchExtension();
        Map<String,JsonNode> sourceShapes=Map.of();
        {}
    }

    /** All auto schedules are already persisted. Read the selected runtime timezone once per graph. */
    public void preflightSchedules(Pipeline pipeline) {
        if (mappingFunctions == null) throw new IllegalStateException("批来源调度规则服务未配置");
        Boolean automatic = mappingFunctions.invoke("nifi_batch_schedule_v1",
                Map.of("operation", "validate", "input", Map.of("dsl", pipeline.dsl())));
        if (Boolean.TRUE.equals(automatic)) nifi.requireDailyScheduleZone();
    }

    /** Validate the selected writer bundle once for the whole graph before replacing any old group. */
    public void preflightWriters(Pipeline pipeline) {
        boolean linewell = false;
        boolean mongoIncremental = false;
        boolean timestampFormatter = false;
        boolean backfillProcessor = false;
        Pipeline.Node exactReaderNode=null;
        for (Pipeline.Node node : pipeline.dsl().nodes()) {
            Map<String, Object> config = node.config() == null ? Map.of() : node.config();
            {}
            boolean manualBackfill=Boolean.parseBoolean(configText(config,"manualBackfill"));
            boolean explicitBackfill=Boolean.parseBoolean(configText(config,"backfillSource"));
            if(manualBackfill||explicitBackfill) {
                if(!"source".equals(node.category())||!supportsSyncSettings(effectiveManifestKey(node)))
                    throw new NodeConfigException(node.id(),node.label(),manualBackfill?"manualBackfill":"backfillSource","补数入口只支持已配置的 JDBC 数据库来源",null);
                backfillWatermark(node,config);
                backfillProcessor=true;
            }
            if(explicitBackfill) {
                String where=firstNonBlankStatic(configText(config,"customWherePredicate"),configText(config,"whereClause"),configText(config,"additionalWhereClause"));
                if(!where.isBlank())validateWherePredicate(where);
                String query=firstNonBlankStatic(configText(config,"customQuery"),configText(config,"sql"));
                if(!query.isBlank()&&!isResultQuery(query))
                    throw new NodeConfigException(node.id(),node.label(),"customQuery","补数查询只支持 SELECT 或 WITH 查询",null);
            }
            if ("sink.jdbc".equals(node.manifestKey())) {
                if (exactReaderNode == null && !jdbcNumberColumns(config).isEmpty()) exactReaderNode = node;
                linewell |= LINEWELL_DATABASE_RECORD_MODE.equals(effectiveJdbcWriterType(config));
                if (Boolean.parseBoolean(configText(config, "insertThenMerge"))) {
                    Map<String,Object> fallback = new LinkedHashMap<>(config);
                    fallback.put("statementType", usesLinewellJdbcWriter(config) ? "MERGE" : "UPSERT");
                    if ("INSERT".equals(jdbcStatementType(configText(fallback,"statementType"),configText(config,"dbType"),fallback)))
                        throw new NodeConfigException(node.id(),node.label(),"insertThenMerge","当前目标写入组件不支持冲突后的更新写入",null);
                    normalizeJdbcSinkKeys(node, fallback, Set.of());
                }
            }
            {}
            {}
            {}
        }
        if(exactReaderNode!=null)requireExactJdbcReader(exactReaderNode);
        if (linewell) nifi.requireLinewellDatabaseRecordExtension();
        {}
        if (backfillProcessor && nifi.findProcessorType("org.apache.nifi.processors.standard.QueryDatabaseTableRecord").isEmpty())
            throw new IllegalStateException("当前 NiFi 节点缺少 QueryDatabaseTableRecord，无法生成备用补数入口；旧流程已保留");
        {}
    }

    private void requireExactJdbcReader(Pipeline.Node node) {
        JsonNode response=nifi.get("/flow/controller-service-types",JsonNode.class);
        String version=com.linewell.dataelement.mapping.core.MappingEngine.engineVersion();
        int matches=0;
        if(response!=null)for(JsonNode type:response.path("controllerServiceTypes")) {
            JsonNode bundle=type.path("bundle");
            if("com.linewell.dataelement.nifi.HaitongJdbcRecordReader".equals(type.path("type").asText())
                    &&"com.linewell.dataelement".equals(bundle.path("group").asText())
                    &&"haitong-mapping-nar".equals(bundle.path("artifact").asText())
                    &&version.equals(bundle.path("version").asText()))matches++;
        }
        if(matches!=1)throw new NodeConfigException(node.id(),node.label(),"targetColumns",
                "精确字段读取需要当前 NiFi 注册唯一匹配版本的 HaitongJdbcRecordReader（haitong-mapping-nar:"+version+"）；旧流程已保留",null);
    }

    /** The registered shared business validates the graph before one capability read. */
    

    private boolean validateDateFetchConfigurations(Pipeline pipeline) {
        boolean dateFetchRequired = false;
        for (Pipeline.Node node : pipeline.dsl().nodes()) {
            if (!supportsSyncSettings(effectiveManifestKey(node))) continue;
            if (Boolean.parseBoolean(configText(node.config(),"backfillSource"))) continue;
            for (String key : List.of("batchSize", "maxRowsPerRun")) {
                try { sourceRowCount(node.config(), key); }
                catch (IllegalStateException ex) {
                    throw new NodeConfigException(node.id(), node.label(), key, ex.getMessage(), ex);
                }
            }
            if (useNativeFullFetch(node.manifestKey(), node.config())) continue;
            try { sourceConfiguration(SOURCE_SYNC_RULES,"dateProperties","config",node.config(),"properties",new LinkedHashMap<>()); }
            catch (IllegalStateException ex) {
                throw new NodeConfigException(node.id(), node.label(), "incrementalColumn", ex.getMessage(), ex);
            }
            String registeredType=currentMaximumSource(node.config())?null:registeredWatermarkType(node.config());
            if(registeredType!=null) {
                String logical=com.linewell.dataelement.mapping.core.JdbcTemporalTypes.logicalType(registeredType,node.config());
                if(!"ANY".equals(logical)&&!Set.of("DATE","DATETIME").contains(logical))
                    throw new NodeConfigException(node.id(),node.label(),"incrementalColumn","时间分片字段 "+configText(node.config(),"incrementalColumn")
                            +" 的登记类型为 "+registeredType+"，当前组件只支持不带时区的 DATE/TIMESTAMP 时间水位",null);
            }
            dateFetchRequired |= !currentMaximumSource(node.config());
        }
        return dateFetchRequired;
    }
    private boolean currentMaximumSource(Map<String, Object> config) {
        return this.<Boolean>sourceConfiguration(SOURCE_SYNC_RULES,"currentMaximum","config",config);
    }

    private boolean useNativeFullFetch(String manifestKey, Map<String, Object> config) {
        return this.<Boolean>sourceConfiguration(SOURCE_SYNC_RULES,"nativeFull","key",manifestKey,"config",config);
    }

    private Map<String,JsonNode> javaMappingSpecifications(Pipeline pipeline){
        Map<String,JsonNode>specs=new LinkedHashMap<>();
        for(var node:pipeline.dsl().nodes())if(javaMappingRequested(node.config()==null?Map.of():node.config())){
            specs.put(node.id(),mappingJson(node.config().get("mappings")));
        }
        if(specs.isEmpty())return specs;
        if(mappingFunctions==null)throw new IllegalStateException("Magic映射上下文未配置");
        // One registered call enriches the whole saved design; business field/reference rules live in Magic.
        return mappingFunctions.invoke("nifi_mapping_context_v1",Map.of("pipeline",pipeline,"specifications",specs));
    }
    public boolean usesJavaMapping(Pipeline pipeline){var published=this.<Pipeline>canvasPolicy("forPublication","value",pipeline);return published.dsl()!=null&&published.dsl().nodes()!=null&&published.dsl().nodes().stream().anyMatch(n->javaMappingRequested(n.config()==null?Map.of():n.config()));}

    private static JsonNode mappingJson(Object value){try{return value instanceof String s?MAPPER.readTree(s):MAPPER.valueToTree(value);}catch(Exception ex){throw new MappingException("INVALID_JSON","映射JSON无效");}}
    private static boolean javaMappingRequested(Map<String,Object> cfg){JsonNode spec=mappingJson(cfg.get("mappings"));return spec!=null&&(spec.path("schemaVersion").asText().equals("2.0")||spec.path("executionEngine").asText().equals("JAVA_RECORD"));}
    /**
     * The address of this platform as seen from the NiFi execution network.
     * It is deliberately optional: ordinary remote APIs must retain the URL
     * registered by the user, while a registered loopback URL needs this
     * boundary-crossing address when NiFi is deployed in another host or
     * container.
     */
    private final Map<String, Object> sharedServiceLocks = new ConcurrentHashMap<>();

    @Autowired
    public DslCompiler(NifiClient nifi,@org.springframework.context.annotation.Lazy com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker functions,ManifestRegistry registry) {
        this.nifi=nifi;this.configuredRuntime=functions!=null;this.mappingFunctions=functions;this.registry=registry;
    }
    public DslCompiler(NifiClient nifi,ManifestRegistry registry){this(nifi,null,registry);}

    private static final int GROUPS_PER_ROW = 5;
    private static final double COLUMN_PITCH = 520;
    private static final double ROW_PITCH = 300;
    // Reserve a full native Process Group card plus space around it, including
    // cards that an operator has dragged between two grid cells.
    private static final double MIN_HORIZONTAL_SEPARATION = 480;
    private static final double MIN_VERTICAL_SEPARATION = 260;

    /** Finds the first free native group card position from one parent inventory. */
    public static Map<String, Double> nextGroupPosition(List<JsonNode> siblings) {
        Set<List<Double>> occupied = new LinkedHashSet<>();
        for (JsonNode group : siblings) {
            JsonNode pos = group.path("component").path("position");
            double x = pos.path("x").asDouble(0);
            double y = pos.path("y").asDouble(0);
            if (!Double.isFinite(x) || !Double.isFinite(y)) continue;
            double nearestRow = Math.floor(y / ROW_PITCH);
            // A card can obstruct only the nearby rows. Index these cells once
            // from the parent's existing inventory; no per-group remote reads.
            for (int offset = -1; offset <= 1; offset++) {
                double candidateY = (nearestRow + offset) * ROW_PITCH;
                if (candidateY < 0 || Math.abs(candidateY - y) >= MIN_VERTICAL_SEPARATION) continue;
                for (int column = 0; column < GROUPS_PER_ROW; column++) {
                    double candidateX = column * COLUMN_PITCH;
                    if (Math.abs(candidateX - x) < MIN_HORIZONTAL_SEPARATION) {
                        occupied.add(List.of(candidateX, candidateY));
                    }
                }
            }
        }
        // Fill the first free cell, left to right and then top to bottom. This
        // also reuses holes after deletion without moving any surviving group.
        for (long slot = 0; ; slot++) {
            List<Double> candidate = List.of((slot % GROUPS_PER_ROW) * COLUMN_PITCH,
                    (slot / GROUPS_PER_ROW) * ROW_PITCH);
            if (!occupied.contains(candidate)) return Map.of("x", candidate.get(0), "y", candidate.get(1));
        }
    }

    /**
     * 编译并部署 pipeline，返回编译产物（包含 processGroupId 与节点映射信息）。
     * 方法结束后 PG 处于 STOPPED，是否启动由上层控制器决定。
     */
    public CompileResult compile(Pipeline pipeline) {
        return compile(pipeline, null);
    }

    /**
     * 编译并部署 pipeline，并在根 PG 创建后立即回调其 id，
     * 便于上层提前持久化清理所需的关联信息。
     */
    public CompileResult compile(Pipeline pipeline, Consumer<String> processGroupCreatedCallback) {
        return compile(pipeline, processGroupCreatedCallback, null);
    }

    public CompileResult compile(Pipeline pipeline, Consumer<String> processGroupCreatedCallback,
            Map<String, Object> layout) {
        return compilePublished(this.<Pipeline>canvasPolicy("forPublication","value",pipeline),processGroupCreatedCallback,layout);
    }

    private CompileResult compilePublished(Pipeline pipeline, Consumer<String> processGroupCreatedCallback,
            Map<String, Object> layout) {
        Objects.requireNonNull(pipeline.dsl(), "Pipeline DSL is required");
        Pipeline.Node periodicSource = this.<Pipeline.Node>sourceConfiguration(SOURCE_SYNC_RULES,"periodicSource","pipeline",pipeline);
        if (periodicSource != null) sourceConfiguration(SOURCE_SYNC_RULES,"periodicPolicy","pipeline",pipeline,"source",periodicSource,"registry",registry);
        validateSourceReadConfigurations(pipeline);
        validateDateFetchConfigurations(pipeline);
        {}
        try (var runtime = nifi.bindRuntimeNode()) {
            return compileValidated(pipeline, processGroupCreatedCallback, layout, periodicSource);
        }
    }

    private CompileResult compileValidated(Pipeline pipeline, Consumer<String> processGroupCreatedCallback,
            Map<String, Object> layout,
            Pipeline.Node periodicSource) {
        preflightSchedules(pipeline);
        preflightWriters(pipeline);
        Map<String,Map<String,String>> programProperties=Map.of();
        Map<String,JsonNode> sourceShapes=Map.of();
        Map<String,JsonNode> javaSpecs=javaMappingSpecifications(pipeline);
        Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Prepared> preparedJavaPlans=javaSpecs.isEmpty()?Map.of():compileMappingPlans(javaSpecs);
        var targetProjections=sharedTargetProjections(pipeline,preparedJavaPlans);
        Map<String,List<String>> hiveNumericText=Map.of();
        Pipeline.Node timestampSink=null;
        Set<String> timestampNodes=jsonCodec("timestampNodes","pipeline",pipeline);
        for(var node:pipeline.dsl().nodes())if("sink.jdbc".equals(node.manifestKey())&&timestampNodes.contains(node.id())
                &&node.config()!=null){
            for(var column:targetColumnMetadata(node.config()))if("DATETIME".equals(com.linewell.dataelement.mapping.core.JdbcTemporalTypes.logicalType(column.type(),node.config()))){timestampSink=node;break;}
            if(timestampSink!=null)break;
        }
        if((timestampSink!=null))
            requireExactJdbcReader(timestampSink!=null?timestampSink:pipeline.dsl().nodes().stream().filter(node->false).findFirst().orElseThrow());
        Map<String,Object> globalJson = jsonCodec("resolve","pipeline",pipeline,"needsSqlTimeWriter",usesSqlSourceRecordWriter(pipeline));
        {}
        String controllerServiceScopeId = layout == null ? "" : (String) layout.get("controllerServiceScopeId");
        boolean hiveHdfsOutput = false;
        String hiveCsvWriterId = (null);
        String parentId = layout == null ? nifi.getRootProcessGroupId() : (String) layout.get("parentId");
        String pgName = layout != null && (String) layout.get("name") != null ? (String) layout.get("name")
                : pipeline.name() == null ? pipeline.id() : pipeline.name();
        Map<?, ?> position = layout == null
                ? nextGroupPosition(nifi.listProcessGroups(parentId))
                : (Map<?, ?>) layout.get("position");
        NifiEntity pg = layout == null
                ? nifi.createProcessGroup(parentId, pgName, ((Number) position.get("x")).doubleValue(), ((Number) position.get("y")).doubleValue())
                : nifi.createProcessGroup(parentId, pgName, ((Number) position.get("x")).doubleValue(), ((Number) position.get("y")).doubleValue(), (String) layout.get("comments"));
        String rootPgId = pg.id();
        if (processGroupCreatedCallback != null) processGroupCreatedCallback.accept(rootPgId);
        String pgId = periodicSource == null ? rootPgId
                : nifi.createSerialBatchGroup(rootPgId, "全量同步批次（上一轮完成后再执行）", 700, 120).id();
        String batchInputId = periodicSource == null ? null : nifi.createInputPort(pgId, "单轮全量触发").id();
        String triggerId = null;
        if (periodicSource != null) {
            Map<String, Object> sourceCfg = periodicSource.config();
            triggerId = nifi.createProcessor(rootPgId, "org.apache.nifi.processors.standard.GenerateFlowFile",
                    "定时全量触发", 160, 120, Map.of("Batch Size", "1", "Custom Text", "full-sync"),
                    firstNonBlankStatic(configText(sourceCfg, "schedulingPeriod"), "60 sec"),
                    firstNonBlankStatic(configText(sourceCfg, "schedulingStrategy"), "TIMER_DRIVEN")).id();
            nifi.executeOnPrimaryNode(triggerId);
            nifi.connectBatchTrigger(rootPgId, triggerId, pgId, batchInputId);
        }
        log.info("Created NiFi PG {} for pipeline {}", pgId, pipeline.id());

        // Reuse the selected node's public JSON codecs without changing their properties or state.
        Map<String, String> sharedGlobalCs = new HashMap<>();
        Set<String> hiveInputNodes=Set.of();
        sharedGlobalCs.put("jsonReader", ((String)globalJson.get("readerId")));
        sharedGlobalCs.put("jsonWriter", ((String)globalJson.get("writerId")));
        if(globalJson.get("timeWriterId")!=null)
            sharedGlobalCs.put("timeJsonWriter",(String)globalJson.get("timeWriterId"));
        sharedGlobalCs.put("hiveJsonReader", ((String)globalJson.get("readerId")));

        // 节点编译上下文：记录每个节点在 NiFi 中创建出来的 CS/Processor 实体 ID。
        Map<String, NodeCompilation> compiled = new LinkedHashMap<>();
        // 预缓存每个节点的 manifest、配置与原生画布布局，供后续阶段使用。
        Map<String, ComponentManifest> manifestByNode = new LinkedHashMap<>();
        Map<String, Map<String, Object>> cfgByNode = new LinkedHashMap<>();
        Map<String, NodeLayout> layoutByNode = assignNodeLayouts(pipeline.dsl());
        Map<String, MappingEngine.CompiledMapping> fieldMappingPlans = new LinkedHashMap<>();
        Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Prepared> javaMappingPlans=new LinkedHashMap<>();
        Set<String> sourceConfigOnlyNodes = new LinkedHashSet<>();
        Map<String,Map<String,String>> dateFetchPoolCandidates=new LinkedHashMap<>();

        // ---- PHASE 1：创建所有 Controller Service（初始为 DISABLED）。----
        for (Pipeline.Node n : pipeline.dsl().nodes()) {
            Map<String,String> sharedCs = sharedJsonForNode(sharedGlobalCs,globalJson,n.id());
            ComponentManifest m = registry.get(effectiveManifestKey(n));
            if (m == null) {
                throw new IllegalStateException("Unknown manifest: " + n.manifestKey());
            }
            CompileSpec spec = m.compile();
            if (spec == null) {
                throw new IllegalStateException("Manifest " + m.key() + " has no compile spec");
            }
            NodeCompilation nc = new NodeCompilation();
            compiled.put(n.id(), nc);
            manifestByNode.put(n.id(), m);

            Map<String, Object> cfg = manifestConfig(m, n.config());
            {}
            // Runtime service IDs are assigned below from registered metadata, never accepted from a draft.
            cfg.remove("_runtimeJdbcTimestampReader");
            if (periodicSource != null && "sink.jdbc".equals(m.key())) {
                String strategy = this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"fullStrategy","config",periodicSource.config());
                cfg.put("statementType", "TRUNCATE_RELOAD".equals(strategy) ? "INSERT"
                        : usesLinewellJdbcWriter(cfg) && this.<Boolean>sourceConfiguration(SOURCE_SYNC_RULES,"linewellOracleTarget","dbType",configText(cfg,"dbType")) ? "MERGE" : "UPSERT");
                if ("TRUNCATE_RELOAD".equals(strategy)) cfg.put("writerType", NATIVE_DATABASE_RECORD_MODE);
            }
            {}
            {}
            if ("source".equals(m.category())) {
                inferDbTypeFromSourceManifest(n.manifestKey(), m.key()).ifPresent(dbType ->
                        cfg.putIfAbsent("dbType", dbType));
                normalizeJdbcSourceConfig(cfg, m.key());
            }
            {}
            cfg.remove("_runtimeHiveTargetInput");
            cfg.remove("_runtimeGovernedAuditFields");
            {}
            cfgByNode.put(n.id(), cfg);

            // HDFS writers use the server-managed CSV writer and Kerberos files,
            // not the HiveServer2 connection pool declared for HiveRecordPut.
            boolean unsecuredOpenSourceHive = false;
            // The isolated source driver authenticates each connection with its own
            // JAAS Subject and explicit files. A second native NiFi Kerberos service
            // would require unrelated JVM-wide nifi.kerberos.krb5.file configuration.
            boolean isolatedHiveSource = false;
            {}
            if ((spec.controllerServices() != null)) {
                for (var csSpec : spec.controllerServices()) {
                    {}
                    Map<String, String> resolved = resolveProps(csSpec.properties(), cfg, nc.csIds, sharedCs);
                    String serviceType = resolveString(csSpec.type(), cfg, nc.csIds, sharedCs);
                    if ("source".equals(m.category()) && "dbcp".equals(csSpec.localId())
                            && "org.apache.nifi.dbcp.DBCPConnectionPool".equals(serviceType)) {
                        String kerberosService = resolved.get("Kerberos User Service");
                        resolved = buildSourceDbcpProperties(cfg);
                        if (kerberosService != null) resolved.put("Kerberos User Service",kerberosService);
                    }
                    {}
                    appendJdbcDriverProperties(serviceType, cfg, resolved);
                    NifiEntity cs = createOrReuseControllerService(pgId, controllerServiceScopeId,
                            serviceType, n.label() + "/" + csSpec.localId(), resolved);
                    nc.csIds.put(csSpec.localId(), cs.id());
                    if("source".equals(m.category())&&"dbcp".equals(csSpec.localId())
                            &&"org.apache.nifi.dbcp.DBCPConnectionPool".equals(serviceType)
                            &&requiresOracleDateFetchPool(m,cfg,resolved)) {
                        Map<String,String> fetchProperties=new LinkedHashMap<>(resolved);
                        // The installed date fetcher calls getObject on timestamp MIN/MAX values.
                        // Confine Oracle's standard Timestamp transport to this task-local pool:
                        // applying J2EE13Compliant to ExecuteSQL/backfill can turn unconstrained
                        // NUMBER metadata/results into FLOAT/Double and lose business precision.
                        fetchProperties.put("oracle.jdbc.J2EE13Compliant","true");
                        dateFetchPoolCandidates.put(n.id(),fetchProperties);
                    }
                }
            }
            {}
            {}
        }

        // Batch registration reads once before ordered node compilation; per-ID errors stay deferred.
        Map<String,Object> legacySpecifications = new LinkedHashMap<>();
        for (Pipeline.Node node : pipeline.dsl().nodes()) {
            var manifest = manifestByNode.get(node.id());
            var config = cfgByNode.get(node.id());
            if (manifest != null && config != null && isFieldMappingTransform(manifest) && !javaMappingRequested(config))
                legacySpecifications.put(node.id(), config.get("mappings"));
        }
        Map<String,Object> legacyConnections = legacySpecifications.isEmpty() ? Map.of()
                : mappingFunctions.invokeOrThrow("nifi_legacy_sql_compile_v1", Map.of("operation","prepareConnections",
                        "input",Map.of("specifications",legacySpecifications)));

        for (Pipeline.Node n : pipeline.dsl().nodes()) {
            ComponentManifest manifest = manifestByNode.get(n.id());
            Map<String, Object> cfg = cfgByNode.get(n.id());
            if (manifest == null || cfg == null) continue;
            if (isFieldMappingTransform(manifest)) {
                try {
                    // 数据上报模板将登记字段中文名作为 CSV/Excel 首行表头，而目标表
                    // 使用英文列名。仅这些带首行表头的格式需要在编译 QueryRecord
                    // 前转换输入列名；JSON 的字段名本来就是接口约定的物理英文列名。
                    Map<String, Object> sourceCfg = resolveUpstreamSourceConfig(pipeline, n.id(), manifestByNode, cfgByNode);
                    {}
                    if(javaMappingRequested(cfg)){
                        if(mappingFunctions==null)throw new IllegalStateException("统一字段规则服务未配置");
                        var javaPlan=preparedJavaPlans.get(n.id());javaMappingPlans.put(n.id(),javaPlan);
                        var outputs=javaPlan.plan().outputFields();fieldMappingPlans.put(n.id(),new MappingEngine.CompiledMapping("","",List.of(),outputs,outputs,outputs));
                        NodeCompilation compilation=compiled.get(n.id());
                        compilation.csIds.put("typed-json-reader", ((String)globalJson.get("readerId")));
                        compilation.csIds.put("typed-json-writer", jsonCodec("writerForNode","selection",globalJson,"nodeId",n.id()));
                        for(var connection:javaPlan.connections().entrySet()){
                            NifiEntity service=nifi.createControllerService(pgId,"org.apache.nifi.dbcp.DBCPConnectionPool",n.label()+"/字典连接",buildSourceDbcpProperties(connection.getValue()));
                            compilation.csIds.put("dict:"+connection.getKey(),service.id());
                        }
                        if(!javaPlan.plan().dictionaries().isEmpty()){
                            Map<String,String> properties=new LinkedHashMap<>();javaPlan.connections().keySet().forEach(id->properties.put(id,compilation.csIds.get("dict:"+id)));
                            properties.put("authorized-definitions",javaPlan.plan().document().path("dictionaryBindings").toString());
                            properties.put("snapshot-payloads",javaPlan.snapshots().toString());
                            NifiEntity service=nifi.createControllerService(pgId,"com.linewell.dataelement.nifi.JdbcHaitongDictionaryService",n.label()+"/批量字典服务",properties);compilation.csIds.put("dictionary-batch",service.id());
                        }
                        continue;
                    }
                    MappingEngine.CompiledMapping plan = withLookupDataSources(
                            mappingFunctions.<MappingEngine.CompiledMapping>invokeOrThrow("nifi_legacy_sql_compile_v1", Map.of("operation","compilePlan","input",cn.hutool.core.lang.Dict.of("raw",cfg.get("mappings"),"authorizedSources",legacyConnections))), sourceCfg);
                    fieldMappingPlans.put(n.id(), plan);
                    if (isFieldEnrichmentTransform(manifest)
                            && sourceDbPushdownRequested(cfg)
                            && mappingFunctions.<Boolean>invokeOrThrow("nifi_legacy_sql_compile_v1", Map.of("operation","supportsSourceDbPushdown","input",cn.hutool.core.lang.Dict.of("raw",cfg.get("mappings"))))
                            && canPushFieldEnrichmentToSource(plan, sourceCfg)) {
                        cfg.put("_runtimeSourceSql", mappingFunctions.<String>invokeOrThrow("nifi_legacy_sql_compile_v1",Map.of("operation","compileSourceDbQuery",
                                "input",cn.hutool.core.lang.Dict.of("raw",cfg.get("mappings"),"sourceTableSql",sourceSqlTable(sourceCfg),
                                        "sourceAlias","src","authorizedSources",legacyConnections,
                                        "identifier",(org.ssssssss.script.runtime.function.MagicScriptLambdaFunction)(context,arguments)->sourceSqlIdentifier((String)arguments[0],sourceCfg)))));
                    }
                    if (!plan.lookups().isEmpty() && !isSourceDbFieldEnrichmentNode(manifest, cfg)) {
                        Set<String> lookupConnectionKeys = new LinkedHashSet<>();
                        for (MappingEngine.LookupPlan lookup : plan.lookups()) {
                            if (lookup.recordLookup() != null && lookup.recordLookupInline()) continue;
                            String key = lookupConnectionKey(lookup);
                            if (!lookupConnectionKeys.add(key)) continue;
                            Map<String, Object> lookupCfg = lookup.dataSource() == null || lookup.dataSource().isEmpty()
                                    ? sourceCfg : lookup.dataSource();
                            NifiEntity cs = nifi.createControllerService(pgId, "org.apache.nifi.dbcp.DBCPConnectionPool",
                                    n.label() + "/" + key, buildSourceDbcpProperties(lookupCfg));
                            compiled.get(n.id()).csIds.put(key, cs.id());
                        }
                    }
                } catch (IllegalStateException ex) {
                    throw new NodeConfigException(n.id(), n.label(), "mappings", ex.getMessage(), ex);
                }
            }
            if (isExternalTransformSqlNode(manifest, cfg)) {
                Map<String, Object> sourceCfg = resolveUpstreamSourceConfig(pipeline, n.id(), manifestByNode, cfgByNode);
                NifiEntity cs = nifi.createControllerService(pgId, "org.apache.nifi.dbcp.DBCPConnectionPool",
                        n.label() + "/sql-dbcp", buildSourceDbcpProperties(sourceCfg));
                compiled.get(n.id()).csIds.put("sql-dbcp", cs.id());
            }
        }
        // Hidden runtime hints are always replaced from the just-authorized plans.
        cfgByNode.values().forEach(config->config.remove("_runtimeTargetProjectionFields"));
        targetProjections.forEach((node,plan)->cfgByNode.get(node).put("_runtimeTargetProjectionFields",plan.outputFields()));
        applyGovernedAuditFields(pipeline,cfgByNode,fieldMappingPlans);
        Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Plan> archivedPlans=new LinkedHashMap<>();javaMappingPlans.forEach((node,plan)->archivedPlans.put(node,plan.plan()));
        Map<String,String> planVersionIds=mappingFunctions==null?Map.of():mappingFunctions.invoke("nifi_mapping_plan_archive_v1",Map.of("pipeline",pipeline,"plans",archivedPlans));
        // Mapping consumers use the same public Reader, including chained mappings and JDBC sinks.
        if(pipeline.dsl().edges()!=null)for(var edge:pipeline.dsl().edges())if(javaMappingPlans.containsKey(edge.source())&&compiled.containsKey(edge.target())){
            compiled.get(edge.target()).csIds.put("jsonReader", ((String)globalJson.get("readerId")));
        }
        // MongoDB needs a document reader so missing embedded keys remain distinct from explicit nulls.
        String mongoReaderId = null;
        for (var node : pipeline.dsl().nodes()) {
            continue;
            
            
        }
        // Final JDBC readers and INSERT projections share the same exact physical-type boundary.
        // Other fields retain the selected public JSON codec's inference and time settings.
        for (var node : pipeline.dsl().nodes()) {
            if (!"sink.jdbc".equals(manifestByNode.get(node.id()).key())) continue;
            Map<String,Object> cfg = cfgByNode.get(node.id());
            List<String> binary = oracleBlobColumns(cfg);
            List<String> numbers = jdbcNumberColumns(cfg);
            List<String> dates=jdbcTemporalFields(cfg,"DATE"),times=jdbcTemporalFields(cfg,"TIME");
            List<String> timestamps = new ArrayList<>();
            if (!usesLinewellJdbcWriter(cfg) && ((Set<String>)globalJson.get("timestampNodes")).contains(node.id())) {
                for (var column : targetColumnMetadata(cfg)) {
                    if ("DATETIME".equals(com.linewell.dataelement.mapping.core.JdbcTemporalTypes.logicalType(column.type(),cfg))) timestamps.add(column.name());
                }
            }
            if(!numbers.isEmpty() || !timestamps.isEmpty() || !dates.isEmpty() || !times.isEmpty()){
                Map<String,String> properties=new LinkedHashMap<>(jsonCodec("readerProperties","selection",globalJson,"nodeId",node.id()));
                properties.put("number-fields",MAPPER.valueToTree(numbers).toString());
                if(!binary.isEmpty())properties.put("binary-fields",MAPPER.valueToTree(binary).toString());
                if(!timestamps.isEmpty())properties.put("timestamp-fields",MAPPER.valueToTree(timestamps).toString());
                if(!dates.isEmpty())properties.put("date-fields",MAPPER.valueToTree(dates).toString());
                if(!times.isEmpty())properties.put("time-fields",MAPPER.valueToTree(times).toString());
                var service=nifi.createControllerService(pgId,"com.linewell.dataelement.nifi.HaitongJdbcRecordReader",node.label()+"/JDBC精确字段Reader",properties);
                compiled.get(node.id()).csIds.put("jdbc-value-reader",service.id());continue;
            }
            if (binary.isEmpty()) continue;
            var service = nifi.createControllerService(pgId, "com.linewell.dataelement.nifi.HaitongBinaryRecordReader",
                    node.label()+"/二进制字段Reader", Map.of("delegate-reader",((String)globalJson.get("readerId")),"binary-fields",MAPPER.valueToTree(binary).toString()));
            compiled.get(node.id()).csIds.put("jdbc-value-reader", service.id());
        }
        // The final Linewell boundary receives the same exact Timestamp carriers. Intermediate
        // QueryRecord/JSON steps keep full-fraction text rather than coercing it through SQL timestamps.
        for(var node:pipeline.dsl().nodes()){
            Map<String,Object> cfg=cfgByNode.get(node.id());
            if(!"sink.jdbc".equals(node.manifestKey())||!((Set<String>)globalJson.get("timestampNodes")).contains(node.id())||!usesLinewellJdbcWriter(cfg))continue;
            List<String> timestamps=new ArrayList<>();
            for(var column:targetColumnMetadata(cfg))if("DATETIME".equals(com.linewell.dataelement.mapping.core.JdbcTemporalTypes.logicalType(column.type(),cfg)))timestamps.add(column.name());
            List<String> dates=jdbcTemporalFields(cfg,"DATE"),times=jdbcTemporalFields(cfg,"TIME");
            if(timestamps.isEmpty()&&dates.isEmpty()&&times.isEmpty())continue;
            Map<String,String> properties=new LinkedHashMap<>(jsonCodec("readerProperties","selection",globalJson,"nodeId",node.id()));
            properties.put("number-fields",MAPPER.valueToTree(jdbcNumberColumns(cfg)).toString());
            List<String> binary=oracleBlobColumns(cfg);if(!binary.isEmpty())properties.put("binary-fields",MAPPER.valueToTree(binary).toString());
            properties.put("timestamp-fields",MAPPER.valueToTree(timestamps).toString());
            if(!dates.isEmpty())properties.put("date-fields",MAPPER.valueToTree(dates).toString());
            if(!times.isEmpty())properties.put("time-fields",MAPPER.valueToTree(times).toString());
            String id=nifi.createControllerService(pgId,"com.linewell.dataelement.nifi.HaitongJdbcRecordReader",node.label()+"/JDBC完整时间Reader",properties).id();
            compiled.get(node.id()).csIds.put("jdbc-timestamp-reader",id);cfg.put("_runtimeJdbcTimestampReader",id);
        }
        // Every Hive JSON reread must preserve the same authorized canonical numeric fields.
        // Create the branch reader before the shared enable phase, never inside processor creation.
        for(Pipeline.Node node:pipeline.dsl().nodes()) {
            continue;
            
            
            
            
            
            
            // Audit epoch values belong to the millisecond formatter, before any timestamp-text reader.
            // With no other exact fields, reuse the public JSON reader instead of creating an empty JDBC reader.
            
            
            // 数值/布尔精确Reader未声明时间列时，不让公共Writer的时间格式推断普通STRING内容。
            
            
            
            
            
            
            
            
            
        }
        Map<String, String> hiveHdfsWriterTypes = new LinkedHashMap<>();
        {}

        sourceConfigOnlyNodes.addAll(resolveSourceConfigOnlyNodes(pipeline, manifestByNode, cfgByNode));
        attachExternalSqlPreStatementsToDownstreamSinks(pipeline, manifestByNode, cfgByNode);
        // An external SQL transform borrows source configuration but never creates its fetcher.
        // Decide from the expanded graph before allocating any private compatibility pool.
        for(Pipeline.Node node:pipeline.dsl().nodes()) {
            Map<String,String> properties=dateFetchPoolCandidates.get(node.id());
            if(properties==null||sourceConfigOnlyNodes.contains(node.id()))continue;
            NifiEntity pool=nifi.createControllerService(pgId,"org.apache.nifi.dbcp.DBCPConnectionPool",node.label()+"/date-fetch-dbcp",properties);
            compiled.get(node.id()).csIds.put("date-fetch-dbcp",pool.id());
        }

        // ---- PHASE 2：批量启用 CS，并等待全部进入 ENABLED。----
        // 顺序很关键：若 CS 仍在 ENABLING，NiFi 会拒绝启动依赖它的处理器。
        Set<String> allCs = new LinkedHashSet<>(sharedGlobalCs.values());
        compiled.values().forEach(nc -> allCs.addAll(nc.csIds.values()));
        allCs.removeAll(((Set<String>)globalJson.get("ids")));
        // 受管服务按所属流程组批量启用，共用一次就绪期限；公共CSV Writer只核验状态。
        nifi.enableControllerServices(pgId, allCs,
                hiveCsvWriterId == null ? Set.of() : Set.of(hiveCsvWriterId), 30_000L);

        // ---- PHASE 3：创建处理器，并建立节点内部连线。----
        for (Pipeline.Node n : pipeline.dsl().nodes()) {
            Map<String,String> sharedCs = sharedJsonForNode(sharedGlobalCs,globalJson,n.id());
            ComponentManifest m = manifestByNode.get(n.id());
            CompileSpec spec = m.compile();
            NodeCompilation nc = compiled.get(n.id());
            Map<String, Object> cfg = cfgByNode.get(n.id());
            NodeLayout nodeLayout = layoutByNode.get(n.id());
            if (nc.csIds.containsKey("jdbc-value-reader")) {
                sharedCs.put("jsonReader", nc.csIds.get("jdbc-value-reader"));
                nc.csIds.put("jsonReader", nc.csIds.get("jdbc-value-reader"));
            }
            if(nc.csIds.containsKey("hive-value-reader"))sharedCs.put("hiveJsonReader",nc.csIds.get("hive-value-reader"));

            if (sourceConfigOnlyNodes.contains(n.id())) {
                continue;
            }

            {}

            {}

            {}

            {}

            if ("source".equals(m.category()) && Boolean.parseBoolean(configText(cfg,"backfillSource"))) {
                buildBackfillSource(pgId,n,nc,nodeLayout,cfg,sharedCs);
                continue;
            }

            if ("source".equals(m.category()) && currentMaximumSource(cfg)
                    && spec.processors() != null && spec.processors().stream()
                        .anyMatch(p -> NifiClient.isTableFetchProcessor(p.type()))) {
                // Existing 2.9.0 has no Initial Load Strategy. Retain the proven
                // NiFi-native initialization path for this saved synchronization mode.
                buildCurrentMaxSource(pgId, n, m, nc, nodeLayout, cfg, sharedCs);
                continue;
            }

            if ("sink.jdbc".equals(m.key())) {
                Set<String> availableFields = resolveUpstreamOutputFields(
                        pipeline, n.id(), manifestByNode, cfgByNode, fieldMappingPlans);
                normalizeJdbcSinkKeys(n, cfg, availableFields);
                normalizeJdbcSinkTableName(cfg);
                boolean typedJavaInput=pipeline.dsl().edges()!=null&&pipeline.dsl().edges().stream().anyMatch(e->e.target().equals(n.id())&&javaMappingPlans.containsKey(e.source()));
                boolean insertAuditProjection = requiresLinewellInsertAuditProjection(m, cfg, availableFields);
                if (Boolean.parseBoolean(configText(cfg,"insertThenMerge"))) {
                    buildInsertThenMergeJdbcSink(pgId,n,m,spec,nc,nodeLayout,cfg,sharedCs,availableFields,!typedJavaInput);
                    continue;
                }
                if (insertAuditProjection || hasAvailableTemporalTargetColumns(cfg, availableFields)&&!typedJavaInput) {
                    buildTemporalJdbcSink(pgId, n, m, spec, nc, nodeLayout, cfg, sharedCs, availableFields,
                            !typedJavaInput, insertAuditProjection);
                    continue;
                }
            }

            {}

            if (isSourceDbFieldEnrichmentNode(m, cfg)) {
                buildExternalSqlTransform(pgId, pipeline, n, nc, nodeLayout, cfg, sharedCs, manifestByNode, cfgByNode, compiled);
                continue;
            }

            if (isFieldMappingTransform(m)) {
                if(javaMappingPlans.containsKey(n.id())){buildJavaMapping(pgId,n,nc,javaMappingPlans.get(n.id()),sharedCs,planVersionIds.get(n.id()),pipeline.id()+":"+n.id(),jdbcAliasesForInput(pipeline,n.id()),false,globalJson);continue;}
                MappingEngine.CompiledMapping plan = fieldMappingPlans.get(n.id());
                if (plan != null && !plan.lookups().isEmpty()) {
                    buildFieldMappingLookupChain(pgId, pipeline, n, spec, nc, nodeLayout, plan,
                            sharedCs, manifestByNode, cfgByNode);
                    continue;
                }
            }

            if (isExternalTransformSqlNode(m, cfg)) {
                buildExternalSqlTransform(pgId, pipeline, n, nc, nodeLayout, cfg, sharedCs, manifestByNode, cfgByNode, compiled);
                continue;
            }

            int sqlInputCount = incomingEdgeCount(pipeline, n.id());
            if (isMultiInputFlowFileSqlNode(pipeline, n.id(), m, cfg)) {
                buildFlowFileSqlTransform(pgId, n, nc, nodeLayout, cfg, sharedCs, sqlInputCount);
                continue;
            }

            if (spec.processors() != null) {
                int row = 0;
                for (var pSpec : spec.processors()) {
                    Map<String, String> resolved = resolveProps(pSpec.properties(), cfg, nc.csIds, sharedCs);
                    {}
                    applyJdbcSinkPreProcessingSql(m, pSpec.localId(), cfg, resolved);
                    normalizeLinewellJdbcSinkProperties(m, pSpec.localId(), cfg, resolved);
                    // 字段映射节点：将前端 mappings 编译成 NiFi 可执行查询表达式。
                    if (isFieldMappingTransform(m) && "map".equals(pSpec.localId())) {
                        try {
                            var mappingPlan = fieldMappingPlans.get(n.id());
                            if (mappingPlan == null) mappingPlan = mappingFunctions.invokeOrThrow("nifi_legacy_sql_compile_v1",
                                    Map.of("operation","compilePlan","input",cn.hutool.core.lang.Dict.of("raw",cfg.get("mappings"),"authorizedSources",legacyConnections)));
                            resolved.put("success", mappingPlan.baseQuery());
                        } catch (IllegalStateException ex) {
                            throw new NodeConfigException(n.id(), n.label(), "mappings", ex.getMessage(), ex);
                        }
                    }
                    applyIncrementalSourceOptions(m, pSpec.localId(), cfg, resolved);
                    applySourceFetchDatabaseType(m, pSpec.type(), cfg, resolved);
                    if (NifiClient.isTableFetchProcessor(pSpec.type())) {
                        if (useNativeFullFetch(m.key(), cfg)) {
                            sourceConfiguration(SOURCE_SYNC_RULES,"nativeFullProperties","properties",resolved);
                            String databaseType = nifiDatabaseType(configText(cfg, "dbType"));
                            resolved.put("Database Type", databaseType);
                            if ("Generic".equals(databaseType)) {
                                // NiFi's generic paging uses LIMIT/OFFSET, which is not portable.
                                resolved.put("Partition Size", "0");
                                resolved.remove("Custom ORDER BY Column");
                            }
                        } else {
                            sourceConfiguration(SOURCE_SYNC_RULES,"dateProperties","config",cfg,"properties",resolved);
                        }
                    }
                    applySourceRecordQueryOptions(m, pSpec.type(), cfg, resolved, sharedCs);
                    // Processors in one DSL component stay on the same row;
                    // NodeLayout has already separated topological columns and
                    // branch lanes so these cards cannot overlap another node.
                    double x = nodeOriginX(nodeLayout) + row * PROCESSOR_COLUMN_GAP;
                    double y = nodeOriginY(nodeLayout);
                    String period = pSpec.schedulingPeriod() == null ? null
                            : resolveString(pSpec.schedulingPeriod(), cfg, nc.csIds, sharedCs);
                    if (period != null && period.isBlank()) period = null;
                    String strategy = pSpec.schedulingStrategy() == null ? null
                            : resolveString(pSpec.schedulingStrategy(), cfg, nc.csIds, sharedCs);
                    String configuredStrategy = stringConfig(cfg, "schedulingStrategy");
                    if (pSpec.schedulingPeriod() != null && !configuredStrategy.isBlank()) {
                        strategy = configuredStrategy;
                    }
                    if (periodicSource != null) {
                        // The parent trigger owns the schedule. All child processors consume inputs.
                        period = null;
                        strategy = "TIMER_DRIVEN";
                    }
                    if (strategy != null && strategy.isBlank()) strategy = null;
                    String processorType = resolveProcessorType(m, pSpec.localId(), pSpec.type(), cfg);
                    {}
                    if(NifiClient.DATE_TABLE_FETCH_TYPE.equals(processorType)&&nc.csIds.containsKey("date-fetch-dbcp"))
                        resolved.put("Database Connection Pooling Service",nc.csIds.get("date-fetch-dbcp"));
                    log.info("Create processor node={} manifest={} localId={} type={}",
                            n.id(), m.key(), pSpec.localId(), processorType);
                    //创建处理器
                    NifiEntity proc = nifi.createProcessor(pgId, processorType,
                            n.label() + "/" + pSpec.localId(),
                            x, y, resolved, period, strategy);
                    nc.processorIds.put(pSpec.localId(), proc.id());
                    // A periodic batch feeds the fetcher through its input port. NiFi
                    // rejects PRIMARY execution for processors with incoming connections.
                    if (periodicSource == null && NifiClient.isTableFetchProcessor(pSpec.type())) {
                        nifi.executeOnPrimaryNode(proc.id());
                    }
                    {}
                    row++;
                }
            }

            if (spec.internalConnections() != null) {
                for (var ic : spec.internalConnections()) {
                    String src = nc.processorIds.get(ic.from());
                    String dst = nc.processorIds.get(ic.to());
                    if (src == null || dst == null) {
                        throw new IllegalStateException("Bad internal connection in " + m.key()
                                + ": " + ic.from() + "->" + ic.to());
                    }
                    nifi.createConnection(pgId, src, "PROCESSOR", dst, "PROCESSOR",
                            List.of(ic.relationship()));
                    nc.usedOutgoing.computeIfAbsent(src, k -> new LinkedHashSet<>()).add(ic.relationship());
                }
            }

            nc.inletProcessorId = spec.inlet() == null ? null : nc.processorIds.get(spec.inlet());
            {}
            if (spec.outlets() != null) {
                for (var o : spec.outlets()) {
                    nc.outlets.put(o.name(), new Outlet(nc.processorIds.get(o.processorRef()), o.relationship()));
                }
            }
        }

        prependSharedTargetProjections(pgId,pipeline,compiled,targetProjections,globalJson);
        // Normalize the authorized source once, before any filter, branch or target mapping.
        {}

        Map<String,String> nativeBackfills=buildAutomaticBackfillSources(pgId,pipeline,compiled,cfgByNode,layoutByNode,sharedGlobalCs,globalJson);

        // ---- PHASE 4：创建跨组件边连接（源 outlet -> 目标 inlet）。----
        Map<String, String> edgeConnectionIds = new LinkedHashMap<>();
        if (pipeline.dsl().edges() != null) {
            for (Pipeline.Edge e : pipeline.dsl().edges()) {
                if (isSourceConfigOnlyEdge(e, manifestByNode, cfgByNode)) {
                    continue;
                }
                NodeCompilation src = compiled.get(e.source());
                NodeCompilation dst = compiled.get(e.target());
                if (src == null || dst == null) {
                    throw new IllegalStateException("Edge references unknown node: " + e.source() + "->" + e.target());
                }
                if (dst.inletProcessorId == null) {
                    throw new IllegalStateException("Target component has no inlet: edge " + e.id());
                }
                Outlet out = resolveOutlet(src, e.outlet());
                if (out == null) {
                    throw new IllegalStateException("Source component has no outlet: edge " + e.id());
                }
                NifiEntity connection = dst.processorIds.containsKey("hive-merge")
                        ? nifi.createBufferedConnection(pgId, out.processorId, dst.inletProcessorId,
                                "PROCESSOR", List.of(out.relationship))
                        : nifi.createConnection(pgId, out.processorId, "PROCESSOR",
                                dst.inletProcessorId, "PROCESSOR", List.of(out.relationship));
                edgeConnectionIds.put(e.id(), connection.id());
                src.usedOutgoing.computeIfAbsent(out.processorId, k -> new LinkedHashSet<>()).add(out.relationship);
                String backfill=nativeBackfills.get(e.source());
                if(backfill!=null) {
                    if(dst.processorIds.containsKey("hive-merge"))
                        nifi.createBufferedConnection(pgId,backfill,dst.inletProcessorId,"PROCESSOR",List.of("success"));
                    else nifi.createConnection(pgId,backfill,"PROCESSOR",dst.inletProcessorId,"PROCESSOR",List.of("success"));
                    src.usedOutgoing.computeIfAbsent(backfill,k->new LinkedHashSet<>()).add("success");
                }
            }
        }

        // Finalize the expanded native graph, rather than individual DSL-node blocks.
        if (periodicSource != null) {
            NodeCompilation source = compiled.get(periodicSource.id());
            source.processorIds.put("periodic-trigger", triggerId);
            String previousId = batchInputId;
            String previousType = "INPUT_PORT";
            if ("TRUNCATE_RELOAD".equals(this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"fullStrategy","config",periodicSource.config()))) {
                Set<String> cleared = new LinkedHashSet<>();
                int index = 0;
                for (Pipeline.Node target : pipeline.dsl().nodes()) {
                    if (!"sink".equals(target.category())) continue;
                    Map<String, Object> cfg = cfgByNode.get(target.id());
                    String dbcp = compiled.get(target.id()).csIds.get("dbcp");
                    String table = sourceConfiguration(SOURCE_SYNC_RULES,"periodicTargetTable","config",cfg);
                    if (!cleared.add(dbcp + ":" + table)) continue;
                    NifiEntity clear = nifi.createProcessor(pgId, PUT_SQL_TYPE, "每轮清空/" + target.label(),
                            160 + index++ * 520, 30, Map.of("JDBC Connection Pool", dbcp,
                                    "SQL Statement", "TRUNCATE TABLE " + table, "Batch Size", "1",
                                    "Support Fragmented Transactions", "false"), null, "TIMER_DRIVEN");
                    source.processorIds.put("periodic-clear-" + index, clear.id());
                    nifi.createConnection(pgId, previousId, previousType, clear.id(), "PROCESSOR",
                            "INPUT_PORT".equals(previousType) ? List.of() : List.of("success"));
                    previousId = clear.id();
                    previousType = "PROCESSOR";
                }
            }
            nifi.createConnection(pgId, previousId, previousType, source.processorIds.get("fetch"), "PROCESSOR",
                    "INPUT_PORT".equals(previousType) ? List.of() : List.of("success"));
        }
        {}
        canvasPolicy("nativeFinalize","nifi",nifi,"groupId",pgId);
        if (periodicSource != null) canvasPolicy("nativeFinalize","nifi",nifi,"groupId",rootPgId);
        disableManualBackfillSources(pgId,pipeline,compiled);

        return new CompileResult(rootPgId, sharedGlobalCs, compiled, edgeConnectionIds,planVersionIds);
    }

    /** A native-only replay source shares the governed downstream graph without changing the saved DSL. */
    private Map<String,String> buildAutomaticBackfillSources(String pgId,Pipeline pipeline,Map<String,NodeCompilation> compiled,
            Map<String,Map<String,Object>> configs,Map<String,NodeLayout> layouts,Map<String,String> sharedCs,Map<String,Object> globalJson) {
        Map<String,String> result=new LinkedHashMap<>();
        for(Pipeline.Node node:pipeline.dsl().nodes()) {
            Map<String,Object> config=configs.get(node.id());
            if(!Boolean.parseBoolean(configText(config,"manualBackfill"))||Boolean.parseBoolean(configText(config,"backfillSource")))continue;
            boolean explicit=pipeline.dsl().nodes().stream().anyMatch(other->Boolean.parseBoolean(configText(other.config(),"backfillSource"))
                    &&sameBackfillSource(node,other,compiled,configs));
            if(explicit)continue;
            NodeCompilation main=compiled.get(node.id());
            if(main==null||!main.processorIds.containsKey("fetch"))
                throw new NodeConfigException(node.id(),node.label(),"manualBackfill","当前来源没有独立读取处理器，无法派生备用补数入口",null);
            Map<String,Object> replayConfig=new LinkedHashMap<>(config);
            for(String key:List.of("customQuery","sql"))replayConfig.remove(key);
            replayConfig.put("backfillSource",true);
            var replay=new Pipeline.Node(node.id()+"/manual-backfill",node.manifestKey(),node.label()+"/备用补数",node.category(),node.x(),node.y(),replayConfig);
            NodeCompilation generated=new NodeCompilation();generated.csIds.putAll(main.csIds);
            NodeLayout layout=layouts.get(node.id());
            buildBackfillSource(pgId,replay,generated,new NodeLayout(layout.column(),layout.row()+1),replayConfig,sharedJsonForNode(sharedCs,globalJson,node.id()));
            String processor=generated.processorIds.get("fetch");
            main.processorIds.put("manual-backfill-fetch",processor);
            result.put(node.id(),processor);
        }
        return result;
    }

    private boolean sameBackfillSource(Pipeline.Node main,Pipeline.Node other,Map<String,NodeCompilation> compiled,Map<String,Map<String,Object>> configs) {
        String db=configText(main.config(),"registeredDatasourceId"),table=configText(main.config(),"sourceTableId");
        if(!db.isBlank()&&!table.isBlank())return db.equals(configText(other.config(),"registeredDatasourceId"))&&table.equals(configText(other.config(),"sourceTableId"));
        NodeCompilation mainNative=compiled.get(main.id()),otherNative=compiled.get(other.id());
        String pool=mainNative==null?null:mainNative.csIds.get("dbcp");
        return pool!=null&&otherNative!=null&&pool.equals(otherNative.csIds.get("dbcp"))
                &&configText(configs.get(main.id()),"table").equals(configText(configs.get(other.id()),"table"));
    }

    /** Disable manual sources only after NiFi can validate their completed outgoing relationships. */
    private void disableManualBackfillSources(String pgId,Pipeline pipeline,Map<String,NodeCompilation> compiled) {
        Set<String> processorIds=new LinkedHashSet<>();
        for(Pipeline.Node node:pipeline.dsl().nodes()) {
            NodeCompilation source=compiled.get(node.id());
            if(source!=null&&source.processorIds.containsKey("manual-backfill-fetch"))processorIds.add(source.processorIds.get("manual-backfill-fetch"));
            if(!"source".equals(node.category())||!Boolean.parseBoolean(configText(node.config(),"backfillSource")))continue;
            String id=source==null?null:source.processorIds.get("fetch");
            if(id==null||id.isBlank())throw new IllegalStateException("补数入口未生成读取处理器："+node.id());
            processorIds.add(id);
        }
        if(processorIds.isEmpty())return;

        // One snapshot supplies all revisions; never query each source separately while iterating.
        JsonNode snapshot=nifi.get("/flow/process-groups/"+pgId,JsonNode.class);
        Map<String,JsonNode> entities=new LinkedHashMap<>();
        if(snapshot!=null)for(JsonNode entity:snapshot.path("processGroupFlow").path("flow").path("processors")) {
            String id=entity.path("id").asText(entity.path("component").path("id").asText());
            if(processorIds.contains(id))entities.put(id,entity);
        }
        // Validate the complete batch before changing any state. Creation always remains STOPPED.
        for(String id:processorIds) {
            JsonNode entity=entities.get(id);
            if(entity==null||!NifiClient.isManualBackfill(entity)
                    ||!"STOPPED".equals(entity.path("component").path("state").asText())
                    ||!entity.path("revision").isObject()||!entity.path("revision").has("version"))
                throw new IllegalStateException("补数入口状态或标记不完整，无法安全禁用："+id);
        }
        for(String id:processorIds) {
            ObjectNode request=MAPPER.createObjectNode();
            request.set("revision",entities.get(id).path("revision"));
            request.put("state","DISABLED");
            request.put("disconnectedNodeAcknowledged",false);
            nifi.put("/processors/"+id+"/run-status",request,NifiEntity.class);
        }
    }

    private String effectiveManifestKey(Pipeline.Node node) {
        return node.manifestKey();
    }

    private static Map<String, Object> manifestConfig(ComponentManifest manifest, Map<String, Object> saved) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (manifest.fields() != null) {
            for (var field : manifest.fields()) {
                if (field.defaultValue() != null) config.put(field.key(), field.defaultValue());
            }
        }
        if (saved != null) config.putAll(saved);
        if (manifest.fields() != null) for (var field : manifest.fields()) {
            if ("read".equals(field.group()) && field.defaultValue() != null && configText(config, field.key()).isBlank())
                config.put(field.key(), field.defaultValue());
            if ("read".equals(field.group()) && "number".equals(field.type()) && !configText(config, field.key()).isBlank()) {
                try { config.put(field.key(), Integer.toString(new java.math.BigDecimal(configText(config, field.key())).intValueExact())); }
                catch (NumberFormatException | ArithmeticException ignored) { /* Preflight reports the field-specific error. */ }
            }
        }
        return config;
    }

    public boolean supportsSyncSettings(String manifestKey) {
        ComponentManifest manifest = registry.get(manifestKey);
        return manifest != null && manifest.compile() != null && manifest.compile().processors() != null
                && manifest.compile().processors().stream().anyMatch(p -> NifiClient.isTableFetchProcessor(p.type()));
    }

    public boolean usesStandardJdbcFullFetch(Pipeline.Node node) {
        return ("source".equals(node.category()) && supportsSyncSettings(effectiveManifestKey(node)))
                && useNativeFullFetch(node.manifestKey(), node.config());
    }



    /** NiFi owns the initial MAX query and cluster watermark; the backend never reads source rows. */
    private void buildCurrentMaxSource(String pgId, Pipeline.Node node, ComponentManifest manifest,
            NodeCompilation compiled, NodeLayout layout, Map<String, Object> cfg, Map<String, String> sharedCs) {
        Map<String, String> fetch = new LinkedHashMap<>();
        fetch.put("Maximum-value Columns", "");
        applyIncrementalSourceOptions(manifest, "fetch", cfg, fetch);
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("Database Connection Pooling Service", compiled.csIds.get("dbcp"));
        properties.put("Table Name", configText(cfg, "table"));
        properties.put("Maximum-value Columns", fetch.get("Maximum-value Columns"));
        properties.put("Database Type", nifiDatabaseType(configText(cfg, "dbType")));
        properties.put("Record Writer", sourceQueryRecordWriter(sharedCs,cfg));
        properties.put("Initial Load Strategy", "Start at Current Maximum Values");
        configureSourceRecordWindow(cfg, properties);
        properties.put("Set Auto Commit", "false");
        properties.put("Use Avro Logical Types", "true");
        String temporalProjection=this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"oracleProjection","config",cfg);
        if(Boolean.TRUE.equals(cfg.get("_runtimeHiveTargetInput")))properties.put("Columns to Return",null);
        else if(!temporalProjection.isBlank())properties.put("Columns to Return",temporalProjection);
        if (fetch.containsKey("Additional WHERE Clause")) properties.put("Additional WHERE Clause", fetch.get("Additional WHERE Clause"));
        NifiEntity processor = nifi.createProcessor(pgId, "org.apache.nifi.processors.standard.QueryDatabaseTableRecord",
                node.label() + "/fetch", nodeOriginX(layout), nodeOriginY(layout), properties,
                firstNonBlankStatic(configText(cfg, "schedulingPeriod"), "60 sec"),
                firstNonBlankStatic(configText(cfg, "schedulingStrategy"), "TIMER_DRIVEN"));
        nifi.executeOnPrimaryNode(processor.id());
        compiled.processorIds.put("fetch", processor.id());
        compiled.outlets.put("default", new Outlet(processor.id(), "success"));
    }

    private String backfillWatermark(Pipeline.Node node,Map<String,Object> config){
        String column=configText(config,"incrementalColumn");
        if(column.isBlank())throw new NodeConfigException(node.id(),node.label(),"incrementalColumn","备用补数默认使用增量水位，请先为来源选择有效的增量字段",null);
        validateColumnList(column,"补数增量字段");
        String tie=configText(config,"tieBreakerColumn");
        if(!tie.isBlank()){validateColumnList(tie,"补数次级增量字段");column=column.trim()+","+tie.trim();}
        return column;
    }

    /** The disabled manual source owns its watermark; it never copies or clears the main source state. */
    private void buildBackfillSource(String pgId,Pipeline.Node node,NodeCompilation compiled,NodeLayout layout,
                                     Map<String,Object> cfg,Map<String,String> sharedCs) {
        Map<String,String> properties=new LinkedHashMap<>();
        properties.put("Database Connection Pooling Service",compiled.csIds.get("dbcp"));
        properties.put("Table Name",configText(cfg,"table"));
        properties.put("Database Type",nifiDatabaseType(configText(cfg,"dbType")));
        properties.put("Record Writer",sourceQueryRecordWriter(sharedCs,cfg));
        properties.put("Initial Load Strategy","Start at Beginning");
        properties.put("Maximum-value Columns",backfillWatermark(node,cfg));
        properties.put("Set Auto Commit","false");
        properties.put("Use Avro Logical Types","true");
        properties.put("Normalize Table/Column Names","false");
        String where=firstNonBlankStatic(configText(cfg,"customWherePredicate"),configText(cfg,"whereClause"),configText(cfg,"additionalWhereClause"));
        String query=firstNonBlankStatic(configText(cfg,"customQuery"),configText(cfg,"sql"));
        if(!where.isBlank())properties.put("Additional WHERE Clause",validateWherePredicate(where));
        if(!query.isBlank()) {
            if(!isResultQuery(query))throw new NodeConfigException(node.id(),node.label(),"customQuery","补数查询只支持 SELECT 或 WITH 查询",null);
            properties.put("Custom Query",query);
        }
        String projection=this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"oracleProjection","config",cfg);
        if(!Boolean.TRUE.equals(cfg.get("_runtimeHiveTargetInput"))&&!projection.isBlank())properties.put("Columns to Return",projection);
        configureSourceRecordWindow(cfg,properties);
        NifiEntity processor=nifi.createProcessor(pgId,"org.apache.nifi.processors.standard.QueryDatabaseTableRecord",
                node.label()+"/fetch",nodeOriginX(layout),nodeOriginY(layout),properties,"1 min","TIMER_DRIVEN",NifiClient.MANUAL_BACKFILL_MARKER);
        nifi.executeOnPrimaryNode(processor.id());
        compiled.processorIds.put("fetch",processor.id());
        compiled.outlets.put("default",new Outlet(processor.id(),"success"));
    }

    /**
     * 文件上报不是把文件字节直接交给字段映射：CSV、JSON 和 Excel 必须先
     * 规范化为 JSON RecordSet。这里的服务全部在画布创建时落到同一个根 PG，
     * 与后续字段映射节点共享 {@code JsonRecordSetWriter} 的输出格式。
     */
    

    /**
     * 生成文件来源的内部子链：GetFTP/GetSFTP -> 扩展名分流 -> Record 转换 ->
     * 汇合。只有 csv、json、xls、xlsx 会进入字段映射；其它文件由路由节点
     * 自动终止，因而不会被误当作业务数据写入目标表。
     */
    

    /**
     * Build the MinIO source as an S3-compatible object-storage chain.
     *
     * <p>MinIO is not a JDBC database.  Treating its bucket as a MySQL schema
     * creates a seemingly successful empty run because ExecuteSQL receives no
     * records.  ListS3 emits one FlowFile per object and FetchS3Object replaces
     * its content with the actual object bytes; the same record conversion path
     * used by FTP then produces the JSON RecordSet expected by field mapping.</p>
     */
    

    

    

    private void connectInternal(String pgId, NodeCompilation nc, String sourceId,
                                 String destinationId, String relationship) {
        nifi.createConnection(pgId, sourceId, "PROCESSOR", destinationId, "PROCESSOR", List.of(relationship));
        nc.usedOutgoing.computeIfAbsent(sourceId, ignored -> new LinkedHashSet<>()).add(relationship);
    }

    

    

    

    /**
     * API pull sources need a FlowFile before InvokeHTTP can send a POST/PUT body.
     * A generated trigger FlowFile also gives the task one authoritative NiFi
     * schedule: TIMER_DRIVEN for periodic polling and CRON_DRIVEN for the rule's
     * configured cron expression.  The HTTP response itself remains JSON and
     * therefore flows directly into the existing field-mapping component.
     */
    

    

    /**
     * A source registration is tested by the platform service, but InvokeHTTP
     * runs inside NiFi.  Consequently {@code localhost} in the registered URL
     * means different machines when NiFi is remote/containerized.  Rewrite
     * only a loopback host using the deployment-provided public base URL; do
     * not touch normal user-supplied API hosts.
     */
    

    

    

    
    private List<String> jdbcTemporalFields(Map<String,Object> cfg,String logical) {
        return targetColumnMetadata(cfg).stream().filter(column->logical.equals(com.linewell.dataelement.mapping.core.JdbcTemporalTypes.logicalType(column.type(),cfg)))
                .map(column->column.name()).distinct().toList();
    }

    private void buildJavaMapping(String pgId,Pipeline.Node node,NodeCompilation compiled,com.linewell.dataelement.mapping.core.MappingEngine.Prepared plan,Map<String,String>shared,String planId,String contextNodeId,Map<String,String> jdbcAliases,boolean binaryAsText,Map<String,Object> jsonServices){
        ObjectNode execution=plan.plan().document().deepCopy();
        ObjectNode deployment=execution.putObject("_deployment").put("contextNodeId",contextNodeId);
        if(((Set<String>)jsonServices.get("timestampNodes")).contains(node.id()))deployment.set("temporalJsonFormats",MAPPER.valueToTree(jsonCodec("formats","selection",jsonServices,"nodeId",node.id())));
        if(planId!=null)deployment.put("planId",planId);
        Map<String,String>properties=new LinkedHashMap<>();properties.put("record-reader",compiled.csIds.getOrDefault("jsonReader",shared.get("jsonReader")));properties.put("record-writer",compiled.csIds.get("typed-json-writer"));properties.put("execution-plan",execution.toString());
        if(compiled.csIds.containsKey("dictionary-batch"))properties.put("dictionary-service",compiled.csIds.get("dictionary-batch"));
        properties.put("typed-record-reader",compiled.csIds.get("typed-json-reader"));
        if(!jdbcAliases.isEmpty())properties.put("jdbc-field-aliases",MAPPER.valueToTree(jdbcAliases).toString());
        if(binaryAsText)properties.put("binary-output-encoding","BASE64_TEXT");
        if(this.<Boolean>jsonCodec("preservesNumbers","selection",jsonServices))properties.put("preserve-json-numbers","true");
        if(this.<Boolean>jsonCodec("timestampsFormatted","selection",jsonServices,"nodeId",node.id()))properties.put("format-historical-timestamp-text","true");
        NifiEntity processor=nifi.createProcessor(pgId,"com.linewell.dataelement.nifi.HaitongTransformRecord",node.label(),node.x(),node.y(),properties,"0 sec","TIMER_DRIVEN");compiled.processorIds.put("map",processor.id());compiled.inletProcessorId=processor.id();compiled.outlets.put("default",new Outlet(processor.id(),"success"));
        canvasPolicy("nativeRetention","nifi",nifi,"groupId",pgId,"processor",processor,"node",node,"compiled",compiled);
    }
    public record MappingReplacement(NodeCompilation node,String planId) {}
    private Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Prepared> compileMappingPlans(Map<String,JsonNode> specifications){
        return mappingFunctions.invokeOrThrow("nifi_mapping_compile_v1",Map.of("operation","compileBatch","input",Map.of("specifications",specifications,"physical",true),"javaBoundary",true));
    }
    /** Shared BINARY values stay binary for JDBC; only Hive's text branch gets Base64 transport. */
    private Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Plan> sharedTargetProjections(
            Pipeline pipeline,Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Prepared> plans){
        return mappingFunctions.invokeForJava("nifi_mapping_compile_v1",Map.of("operation","targetProjections","input",Map.of("plans",plans)));
    }
    private void prependSharedTargetProjections(String group,Pipeline pipeline,Map<String,NodeCompilation> compiled,
            Map<String,com.linewell.dataelement.mapping.core.MappingEngine.Plan> projections,Map<String,Object> globalJson){
        for(Pipeline.Node sink:pipeline.dsl().nodes()){
            var plan=projections.get(sink.id());if(plan==null)continue;
            NodeCompilation target=compiled.get(sink.id()),projection=new NodeCompilation();
            projection.csIds.put("jsonReader",((String)globalJson.get("readerId")));projection.csIds.put("typed-json-reader",((String)globalJson.get("readerId")));
            projection.csIds.put("typed-json-writer",jsonCodec("writerForNode","selection",globalJson,"nodeId",sink.id()));
            var node=new Pipeline.Node(sink.id(),"transform.field-enrichment",sink.label()+"/目标字段投影","transform",sink.x()-PROCESSOR_COLUMN_GAP,sink.y(),Map.of());
            buildJavaMapping(group,node,projection,new com.linewell.dataelement.mapping.core.MappingEngine.Prepared(plan,Map.of()),Map.of(),null,
                    pipeline.id()+":"+sink.id()+":physical-fields",Map.of(),false,globalJson);
            var output=projection.outlets.get("default");connectInternal(group,projection,output.processorId(),target.inletProcessorId,output.relationship());
            projection.processorIds.forEach((id,value)->target.processorIds.put("target-projection-"+id,value));
            projection.usedOutgoing.forEach((id,relationships)->target.usedOutgoing.computeIfAbsent(id,key->new LinkedHashSet<>()).addAll(relationships));
            target.inletProcessorId=projection.inletProcessorId;
        }
    }
    /** Field-only upgrade: resolve public JSON codecs; keep source processors and their state. */
    public MappingReplacement createMappingReplacement(Pipeline pipeline,Pipeline.Node node,String group,String reader,String typedReader,String writer,com.linewell.dataelement.mapping.core.MappingEngine.Prepared prepared){
        if(this.<Pipeline>canvasPolicy("forPublication","value",pipeline).dsl().nodes().stream().noneMatch(candidate->candidate.id().equals(node.id())))
            throw new IllegalStateException("多目标链路的下游 Hive 原始写入分支不发布字段治理组件，请重新发布整个任务以更新连接关系");
        Map<String,Object> globalJson = jsonCodec("resolve","pipeline",pipeline);
        NodeCompilation compiled=new NodeCompilation();compiled.csIds.put("typed-json-reader",((String)globalJson.get("readerId")));compiled.csIds.put("typed-json-writer",jsonCodec("writerForNode","selection",globalJson,"nodeId",node.id()));compiled.csIds.put("jsonReader",((String)globalJson.get("readerId")));
        Map<String,String> ids=mappingFunctions.invoke("nifi_mapping_plan_archive_v1",Map.of("pipeline",pipeline,"plans",Map.of(node.id(),prepared.plan())));List<NifiEntity> created=new ArrayList<>();
        for(var connection:prepared.connections().entrySet()){NifiEntity service=nifi.createControllerService(group,"org.apache.nifi.dbcp.DBCPConnectionPool",node.label()+"/升级字典连接",buildSourceDbcpProperties(connection.getValue()));compiled.csIds.put("dict:"+connection.getKey(),service.id());created.add(service);}
        for(NifiEntity service:created){enableCreatedService(service);nifi.waitForControllerServiceEnabled(service.id(),30_000L);}
        if(!prepared.plan().dictionaries().isEmpty()){Map<String,String>properties=new LinkedHashMap<>();prepared.connections().keySet().forEach(id->properties.put(id,compiled.csIds.get("dict:"+id)));properties.put("authorized-definitions",prepared.plan().document().path("dictionaryBindings").toString());properties.put("snapshot-payloads",prepared.snapshots().toString());NifiEntity service=nifi.createControllerService(group,"com.linewell.dataelement.nifi.JdbcHaitongDictionaryService",node.label()+"/升级批量字典",properties);compiled.csIds.put("dictionary-batch",service.id());enableCreatedService(service);}
        buildJavaMapping(group,node,compiled,prepared,Map.of("jsonReader",((String)globalJson.get("readerId"))),ids.get(node.id()),pipeline.id()+":"+node.id(),jdbcAliasesForInput(pipeline,node.id()),false,globalJson);return new MappingReplacement(compiled,ids.get(node.id()));
    }
    
    /** Only a direct JDBC source emits wire aliases. Downstream mapping nodes
     * already receive restored names and must not reinterpret their output keys. */
    private Map<String,String> jdbcAliasesForInput(Pipeline pipeline,String nodeId){
        Map<String,String> result=Map.of();
        for(Pipeline.Edge edge:pipeline.dsl().edges()){
            if(!nodeId.equals(edge.target()))continue;
            Pipeline.Node source=pipeline.dsl().nodes().stream().filter(candidate->candidate.id().equals(edge.source())).findFirst().orElse(null);
            if(source==null)continue;
            ComponentManifest manifest=registry.get(effectiveManifestKey(source));
            if(manifest==null||!"source".equals(manifest.category()))continue;
            Map<String,Object> config=manifestConfig(manifest,source.config());
            inferDbTypeFromSourceManifest(source.manifestKey(),manifest.key()).ifPresent(type->config.putIfAbsent("dbType",type));
            normalizeJdbcSourceConfig(config,manifest.key());
            Map<String,String> aliases=this.<Map<String,String>>sourceConfiguration(SOURCE_SYNC_RULES,"jdbcAliases","config",config);
            if(!aliases.isEmpty()){
                if(!result.isEmpty())throw new IllegalStateException("字段治理输入有多个JDBC来源，无法唯一恢复登记字段");
                result=aliases;
            }
        }
        return result;
    }
    private void enableCreatedService(NifiEntity service){ObjectNode body=MAPPER.createObjectNode();body.set("revision",MAPPER.valueToTree(service.revision()));body.put("state","ENABLED").put("disconnectedNodeAcknowledged",false);nifi.put("/controller-services/"+service.id()+"/run-status",body,JsonNode.class);}
    private Map<String,String> sharedJsonForNode(Map<String,String> globals,Map<String,Object> services,String nodeId) {
        return jsonCodec("shared","globals",globals,"selection",services,"nodeId",nodeId);
    }
    private boolean hasAvailableTemporalTargetColumns(Map<String, Object> cfg, Set<String> availableFields) {
        if (availableFields == null || availableFields.isEmpty()) {
            return false;
        }
        Set<String> availableLower = availableFields.stream()
                .map(field -> field.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        return targetColumnMetadata(cfg).stream()
                .anyMatch(column -> isTemporalColumn(column.type())
                        && availableLower.contains(column.name().toLowerCase(Locale.ROOT)));
    }

    private List<String> oracleBlobColumns(Map<String,Object> cfg) {
        if (!"ORACLE".equalsIgnoreCase(configText(cfg,"dbType"))) return List.of();
        if (!(cfg.get("targetColumns") instanceof List<?> columns)) return List.of();
        Set<String> result = new LinkedHashSet<>();
        for (Object raw : columns) {
            Map<String,Object> column = objectMap(raw);
            String type = firstNonBlankStatic(configText(column,"columnType"),configText(column,"column_type"),
                    configText(column,"typeName"),configText(column,"dataType"),configText(column,"data_type"));
            if (!"BLOB".equalsIgnoreCase(type.replaceFirst("\\s*\\(.*$", "").trim())) continue;
            String name = firstNonBlankStatic(configText(column,"columnName"),configText(column,"name"));
            if (!name.isBlank()) result.add(name);
        }
        return List.copyOf(result);
    }
    private List<String> jdbcNumberColumns(Map<String,Object> cfg) {
        if(!(cfg.get("targetColumns") instanceof List<?> columns))return List.of();
        Set<String> result=new LinkedHashSet<>();
        for(Object raw:columns){Map<String,Object> column=objectMap(raw);
            String type=firstNonBlankStatic(configText(column,"columnType"),configText(column,"column_type"),configText(column,"typeName"),configText(column,"dataType"),configText(column,"data_type"));
            if(!Set.of("NUMBER","DECIMAL","NUMERIC").contains(type.replaceFirst("\\s*\\(.*$","").trim().toUpperCase(Locale.ROOT)))continue;
            String name=firstNonBlankStatic(configText(column,"columnName"),configText(column,"name"));if(!name.isBlank())result.add(name);
        }return List.copyOf(result);
    }

    private boolean requiresLinewellInsertAuditProjection(ComponentManifest manifest, Map<String,Object> cfg, Set<String> availableFields) {
        if (!usesLinewellJdbcWriter(manifest,"put",cfg)
                || !"INSERT".equals(jdbcStatementType(configText(cfg,"statementType"),configText(cfg,"dbType"),cfg))) return false;
        return targetColumnMetadata(cfg).stream().anyMatch(column -> this.<Boolean>sourceConfiguration(SOURCE_SYNC_RULES,"auditClock","field",column.name(),"config",cfg)
                && (availableFields.isEmpty() || availableFields.stream().anyMatch(field -> column.name().equalsIgnoreCase(field))));
    }

    private static boolean isDatabaseClockInsertColumn(String field) {
        return "ODS_RKSJ".equalsIgnoreCase(field) || "ODS_GXSJ".equalsIgnoreCase(field);
    }

    private void buildTemporalJdbcSink(String pgId, Pipeline.Node node, ComponentManifest manifest, CompileSpec spec, NodeCompilation nc,
                                       NodeLayout nodeLayout, Map<String, Object> cfg, Map<String, String> sharedCs,
                                       Set<String> availableFields, boolean normalizeTemporalValues, boolean insertAuditProjection) {
        double x = nodeOriginX(nodeLayout);
        double y = nodeOriginY(nodeLayout);
        NifiEntity normalize=createJdbcSinkProjection(pgId,node,nc,nodeLayout,cfg,sharedCs,availableFields,normalizeTemporalValues,insertAuditProjection);

        CompileSpec.ProcessorSpec putSpec = spec.processors().stream()
                .filter(processor -> "put".equals(processor.localId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("sink.jdbc manifest missing processor"));
        Map<String, String> resolved = resolveProps(putSpec.properties(), cfg, nc.csIds, sharedCs);
        applyJdbcSinkPreProcessingSql(null, putSpec.localId(), cfg, resolved);
        normalizeLinewellJdbcSinkProperties(manifest, putSpec.localId(), cfg, resolved);
        String processorType = resolveProcessorType(manifest, putSpec.localId(), putSpec.type(), cfg);
        // 转换后的记录批次可以直接写入；额外 MergeRecord 会再次编码并等待合并桶。
        NifiEntity put = nifi.createProcessor(pgId, processorType, node.label() + "/" + putSpec.localId(),
                x, y + PROCESSOR_ROW_GAP, resolved, null, null);
        nc.processorIds.put(putSpec.localId(), put.id());
        connectInternal(pgId,nc,normalize.id(),put.id(),"success");
        if (insertAuditProjection) loopProjectionFailure(pgId,nc,normalize.id());
        if (spec.outlets() != null) {
            for (CompileSpec.Outlet outlet : spec.outlets()) {
                nc.outlets.put(outlet.name(), new Outlet(put.id(), outlet.relationship()));
            }
        }
    }

    /** Project database-clock audit columns only inside the JDBC branch, after shared governance. */
    private NifiEntity createJdbcSinkProjection(String pgId,Pipeline.Node node,NodeCompilation nc,NodeLayout nodeLayout,
            Map<String,Object> cfg,Map<String,String> sharedCs,Set<String> availableFields,
            boolean normalizeTemporalValues,boolean insertAuditProjection) {
        List<TargetColumnMetadata> columns = targetColumnMetadata(cfg);
        Set<String> availableLower = availableFields.stream()
                .map(field -> field.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        List<String> projections = new ArrayList<>();
        for (TargetColumnMetadata column : columns) {
            // Linewell INSERT appends these SQL values to the column list. Its MERGE adapter
            // removes incoming duplicates itself; INSERT requires a record projection first.
            if (insertAuditProjection && this.<Boolean>sourceConfiguration(SOURCE_SYNC_RULES,"auditClock","field",column.name(),"config",cfg)) continue;
            if (!availableLower.isEmpty() && !availableLower.contains(column.name().toLowerCase(Locale.ROOT))) {
                continue;
            }
            String identifier = queryIdentifier(column.name());
            projections.add(normalizeTemporalValues && isTemporalColumn(column.type())
                    ? normalizeTemporalProjection(identifier)
                    : identifier + " AS " + identifier);
        }
        if (projections.isEmpty()) {
            throw new NodeConfigException(node.id(), node.label(), "targetColumns", "请先探查目标字段", null);
        }
        double x = nodeOriginX(nodeLayout);
        double y = nodeOriginY(nodeLayout);
        NifiEntity normalize = nifi.createProcessor(pgId, "org.apache.nifi.processors.standard.QueryRecord",
                node.label() + "/normalize", x, y, Map.of(
                        "Record Reader", sharedCs.get("jsonReader"),
                        "Record Writer", sharedCs.get("jsonWriter"),
                        "Include Zero Record FlowFiles", "false",
                        "success", "SELECT " + String.join(", ", projections) + " FROM FLOWFILE"
                ), null, null);
        nc.processorIds.put("normalize", normalize.id());
        nc.inletProcessorId = normalize.id();
        return normalize;
    }

    private void loopProjectionFailure(String pgId,NodeCompilation nc,String projection) {
        nifi.createConnection(pgId,projection,"PROCESSOR",projection,"PROCESSOR",List.of("failure"));
        nc.usedOutgoing.computeIfAbsent(projection,key->new LinkedHashSet<>()).add("failure");
    }

    /** New rows take the INSERT path; only permanent INSERT failures fall back to keyed update/insert. */
    private void buildInsertThenMergeJdbcSink(String pgId,Pipeline.Node node,ComponentManifest manifest,CompileSpec spec,
            NodeCompilation nc,NodeLayout layout,Map<String,Object> cfg,Map<String,String> sharedCs,
            Set<String> availableFields,boolean normalizeTemporalValues) {
        Map<String,Object> fallbackCfg=new LinkedHashMap<>(cfg);
        fallbackCfg.put("statementType",usesLinewellJdbcWriter(cfg)?"MERGE":"UPSERT");
        normalizeJdbcSinkKeys(node,fallbackCfg,availableFields);
        Map<String,Object> insertCfg=new LinkedHashMap<>(fallbackCfg);
        insertCfg.put("statementType","INSERT");
        // An absent historical writerType otherwise forces the legacy MERGE default.
        insertCfg.put("writerType",effectiveJdbcWriterType(cfg));
        boolean projectAudit=requiresLinewellInsertAuditProjection(manifest,insertCfg,availableFields);
        boolean project=projectAudit||normalizeTemporalValues&&hasAvailableTemporalTargetColumns(cfg,availableFields);
        double x=nodeOriginX(layout),y=nodeOriginY(layout);
        NifiEntity projection=project?createJdbcSinkProjection(pgId,node,nc,layout,cfg,sharedCs,availableFields,normalizeTemporalValues,projectAudit):null;
        CompileSpec.ProcessorSpec putSpec=spec.processors().stream().filter(p->"put".equals(p.localId())).findFirst()
                .orElseThrow(()->new IllegalStateException("sink.jdbc manifest missing processor"));
        String processorType=resolveProcessorType(manifest,"put",putSpec.type(),cfg);
        Map<String,String> insertProps=resolveProps(putSpec.properties(),insertCfg,nc.csIds,sharedCs);
        normalizeLinewellJdbcSinkProperties(manifest,"put",insertCfg,insertProps);
        applyJdbcSinkPreProcessingSql(manifest,"put",cfg,insertProps);
        NifiEntity insert=nifi.createProcessor(pgId,processorType,node.label()+"/insert",x+(project?PROCESSOR_COLUMN_GAP:0),y,insertProps,null,null);
        Map<String,String> fallbackProps=resolveProps(putSpec.properties(),fallbackCfg,nc.csIds,sharedCs);
        normalizeLinewellJdbcSinkProperties(manifest,"put",fallbackCfg,fallbackProps);
        NifiEntity fallback=nifi.createProcessor(pgId,processorType,node.label()+"/put",x+(project?2:1)*PROCESSOR_COLUMN_GAP,y,fallbackProps,null,null);
        nc.processorIds.put("insert",insert.id());nc.processorIds.put("put",fallback.id());
        nc.inletProcessorId=projection==null?insert.id():projection.id();
        if(projection!=null){connectInternal(pgId,nc,projection.id(),insert.id(),"success");loopProjectionFailure(pgId,nc,projection.id());}
        connectInternal(pgId,nc,insert.id(),fallback.id(),"failure");
        connectInternal(pgId,nc,insert.id(),insert.id(),"retry");
        nifi.createConnection(pgId,fallback.id(),"PROCESSOR",fallback.id(),"PROCESSOR",List.of("failure","retry"));
        nc.usedOutgoing.computeIfAbsent(fallback.id(),key->new LinkedHashSet<>()).addAll(List.of("failure","retry"));
        if(spec.outlets()!=null)for(CompileSpec.Outlet outlet:spec.outlets())
            nc.outlets.put(outlet.name(),new Outlet(fallback.id(),outlet.relationship()));
    }

    private Set<String> resolveUpstreamOutputFields(Pipeline pipeline,
                                                    String targetNodeId,
                                                    Map<String, ComponentManifest> manifestByNode,
                                                    Map<String, Map<String, Object>> cfgByNode,
                                                    Map<String, MappingEngine.CompiledMapping> mappingPlans) {
        Object projected=cfgByNode.getOrDefault(targetNodeId,Map.of()).get("_runtimeTargetProjectionFields");
        if(projected instanceof Collection<?> names){Set<String> result=new LinkedHashSet<>();names.forEach(name->result.add(Objects.toString(name)));return result;}
        return resolveInputFields(pipeline, targetNodeId, manifestByNode, cfgByNode, mappingPlans,
                new LinkedHashSet<>());
    }

    /** Only fields supplied by governance on every input path suppress database-clock fallback. */
    private void applyGovernedAuditFields(Pipeline pipeline,Map<String,Map<String,Object>> configs,
            Map<String,MappingEngine.CompiledMapping> plans){
        Map<String,Pipeline.Node> nodes=new LinkedHashMap<>();pipeline.dsl().nodes().forEach(node->nodes.put(node.id(),node));
        Map<String,Set<String>> incoming=new LinkedHashMap<>();
        for(var edge:pipeline.dsl().edges()==null?List.<Pipeline.Edge>of():pipeline.dsl().edges())
            if(!Set.of("failure","retry").contains(Objects.toString(edge.outlet(),"").toLowerCase(Locale.ROOT)))
                incoming.computeIfAbsent(edge.target(),key->new LinkedHashSet<>()).add(edge.source());
        Map<String,Set<String>> memo=new HashMap<>();
        for(var node:pipeline.dsl().nodes())if("sink.jdbc".equals(node.manifestKey()))
            configs.get(node.id()).put("_runtimeGovernedAuditFields",List.copyOf(governedAuditInputs(node.id(),nodes,incoming,plans,memo,new HashSet<>())));
    }
    private Set<String> governedAuditInputs(String id,Map<String,Pipeline.Node> nodes,Map<String,Set<String>> incoming,
            Map<String,MappingEngine.CompiledMapping> plans,Map<String,Set<String>> memo,Set<String> visiting){
        if(memo.containsKey(id))return memo.get(id);
        if(!visiting.add(id))return Set.of();
        Set<String> result=null;
        for(String parent:incoming.getOrDefault(id,Set.of())){
            Set<String> supplied=new LinkedHashSet<>();
            var mapping=plans.get(parent);
            if(mapping!=null)mapping.outputFields().stream().filter(DslCompiler::isDatabaseClockInsertColumn)
                    .map(name->name.toUpperCase(Locale.ROOT)).forEach(supplied::add);
            else {
                var node=nodes.get(parent);
                if(node!=null&&(node.category().equals("transport")||node.manifestKey().equals("route.funnel")))
                    supplied.addAll(governedAuditInputs(parent,nodes,incoming,plans,memo,visiting));
            }
            if(result==null)result=supplied;else result.retainAll(supplied);
        }
        visiting.remove(id);Set<String> resolved=result==null?Set.of():Set.copyOf(result);memo.put(id,resolved);return resolved;
    }

    private Set<String> resolveInputFields(Pipeline pipeline,
                                           String nodeId,
                                           Map<String, ComponentManifest> manifestByNode,
                                           Map<String, Map<String, Object>> cfgByNode,
                                           Map<String, MappingEngine.CompiledMapping> mappingPlans,
                                           Set<String> visited) {
        Set<String> fields = new LinkedHashSet<>();
        if (pipeline.dsl().edges() == null) return fields;
        for (Pipeline.Edge edge : pipeline.dsl().edges()) {
            if (nodeId.equals(edge.target())) {
                fields.addAll(resolveNodeOutputFields(pipeline, edge.source(), manifestByNode, cfgByNode,
                        mappingPlans, visited));
            }
        }
        return fields;
    }

    private Set<String> resolveNodeOutputFields(Pipeline pipeline,
                                                String nodeId,
                                                Map<String, ComponentManifest> manifestByNode,
                                                Map<String, Map<String, Object>> cfgByNode,
                                                Map<String, MappingEngine.CompiledMapping> mappingPlans,
                                                Set<String> visited) {
        if (!visited.add(nodeId)) return Set.of();
        ComponentManifest manifest = manifestByNode.get(nodeId);
        Map<String, Object> cfg = cfgByNode.getOrDefault(nodeId, Map.of());
        if (manifest == null) return Set.of();

        Set<String> fields = new LinkedHashSet<>();
        if (isFieldMappingTransform(manifest)) {
            MappingEngine.CompiledMapping plan = mappingPlans.get(nodeId);
            if (plan != null) fields.addAll(plan.outputFields());
            else {
                JsonNode specification=mappingJson(cfg.get("mappings"));
                for(JsonNode rule:specification.path("rules")) {
                    String name=rule.path("target").path("name").asText();
                    if(!name.isBlank())fields.add(name);
                }
                for(JsonNode rule:specification.path("mappings")) {
                    String name=rule.path("to").asText().replaceFirst("^/","");
                    if(!name.isBlank())fields.add(name);
                }
            }
            if (mappingPassthroughEnabled(cfg.get("mappings"))) {
                fields.addAll(resolveInputFields(pipeline, nodeId, manifestByNode, cfgByNode, mappingPlans, visited));
            }
            return fields;
        }

        fields.addAll(configuredColumnNames(cfg.get("outputColumns")));
        if ("source".equals(manifest.category())) {
            fields.addAll(configuredColumnNames(cfg.get("sourceColumns")));
            Object byTable = cfg.get("sourceColumnsByTable");
            if (byTable instanceof Map<?, ?> tables) {
                tables.values().forEach(value -> fields.addAll(configuredColumnNames(value)));
            }
            return fields;
        }
        if (!fields.isEmpty()) return fields;

        return resolveInputFields(pipeline, nodeId, manifestByNode, cfgByNode, mappingPlans, visited);
    }

    private Set<String> configuredColumnNames(Object rawColumns) {
        if (!(rawColumns instanceof List<?> columns)) return Set.of();
        Set<String> names = new LinkedHashSet<>();
        for (Object raw : columns) {
            if (raw == null) continue;
            if (raw instanceof String text) {
                if (!text.isBlank()) names.add(text.trim());
                continue;
            }
            Map<String, Object> column = objectMap(raw);
            String name = firstNonBlank(stringValue(column.get("columnName")), stringValue(column.get("name")));
            if (!name.isBlank()) names.add(name);
        }
        return names;
    }

    private boolean mappingPassthroughEnabled(Object rawMappings) {
        if (rawMappings == null) return false;
        try {
            com.fasterxml.jackson.databind.JsonNode spec = rawMappings instanceof String text
                    ? MAPPER.readTree(text)
                    : MAPPER.valueToTree(rawMappings);
            return spec != null && spec.path("passthroughUnmapped").asBoolean(false);
        } catch (Exception ignored) {
            return false;
        }
    }

    private List<TargetColumnMetadata> targetColumnMetadata(Map<String, Object> cfg) {
        Object rawColumns = cfg.get("targetColumns");
        if (!(rawColumns instanceof List<?> columns)) return List.of();
        List<TargetColumnMetadata> result = new ArrayList<>();
        for (Object raw : columns) {
            if (raw == null) continue;
            Map<String, Object> column = objectMap(raw);
            String name = firstNonBlank(stringValue(column.get("columnName")), stringValue(column.get("name")));
            if (name.isBlank()) continue;
            String type = firstNonBlank(stringValue(column.get("dataType")),
                    stringValue(column.get("columnType")), stringValue(column.get("typeName")));
            boolean primaryKey = columnFlag(column, "primaryKey", "primary_key", "isPrimaryKey", "is_primary_key", "isPk", "is_pk");
            boolean unique = columnFlag(column, "isUnique", "is_unique", "unique", "uk");
            result.add(new TargetColumnMetadata(name, type, primaryKey, unique));
        }
        return result;
    }

    private void normalizeJdbcSinkKeys(Pipeline.Node node, Map<String, Object> cfg, Set<String> availableFields) {
        if (cfg == null) return;
        String statementType = jdbcStatementType(
                String.valueOf(cfg.getOrDefault("statementType", "INSERT")),
                String.valueOf(cfg.getOrDefault("dbType", "MYSQL")), cfg);
        if (!Set.of("UPSERT", "MERGE", "UPDATE", "DELETE").contains(statementType)) {
            return;
        }
        List<TargetColumnMetadata> columns = targetColumnMetadata(cfg);
        if (columns.isEmpty()) {
            throw new NodeConfigException(node.id(), node.label(), "targetColumns",
                    "UPSERT requires probed target columns and a business primary or unique key", null);
        }

        Map<String, String> actualNames = new LinkedHashMap<>();
        Map<String, TargetColumnMetadata> metadataByName = new LinkedHashMap<>();
        for (TargetColumnMetadata column : columns) {
            actualNames.put(column.name().toLowerCase(Locale.ROOT), column.name());
            metadataByName.put(column.name().toLowerCase(Locale.ROOT), column);
        }

        String rawKeys = stringConfig(cfg, "updateKeys");
        List<String> normalized = new ArrayList<>();
        for (String part : rawKeys.split(",")) {
            String key = part.trim();
            if (key.isEmpty()) continue;
            TargetColumnMetadata metadata = metadataByName.get(key.toLowerCase(Locale.ROOT));
            if (metadata == null) {
                throw new NodeConfigException(node.id(), node.label(), "updateKeys",
                        "Update key " + key + " does not exist in the target table", null);
            }
            if (!isBusinessStableKey(metadata)) {
                throw new NodeConfigException(node.id(), node.label(), "updateKeys",
                        "Update key " + metadata.name() + " must be a business primary or unique key; ODS_UUID cannot be used", null);
            }
            normalized.add(actualNames.get(key.toLowerCase(Locale.ROOT)));
        }

        if (normalized.isEmpty()) {
            normalized = stableKeyColumnNames(columns);
        }
        if (normalized.isEmpty()) {
            throw new NodeConfigException(node.id(), node.label(), "updateKeys",
                    "UPSERT requires a business primary or unique key. Configure one on the target table, then probe the columns again", null);
        }
        Set<String> availableLower = availableFields == null ? Set.of() : availableFields.stream()
                .filter(Objects::nonNull)
                .map(field -> field.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        for (String key : normalized) {
            if (!availableLower.isEmpty() && !availableLower.contains(key.toLowerCase(Locale.ROOT))) {
                throw new NodeConfigException(node.id(), node.label(), "updateKeys",
                        "Update key " + key + " is not mapped from the source data", null);
            }
        }
        cfg.put("updateKeys", String.join(",", normalized));
    }

    /**
     * NiFi performs metadata lookup before writing records. Oracle-compatible
     * drivers expose unquoted identifiers in upper case, so a lower-case table
     * name from the catalog must be normalized before it reaches PutDatabaseRecord.
     */
    static void normalizeJdbcSinkTableName(Map<String, Object> cfg) {
        normalizeOracleCompatibleTableName(cfg);
    }

    /**
     * Normalize source table names before GenerateTableFetch performs its own
     * metadata query. Oracle does not resolve a table in another owner unless
     * the owner is part of the identifier.
     */
    static void normalizeJdbcSourceTableName(Map<String, Object> cfg) {
        normalizeOracleCompatibleTableName(cfg);
    }

    void normalizeJdbcSourceConfig(Map<String, Object> cfg) {
        normalizeJdbcSourceConfig(cfg, null);
    }

    private void normalizeJdbcSourceConfig(Map<String, Object> cfg, String manifestKey) {
        if (cfg == null) return;
        // The shared OceanBase source manifest represents both compatibility modes.
        // Promote Oracle mode before normalizing identifiers so it receives the
        // Oracle owner/table rules, JDBC URL, driver dialect and fetch SQL syntax.
        {}
        normalizeJdbcSourceTableName(cfg);

        String databaseType = configText(cfg, "dbType").toUpperCase(Locale.ROOT);
        if (!"ORACLE".equals(databaseType)) return;

        String service = firstNonBlankStatic(configText(cfg, "sid"),
                configText(cfg, "serviceName"), configText(cfg, "database"));
        if (service.isBlank()) return;

        cfg.put("sid", service);
        cfg.put("serviceName", service);
        cfg.put("database", service);
        if (!configText(cfg, "jdbcUrl").isBlank()) return;

        String host = configText(cfg, "host");
        String port = firstNonBlankStatic(configText(cfg, "port"), "1521");
        String connectionType = firstNonBlankStatic(configText(cfg, "connectionType"),
                configText(cfg, "jdbcType")).toUpperCase(Locale.ROOT);
        String jdbcUrl = "SID".equals(connectionType)
                ? "jdbc:oracle:thin:@" + host + ":" + port + ":" + service
                : "jdbc:oracle:thin:@//" + host + ":" + port + "/" + service;
        cfg.put("jdbcUrl", jdbcUrl);
    }

    /**
     * A pipeline stores only {@code hiveProfile=default}, Hive database and table.
     * Resolve the MRS/Kerberos files immediately before deployment so their paths
     * never become part of the user-saved DSL or a browser response.
     */
    

    static String sourceFetchDatabaseType(Map<String, Object> cfg) {
        if (cfg == null) return null;
        String databaseType = configText(cfg, "dbType").toUpperCase(Locale.ROOT);
        if ("ORACLE".equals(databaseType)) {
            // Always use the original Oracle dialect, even against newer versions.
            // It emits ROWNUM pagination, which is compatible with Oracle 11g and
            // older Oracle-compatible OceanBase clusters.  The modern dialect
            // produces FETCH NEXT ... ROWS ONLY, which is rejected by those
            // databases (ORA-00933).
            return "Oracle";
        }
        {}
        return switch (databaseType) {
            case "MYSQL" -> "MySQL";
            
            case "DM", "DAMENG" -> "Dameng";
            
            default -> "Generic";
        };
    }

    

    private static void normalizeOracleCompatibleTableName(Map<String, Object> cfg) {
        if (cfg == null) return;
        String table = configText(cfg, "table");
        if (table.isBlank()) return;

        String databaseType = configText(cfg, "dbType").toUpperCase(Locale.ROOT);
        if (!Set.of("ORACLE","DM","DAMENG").contains(databaseType)) {
            return;
        }

        var parts=com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(table);
        if(parts.size()>2)throw new IllegalArgumentException("Oracle兼容对象名最多包含Schema和表名");
        String schema = firstNonBlankStatic(configText(cfg, "schema"),
                configText(cfg, "defaultSchema"), configText(cfg, "currentSchema"),
                configText(cfg, "schemaName"), configText(cfg, "schema_name"),
                configText(cfg, "owner"));
        if(parts.size()==1&&!schema.isBlank()) {
            if(com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(schema).size()!=1)
                throw new IllegalArgumentException("Schema必须是单个名称");
            table=schema+"."+table;
        }
        cfg.put("table",com.linewell.dataelement.integration.metadata.ddl.DdlDialect.oracleObjectName(table));
    }

    private static String configText(Map<String, Object> cfg, String key) {
        Object value = cfg.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String firstNonBlankStatic(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private List<String> stableKeyColumnNames(List<TargetColumnMetadata> columns) {
        List<String> keys = new ArrayList<>();
        for (TargetColumnMetadata column : columns) {
            if (isBusinessStableKey(column)) {
                keys.add(column.name());
            }
        }
        return keys;
    }

    private boolean isBusinessStableKey(TargetColumnMetadata column) {
        return column != null
                && !"ODS_UUID".equalsIgnoreCase(column.name())
                && (column.primaryKey() || column.unique());
    }

    private boolean columnFlag(Map<String, Object> column, String... keys) {
        for (String key : keys) {
            Object value = column.get(key);
            if (value instanceof Boolean flag && flag) return true;
            if (value instanceof Number number && number.intValue() == 1) return true;
            String text = stringValue(value);
            if ("1".equals(text) || "true".equalsIgnoreCase(text)) return true;
        }
        return false;
    }

    private boolean isTemporalColumn(String type) {
        String normalized = type == null ? "" : type.toLowerCase(Locale.ROOT);
        return normalized.contains("date") || normalized.contains("time") || normalized.contains("timestamp");
    }

    

    

    

    

    

    

    

    

    

    

    

    

    

    private String normalizeTemporalProjection(String identifier) {
        // External file timestamps commonly arrive as ISO-8601 values such as
        // 2026-09-12T09:00:00Z.  NiFi's JSON reader leaves the UTC suffix in
        // place, while Dameng DATE/DATETIME accepts the local 19-character
        // representation only.  Normalize the common ISO, date-only, minute
        // and fractional-second forms before PutDatabaseRecord binds them.
        String text = "REPLACE(REPLACE(CAST(" + identifier + " AS VARCHAR), 'T', ' '), '/', '-')";
        return "CASE WHEN " + identifier + " IS NULL THEN NULL "
                + "WHEN CHAR_LENGTH(" + text + ") = 10 THEN " + text + " || ' 00:00:00' "
                + "WHEN CHAR_LENGTH(" + text + ") = 16 THEN " + text + " || ':00' "
                + "WHEN CHAR_LENGTH(" + text + ") >= 19 THEN SUBSTRING(" + text + " FROM 1 FOR 19) "
                + "ELSE " + text + " END AS " + identifier;
    }

    private void buildFieldMappingLookupChain(String pgId,
                                              Pipeline pipeline,
                                              Pipeline.Node node,
                                              CompileSpec spec,
                                              NodeCompilation nc,
                                              NodeLayout nodeLayout,
                                              MappingEngine.CompiledMapping plan,
                                              Map<String, String> sharedCs,
                                              Map<String, ComponentManifest> manifestByNode,
                                              Map<String, Map<String, Object>> cfgByNode) {
        double x = nodeOriginX(nodeLayout);
        double flowRowY = nodeOriginY(nodeLayout);
        NifiEntity baseQuery = nifi.createProcessor(pgId, "org.apache.nifi.processors.standard.QueryRecord",
                node.label() + "/base-query", x + PROCESSOR_COLUMN_GAP, flowRowY, Map.of(
                        "Record Reader", sharedCs.get("jsonReader"),
                        "Record Writer", sharedCs.get("jsonWriter"),
                        "Include Zero Record FlowFiles", "false",
                        "success", plan.baseQuery()
                ), null, null);
        nc.processorIds.put("base-query", baseQuery.id());
        nc.inletProcessorId = baseQuery.id();

        List<MappingEngine.LookupPlan> recordLookups = plan.lookups().stream()
                .filter(lookup -> lookup.recordLookup() != null).toList();
        String previous = baseQuery.id();
        Set<String> availableFields = new LinkedHashSet<>(plan.baseFields());
        if (!recordLookups.isEmpty()) {
            NifiEntity translate = nifi.createProcessor(pgId, NifiClient.GROOVY_RECORD_LOOKUP_TYPE,
                    node.label() + "/多值翻译", x + PROCESSOR_COLUMN_GAP, flowRowY + PROCESSOR_ROW_GAP,
                    multiValueRule("nativeProperties","lookups",recordLookups,"reader",sharedCs.get("jsonReader"),"writer",sharedCs.get("jsonWriter"),
                            "serviceIds",recordLookups.stream().map(lookup->lookup.recordLookupInline()?null:nc.csIds.get(lookupConnectionKey(lookup))).toList()), null, null);
            nc.processorIds.put("multi-value-translate", translate.id());
            connectInternal(pgId, nc, previous, translate.id(), "success");
            previous = translate.id();
            recordLookups.forEach(lookup -> availableFields.add(lookup.targetField()));
            flowRowY += PROCESSOR_ROW_GAP;
        }
        String splitId = "";
        if (plan.lookups().stream().anyMatch(lookup -> lookup.recordLookup() == null)) {
            NifiEntity split = nifi.createProcessor(pgId, SPLIT_RECORD_TYPE,
                    node.label() + "/split", x, flowRowY, Map.of(
                            "Record Reader", sharedCs.get("jsonReader"),
                            "Record Writer", sharedCs.get("jsonWriter"),
                            "Records Per Split", "1"
                    ), null, null);
            nc.processorIds.put("split", split.id());
            connectInternal(pgId, nc, previous, split.id(), "success");
            previous = split.id();
            splitId = split.id();
        }
        // A lookup plan describes one target value, but it does not need one
        // NiFi chain.  Keep one chain per dictionary connection instead: the
        // ExecuteSQLRecord query below joins all lookup subqueries in one DB
        // round trip and carries all eight converted fields forward together.
        Map<String, List<MappingEngine.LookupPlan>> lookupGroups = new LinkedHashMap<>();
        for (MappingEngine.LookupPlan lookup : plan.lookups()) {
            if (lookup.recordLookup() != null) continue;
            lookupGroups.computeIfAbsent(lookupConnectionKey(lookup), ignored -> new ArrayList<>()).add(lookup);
        }
        int groupIndex = 0;
        for (List<MappingEngine.LookupPlan> lookups : lookupGroups.values()) {
            int chainIndex = groupIndex++;
            double lookupRowY = flowRowY + PROCESSOR_ROW_GAP + chainIndex * PROCESSOR_ROW_GAP;
            boolean leftToRight = chainIndex % 2 == 0;
            double extractX = x + (leftToRight ? 0 : 2 * PROCESSOR_COLUMN_GAP);
            double argsX = x + PROCESSOR_COLUMN_GAP;
            double execX = x + (leftToRight ? 2 * PROCESSOR_COLUMN_GAP : 0);
            NifiEntity extract = nifi.createProcessor(pgId, EVALUATE_JSON_PATH_TYPE,
                    node.label() + "/lookup-extract-" + chainIndex, extractX, lookupRowY,
                    buildLookupExtractProperties(availableFields, lookups), null, null);
            nc.processorIds.put("lookup-extract-" + chainIndex, extract.id());
            String relationship = previous.equals(splitId) ? "splits" : "success";
            nifi.createConnection(pgId, previous, "PROCESSOR", extract.id(), "PROCESSOR", List.of(relationship));
            nc.usedOutgoing.computeIfAbsent(previous, k -> new LinkedHashSet<>()).add(relationship);

            Set<String> currentTargets = lookups.stream()
                    .map(MappingEngine.LookupPlan::targetField)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            List<String> passThroughFields = availableFields.stream()
                    .filter(field -> !currentTargets.contains(field))
                    .toList();
            NifiEntity attrs = nifi.createProcessor(pgId, UPDATE_ATTRIBUTE_TYPE,
                    node.label() + "/lookup-args-" + chainIndex, argsX, lookupRowY,
                    buildLookupArgumentProperties(lookups, passThroughFields), null, null);
            nc.processorIds.put("lookup-args-" + chainIndex, attrs.id());
            nifi.createConnection(pgId, extract.id(), "PROCESSOR", attrs.id(), "PROCESSOR", List.of("matched"));
            nc.usedOutgoing.computeIfAbsent(extract.id(), k -> new LinkedHashSet<>()).add("matched");

            NifiEntity exec = nifi.createProcessor(pgId, EXECUTE_SQL_RECORD_TYPE,
                    node.label() + (lookups.stream().anyMatch(MappingEngine.LookupPlan::multiValue)
                            ? "/多值翻译-lookup-exec-" : "/lookup-exec-") + chainIndex, execX, lookupRowY, Map.of(
                            "Database Connection Pooling Service", nc.csIds.get(lookupConnectionKey(lookups.getFirst())),
                            "Record Writer", sharedCs.get("jsonWriter"),
                            "SQL Query", buildLookupEnrichmentQuery(lookups, passThroughFields)
                    ), null, null);
            nc.processorIds.put("lookup-exec-" + chainIndex, exec.id());
            nifi.createConnection(pgId, attrs.id(), "PROCESSOR", exec.id(), "PROCESSOR", List.of("success"));
            nc.usedOutgoing.computeIfAbsent(attrs.id(), k -> new LinkedHashSet<>()).add("success");
            previous = exec.id();
            availableFields.addAll(currentTargets);
        }

        double finalQueryY = flowRowY + PROCESSOR_ROW_GAP + lookupGroups.size() * PROCESSOR_ROW_GAP;
        NifiEntity finalQuery = nifi.createProcessor(pgId, "org.apache.nifi.processors.standard.QueryRecord",
                node.label() + "/map", x + PROCESSOR_COLUMN_GAP, finalQueryY, Map.of(
                        "Record Reader", sharedCs.get("jsonReader"),
                        "Record Writer", sharedCs.get("jsonWriter"),
                        "Include Zero Record FlowFiles", "false",
                        "success", fieldMappingFinalQuery(pipeline, node.id(), manifestByNode, cfgByNode, plan)
                ), null, null);
        nc.processorIds.put("map", finalQuery.id());
        nifi.createConnection(pgId, previous, "PROCESSOR", finalQuery.id(), "PROCESSOR", List.of("success"));
        nc.usedOutgoing.computeIfAbsent(previous, k -> new LinkedHashSet<>()).add("success");
        nc.outlets.put("default", new Outlet(finalQuery.id(), "success"));
    }

    private String fieldMappingFinalQuery(Pipeline pipeline,
                                          String nodeId,
                                          Map<String, ComponentManifest> manifestByNode,
                                          Map<String, Map<String, Object>> cfgByNode,
                                          MappingEngine.CompiledMapping plan) {
        Set<String> temporalFields = downstreamTargetTemporalFields(pipeline, nodeId, manifestByNode, cfgByNode);
        if (temporalFields.isEmpty()) {
            return plan.finalQuery();
        }
        List<String> projections = new ArrayList<>();
        for (String field : plan.outputFields()) {
            String identifier = queryIdentifier(field);
            if (temporalFields.contains(field.toLowerCase(Locale.ROOT))) {
                projections.add(normalizeTemporalProjection(identifier));
            } else {
                projections.add(identifier + " AS " + identifier);
            }
        }
        return projections.isEmpty() ? plan.finalQuery() : "SELECT " + String.join(", ", projections) + " FROM FLOWFILE";
    }

    private String lookupConnectionKey(MappingEngine.LookupPlan lookup) {
        String value = lookup.dataSource() == null ? "" : stringValue(lookup.dataSource().get("datasourceId"));
        if (value.isBlank()) value = lookup.dataSource() == null ? "" : stringValue(lookup.dataSource().get("id"));
        if (value.isBlank()) return "lookup-dbcp-source";
        return "lookup-dbcp-" + value.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private MappingEngine.CompiledMapping withLookupDataSources(
            MappingEngine.CompiledMapping plan, Map<String, Object> sourceCfg) {
        if (plan.lookups().isEmpty()) return plan;
        List<MappingEngine.LookupPlan> lookups = new ArrayList<>();
        for (MappingEngine.LookupPlan lookup : plan.lookups()) {
            if (lookup.recordLookup() != null && lookup.recordLookupInline()) {
                lookups.add(lookup);
                continue;
            }
            Map<String, Object> effective = lookup.dataSource() == null || lookup.dataSource().isEmpty()
                    ? sourceCfg : lookup.dataSource();
            Map<String, Object> config = new LinkedHashMap<>(effective == null ? Map.of() : effective);
            DatabaseType type = lookupDatabaseType(config);
            if (type == null) {
                throw new IllegalStateException("字典查询数据源未配置数据库类型或可识别的 JDBC 地址");
            }
            // The DBCP service and its SQL must use the same resolved connection,
            // including legacy rules that inherit the upstream source connection.
            config.put("dbType", type.name());
            String url = firstNonBlank(stringValue(config.get("jdbcUrl")),
                    stringValue(config.get("jdbcURL")), stringValue(config.get("jdbc_url")));
            if (url != null) config.put("jdbcUrl", url);
            lookups.add(new MappingEngine.LookupPlan(lookup.targetField(), lookup.resultColumn(),
                    lookup.parameterizedSql(), lookup.parameterFields(), lookup.parameterRecordFields(),
                    lookup.onMissing(), config, lookup.multiValue(), lookup.recordLookup()));
        }
        return new MappingEngine.CompiledMapping(plan.baseQuery(), plan.finalQuery(), List.copyOf(lookups),
                plan.baseFields(), plan.outputFields(), plan.runtimeFields());
    }

    private Set<String> downstreamTargetTemporalFields(Pipeline pipeline,
                                                       String nodeId,
                                                       Map<String, ComponentManifest> manifestByNode,
                                                       Map<String, Map<String, Object>> cfgByNode) {
        Set<String> fields = new LinkedHashSet<>();
        if (pipeline.dsl().edges() == null) return fields;
        for (Pipeline.Edge edge : pipeline.dsl().edges()) {
            if (!nodeId.equals(edge.source())) continue;
            ComponentManifest targetManifest = manifestByNode.get(edge.target());
            if (targetManifest == null || !"sink".equals(targetManifest.category())) continue;
            Map<String, Object> targetCfg = cfgByNode.get(edge.target());
            if (targetCfg == null) continue;
            Object rawColumns = targetCfg.get("targetColumns");
            if (!(rawColumns instanceof List<?> columns)) continue;
            for (Object rawColumn : columns) {
                if (rawColumn == null) continue;
                Map<String, Object> column = objectMap(rawColumn);
                String name = stringValue(column.get("columnName"));
                if (name.isBlank()) name = stringValue(column.get("name"));
                if (name.isBlank()) continue;
                String type = (stringValue(column.get("dataType")) + " "
                        + stringValue(column.get("columnType")) + " "
                        + stringValue(column.get("typeName"))).toLowerCase(Locale.ROOT);
                if (type.contains("date") || type.contains("time") || type.contains("timestamp")) {
                    fields.add(name.toLowerCase(Locale.ROOT));
                }
            }
        }
        return fields;
    }

    private String queryIdentifier(String field) {
        return "\"" + field.replace("\"", "\"\"") + "\"";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> objectMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                if (k != null) result.put(String.valueOf(k), v);
            });
            return result;
        }
        return MAPPER.convertValue(value, Map.class);
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private Map<String, String> buildLookupExtractProperties(Set<String> availableFields,
                                                             List<MappingEngine.LookupPlan> lookups) {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("Destination", "flowfile-attribute");
        props.put("Return Type", "scalar");
        props.put("Path Not Found Behavior", "skip");
        Set<String> fields = new LinkedHashSet<>(availableFields);
        for (MappingEngine.LookupPlan lookup : lookups) {
            fields.addAll(lookup.parameterRecordFields());
        }
        for (String field : fields) {
            props.put(lookupAttr(field), jsonPath(field));
        }
        return props;
    }

    /**
     * Assign each DSL node to a stable, compact native-canvas slot. Adjacent
     * topological levels share a two-column band, and each following pair
     * folds underneath it in the opposite direction. A linear flow is thus
     * rendered as {@code left -> right, down, right -> left, down}, rather
     * than stretching one processor card across the canvas for every level.
     * Nodes in the same level retain separate vertically ordered lanes. The
     * editor's y/x positions are used only to retain the user's branch order.
     *
     * <p>Invalid cyclic graphs are kept deployable for backward compatibility:
     * the first unresolved node starts a new column and the remaining nodes
     * continue through the same deterministic traversal.</p>
     */
    static Map<String, NodeLayout> assignNodeLayouts(Pipeline.Dsl dsl) {
        if (dsl == null || dsl.nodes() == null || dsl.nodes().isEmpty()) {
            return Map.of();
        }

        Map<String, Pipeline.Node> nodesById = new LinkedHashMap<>();
        Map<String, Integer> declarationOrder = new LinkedHashMap<>();
        for (int index = 0; index < dsl.nodes().size(); index++) {
            Pipeline.Node node = dsl.nodes().get(index);
            if (node == null || node.id() == null || node.id().isBlank()) continue;
            nodesById.putIfAbsent(node.id(), node);
            declarationOrder.putIfAbsent(node.id(), index);
        }
        if (nodesById.isEmpty()) return Map.of();

        Map<String, List<String>> outgoing = new LinkedHashMap<>();
        Map<String, Integer> incomingCount = new LinkedHashMap<>();
        Map<String, Integer> levelByNode = new LinkedHashMap<>();
        for (String id : nodesById.keySet()) {
            outgoing.put(id, new ArrayList<>());
            incomingCount.put(id, 0);
            levelByNode.put(id, 0);
        }
        if (dsl.edges() != null) {
            for (Pipeline.Edge edge : dsl.edges()) {
                if (edge == null || !nodesById.containsKey(edge.source()) || !nodesById.containsKey(edge.target())) {
                    continue;
                }
                outgoing.get(edge.source()).add(edge.target());
                incomingCount.merge(edge.target(), 1, Integer::sum);
            }
        }

        Comparator<String> declarationComparator = Comparator.comparingInt(declarationOrder::get);
        PriorityQueue<String> ready = new PriorityQueue<>(declarationComparator);
        incomingCount.forEach((id, count) -> {
            if (count == 0) ready.add(id);
        });

        Set<String> placed = new LinkedHashSet<>();
        while (placed.size() < nodesById.size()) {
            if (ready.isEmpty()) {
                // Break a cycle deterministically. Its outgoing edges still
                // advance the dependent levels below, so the resulting canvas
                // remains readable instead of collapsing at one coordinate.
                nodesById.keySet().stream().filter(id -> !placed.contains(id))
                        .min(declarationComparator).ifPresent(ready::add);
            }
            String id = ready.remove();
            if (!placed.add(id)) continue;
            int level = levelByNode.get(id);
            for (String target : outgoing.getOrDefault(id, List.of())) {
                if (placed.contains(target)) continue;
                levelByNode.merge(target, level + 1, Math::max);
                int remaining = incomingCount.merge(target, -1, Integer::sum);
                if (remaining <= 0) ready.add(target);
            }
        }

        Map<Integer, List<Pipeline.Node>> nodesByLevel = new TreeMap<>();
        for (Pipeline.Node node : nodesById.values()) {
            nodesByLevel.computeIfAbsent(levelByNode.get(node.id()), ignored -> new ArrayList<>()).add(node);
        }
        Comparator<Pipeline.Node> laneOrder = Comparator
                .comparingDouble(Pipeline.Node::y)
                .thenComparingDouble(Pipeline.Node::x)
                .thenComparingInt(node -> declarationOrder.get(node.id()));
        Map<String, NodeLayout> result = new LinkedHashMap<>();
        int baseRow = 0;
        int highestLevel = nodesByLevel.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
        for (int firstLevel = 0, band = 0; firstLevel <= highestLevel; firstLevel += 2, band++) {
            List<Pipeline.Node> firstNodes = new ArrayList<>(nodesByLevel.getOrDefault(firstLevel, List.of()));
            List<Pipeline.Node> secondNodes = new ArrayList<>(nodesByLevel.getOrDefault(firstLevel + 1, List.of()));
            firstNodes.sort(laneOrder);
            secondNodes.sort(laneOrder);

            // Fold alternate level pairs so a long linear pipeline remains a
            // compact zig-zag. This also keeps the direction of each connector
            // visually obvious in the native NiFi canvas.
            boolean leftToRight = band % 2 == 0;
            int firstColumn = leftToRight ? 0 : 1;
            int secondColumn = leftToRight ? 1 : 0;
            int firstHeight = placeLayoutBand(result, firstNodes, firstColumn, baseRow);
            int secondHeight = placeLayoutBand(result, secondNodes, secondColumn, baseRow);
            baseRow += Math.max(1, Math.max(firstHeight, secondHeight));
        }
        return result;
    }

    private static int placeLayoutBand(Map<String, NodeLayout> result,
                                       List<Pipeline.Node> nodes,
                                       int column,
                                       int baseRow) {
        int row = baseRow;
        for (Pipeline.Node node : nodes) {
            result.put(node.id(), new NodeLayout(column, row));
            row += nativeCanvasHeightUnits(node);
        }
        return row - baseRow;
    }

    /**
     * Reserve only the vertical space that a generated native sub-flow needs.
     * Ordinary materialization nodes stay one compact unit apart; file and
     * record-routing nodes expand locally because they create several native
     * processors beneath the same editor component.
     */
    private static int nativeCanvasHeightUnits(Pipeline.Node node) {
        if (node == null) return 1;
        if (Boolean.parseBoolean(configText(node.config(),"manualBackfill"))) return 2;
        String key = node.manifestKey() == null ? "" : node.manifestKey();
        return switch (key) {
            
            
            
            // A lookup mapping can emit a multi-stage native chain. Reserve
            // the largest standard block rather than allowing its lower
            // processors to collide with the following topology band.
            case "transform.field-enrichment" -> 6;
            default -> 1;
        };
    }

    private double nodeOriginX(NodeLayout layout) {
        return CANVAS_ORIGIN_X + layout.column() * NODE_COLUMN_WIDTH;
    }

    private double nodeOriginY(NodeLayout layout) {
        return CANVAS_ORIGIN_Y + layout.row() * NODE_ROW_HEIGHT;
    }

    private Map<String, String> buildLookupArgumentProperties(List<MappingEngine.LookupPlan> lookups,
                                                              List<String> passThroughFields) {
        Map<String, String> props = new LinkedHashMap<>();
        Set<String> retainedFields = new LinkedHashSet<>(passThroughFields);
        int argIndex = 1;
        for (String field : passThroughFields) {
            props.put("sql.args." + argIndex + ".type", "12");
            props.put("sql.args." + argIndex + ".value", "${" + lookupAttr(field) + "}");
            argIndex++;
        }
        for (MappingEngine.LookupPlan lookup : lookups) {
            for (String field : lookup.parameterRecordFields()) {
                props.put("sql.args." + argIndex + ".type", "12");
                props.put("sql.args." + argIndex + ".value", "${" + lookupAttr(field) + "}");
                argIndex++;
            }
        }
        return props;
    }

    private String buildLookupEnrichmentQuery(List<MappingEngine.LookupPlan> lookups,
                                              List<String> passThroughFields) {
        MappingEngine.LookupPlan dialectLookup = lookups.getFirst();
        List<String> projections = new ArrayList<>();
        for (String field : passThroughFields) {
            projections.add("NULLIF(?, '') AS " + jdbcAlias(field, dialectLookup));
        }
        for (int i = 0; i < lookups.size(); i++) {
            MappingEngine.LookupPlan lookup = lookups.get(i);
            String alias = "lookup_result_" + i;
            projections.add(lookupResultColumnReference(alias, lookup, dialectLookup)
                    + " AS " + jdbcAlias(lookup.targetField(), dialectLookup));
        }
        StringBuilder query = new StringBuilder("SELECT ")
                .append(String.join(", ", projections))
                .append(" FROM (").append(lookupAnchorQuery(dialectLookup)).append(") lookup_anchor");
        for (int i = 0; i < lookups.size(); i++) {
            query.append(" LEFT JOIN (")
                    .append(lookups.get(i).parameterizedSql())
                    .append(") lookup_result_").append(i).append(" ON 1 = 1");
        }
        return query.toString();
    }

    /**
     * Single and grouped lookups share the same SQL dialect and anchor rules.
     */
    private String buildLookupEnrichmentQuery(MappingEngine.LookupPlan lookup,
                                              List<String> passThroughFields) {
        return buildLookupEnrichmentQuery(List.of(lookup), passThroughFields);
    }

    private String lookupAnchorQuery(MappingEngine.LookupPlan lookup) {
        DatabaseType type = lookupDatabaseType(lookup.dataSource());
        String from = type == null ? " FROM DUAL" : switch (type) {
            case ORACLE, DAMENG -> " FROM DUAL";
            
            case GBASE8S -> " FROM systables WHERE tabid = 1";
            default -> "";
        };
        return "SELECT 1 AS " + jdbcAlias("__lookup_anchor", lookup) + from;
    }

    private DatabaseType lookupDatabaseType(Map<String, Object> config) {
        if (config == null || config.isEmpty()) return null;
        String raw = firstNonBlank(stringValue(config.get("dbType")), stringValue(config.get("databaseType")),
                stringValue(config.get("database_type")));
        if (raw == null) {
            String url = firstNonBlank(stringValue(config.get("jdbcUrl")), stringValue(config.get("jdbcURL")),
                    stringValue(config.get("jdbc_url")));
            if (url == null || !url.toLowerCase(Locale.ROOT).startsWith("jdbc:")) return null;
            String protocol = url.substring(5).split(":", 2)[0].toLowerCase(Locale.ROOT);
            raw = switch (protocol) {
                
                case "dm" -> "dameng";
                
                default -> protocol;
            };
        }
        try {
            return (com.linewell.dataelement.integration.metadata.model.enums.DatabaseType) datasourceConfig("databaseType", "raw", (raw), "config", config);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("字典查询数据源的数据库类型不受支持", ex);
        }
    }

    private String lookupAttr(String field) {
        return "fm.lookup." + field.replaceAll("[^A-Za-z0-9_\\-.]", "_");
    }

    /**
     * A registration-generated dictionary query normally exposes a plain
     * alias, for example {@code SELECT DICT_NAME AS SCR_CYZJDM_cn ...}.  Oracle
     * (and DM in Oracle compatibility mode) fold that unquoted alias to upper
     * case.  Referencing it later as {@code "SCR_CYZJDM_cn"} is therefore a
     * different, nonexistent identifier and makes ExecuteSQLRecord fail with
     * ORA-00904 before the record can reach the target table.
     *
     * <p>Use an unquoted reference for ordinary generated field names so the
     * dictionary database applies its native folding rule.  The final output
     * alias remains dialect-quoted by {@link #jdbcAlias(String,
     * MappingEngine.LookupPlan)}, which preserves the configured target
     * field name (including generated {@code _cn} fields) in the NiFi record.
     * Non-ordinary/reserved aliases retain the existing dialect quoting because
     * those rules may intentionally use a quoted identifier in custom SQL.</p>
     */
    private String lookupResultColumnReference(String tableAlias,
                                               MappingEngine.LookupPlan lookup,
                                               MappingEngine.LookupPlan dialectLookup) {
        String column = lookup.resultColumn();
        boolean plainIdentifier = column.matches("[A-Za-z_][A-Za-z0-9_]*");
        boolean reserved = JDBC_RESERVED_ALIASES.contains(column.toUpperCase(Locale.ROOT));
        if (plainIdentifier && !reserved) {
            return tableAlias + "." + column;
        }
        return tableAlias + "." + jdbcAlias(column, dialectLookup);
    }

    private String jsonPath(String field) {
        // SplitRecord emits one JSON object for each split FlowFile with the
        // JsonRecordSetWriter used by the field-enrichment chain. Treating
        // that object as an array ($[0]) makes EvaluateJsonPath resolve every
        // lookup argument to an empty value, so the downstream SQL and sink
        // receive nulls for otherwise present source fields.
        if (field.matches("[A-Za-z_][A-Za-z0-9_]*")) return "$." + field;
        return "$['" + field.replace("'", "\\'") + "']";
    }

    private String jdbcAlias(String field, MappingEngine.LookupPlan lookup) {
        DatabaseType databaseType = lookupDatabaseType(lookup.dataSource());
        // A missing dialect historically represents the Oracle/ANSI execution
        // path. Quote every projection there so Oracle preserves the field's
        // original case, including generated __lookup_* aliases.
        // PostgreSQL folds unquoted output labels to lower case. Preserve the
        // mapping's exact field names for the following QueryRecord/JSON stage.
        if (databaseType == null || Set.of(DatabaseType.ORACLE).contains(databaseType)) {
            return "\"" + field.replace("\"", "\"\"") + "\"";
        }

        boolean plainIdentifier = field.matches("[A-Za-z_][A-Za-z0-9_]*");
        boolean reserved = JDBC_RESERVED_ALIASES.contains(field.toUpperCase(Locale.ROOT));
        if (plainIdentifier && !reserved) return field;
        if (Set.of(DatabaseType.MYSQL,DatabaseType.GBASE8A).contains(databaseType)) {
            return "`" + field.replace("`", "``") + "`";
        }
        return "\"" + field.replace("\"", "\"\"") + "\"";
    }

    private void buildExternalSqlTransform(String pgId,
                                           Pipeline pipeline,
                                           Pipeline.Node node,
                                           NodeCompilation nc,
                                           NodeLayout nodeLayout,
                                           Map<String, Object> cfg,
                                           Map<String, String> sharedCs,
                                           Map<String, ComponentManifest> manifestByNode,
                                           Map<String, Map<String, Object>> cfgByNode,
                                           Map<String, NodeCompilation> compiled) {
        double x = nodeOriginX(nodeLayout);
        double y = nodeOriginY(nodeLayout);
        Map<String, Object> sourceCfg = resolveUpstreamSourceConfig(pipeline, node.id(), manifestByNode, cfgByNode);
        String schedulingPeriod = stringConfig(sourceCfg, "schedulingPeriod");
        if (schedulingPeriod.isBlank()) {
            schedulingPeriod = "60 sec";
        }
        String schedulingStrategy = stringConfig(sourceCfg, "schedulingStrategy");
        if (schedulingStrategy.isBlank()) {
            schedulingStrategy = "TIMER_DRIVEN";
        }
        NifiEntity proc = nifi.createProcessor(pgId, EXECUTE_SQL_RECORD_TYPE,
                node.label() + "/query", x, y, Map.of(
                        "Database Connection Pooling Service", nc.csIds.get("sql-dbcp"),
                        "SQL Query", lastResultQuery(stringConfig(cfg, "_runtimeSourceSql").isBlank()
                                ? String.valueOf(cfg.get("sql")) : stringConfig(cfg, "_runtimeSourceSql")),
                        "Record Writer", requireTimeJsonWriter(sharedCs),
                        "Use Avro Logical Types", "true",
                        "Output Empty FlowFile", "false"
                ), schedulingPeriod, schedulingStrategy);
        nc.processorIds.put("query", proc.id());
        nc.inletProcessorId = proc.id();
        nc.outlets.put("default", new Outlet(proc.id(), "success"));
    }

    private String lastResultQuery(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            return "SELECT 1";
        }
        List<String> statements = splitSqlStatements(rawSql);
        for (int i = statements.size() - 1; i >= 0; i--) {
            String stmt = statements.get(i).trim();
            if (isResultQuery(stmt)) {
                return stmt;
            }
        }
        return rawSql.trim();
    }

    private List<String> preResultStatements(String rawSql) {
        List<String> statements = splitSqlStatements(rawSql == null ? "" : rawSql);
        int resultIndex = -1;
        for (int i = statements.size() - 1; i >= 0; i--) {
            if (isResultQuery(statements.get(i))) {
                resultIndex = i;
                break;
            }
        }
        if (resultIndex <= 0) {
            return List.of();
        }
        List<String> pre = new ArrayList<>();
        for (int i = 0; i < resultIndex; i++) {
            String stmt = statements.get(i).trim();
            if (!stmt.isBlank() && !isResultQuery(stmt)) {
                pre.add(stmt);
            }
        }
        return pre;
    }

    private void attachExternalSqlPreStatementsToDownstreamSinks(Pipeline pipeline,
                                                                 Map<String, ComponentManifest> manifestByNode,
                                                                 Map<String, Map<String, Object>> cfgByNode) {
        if (pipeline.dsl() == null || pipeline.dsl().nodes() == null) {
            return;
        }
        for (Pipeline.Node node : pipeline.dsl().nodes()) {
            ComponentManifest manifest = manifestByNode.get(node.id());
            Map<String, Object> cfg = cfgByNode.get(node.id());
            if (!isExternalTransformSqlNode(manifest, cfg)) {
                continue;
            }
            List<String> preStatements = preResultStatements(stringConfig(cfg, "sql"));
            if (preStatements.isEmpty()) {
                continue;
            }
            String sinkId = downstreamSinkNodeId(pipeline, node.id(), manifestByNode);
            if (sinkId == null) {
                continue;
            }
            Map<String, Object> sinkCfg = cfgByNode.get(sinkId);
            ComponentManifest sinkManifest = manifestByNode.get(sinkId);
            if (sinkCfg == null || sinkManifest == null || !"sink.jdbc".equals(sinkManifest.key())) {
                continue;
            }
            String existing = stringConfig(sinkCfg, "__preProcessingSql");
            String incoming = String.join(";\n", preStatements);
            sinkCfg.put("__preProcessingSql", existing.isBlank() ? incoming : existing + ";\n" + incoming);
        }
    }

    private void applyJdbcSinkPreProcessingSql(ComponentManifest manifest,
                                               String localId,
                                               Map<String, Object> cfg,
                                               Map<String, String> resolved) {
        if (!"put".equals(localId)) {
            return;
        }
        if (manifest != null && !"sink.jdbc".equals(manifest.key())) {
            return;
        }
        String preSql = stringConfig(cfg, "__preProcessingSql");
        if (!preSql.isBlank()) {
            resolved.put("Pre-Processing SQL", preSql);
        }
    }

    /**
     * LinewellPutDatabaseRecord declares the required properties by stable API
     * keys, while the native processor accepts the display names used in the
     * generic JDBC manifest. Sending display names to Linewell creates dynamic
     * properties with the same caption and leaves its real required properties
     * empty, so the processor can never become valid. Translate only for the
     * selected Linewell writer; the native component deliberately keeps its
     * existing manifest contract.
     */
    private void normalizeLinewellJdbcSinkProperties(ComponentManifest manifest,
                                                      String localId,
                                                      Map<String, Object> cfg,
                                                      Map<String, String> properties) {
        if (properties != null && "sink.jdbc".equals(manifest.key()) && "put".equals(localId)
                && !usesLinewellJdbcWriter(manifest, localId, cfg)) {
            normalizeNativeJdbcTableProperties(properties);
        }
        if (properties != null && "sink.jdbc".equals(manifest.key()) && "put".equals(localId)) {
            normalizeJdbcIdentifierProperties(cfg,properties,usesLinewellJdbcWriter(manifest,localId,cfg));
        }
        if (!usesLinewellJdbcWriter(manifest, localId, cfg) || properties == null) {
            return;
        }
        moveProcessorProperty(properties, "Record Reader", "put-db-record-record-reader");
        String timestampReader=configText(cfg,"_runtimeJdbcTimestampReader");
        if(!timestampReader.isBlank())properties.put("put-db-record-record-reader",timestampReader);
        moveProcessorProperty(properties, "Database Connection Pooling Service", "put-db-record-dcbp-service");
        moveProcessorProperty(properties, "Database Type", "db-type");
        moveProcessorProperty(properties, "Statement Type", "put-db-record-statement-type");
        moveProcessorProperty(properties, "Update Keys", "put-db-record-update-keys");
        moveProcessorProperty(properties, "Table Name", "put-db-record-table-name");
        moveProcessorProperty(properties, "Unmatched Field Behavior", "put-db-record-unmatched-field-behavior");
        moveProcessorProperty(properties, "Unmatched Column Behavior", "put-db-record-unmatched-column-behavior");

        // LinewellPutDatabaseRecord has a MERGE-specific matching property in
        // addition to the inherited Update Keys property.  The compiler has
        // already normalized updateKeys from the probed target table (and thus
        // fills its business primary key for generated tasks), so copy that
        // canonical value to the custom processor's actual property key.
        // Without this, the native card displays an empty “merge 方式更新依据字段”
        // and Linewell MERGE cannot reliably match existing target records.
        String updateKeys = properties.get("put-db-record-update-keys");
        if (updateKeys != null && !updateKeys.isBlank()) {
            properties.put("merge update keys", updateKeys);
        }
        properties.putAll(this.<Map<String,String>>sourceConfiguration(SOURCE_SYNC_RULES,"auditDefaults",
                "columns",targetColumnMetadata(cfg).stream().map(TargetColumnMetadata::name).toList(),"config",cfg));
    }

    private void normalizeJdbcIdentifierProperties(Map<String,Object> cfg, Map<String,String> properties, boolean linewell) {
        com.linewell.dataelement.integration.metadata.model.enums.DatabaseType type;
        try { type = com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.fromCode(configText(cfg,"dbType")); }
        catch (IllegalArgumentException unknown) { type = null; }
        boolean oracle = com.linewell.dataelement.integration.metadata.ddl.DdlDialect.family(type)
                == com.linewell.dataelement.integration.metadata.ddl.DdlDialect.Family.ORACLE;
        Set<String> translatedNames = new HashSet<>();
        for (TargetColumnMetadata column : targetColumnMetadata(cfg)) {
            String name = column.name();
            // Use the actual metadata spelling for SQL. Ordinary Oracle columns still fold to upper case;
            // a lower-case physical name or _id/@timestamp must remain quoted when the writer uses it.
            if (com.linewell.dataelement.integration.metadata.ddl.DdlDialect.requiresQuoting(type,name)
                    || oracle && !name.equals(name.toUpperCase(Locale.ROOT))) {
                properties.put(linewell ? "put-db-record-quoted-identifiers" : "Quote Column Identifiers", "true");
            }
            // Preserve distinct _id/id bindings for both native and inherited Linewell properties.
            if (!translatedNames.add(name.replace("_", "").toUpperCase(Locale.ROOT))) {
                properties.put(linewell ? "put-db-record-translate-field-names" : "Translate Field Names", "false");
            }
        }
    }

    /** Native PutDatabaseRecord performs separate JDBC schema/table lookups. */
    static void normalizeNativeJdbcTableProperties(Map<String, String> properties) {
        if (properties == null) return;
        String table = properties.get("Table Name");
        if (table == null) return;
        String[] parts = table.split("\\.", -1);
        if (parts.length == 2 && !parts[0].isBlank() && !parts[1].isBlank()) {
            properties.put("Schema Name", parts[0]);
            properties.put("Table Name", parts[1]);
        }
    }

    private static void moveProcessorProperty(Map<String, String> properties, String displayName, String apiName) {
        String value = properties.remove(displayName);
        if (value != null) {
            properties.put(apiName, value);
        }
    }

    private boolean usesLinewellJdbcWriter(ComponentManifest manifest, String localId, Map<String, Object> cfg) {
        if (manifest == null || !"sink.jdbc".equals(manifest.key()) || !"put".equals(localId)) {
            return false;
        }
        return LINEWELL_DATABASE_RECORD_MODE.equals(effectiveJdbcWriterType(cfg));
    }

    private boolean isResultQuery(String sql) {
        String lower = sql == null ? "" : sql.stripLeading().toLowerCase(Locale.ROOT);
        return lower.matches("^(select|with)\\b[\\s\\S]*");
    }

    private String downstreamSinkNodeId(Pipeline pipeline,
                                        String nodeId,
                                        Map<String, ComponentManifest> manifestByNode) {
        if (pipeline.dsl() == null || pipeline.dsl().edges() == null) {
            return null;
        }
        for (Pipeline.Edge edge : pipeline.dsl().edges()) {
            if (!nodeId.equals(edge.source())) {
                continue;
            }
            ComponentManifest targetManifest = manifestByNode.get(edge.target());
            if (targetManifest != null && "sink".equals(targetManifest.category())) {
                return edge.target();
            }
        }
        return null;
    }

    private List<String> splitSqlStatements(String rawSql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < rawSql.length(); i++) {
            char ch = rawSql.charAt(i);
            char next = i + 1 < rawSql.length() ? rawSql.charAt(i + 1) : 0;
            if (quote != 0) {
                current.append(ch);
                if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '-' && next == '-') {
                int end = rawSql.indexOf('\n', i + 2);
                if (end < 0) {
                    current.append(rawSql.substring(i));
                    break;
                }
                current.append(rawSql, i, end + 1);
                i = end;
                continue;
            }
            if (ch == '\'' || ch == '"' || ch == '`') {
                quote = ch;
                current.append(ch);
                continue;
            }
            if (ch == ';') {
                String stmt = current.toString().trim();
                if (!stmt.isBlank()) statements.add(stmt);
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isBlank()) statements.add(tail);
        return statements;
    }

    private void buildFlowFileSqlTransform(String pgId,
                                           Pipeline.Node node,
                                           NodeCompilation nc,
                                           NodeLayout nodeLayout,
                                           Map<String, Object> cfg,
                                           Map<String, String> sharedCs,
                                           int mergeInputCount) {
        double x = nodeOriginX(nodeLayout);
        double y = nodeOriginY(nodeLayout);
        String queryInputProcessorId;
        boolean mergeInputs = mergeInputCount > 1;
        String recordReader = sharedCs.get("jsonReader");
        if (mergeInputs) {
            String minRecords = stringConfig(cfg, "mergeMinimumRecords");
            if (minRecords.isBlank()) {
                minRecords = "2147483647";
            }
            String maxBinAge = stringConfig(cfg, "mergeMaxBinAge");
            if (maxBinAge.isBlank()) {
                maxBinAge = "30 sec";
            }
            NifiEntity merge = nifi.createProcessor(pgId, MERGE_RECORD_TYPE,
                    node.label() + "/merge-inputs", x, y, Map.of(
                            "Record Reader", recordReader,
                            "Record Writer", sharedCs.get("jsonWriter"),
                            "Minimum Number of Records", minRecords,
                            "Maximum Number of Records", minRecords,
                            "Max Bin Age", maxBinAge
                    ), null, null);
            nc.processorIds.put("merge-inputs", merge.id());
            nc.inletProcessorId = merge.id();
            queryInputProcessorId = merge.id();
            y += 140;
        } else {
            queryInputProcessorId = null;
        }

        NifiEntity query = nifi.createProcessor(pgId, "org.apache.nifi.processors.standard.QueryRecord",
                node.label() + "/query", x, y, Map.of(
                        "Record Reader", recordReader,
                        "Record Writer", sharedCs.get("jsonWriter"),
                        "Include Zero Record FlowFiles", "false",
                        "result", String.valueOf(cfg.getOrDefault("sql", "SELECT * FROM FLOWFILE"))
                ), null, null);
        nc.processorIds.put("query", query.id());
        if (mergeInputs) {
            nifi.createConnection(pgId, queryInputProcessorId, "PROCESSOR", query.id(), "PROCESSOR", List.of("merged"));
            nc.usedOutgoing.computeIfAbsent(queryInputProcessorId, k -> new LinkedHashSet<>()).add("merged");
        } else {
            nc.inletProcessorId = query.id();
        }
        nc.outlets.put("default", new Outlet(query.id(), "result"));
    }

    private boolean isMultiInputFlowFileSqlNode(Pipeline pipeline,
                                                String nodeId,
                                                ComponentManifest manifest,
                                                Map<String, Object> cfg) {
        {
            return false;
        }
        
        
    }

    private int incomingEdgeCount(Pipeline pipeline, String nodeId) {
        if (pipeline.dsl() == null || pipeline.dsl().edges() == null) {
            return 0;
        }
        int count = 0;
        for (Pipeline.Edge edge : pipeline.dsl().edges()) {
            if (nodeId.equals(edge.target())) {
                count++;
            }
        }
        return count;
    }

    private boolean isExternalTransformSqlNode(ComponentManifest manifest, Map<String, Object> cfg) {
        return sourceConfiguration(SOURCE_SYNC_RULES,"externalSql","manifest",manifest,"config",cfg);
    }


    private boolean isFieldMappingTransform(ComponentManifest manifest) {
        return manifest != null && (("transform.field-enrichment".equals(manifest.key())));
    }

    private boolean isFieldEnrichmentTransform(ComponentManifest manifest) {
        return manifest != null && "transform.field-enrichment".equals(manifest.key());
    }

    private boolean sourceDbPushdownRequested(Map<String, Object> cfg) {
        String mode = stringConfig(cfg, "executionMode").toUpperCase(Locale.ROOT);
        return mode.isBlank() || "AUTO".equals(mode) || "SOURCE_DB".equals(mode);
    }

    private boolean isSourceDbFieldEnrichmentNode(ComponentManifest manifest, Map<String, Object> cfg) {
        return sourceConfiguration(SOURCE_SYNC_RULES,"sourceFieldEnrichment","manifest",manifest,"config",cfg);
    }

    private boolean canPushFieldEnrichmentToSource(MappingEngine.CompiledMapping plan,
                                                    Map<String, Object> sourceCfg) {
        if (plan == null || sourceCfg == null || sourceCfg.isEmpty()) return false;
        // ExecuteSQLRecord runs the generated statement as one whole-table query.  Do not
        // replace an incremental GenerateTableFetch source with it: doing so would lose
        // the source watermark/pagination semantics.  Incremental sources retain the
        // existing record-mode mapping path until a query-aware incremental compiler is
        // introduced.
        String syncMode = stringConfig(sourceCfg, "syncMode");
        if (!"FULL".equalsIgnoreCase(syncMode)) return false;
        return plan.lookups().stream().allMatch(lookup -> {
            if ("FAIL".equalsIgnoreCase(lookup.onMissing())) return false;
            return sameJdbcSource(sourceCfg, lookup.dataSource());
        });
    }

    private boolean sameJdbcSource(Map<String, Object> sourceCfg, Map<String, Object> lookupCfg) {
        if (lookupCfg == null || lookupCfg.isEmpty()) return true;
        String sourceId = firstNonBlankStatic(configText(sourceCfg, "datasourceId"), configText(sourceCfg, "sourceDbId"),
                configText(sourceCfg, "dbId"), configText(sourceCfg, "id"));
        String lookupId = firstNonBlankStatic(configText(lookupCfg, "datasourceId"), configText(lookupCfg, "sourceDbId"),
                configText(lookupCfg, "dbId"), configText(lookupCfg, "id"));
        if (!sourceId.isBlank() && !lookupId.isBlank()) return sourceId.equals(lookupId);
        String sourceUrl = buildSourceJdbcUrl(sourceCfg);
        String lookupUrl = buildSourceJdbcUrl(lookupCfg);
        return !sourceUrl.isBlank() && sourceUrl.equalsIgnoreCase(lookupUrl);
    }

    private String sourceSqlTable(Map<String, Object> sourceCfg) {
        String table = firstNonBlankStatic(configText(sourceCfg, "table"), configText(sourceCfg, "sourceTableName"));
        if (table.isBlank()) throw new IllegalStateException("字段增强来源 SQL 下推需要来源表名");
        String type=configText(sourceCfg,"dbType").toUpperCase(Locale.ROOT);
        if(Set.of("ORACLE","DM","DAMENG").contains(type)) {
            if(com.linewell.dataelement.integration.metadata.ddl.DdlDialect.names(table).size()>2)
                throw new IllegalArgumentException("Oracle兼容对象名最多包含Schema和表名");
            return com.linewell.dataelement.integration.metadata.ddl.DdlDialect.oracleObjectName(table);
        }
        String[] parts = table.replace("`", "").replace("\"", "").split("\\.");
        List<String> identifiers = new ArrayList<>();
        for (String part : parts) {
            String value = part.trim();
            if (!value.matches("[A-Za-z0-9_][A-Za-z0-9_$]*")) {
                throw new IllegalStateException("来源表名不支持来源 SQL 下推: " + table);
            }
            identifiers.add(sourceSqlIdentifier(value, sourceCfg));
        }
        return String.join(".", identifiers);
    }

    private String sourceSqlIdentifier(String identifier, Map<String, Object> sourceCfg) {
        if (identifier == null || !identifier.matches("[A-Za-z0-9_][A-Za-z0-9_$]*")) {
            throw new IllegalArgumentException("非法 SQL 标识符: " + identifier);
        }
        String dbType = stringConfig(sourceCfg, "dbType").toUpperCase(Locale.ROOT);
        if (dbType.contains("MYSQL") || dbType.contains("MARIADB")) {
            return "`" + identifier + "`";
        }
        return "\"" + identifier + "\"";
    }

    private Set<String> resolveSourceConfigOnlyNodes(Pipeline pipeline,
                                                     Map<String, ComponentManifest> manifestByNode,
                                                     Map<String, Map<String, Object>> cfgByNode) {
        Set<String> ids = new HashSet<>();
        if (pipeline.dsl() == null || pipeline.dsl().edges() == null) {
            return ids;
        }
        for (Pipeline.Node node : pipeline.dsl().nodes()) {
            ComponentManifest sourceManifest = manifestByNode.get(node.id());
            if (sourceManifest == null || !"source".equals(sourceManifest.category())) {
                continue;
            }
            List<Pipeline.Edge> outgoing = pipeline.dsl().edges().stream()
                    .filter(edge -> node.id().equals(edge.source()))
                    .toList();
            if (outgoing.isEmpty()) {
                continue;
            }
            boolean configOnly = outgoing.stream().allMatch(edge ->
                    isExternalTransformSqlNode(manifestByNode.get(edge.target()), cfgByNode.get(edge.target())));
            if (configOnly) {
                ids.add(node.id());
            }
        }
        return ids;
    }

    private boolean isSourceConfigOnlyEdge(Pipeline.Edge edge,
                                           Map<String, ComponentManifest> manifestByNode,
                                           Map<String, Map<String, Object>> cfgByNode) {
        ComponentManifest sourceManifest = manifestByNode.get(edge.source());
        ComponentManifest targetManifest = manifestByNode.get(edge.target());
        return sourceManifest != null
                && "source".equals(sourceManifest.category())
                && isExternalTransformSqlNode(targetManifest, cfgByNode.get(edge.target()));
    }

    /**
     * ExcelReader uses the first row as Record field names.  Data-report
     * templates deliberately expose the registered Chinese labels to users,
     * whereas generated field mappings target the physical English columns.
     * Convert only CSV and workbook mapping inputs to those labels before the
     * QueryRecord SQL is generated. JSON keys are part of the data contract
     * and must remain physical column names.
     */
    

    

    

    

    private Map<String, Object> resolveUpstreamSourceConfig(Pipeline pipeline,
                                                            String nodeId,
                                                            Map<String, ComponentManifest> manifestByNode,
                                                            Map<String, Map<String, Object>> cfgByNode) {
        if (pipeline.dsl() == null || pipeline.dsl().edges() == null) {
            throw new IllegalStateException("lookup/sql transform requires upstream source node");
        }
        Deque<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        for (Pipeline.Edge edge : pipeline.dsl().edges()) {
            if (nodeId.equals(edge.target())) {
                queue.add(edge.source());
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!visited.add(current)) {
                continue;
            }
            ComponentManifest manifest = manifestByNode.get(current);
            if (manifest != null && "source".equals(manifest.category())) {
                return cfgByNode.get(current);
            }
            for (Pipeline.Edge edge : pipeline.dsl().edges()) {
                if (current.equals(edge.target())) {
                    queue.add(edge.source());
                }
            }
        }
        throw new IllegalStateException("lookup/sql transform requires upstream source node");
    }

    private Optional<String> inferDbTypeFromSourceManifest(String nodeManifestKey, String manifestKey) {
        String key = firstNonBlank(nodeManifestKey, manifestKey);
        if (key == null) {
            return Optional.empty();
        }
        String normalized = key.trim().toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("source.")) {
            return Optional.empty();
        }
        String suffix = normalized.substring("source.".length()).replace('-', '_');
        if (suffix.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(switch (suffix) {
            case "dameng", "dm" -> "DM";
            
            
            
            
            default -> suffix.toUpperCase(Locale.ROOT);
        });
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    public Map<String, String> registeredMySqlReadPool(Map<String, Object> connection) {
        if (!"mysql".equalsIgnoreCase(configText(connection, "dbType"))) {
            throw new MappingException("RESOURCE_FORBIDDEN", "来源登记不是 MySQL");
        }
        return buildSourceDbcpProperties(connection);
    }

    public Map<String, String> registeredJdbcTransportPool(Map<String, Object> connection, JsonNode physicalColumns) {
        Map<String, Object> config = new LinkedHashMap<>(connection);
        config.remove("driverLocations");
        config.remove("nifiDriverLocations");
        if (physicalColumns != null) {
            if (!"ORACLE".equalsIgnoreCase(configText(config, "dbType"))) {
                throw new MappingException("RESOURCE_FORBIDDEN", "已登记目标不是 Oracle");
            }
            List<Map<String, String>> targetColumns = new ArrayList<>();
            for (JsonNode column : physicalColumns) {
                targetColumns.add(Map.of("columnName", column.path("name").asText(),
                        "columnType", column.path("physicalType").asText()));
            }
            config.put("targetColumns", targetColumns);
        }
        return buildSourceDbcpProperties(config);
    }

    private Map<String, String> buildSourceDbcpProperties(Map<String, Object> sourceCfg) {
        Map<String, String> props = new LinkedHashMap<>();
        JdbcDriverSpec driver = jdbcDriverSpec(sourceCfg);
        String jdbcUrl = jdbcConnectionUrl(sourceCfg);
        if (jdbcUrl.startsWith("jdbc:mysql:") && !configText(sourceCfg, "defaultFetchSize").isBlank()) {
            String fetch = sourceRowCount(Collections.singletonMap("maxRowsPerRun", sourceCfg.get("defaultFetchSize")), "maxRowsPerRun");
            jdbcUrl = jdbcUrl.replaceAll("(?i)([?&])defaultFetchSize=[^&]*", "$1defaultFetchSize=" + fetch);
            jdbcUrl = appendJdbcParamIfMissing(jdbcUrl, "defaultFetchSize", fetch);
            jdbcUrl = appendJdbcParamIfMissing(jdbcUrl, "useCursorFetch", "true");
        }
        boolean openSourceHive = false;
        {}
        props.put("Database Connection URL", com.linewell.dataelement.integration.metadata.jdbc.MySqlIntegerReadPolicy.url(jdbcUrl));
        props.put("Database Driver Class Name", (driver.driverClass()));
        props.put("Database Driver Locations", requiredJdbcDriverLocation(sourceCfg, driver.driverLocations()));
        {}
        // NiFi's optional credentials reject an explicit empty value. Omit
        // absent credentials instead of turning Java null into the password
        // "null"; preserve every character of a configured nonempty secret.
        putOptionalDbcpCredential(props, "Database User", sourceCfg.get("username"));
        putOptionalDbcpCredential(props, "Password", sourceCfg.get("password"));
        appendJdbcDriverProperties("org.apache.nifi.dbcp.DBCPConnectionPool", sourceCfg, props);
        return props;
    }

    /** Use only trusted, non-time-zone Oracle temporal watermarks; never infer support from an OB alias. */
    private boolean requiresOracleDateFetchPool(ComponentManifest manifest,Map<String,Object> config,Map<String,String> pool) {
        if(!"oracle.jdbc.OracleDriver".equals(pool.get("Database Driver Class Name"))
                ||!Objects.toString(pool.get("Database Connection URL"),"").startsWith("jdbc:oracle:")
                ||Boolean.parseBoolean(configText(config,"backfillSource"))||currentMaximumSource(config)
                ||configText(config,"registeredDatasourceId").isBlank()||configText(config,"sourceTableId").isBlank()
                ||manifest.compile()==null||manifest.compile().processors()==null
                ||manifest.compile().processors().stream().noneMatch(processor->"fetch".equals(processor.localId())
                    &&NifiClient.DATE_TABLE_FETCH_TYPE.equals(resolveProcessorType(manifest,processor.localId(),processor.type(),config))))return false;
        String type=registeredWatermarkType(config);
        return type!=null&&("DATE".equals(type)||type.matches("TIMESTAMP(?:\\s*\\(\\d+\\))?"));
    }

    private static String registeredWatermarkType(Map<String,Object> config) {
        String watermark=configText(config,"incrementalColumn");
        if(configText(config,"registeredDatasourceId").isBlank()||configText(config,"sourceTableId").isBlank()
                ||!(config.get("sourceColumns") instanceof List<?> columns)||watermark.isBlank())return null;
        List<Map<?,?>> matches=new ArrayList<>();
        for(Object item:columns)if(item instanceof Map<?,?> column) {
            String name=firstColumnValue(column,"columnName","name");
            if(watermark.equalsIgnoreCase(name))matches.add(column);
        }
        if(matches.size()!=1)return null;
        String type=firstColumnValue(matches.getFirst(),"sourceColumnType","columnType","column_type","typeName","dataType","data_type","type")
                .toUpperCase(Locale.ROOT).replaceAll("\\s+"," ").trim();
        return type.isBlank()?null:type;
    }

    private static String firstColumnValue(Map<?,?> column,String... keys) {
        for(String key:keys){Object value=column.get(key);if(value!=null&&!value.toString().isBlank())return value.toString().trim();}
        return "";
    }

    private static void putOptionalDbcpCredential(Map<String, String> properties, String key, Object value) {
        if (value != null && !String.valueOf(value).isEmpty()) properties.put(key, String.valueOf(value));
    }

    static void appendJdbcDriverProperties(String serviceType, Map<String, Object> config,
                                           Map<String, String> properties) {
        if (!"org.apache.nifi.dbcp.DBCPConnectionPool".equals(serviceType) || properties == null) {
            return;
        }
        JdbcDriverPropertyResolver.resolve(config).forEach(properties::putIfAbsent);
        String configured=configText(config,"maxTotalConnections");
        if(configured.isBlank())configured="50";
        try{int limit=Integer.parseInt(configured);if(limit<1||limit>1000)throw new NumberFormatException();}
        catch(NumberFormatException invalid){throw new IllegalStateException("连接池最大连接数须为1至1000之间的整数");}
        properties.putIfAbsent("Max Total Connections",configured);
        String wait=configText(config,"connectionMaxWaitTime");
        properties.putIfAbsent("Max Wait Time",wait.isBlank()?"30 sec":wait);
    }

    private String buildSourceJdbcUrl(Map<String, Object> sourceCfg) {
        String type = configText(sourceCfg,"dbType");
        if (type.isBlank()) type = "MYSQL";
        return (String) datasourceConfig("jdbcUrl", "raw", type, "config", sourceCfg, "row", Map.of());
    }

    

    /** Builds the PostgreSQL-compatible GaussDB URL used by both source and lookup DBCP services. */
    

    // ---------------------------------------------------------------------
    // 模板变量解析
    // ---------------------------------------------------------------------

    /**
     * 批量解析属性模板（如 ${config.xxx} / ${cs.xxx} / ${jdbc.xxx}）。
     */
    /**
     * DBCP and Kerberos services are infrastructure resources. When the
     * hierarchy provides an application parent, keep one deterministic service
     * there and let child task groups reference it. Other services stay in the
     * task group because their schema or behavior is part of that flow.
     */
    private NifiEntity createOrReuseControllerService(String taskGroupId, String applicationScopeId,
                                                       String type, String taskScopedName,
                                                       Map<String, String> properties) {
        if (applicationScopeId == null || applicationScopeId.isBlank() || !isApplicationShareable(type)) {
            return nifi.createControllerService(taskGroupId, type, taskScopedName, properties);
        }
        String identity = controllerServiceFingerprint(type, properties);
        String name = sharedServiceName(type, identity);
        String lockKey = applicationScopeId + ':' + identity;
        Object lock = sharedServiceLocks.computeIfAbsent(lockKey, ignored -> new Object());
        synchronized (lock) {
            for (JsonNode existing : nifi.listControllerServices(applicationScopeId)) {
                JsonNode component = existing.path("component");
                if (!type.equals(component.path("type").asText())
                        || !name.equals(component.path("name").asText())) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> reused = MAPPER.convertValue(component, Map.class);
                log.info("Reusing application Controller Service {} ({}) in scope {}", name,
                        component.path("id").asText(), applicationScopeId);
                return new NifiEntity(null, reused, null, null);
            }
            log.info("Creating application Controller Service {} in scope {}", name, applicationScopeId);
            return nifi.createControllerService(applicationScopeId, type, name, properties);
        }
    }

    /**
     * The production Hive flow names a server-managed CSV writer. A freshly
     * created CSV writer would emit commas and a header by default, which is
     * unsafe for a Hive table without a matching SerDe. Reuse the managed
     * profile unchanged: the connection mode does not establish the selected
     * table's SerDe or its null/escaping rules. Only an ancestor service is
     * visible to the task PG.
     */
    

    private static boolean isApplicationShareable(String type) {
        return "org.apache.nifi.dbcp.DBCPConnectionPool".equals(type)
                || "org.apache.nifi.kerberos.KerberosKeytabUserService".equals(type);
    }

    /** A short, non-reversible identifier: the service name never exposes credentials. */
    private static String controllerServiceFingerprint(String type, Map<String, String> properties) {
        StringBuilder canonical = new StringBuilder(type == null ? "" : type).append('\n');
        if (properties != null) {
            properties.keySet().stream().sorted().forEach(key -> canonical.append(key).append('=')
                    .append(properties.getOrDefault(key, "")).append('\n'));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < 8; i++) out.append(String.format("%02x", digest[i]));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String sharedServiceName(String type, String fingerprint) {
        String category = type.contains("Kerberos") ? "Kerberos" : "数据库连接";
        return "共享/" + category + '/' + fingerprint;
    }

    private Map<String, String> resolveProps(Map<String, String> template,
                                             Map<String, Object> cfg,
                                             Map<String, String> localCs,
                                             Map<String, String> sharedCs) {
        if (template == null || template.isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        template.forEach((k, v) -> {
            String resolved = resolveString(v, cfg, localCs, sharedCs);
            if (resolved != null && !resolved.isEmpty()) {
                out.put(k, resolved);
            }
        });
        applyNodeJdbcDriverLocation(cfg, out);

        return out;
    }

    

    /**
     * A node-specific setting must replace a manifest's development-machine path, but it must
     * remain a concrete JAR path.  Previously this method replaced a correctly resolved value
     * such as {@code /opt/nifi/lib/jdbc/oceanbase-client-2.4.17.jar} with just
     * {@code /opt/nifi/lib/jdbc/}.  Whether a DBCP service can discover a directory is dependent
     * on the native NiFi/Leefy version and class-loader configuration, so deployments must never
     * rely on that behaviour.
     */
    private void applyNodeJdbcDriverLocation(Map<String, Object> cfg, Map<String, String> properties) {
        if (properties == null || !properties.containsKey("Database Driver Locations")) {
            return;
        }
        String configuredLocation = jdbcDriverSpec(cfg).driverLocations();
        if (configuredLocation == null || configuredLocation.isBlank()) {
            // Focused compiler tests and explicitly embedded legacy manifests may not have a
            // runtime-node override. Keep a manifest value only when it already names a JAR.
            requiredJdbcDriverLocation(cfg, properties.get("Database Driver Locations"));
            return;
        }
        properties.put("Database Driver Locations", requiredJdbcDriverLocation(cfg, configuredLocation));
    }

    private String requiredJdbcDriverLocation(Map<String, Object> cfg, String location) {
        String resolved = location == null ? "" : location.trim();
        String dbType = String.valueOf(cfg.getOrDefault("dbType", "MYSQL")).trim().toUpperCase(Locale.ROOT);
        // Isolated compiler tests intentionally have no selected runtime node and therefore no
        // portable container path to validate. Real deployments always resolve a runtime node.
        if (resolved.isBlank() && !configuredRuntime) return resolved;
        // Hive is the intentional exception: its JDBC client needs several transitive JARs and
        // is loaded from a dedicated directory by the NiFi startup configuration.
        {}
        if (resolved.matches("(?i).*\\.jar(?:\\s*,\\s*.*\\.jar)*")) return resolved;
        String examplePath = resolveNodeJdbcDriverLocation(dbType, "/opt/nifi/nifi-current/lib/jdbc");
        throw new IllegalStateException("NiFi JDBC 驱动必须配置为容器内可访问的完整 JAR 文件路径，不能只填写目录。"
                + "当前画布节点的数据库类型为 " + dbType + "；请在【节点管理】为该类型配置例如 "
                + dbType + '=' + examplePath);
    }

    /**
     * Resolves the runtime extension selected in the canvas rather than relying
     * on a Java package recorded by the frontend. Product-level names stay
     * stable while the deployed Leafy/NiFi NAR can use its own package name.
     */
    private String resolveProcessorType(ComponentManifest manifest, String localId, String declaredType,
                                        Map<String, Object> cfg) {
        {}
        if (manifest == null || !"put".equals(localId)) {
            if (!NifiClient.isTableFetchProcessor(declaredType)) return declaredType;
            return manifest != null && useNativeFullFetch(manifest.key(), cfg)
                    ? NifiClient.NATIVE_TABLE_FETCH_TYPE : NifiClient.DATE_TABLE_FETCH_TYPE;
        }
        if ("sink.jdbc".equals(manifest.key())) {
            String writerType = effectiveJdbcWriterType(cfg);
            if (LINEWELL_DATABASE_RECORD_MODE.equals(writerType)) {
                return nifi.findProcessorType(LINEWELL_DATABASE_RECORD_WRITER)
                        .orElseThrow(() -> new IllegalStateException(
                                "当前 Leafy/NiFi 节点未安装 " + LINEWELL_DATABASE_RECORD_WRITER
                                        + "，请安装 datadevs-database-nar，或在画布中改选“NiFi 原生 PutDatabaseRecord”。"));
            }
            if (NATIVE_DATABASE_RECORD_MODE.equals(writerType)) {
                return declaredType;
            }
            throw new IllegalStateException("不支持的 JDBC 目标表写入组件：" + writerType);
        }
        {
            return declaredType;
        }
        
        
        
        
        
        
    }

    

    

    /** Expand one Hive sink into the production-proven record-to-HDFS chain. */
    

    
    /** Numeric shared outputs remain exact even when Hive stores them in textual columns. */
    
    
    
    
    

    /** MergeRecord固定使用公共JSON Reader；精确Reader仅供前置布尔／日期转换或直接转换节点消费。 */
    

    

    /** Explicit overrides are retained; newly generated templates default to ten minutes. */
    

    /**
     * Builds the shared PutHDFS/PutHwHDFS configuration for batch Hive writes.
     * Unlike HiveRecordPut, these processors write bytes to the physical table location
     * and does not speak to HiveServer2, so Hive database/table JDBC properties
     * must never be carried across to this processor.
     */
    

    

    

    /**
     * 解析单个模板字符串，支持一个字符串内包含多个占位符。
     */
    private String resolveString(String input, Map<String, Object> cfg,
                                 Map<String, String> localCs, Map<String, String> sharedCs) {
        if (input == null) return null;
        Matcher m = VAR.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String expr = m.group(1).trim();
            String val = lookup(expr, cfg, localCs, sharedCs);
            m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : val));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 按变量前缀分发解析来源：config/cs/jdbc。
     */
    private String lookup(String expr, Map<String, Object> cfg,
                          Map<String, String> localCs, Map<String, String> sharedCs) {
        if (expr.startsWith("config.")) {
            String key = expr.substring("config.".length());
            Object v = cfg.get(key);
            if ("jdbcUrl".equals(key)) {
                if (requiresOracleTypedBinding(cfg)) return jdbcConnectionUrl(cfg);
                return normalizeJdbcUrlForDbType(v == null ? null : String.valueOf(v), String.valueOf(cfg.getOrDefault("dbType", "MYSQL")));
            }
            return v == null ? null : String.valueOf(v);
        }
        if (expr.startsWith("cs.")) {
            String key = expr.substring("cs.".length());
            String id = localCs.get(key);
            if (id != null) return id;
            return sharedCs.get(key);
        }
        if (expr.startsWith("jdbc.")) {
            JdbcDriverSpec spec = jdbcDriverSpec(cfg);
            return switch (expr.substring("jdbc.".length())) {
                case "url" -> jdbcConnectionUrl(cfg);
                case "driverClass" -> spec.driverClass();
                case "driverLocations" -> spec.driverLocations();
                case "dialectServiceType" -> spec.dialectServiceType();
                case "databaseType" -> nifiDatabaseType(String.valueOf(cfg.getOrDefault("dbType", "MYSQL")));
                case "statementType" -> jdbcStatementType(
                        String.valueOf(cfg.getOrDefault("statementType", "INSERT")),
                        String.valueOf(cfg.getOrDefault("dbType", "MYSQL")), cfg);
                default -> null;
            };
        }
        log.warn("Unknown template variable: ${}{}{}", "{", expr, "}");
        return "${" + expr + "}";
    }

    /**
     * 根据库类型返回 JDBC 驱动、驱动包位置和 NiFi 方言服务类型。
     */
    private JdbcDriverSpec jdbcDriverSpec(Map<String, Object> config) {
        String dbType=String.valueOf(config.getOrDefault("dbType","MYSQL"));
        String jdbcUrl=config.get("jdbcUrl")==null?null:String.valueOf(config.get("jdbcUrl"));
        JdbcDriverSpec resolved=jdbcDriverSpec(dbType,jdbcUrl);
        String configured=firstNonBlank(stringConfig(config,"driverLocations"),stringConfig(config,"nifiDriverLocations"));
        if(configured!=null)return oracleBindingDriver(config,new JdbcDriverSpec(resolved.driverClass(),resolveNodeJdbcDriverLocation(dbType,configured),resolved.dialectServiceType()));
        if(!configuredRuntime)return oracleBindingDriver(config,resolved);
        String location=nifi.jdbcDriverLocation(requiresOracleTypedBinding(config)?"ORACLE_TYPED":dbType);
        if(location.isBlank())throw new IllegalStateException("NiFi 节点“"+nifi.runtimeNodeCode()+"”未配置 JDBC 驱动目录");
        return oracleBindingDriver(config,new JdbcDriverSpec(resolved.driverClass(),resolveNodeJdbcDriverLocation(dbType,location),resolved.dialectServiceType()));
    }

    private boolean requiresOracleTypedBinding(Map<String,Object> config) {
        try {
            if (com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.fromCode(configText(config,"dbType"))
                    != com.linewell.dataelement.integration.metadata.model.enums.DatabaseType.ORACLE) return false;
        } catch (IllegalArgumentException unknown) { return false; }
        if (!(config.get("targetColumns") instanceof List<?> columns)) return false;
        for (Object raw : columns) {
            if (raw == null) continue;
            Map<String,Object> column = objectMap(raw);
            String type = firstNonBlankStatic(configText(column,"columnType"), configText(column,"column_type"),
                    configText(column,"typeName"), configText(column,"dataType"), configText(column,"data_type"));
            type = type.toUpperCase(Locale.ROOT).replaceAll("\\(.*", "").trim();
            if (Set.of("BLOB","NCLOB","BINARY_FLOAT","BINARY_DOUBLE").contains(type)) return true;
        }
        return false;
    }

    private JdbcDriverSpec oracleBindingDriver(Map<String,Object> config, JdbcDriverSpec driver) {
        if (!requiresOracleTypedBinding(config)) return driver;
        if (configuredRuntime && !java.util.Objects.toString(driver.driverLocations(), "").contains(
                com.linewell.dataelement.metautil.jdbc.NifiOracleJdbcDriver.ASSET_NAME)) {
            throw new IllegalStateException("Oracle厂商类型目标需要在节点ORACLE_TYPED路径同时配置原生Oracle JDBC客户端和"
                    + com.linewell.dataelement.metautil.jdbc.NifiOracleJdbcDriver.ASSET_NAME);
        }
        return new JdbcDriverSpec(com.linewell.dataelement.metautil.jdbc.NifiOracleJdbcDriver.class.getName(),
                driver.driverLocations(), driver.dialectServiceType());
    }

    private String jdbcConnectionUrl(Map<String,Object> config) {
        String url = buildSourceJdbcUrl(config);
        if (!requiresOracleTypedBinding(config)) return url;
        String nativePrefix = com.linewell.dataelement.metautil.jdbc.NifiOracleJdbcDriver.NATIVE_URL_PREFIX;
        String compatiblePrefix = com.linewell.dataelement.metautil.jdbc.NifiOracleJdbcDriver.URL_PREFIX;
        if (url.startsWith(nativePrefix)) return compatiblePrefix + url.substring(nativePrefix.length());
        if (url.startsWith(compatiblePrefix)) return url;
        throw new IllegalStateException("Oracle厂商类型目标需要原生Oracle JDBC地址");
    }

    

    /**
     * The node-management contract stores a container-local JDBC <em>directory</em>,
     * not a vendor-version-specific JAR.  Keep the filename in the compiler's
     * managed compatibility map so a task can be deployed consistently after a
     * node is moved.  Explicit JAR paths remain untouched for installations
     * that use a different driver version.
     */
    private String resolveNodeJdbcDriverLocation(String dbType, String configuredLocation) {
        String location = configuredLocation == null ? "" : configuredLocation.trim();
        if (location.isBlank() || location.matches("(?i).*\\.jar(?:\\s*,\\s*.*\\.jar)*")) {
            return location;
        }
        String type = dbType == null ? "" : dbType.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        // Huawei MRS Hive intentionally loads a client library directory; it
        // has several transitive JARs and is handled by the Hive-specific path.
        {}
        // The official 0.6.5 all classifier omits ClickHouseClient; the main
        // artifact and its same-version dependency bundle must share a loader.
        {}
        String driverFile = switch (type) {
            case "MYSQL" -> "mysql-connector-j-8.4.0.jar";
            
            
            
            case "ORACLE" -> "ojdbc8-12.2.0.1.jar";
            
            
            case "DM", "DAMENG" -> "DmJdbcDriver18-8.1.3.140.jar";
            
            case "GBASE8A" -> "gbase-connector-java.jar";
            
            case "GBASE8S" -> "gbasedbtjdbc.jar";
            
            
            
            default -> "";
        };
        if (driverFile.isBlank()) {
            return location;
        }
        return location.replaceAll("/+$", "") + '/' + driverFile;
    }

    private JdbcDriverSpec jdbcDriverSpec(String dbType) {
        return jdbcDriverSpec(dbType, null);
    }

    private JdbcDriverSpec jdbcDriverSpec(String dbType, String jdbcUrl) {
        String type = dbType == null ? "MYSQL" : dbType.trim().toUpperCase(Locale.ROOT);
        String lowerUrl = jdbcUrl == null ? "" : jdbcUrl.trim().toLowerCase(Locale.ROOT);
        {}
        {}
        {}
        return switch (type) {
            
            
            
            case "ORACLE" ->
                    new JdbcDriverSpec("oracle.jdbc.OracleDriver", "", "org.apache.nifi.dbcp.OracleDatabaseDialectService");
            
            
            case "DM", "DAMENG" ->
                    new JdbcDriverSpec("dm.jdbc.driver.DmDriver", "", "org.apache.nifi.dbcp.OracleDatabaseDialectService");
        // Use the managed file name instead of a vendor versioned name so the canvas
        // configuration and the NiFi driver mount stay compatible across driver upgrades.
        
            case "GBASE8A" ->
                    new JdbcDriverSpec("com.gbase.jdbc.Driver", "", "org.apache.nifi.dbcp.GenericDatabaseDialectService");
            
            case "GBASE8S" ->
                    new JdbcDriverSpec("com.gbasedbt.jdbc.Driver", "", "org.apache.nifi.dbcp.GenericDatabaseDialectService");
            
            
            
            
            
            
            
            
            
            
            
            default ->
                    new JdbcDriverSpec("com.mysql.cj.jdbc.Driver", "", "org.apache.nifi.dbcp.MySQLDatabaseDialectService");
        };
    }

    /**
     * 将画布 dbType 映射为 PutDatabaseRecord 的 Database Type 允许值。
     */
    private String nifiDatabaseType(String dbType) {
        String type = dbType == null ? "MYSQL" : dbType.trim().toUpperCase(Locale.ROOT);
        return switch (type) {
            case "MYSQL" -> "MySQL";
            
            case "ORACLE" -> "Oracle";
            case "ORACLE 12+", "ORACLE12+", "ORACLE12", "ORACLE_12", "ORACLE 12" -> "Oracle 12+";
            case "DM", "DAMENG" -> "Oracle 12+";
            case "MS SQL" -> "MS SQL 2012+";
            case "MS SQL 2008" -> "MS SQL 2008";
            case "PHOENIX" -> "Phoenix";
            // 其余数据库类型在 PutDatabaseRecord 中无专属枚举时回退 Generic。
            default -> "Generic";
        };
    }

    /**
     * source/fetch 节点的增量同步选项处理：
     * FULL 模式移除 Maximum-value Columns；INCREMENTAL 模式强校验增量字段并拼接条件参数。
     */
    private void applyIncrementalSourceOptions(ComponentManifest manifest, String localProcessorId,
                                               Map<String, Object> cfg, Map<String, String> resolved) {
        if (!"source".equals(manifest.category()) || !"fetch".equals(localProcessorId)) return;
        if (manifest.compile() == null || manifest.compile().processors() == null
                || manifest.compile().processors().stream().noneMatch(p -> localProcessorId.equals(p.localId()) && NifiClient.isTableFetchProcessor(p.type()))) return;
        sourceConfiguration(SOURCE_SYNC_RULES,"incrementalProperties","key",manifest.key(),"config",cfg,"properties",resolved);
    }

    /** Build the Huawei MRS-compatible Hive JDBC URL used by the NiFi DBCP service. */
    

    

    /**
     * GenerateTableFetch defaults to Generic SQL, which produces LIMIT/OFFSET.
     * Oracle and OceanBase Oracle require the processor's Oracle dialect instead.
     */
    private void applySourceFetchDatabaseType(ComponentManifest manifest, String processorType,
                                              Map<String, Object> cfg, Map<String, String> resolved) {
        if (!"source".equals(manifest.category())) return;
        if (!NifiClient.isTableFetchProcessor(processorType)) return;
        String databaseType = sourceFetchDatabaseType(cfg);
        if (databaseType != null) {
            resolved.put("Database Type", databaseType);
        }
        String temporalProjection=this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"oracleProjection","config",cfg);
        String jdbcProjection=this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"jdbcProjection","config",cfg);
        if(!jdbcProjection.isBlank())resolved.put("Columns to Return",jdbcProjection);
        else if(Boolean.TRUE.equals(cfg.get("_runtimeHiveTargetInput")))resolved.put("Columns to Return",null);
        else if(!temporalProjection.isBlank())resolved.put("Columns to Return",temporalProjection);
    }

    /**
     * 对 ExecuteSQLRecord 追加统一行为配置，避免输出空 FlowFile。
     */
    private void applySourceRecordQueryOptions(ComponentManifest manifest, String processorType,
                                              Map<String, Object> cfg, Map<String, String> resolved,
                                              Map<String, String> sharedCs) {
        if (!"source".equals(manifest.category()) || !EXECUTE_SQL_RECORD_TYPE.equals(processorType)) return;
        resolved.put("Output Empty FlowFile", "false");
        configureSourceRecordWindow(cfg, resolved);
        resolved.put("Use Avro Logical Types", "true");
        resolved.put("Record Writer", requireTimeJsonWriter(sharedCs));
    }

    /** Record windows and JDBC fetch hints are independent of the date partition size. */
    private void configureSourceRecordWindow(Map<String, Object> cfg, Map<String, String> properties) {
        sourceConfiguration(SOURCE_SYNC_RULES,"recordWindow","config",cfg,"properties",properties);
    }

    private String sourceRowCount(Map<String, Object> cfg, String key) {
        return this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"rowCount","config",cfg,"key",key);
    }

    /** Read knobs belong to the source processor, independently of watermark support. No database reads. */
    private void validateSourceReadConfigurations(Pipeline pipeline) {
        var fileFlags=Map.<String,Map<String,Object>>of();
        for (var node : pipeline.dsl().nodes()) {
            if (!"source".equals(node.category())) continue;
            var manifest = registry.get(effectiveManifestKey(node));
            if (manifest == null || manifest.fields() == null) continue;
            var config = manifestConfig(manifest, node.config());
            {}
            {}
            for (var field : manifest.fields()) {
                if (!"read".equals(field.group()) || !"number".equals(field.type())) continue;
                var fileRules=Map.of();
                if(((Collection<?>)fileRules.getOrDefault("skip",List.of())).contains(field.key()))continue;
                String text = configText(config, field.key());
                if (text.isBlank()) continue;
                int minimum = Set.of("maxRowsPerRun", "defaultFetchSize").contains(field.key()) ? 0 : 1;
                int maximum = "maxFilesPerRun".equals(field.key()) ? ((Number)fileRules.getOrDefault("maxFiles",Integer.MAX_VALUE)).intValue() : Integer.MAX_VALUE;
                try {
                    int count = new java.math.BigDecimal(text).intValueExact();
                    if (count < minimum || count > maximum) throw new ArithmeticException();
                } catch (NumberFormatException | ArithmeticException ex) {
                    throw new NodeConfigException(node.id(), node.label(), field.key(),
                            field.label() + "必须为" + minimum + "～" + maximum + " 的整数", ex);
                }
            }
            {}
        }
    }

    private String sourceQueryRecordWriter(Map<String,String> sharedCs,Map<String,Object> sourceCfg) {
        return jsonCodec("sourceWriter","globals",sharedCs,"config",sourceCfg);
    }

    private String requireTimeJsonWriter(Map<String,String> sharedCs) {
        return jsonCodec("requireTimeId","globals",sharedCs);
    }

    /**
     * 读取并 trim 配置值，空值返回空串，便于后续判空逻辑统一。
     */
    private String stringConfig(Map<String, Object> cfg, String key) {
        Object raw = cfg.get(key);
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    /**
     * 校验列名列表，仅允许字段标识符，防止把表达式/SQL 片段误填入字段位。
     */
    private void validateColumnList(String raw, String label) {
        sourceConfiguration(SOURCE_SYNC_RULES,"validateColumns","value",raw,"label",label);
    }

    /**
     * 校验自定义 WHERE 片段，仅允许条件表达式，禁止完整 SQL 与注释语法。
     */
    private String validateWherePredicate(String where) {
        return this.<String>sourceConfiguration(SOURCE_SYNC_RULES,"wherePredicate","value",where);
    }

    /**
     * 针对 MySQL 兼容库补齐常用 JDBC 参数（缺失才补）。
     */
    private String normalizeJdbcUrlForDbType(String url, String dbType) {
        if (url == null || url.isBlank()) return url;
        String type = dbType == null ? "MYSQL" : dbType.trim().toUpperCase(Locale.ROOT);
        String normalizedUrl = url.trim();
        String lowerUrl = normalizedUrl.toLowerCase(Locale.ROOT);
        {}
        {}
        lowerUrl = normalizedUrl.toLowerCase(Locale.ROOT);
        boolean mysqlCompatible = ((((((("MYSQL".equals(type))))))))
                || lowerUrl.startsWith("jdbc:mysql:")
                || lowerUrl.startsWith("jdbc:mariadb:")
                || lowerUrl.startsWith("jdbc:oceanbase:");
        if (!mysqlCompatible) return normalizedUrl;
        String normalized = lowerUrl.contains("sslmode=") ? normalizedUrl : appendJdbcParamIfMissing(normalizedUrl, "useSSL", "false");
        normalized = appendJdbcParamIfMissing(normalized, "serverTimezone", "Asia/Shanghai");
        normalized = appendJdbcParamIfMissing(normalized, "allowPublicKeyRetrieval", "true");
        return normalized;
    }

    /**
     * 若 URL 未包含目标参数，则以 query 参数方式追加。
     */
    private String appendJdbcParamIfMissing(String url, String key, String value) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.matches(".*([?&])" + Pattern.quote(key.toLowerCase(Locale.ROOT)) + "=.*")) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + key + "=" + value;
    }

    /**
     * 规范化写入策略，且对不支持 UPSERT 的数据库回退为 INSERT。
     */
    private String jdbcStatementType(String statementType, String dbType, Map<String, Object> cfg) {
        String type = statementType == null ? "INSERT" : statementType.trim().toUpperCase(Locale.ROOT);
        String databaseType = dbType == null ? "MYSQL" : dbType.trim().toUpperCase(Locale.ROOT);
        boolean linewellWriter = usesLinewellJdbcWriter(cfg);
        // A JDBC sink created before writerType/statementType were persisted
        // historically uses Linewell on Oracle targets.  Keep that default
        // only while the write mode has never been selected; an explicit
        // INSERT, UPSERT, UPDATE or DELETE on Linewell must remain intact.
        if (linewellWriter && (stringConfig(cfg, "writerType").isBlank()
                || stringConfig(cfg, "statementType").isBlank())) {
            return "MERGE";
        }
        if ("MERGE".equals(type) && !linewellWriter) {
            throw new IllegalStateException("MERGE 仅支持 LinewellPutDatabaseRecord；请切换目标表写入组件后再部署。");
        }
        if ("UPSERT".equals(type) && !linewellWriter
                && Set.of("GBASE8A").contains(databaseType)) {
            log.warn("{} does not support PutDatabaseRecord UPSERT in this canvas adapter; using INSERT instead", databaseType);
            return "INSERT";
        }
        return switch (type) {
            case "UPSERT", "MERGE", "UPDATE", "DELETE" -> type;
            default -> "INSERT";
        };
    }

    private boolean usesLinewellJdbcWriter(Map<String, Object> cfg) {
        return LINEWELL_DATABASE_RECORD_MODE.equals(effectiveJdbcWriterType(cfg));
    }

    /**
     * Respects an explicit writer selection for every JDBC target. For legacy
     * flows with no selection, keep the historical default: Oracle variants
     * use Linewell and all other databases use NiFi's native writer.
     */
    private String effectiveJdbcWriterType(Map<String, Object> cfg) {
        return sourceConfiguration(SOURCE_SYNC_RULES,"jdbcWriterType","config",cfg);
    }


    // ---------------------------------------------------------------------
    // 编译结果与辅助类型
    // ---------------------------------------------------------------------

    public record CompileResult(String processGroupId, Map<String, String> sharedControllerServiceIds,
                                Map<String, NodeCompilation> nodes,
                                Map<String, String> edgeConnectionIds,Map<String,String> planVersionIds) {
        public CompileResult(String group,Map<String,String> services,Map<String,NodeCompilation> nodes,Map<String,String> edges){this(group,services,nodes,edges,Map.of());}
    }

    private record JdbcDriverSpec(String driverClass, String driverLocations, String dialectServiceType) {
    }

    private record TargetColumnMetadata(String name, String type, boolean primaryKey, boolean unique) {
    }

    /** Native NiFi canvas grid coordinates for one DSL component. */
    record NodeLayout(int column, int row) {
    }

    /**
     * Edges name a component outlet, not a native NiFi relationship. Older
     * governance designs incorrectly saved "success" for a single default
     * outlet. Accept only that unambiguous legacy form; never guess a branch.
     * Runtime node mappings must use the same resolver as compilation.
     */
    public static Outlet resolveOutlet(NodeCompilation node, String requested) {
        if (node == null) return null;
        if (requested == null) return node.outlets.values().stream().findFirst().orElse(null);
        Outlet exact = node.outlets.get(requested);
        if (exact != null) return exact;
        Outlet fallback = node.outlets.get("default");
        return "success".equals(requested) && node.outlets.size() == 1
                && fallback != null && "success".equals(fallback.relationship()) ? fallback : null;
    }

    public static final class NodeCompilation {
        public final Map<String, String> csIds = new LinkedHashMap<>();
        public final Map<String, String> processorIds = new LinkedHashMap<>();
        /**
         * processorId -> 已被连线使用的 relationship（这些关系不能被 auto-terminate）。
         */
        public final Map<String, Set<String>> usedOutgoing = new LinkedHashMap<>();
        public String inletProcessorId;
        public final Map<String, Outlet> outlets = new LinkedHashMap<>();
    }

    public record Outlet(String processorId, String relationship) {
    }

    public static class NodeConfigException extends IllegalStateException {
        private final String nodeId;
        private final String nodeLabel;
        private final String fieldKey;

        /**
         * 用于把节点级配置错误精准回传到前端定位。
         */
        public NodeConfigException(String nodeId, String nodeLabel, String fieldKey, String message, Throwable cause) {
            super(message, cause);
            this.nodeId = nodeId;
            this.nodeLabel = nodeLabel;
            this.fieldKey = fieldKey;
        }

        public String nodeId() {
            return nodeId;
        }

        public String nodeLabel() {
            return nodeLabel;
        }

        public String fieldKey() {
            return fieldKey;
        }
    }
}
