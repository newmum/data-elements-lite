package com.linewell.dataelement.integration.nifi.canvas.nifi;

import com.linewell.dataelement.magic.runtime.route.RegisteredMagicFunctionInvoker;
import org.springframework.util.StringUtils;

import com.linewell.dataelement.integration.nifi.protocol.NifiEntity;
import com.linewell.dataelement.integration.nifi.protocol.RevisionDto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin wrapper over NiFi 2.x /nifi-api.
 * Responsibilities:
 *  - Authentication (single-user token via /access/token), cached & auto-refreshed.
 *  - Revision-aware PUT/DELETE (re-fetch on 409 once).
 *  - Convenience methods for Process Groups / Processors / Controller Services / Connections.
 */
@Component
public class NifiClient {

    private static final Logger log = LoggerFactory.getLogger(NifiClient.class);
    private static final String API_PREFIX = "/nifi-api";
    public static final String LINEWELL_AUDIT_INTENT_PREFIX="__haitong.linewell.";

    /** Resolve internal intents against actual installed extension descriptors; reject ambiguous/dynamic keys. */
    public static Map<String,String> resolveAuditPropertyDescriptors(Map<String,String> intents,JsonNode descriptors) {
        Map<String,String> result=new LinkedHashMap<>();
        for(var intent:intents.entrySet()){
            String kind=intent.getKey().substring(LINEWELL_AUDIT_INTENT_PREFIX.length());List<String> matches=new ArrayList<>();
            descriptors.fields().forEachRemaining(entry->{String caption=(entry.getKey()+" "+entry.getValue().path("displayName").asText()).toLowerCase(Locale.ROOT).replaceAll("[\\s_-]","");
                boolean match=switch(kind){
                    case "insert-values"->caption.contains("insert")&&(caption.contains("追加")||caption.contains("append")||caption.contains("add"))&&caption.contains("value");
                    case "update-values"->caption.contains("update")&&(caption.contains("追加")||caption.contains("append")||caption.contains("add"))&&caption.contains("value");
                    case "exclude-update"->caption.contains("merge")&&caption.contains("update")&&(caption.contains("排除")||caption.contains("exclude"));
                    default->false;
                };if(match&&!entry.getValue().path("dynamic").asBoolean())matches.add(entry.getKey());});
            if(matches.size()!=1)throw new IllegalStateException("Linewell写入组件缺少或无法唯一识别ODS时间属性："+kind+"；请核对已安装扩展，禁止创建同名动态属性");
            result.put(matches.getFirst(),intent.getValue());
        }
        return result;
    }

    public static final String MANUAL_BACKFILL_MARKER = "[haitong:manual-backfill]";

    /** Native processor protocol identifiers belong to the NiFi adapter, independent of compiler policy. */
    public static final String GROOVY_RECORD_LOOKUP_TYPE = "org.apache.nifi.processors.groovyx.ExecuteGroovyScript";
    public static final String DATE_TABLE_FETCH_TYPE = "com.linewell.microservice.processors.database.GenerateDateTableFetch";
    public static final String NATIVE_TABLE_FETCH_TYPE = "org.apache.nifi.processors.standard.GenerateTableFetch";
    public static final String DATE_TABLE_FETCH_BUNDLE_VERSION = "2.9.0";
    public static final String DATE_TABLE_FETCH_PARTITION_SIZE = "gen-table-fetch-partition-size";
    public static final String DATE_TABLE_FETCH_PARTITION_COLUMN = "gen-table-column-for-val-partitioning";

    public static boolean isTableFetchProcessor(String type) {
        return type != null && (type.endsWith(".GenerateTableFetch") || type.endsWith(".GenerateDateTableFetch"));
    }

    private static final String EXECUTE_SQL_RECORD_TYPE = "org.apache.nifi.processors.standard.ExecuteSQLRecord";
    private static final String USE_AVRO_LOGICAL_TYPES = "Use Avro Logical Types";
    private static final String LINEWELL_DATABASE_RECORD = "LinewellPutDatabaseRecord";
    private static final String LINEWELL_DATABASE_BUNDLE_GROUP = "com.linewell.microservice";
    private static final String LINEWELL_DATABASE_BUNDLE_ARTIFACT = "datadevs-database-nar";
    private static final Duration TOKEN_TTL = Duration.ofMinutes(10);
    private static final MediaType APPLICATION_JSON_UTF8 =
            new MediaType("application", "json", StandardCharsets.UTF_8);

    private final RegisteredMagicFunctionInvoker runtimeFunctions;
    
    private final ObjectMapper mapper;
    private final String clientId = UUID.randomUUID().toString();
    private final Map<String, TokenHolder> tokens = new ConcurrentHashMap<>();
    private final Map<String, ProvenanceProcessorField> provenanceProcessorFields = new ConcurrentHashMap<>();
    private final ThreadLocal<RuntimeBinding> runtimeBinding = new ThreadLocal<>();

    /** Resolve node binding before graph traversal, then pass that binding through synchronous NiFi operations. */
    public RuntimeScope bindRuntimeNode() {
        RuntimeBinding previous=runtimeBinding.get();RuntimeNode node=selectedRuntimeNode();
        runtimeBinding.set(previous==null?new RuntimeBinding(node,new java.util.HashMap<>()):previous);
        return new RuntimeScope(previous);
    }

    public RuntimeScope bindAssignedNode(String nodeId) {
        if(nodeId==null||nodeId.isBlank())return bindRuntimeNode();
        RuntimeBinding previous=runtimeBinding.get();
        if(previous!=null&&nodeId.equals(selectedRuntimeNode().id()))return new RuntimeScope(previous);
        RuntimeNode node=resolveAssignedRuntimeNode(nodeId);
        runtimeBinding.set(new RuntimeBinding(node,new java.util.HashMap<>()));return new RuntimeScope(previous);
    }

    public String jdbcDriverLocation(String databaseType) {
        return selectedRuntimeNode().jdbcDriverLocation(databaseType);
    }

    public String runtimeNodeCode() {
        return selectedRuntimeNode().code();
    }

    public String runtimeNodeId() {
        return selectedRuntimeNode().id();
    }

    /** Build a direct native link from the configured workspace endpoint. No credentials are sent to the browser. */
    public String assignedNodeUiUrl(String nodeId, String groupId) {
        var node = resolveAssignedRuntimeNode(nodeId);
        var endpoint = java.net.URI.create(node.baseUrl());
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || !("http".equalsIgnoreCase(endpoint.getScheme()) || "https".equalsIgnoreCase(endpoint.getScheme()))) {
            throw new IllegalStateException("数据接入节点的 NiFi 地址无法用于浏览器访问，请检查节点发布地址");
        }
        return org.springframework.web.util.UriComponentsBuilder.fromUri(endpoint)
                .path("/nifi/").fragment("/process-groups/{groupId}").buildAndExpand(groupId).encode().toUriString();
    }

    private RuntimeNode selectedRuntimeNode() {
        RuntimeBinding binding=runtimeBinding.get();return binding==null?resolveRuntimeNode():binding.node();
    }

    private record RuntimeBinding(RuntimeNode node,Map<String,JsonNode> extensionTypes,Map<RuntimeNode,RestClient> clients) {
        RuntimeBinding(RuntimeNode node,Map<String,JsonNode> extensionTypes){this(node,extensionTypes,new java.util.HashMap<>());}
    }

    public void requireDailyScheduleZone() {
        String zone = extensionTypes("/flow/about", "about").path("timezone").asText("");
        // AboutDTO uses the short display name (CST is also used in North America).
        if ("CST".equals(zone) && extensionTypes("/flow/config", "flowConfiguration")
                .path("timeOffset").asInt(Integer.MIN_VALUE) == 8 * 60 * 60 * 1000) return;
        // NiFi evaluates Cron in its JVM timezone; accept aliases with the same current/future rules.
        try {
            var expected = java.time.ZoneId.of("Asia/Shanghai").getRules();
            var actual = java.time.ZoneId.of(zone, java.time.ZoneId.SHORT_IDS).getRules();
            var now = java.time.Instant.now();
            if (expected.getOffset(now).equals(actual.getOffset(now)) && actual.nextTransition(now) == null) return;
        } catch (java.time.DateTimeException invalid) { /* actionable failure below */ }
        throw new IllegalStateException("每日错峰使用北京时间，当前 NiFi 时区为 " + (zone.isBlank() ? "未知" : zone)
                + "；请将 NiFi JVM 时区配置为 Asia/Shanghai 后重试，旧流程已保留");
    }

    /** Request-scoped capability snapshot; never shared across node bindings or deployments. */
    private JsonNode extensionTypes(String path, String field) {
        RuntimeBinding binding = runtimeBinding.get();
        if (binding == null) return get(path, JsonNode.class).path(field);
        selectedRuntimeNode(); // Revalidate the selected node even when the snapshot is already populated.
        return binding.extensionTypes().computeIfAbsent(path, ignored -> get(path, JsonNode.class).path(field));
    }

    public final class RuntimeScope implements AutoCloseable {
        private final RuntimeBinding previous;
        private final Thread owner = Thread.currentThread();
        private boolean closed;
        private RuntimeScope(RuntimeBinding previous) { this.previous = previous; }
        @Override public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("NiFi 节点绑定必须在原线程释放");
            if (closed) return;
            if (previous == null) runtimeBinding.remove(); else runtimeBinding.set(previous);
            closed = true;
        }
    }

    public NifiClient(@org.springframework.context.annotation.Lazy RegisteredMagicFunctionInvoker runtimeFunctions,
                      ObjectMapper mapper) {
        this.runtimeFunctions = runtimeFunctions;
        this.mapper = mapper;
    }

    /** The session-less native proxy retains its configured protocol binding. */
    public RuntimeNode resolveRuntimeNode(){return defaultRuntimeNode();}
    private RuntimeNode defaultRuntimeNode() {
        return runtimeNode(this.<Map<String,Object>>runtimeConfiguration("default",null,false)).requireValidConnection();
    }
    public RuntimeNode resolveAssignedRuntimeNode(String nodeId) {
        return runtimeNode(this.<Map<String,Object>>runtimeConfiguration("assigned",nodeId,false)).requireValidConnection();
    }
    public List<Map<String,Object>> samplingConfigurations() {
        return runtimeConfiguration("sampling",null,true);
    }
    @SuppressWarnings("unchecked") private <T>T runtimeConfiguration(String resolution,String nodeId,boolean allNodes) {
        var input=new java.util.LinkedHashMap<String,Object>();
        input.put("nodeId",nodeId);input.put("allNodes",allNodes);input.put("resolution",resolution);
        input.put("consume",(org.ssssssss.script.runtime.function.MagicScriptLambdaFunction)(context,arguments)->arguments[0]);
        Object value=runtimeFunctions.invoke("nifi_runtime_node_read_v1",input);
        if(value instanceof RuntimeException failure)throw failure;
        if(value instanceof Error fatal)throw fatal;
        return (T)value;
    }
    /** Protocol descriptor construction only; registration and state policy remain in Magic. */


    public RuntimeNode runtimeNode(Map<String, Object> row) {
        return new RuntimeNode(
                text(row.get("tid")),
                text(row.get("node_code")),
                text(row.get("base_url")).replaceAll("/+$", ""),
                text(row.get("auth_username")),
                text(row.get("auth_password")),
                Boolean.TRUE.equals(row.get("insecure_tls")) || "1".equals(text(row.get("insecure_tls"))),
                text(row.get("root_process_group_id")),
                text(row.get("jdbc_driver_locations"))
        );
    }

    private static String text(Object value){return value==null?"":String.valueOf(value).trim();}

    public static final class NodeNotConfiguredException extends IllegalStateException {
        public NodeNotConfiguredException() {
            super("当前工作区尚未配置 NiFi 节点，请在节点管理中配置并启用后查看实时状态");
        }
    }

    public record RuntimeNode(
            String id,
            String code,
            String baseUrl,
            String username,
            String password,
            boolean insecureTls,
            String rootProcessGroupId,
            String jdbcDriverLocations
    ) {
        /** Compatibility constructor for callers that do not need node JDBC mappings. */
        public RuntimeNode(String id, String code, String baseUrl, String username,
                           String password, boolean insecureTls, String rootProcessGroupId) {
            this(id, code, baseUrl, username, password, insecureTls, rootProcessGroupId, "");
        }

        public String tokenCacheKey(){return id+":"+baseUrl;}

        public RuntimeNode requireValidConnection() {
            if (!StringUtils.hasText(code) || !StringUtils.hasText(baseUrl)) {
                throw new IllegalStateException("NiFi 节点缺少节点编码或发布地址，请在节点管理中补全");
            }
            if (!isAnonymousHttp() && (!StringUtils.hasText(username) || !StringUtils.hasText(password))) {
                throw new IllegalStateException("NiFi 节点缺少认证信息，仅 HTTP 节点可同时留空用户名和密码");
            }
            return this;
        }

        public boolean isAnonymousHttp() {
            return baseUrl.startsWith("http://") && !StringUtils.hasText(username) && !StringUtils.hasText(password);
        }

        public boolean skipTlsVerification() {
            return insecureTls && baseUrl.startsWith("https://");
        }

        /**
         * Returns the node-local JDBC driver JAR path for the requested database type.
         * Values may be a single path or DB_TYPE=/path mappings; non-Hive DBCP services must
         * receive a complete JAR path because directory discovery differs across NiFi/Leefy
         * versions and class-loader configurations.
         */
        public String jdbcDriverLocation(String dbType) {
            if (!StringUtils.hasText(jdbcDriverLocations)) {
                return "";
            }
            String configured = jdbcDriverLocations.trim();
            if (!configured.contains("=")) {
                return configured;
            }
            String expected = normalizeDbType(dbType);
            String fallback = "";
            for (String line : jdbcDriverLocations.split("[\\r\\n;]+")) {
                int separator = line.indexOf('=');
                if (separator < 1) {
                    continue;
                }
                String key = normalizeDbType(line.substring(0, separator));
                String value = line.substring(separator + 1).trim();
                if (!StringUtils.hasText(value)) {
                    continue;
                }
                if (expected.equals(key)) {
                    return value;
                }
                if ("DEFAULT".equals(key) || "*".equals(key)) {
                    fallback = value;
                }
            }
            return fallback;
        }

        private static String normalizeDbType(String value) {
            String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT)
                    .replace('-', '_').replace(' ', '_');
            return switch (normalized) {
                case "DAMENG" -> "DM";
                case "POSTGRES", "POSTGRESQL", "TDSQL_PG" -> "POSTGRESQL";
                case "OPENGAUSS" -> "GAUSSDB";
                case "MSSQL", "MS_SQL" -> "SQLSERVER";
                case "OCEANBASEMYSQL" -> "OCEANBASE_MYSQL";
                case "OCEANBASEORACLE" -> "OCEANBASE_ORACLE";
                default -> normalized;
            };
        }
    }

    public String clientId() { return clientId; }

    private ObjectNode mappingBundle(){return mapper.createObjectNode().put("group","com.linewell.dataelement").put("artifact","haitong-mapping-nar").put("version",com.linewell.dataelement.mapping.core.MappingEngine.engineVersion());}

    private ObjectNode dateFetchBundle() {
        return mapper.createObjectNode().put("group", "com.linewell.microservice").put("artifact", "datadevs-database-nar")
                .put("version", DATE_TABLE_FETCH_BUNDLE_VERSION);
    }

    public void requireLinewellDatabaseRecordExtension() {
        linewellDatabaseRecordExtension();
    }

    private static boolean isLinewellDatabaseRecord(String type) {
        return type != null && (LINEWELL_DATABASE_RECORD.equals(type) || type.endsWith("." + LINEWELL_DATABASE_RECORD));
    }

    private record DatabaseRecordExtension(String type, ObjectNode bundle) {}

    /** Select the newest installed version in the known NAR family, never a same-name third-party bundle. */
    private DatabaseRecordExtension linewellDatabaseRecordExtension() {
        java.util.SortedSet<String> available = new java.util.TreeSet<>();
        java.util.SortedMap<String, DatabaseRecordExtension> matchingTypes = new java.util.TreeMap<>();
        ComparableVersion newest = null;
        String selectedVersion = null;
        for (JsonNode processor : extensionTypes("/flow/processor-types", "processorTypes")) {
            String type = processor.path("type").asText();
            if (!isLinewellDatabaseRecord(type)) continue;
            JsonNode bundle = processor.path("bundle");
            available.add(type + " [" + bundleCoordinates(bundle) + "]");
            if (!LINEWELL_DATABASE_BUNDLE_GROUP.equals(bundle.path("group").asText())
                    || !LINEWELL_DATABASE_BUNDLE_ARTIFACT.equals(bundle.path("artifact").asText())) continue;
            String version = bundle.path("version").asText();
            // Bound external metadata before parsing; do not guess a version for an incomplete coordinate.
            if (!bundle.path("version").isTextual() || version.length() > 256
                    || !version.matches("[0-9][0-9A-Za-z._+\\-]*")) continue;
            ComparableVersion candidate = new ComparableVersion(version);
            int compared = newest == null ? 1 : candidate.compareTo(newest);
            // Maven-equivalent spellings (2.10 / 2.10.0) still need an exact, deterministic NiFi coordinate.
            if (compared > 0 || compared == 0 && version.compareTo(selectedVersion) > 0) {
                newest = candidate;
                selectedVersion = version;
                matchingTypes.clear();
            }
            if (version.equals(selectedVersion)) matchingTypes.put(type, new DatabaseRecordExtension(type,
                    mapper.createObjectNode().put("group", LINEWELL_DATABASE_BUNDLE_GROUP)
                            .put("artifact", LINEWELL_DATABASE_BUNDLE_ARTIFACT).put("version", version)));
        }
        if (matchingTypes.size() == 1) return matchingTypes.get(matchingTypes.firstKey());
        String reason = available.isEmpty() ? "当前 NiFi 未注册 LinewellPutDatabaseRecord 处理器"
                : matchingTypes.isEmpty() ? "当前 NiFi 未注册可用的 LinewellPutDatabaseRecord Bundle"
                : "当前 NiFi 的最新 Bundle 中存在多个 LinewellPutDatabaseRecord 处理器类型";
        throw new IllegalStateException(reason + "；自动选择范围：" + LINEWELL_DATABASE_BUNDLE_GROUP
                + ":" + LINEWELL_DATABASE_BUNDLE_ARTIFACT + " 的最高已注册版本"
                + "；当前 NiFi 已注册：" + (available.isEmpty() ? "无" : String.join("、", available))
                + "；请核对各 NiFi 节点安装的扩展；旧流程已保留");
    }

    public void requireDateFetchExtension() {
        String processorType = DATE_TABLE_FETCH_TYPE;
        ObjectNode required = dateFetchBundle();
        java.util.SortedSet<String> available = new java.util.TreeSet<>();
        JsonNode types = extensionTypes("/flow/processor-types", "processorTypes");
        for (JsonNode type : types) {
            if (!processorType.equals(type.path("type").asText())) continue;
            JsonNode bundle = type.path("bundle");
            available.add(bundleCoordinates(bundle));
            // Bundle identity has three fields. Additional response metadata must
            // not make an otherwise identical installed extension appear missing.
            if (matchesBundle(required, bundle)) return;
        }
        String reason = available.isEmpty()
                ? "当前 NiFi 未注册 GenerateDateTableFetch 处理器（" + processorType + "）"
                : "当前 NiFi 已注册 GenerateDateTableFetch，但扩展版本或坐标不匹配";
        throw new IllegalStateException(reason + "；平台要求：" + bundleCoordinates(required)
                + "；当前 NiFi 已注册：" + (available.isEmpty() ? "无" : String.join("、", available))
                + "；请在平台连接的 NiFi 安装 datadevs-database-nar-" + required.path("version").asText()
                + ".nar，并确认扩展列表显示该版本；旧流程已保留");
    }

    private static String bundleCoordinates(JsonNode bundle) {
        return bundle.path("group").asText("未知") + ":" + bundle.path("artifact").asText("未知")
                + ":" + bundle.path("version").asText("未知");
    }

    private static boolean matchesBundle(JsonNode required, JsonNode actual) {
        return required.path("group").equals(actual.path("group"))
                && required.path("artifact").equals(actual.path("artifact"))
                && required.path("version").equals(actual.path("version"));
    }

    public void requireMappingExtension(){
        JsonNode processors=extensionTypes("/flow/processor-types","processorTypes");
        JsonNode services=extensionTypes("/flow/controller-service-types","controllerServiceTypes");
        ObjectNode required=mappingBundle();
        java.util.List<String> mismatches=new java.util.ArrayList<>();
        for(var entry:java.util.List.of(java.util.Map.entry(processors,"com.linewell.dataelement.nifi.HaitongTransformRecord"),java.util.Map.entry(processors,"com.linewell.dataelement.nifi.HaitongNormalizeJsonRecords"),java.util.Map.entry(services,"com.linewell.dataelement.nifi.JdbcHaitongDictionaryService"))){
            int count=0;
            java.util.SortedSet<String> available=new java.util.TreeSet<>();
            for(JsonNode type:entry.getKey())if(type.path("type").asText().equals(entry.getValue())){
                available.add(bundleCoordinates(type.path("bundle")));
                if(matchesBundle(required,type.path("bundle")))count++;
            }
            if(count!=1)mismatches.add(entry.getValue().substring(entry.getValue().lastIndexOf('.')+1)
                    +" 当前已注册："+(available.isEmpty()?"无":String.join("、",available))+"，要求版本匹配数："+count);
        }
        if(!mismatches.isEmpty())throw new IllegalStateException("字段治理扩展与后端版本不一致；后端字段治理内核版本："
                +com.linewell.dataelement.mapping.core.MappingEngine.engineVersion()+"；要求扩展："+bundleCoordinates(required)
                +"；"+String.join("；",mismatches)+"；请安装匹配目标 NiFi SDK 的 haitong-mapping-nar-"
                +required.path("version").asText()+".nar，并确认处理器与字典服务均已注册同版扩展；旧流程已保留");
        // These native type endpoints replicate through the NiFi coordinator.
        // NiFi validates bundle availability during replicated component creation;
        // a connected cluster is not itself a reason to reject publication.
    }

    public NifiEntity createRetentionFunnel(String pgId,double x,double y){
        ObjectNode component=mapper.createObjectNode();component.set("position",mapper.createObjectNode().put("x",x).put("y",y));
        ObjectNode envelope=mapper.createObjectNode();envelope.set("revision",mapper.valueToTree(RevisionDto.initial(clientId)));envelope.set("component",component);
        return post("/process-groups/"+pgId+"/funnels",envelope,NifiEntity.class);
    }

    /** Versioned component patch using an already-read snapshot; transport and revision failures stay in put. */
    public JsonNode putLayoutSnapshot(String path,JsonNode snapshot,ObjectNode component) {
        ObjectNode body=mapper.createObjectNode();body.set("component",component);
        body.set("revision",mapper.createObjectNode().put("version",snapshot.path("revision").path("version").asLong()).put("clientId",clientId));
        return put(path,body,JsonNode.class);
    }

    // ---------------------------------------------------------------------
    // Auth
    // ---------------------------------------------------------------------

    private String authHeader() {
        return authHeader(selectedRuntimeNode());
    }

    private String authHeader(RuntimeNode node) {
        if (node.isAnonymousHttp()) return null;
        TokenHolder cached = tokens.get(node.tokenCacheKey());
        if (cached != null && cached.expiresAt.isAfter(Instant.now())) {
            return "Bearer " + cached.token;
        }
        return "Bearer " + acquireToken(node);
    }

    private synchronized String acquireToken(RuntimeNode node) {
        TokenHolder cached = tokens.get(node.tokenCacheKey());
        if (cached != null && cached.expiresAt.isAfter(Instant.now())) {
            return cached.token;
        }
        var form = new LinkedMultiValueMap<String, String>();
        form.add("username", node.username());
        form.add("password", node.password());
        try {
            String t = http(node).post()
                    .uri(API_PREFIX + "/access/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .body(String.class);
            if (t == null || t.isBlank()) {
                throw new NifiException("Empty token from NiFi", 500, null);
            }
            tokens.put(node.tokenCacheKey(), new TokenHolder(t.trim(), Instant.now().plus(TOKEN_TTL)));
            log.info("Acquired NiFi access token for node {} (cached for {}m)", node.code(), TOKEN_TTL.toMinutes());
            return t.trim();
        } catch (HttpStatusCodeException e) {
            throw wrap("Acquire NiFi token", e);
        } catch (ResourceAccessException e) {
            throw connect("Acquire NiFi token", e);
        }
    }

    private RestClient http() {
        return http(selectedRuntimeNode());
    }

    /** Per-node HTTP transport factory; session binding and scoped caching are handled below. */
    protected RestClient restClient(RuntimeNode node) {
        return RestClient.builder().baseUrl(node.baseUrl())
                .requestFactory(com.linewell.dataelement.integration.nifi.canvas.config.NifiClientConfig.createRequestFactory(node.skipTlsVerification())).build();
    }

    private RestClient http(RuntimeNode node) {
        RuntimeBinding binding = runtimeBinding.get();
        if (binding != null) {
            selectedRuntimeNode();
            if (!binding.node().equals(node)) throw new IllegalStateException("NiFi 请求节点与当前发布范围不一致");
            return binding.clients().computeIfAbsent(node, this::restClient);
        }
        return restClient(node);
    }

    /** One visible-service snapshot per poll; enable dependency layers only within this publication. */
    public void enableControllerServices(String groupId, java.util.Set<String> requested,
                                         java.util.Set<String> observeOnly, long timeoutMs) {
        var pending = new java.util.LinkedHashSet<>(requested);
        pending.addAll(observeOnly);
        if (pending.isEmpty()) return;
        if (pending.size() > 256) throw new IllegalArgumentException("一次发布最多核验256个控制器服务");
        var sent = new java.util.HashSet<String>();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            JsonNode response = get("/flow/process-groups/" + groupId
                    + "/controller-services?includeAncestorGroups=true&includeDescendantGroups=false&includeReferencingComponents=false", JsonNode.class);
            JsonNode services = response.path("controllerServices");
            if (!services.isArray()) throw new NifiException("NiFi 未返回控制器服务清单", 502, null);
            var visible = new java.util.LinkedHashMap<String, JsonNode>();
            for (JsonNode service : services) {
                String id = service.path("component").path("id").asText(service.path("id").asText());
                if (!id.isBlank()) visible.put(id, service.path("component"));
            }
            var found = new java.util.HashSet<String>();
            var activate = new java.util.LinkedHashMap<String, ObjectNode>();
            var ready = new java.util.HashSet<String>();
            var waiting = new java.util.ArrayList<String>();
            for (JsonNode service : services) {
                JsonNode component = service.path("component");
                String id = component.path("id").asText(service.path("id").asText());
                if (!pending.contains(id)) continue;
                found.add(id);
                String state = component.path("state").asText();
                if ("ENABLED".equals(state)) { ready.add(id); continue; }
                String name = component.path("name").asText(id);
                if (name.isBlank()) name = id;
                JsonNode validationErrors = component.path("validationErrors");
                String errors = validationErrors.isArray() && !validationErrors.isEmpty() ? validationErrors.toString() : null;
                if (observeOnly.contains(id) && ("DISABLED".equals(state) || "DISABLING".equals(state))) {
                    throw new NifiException("公共控制器服务未启用：" + name + "（" + state + "）。请在 NiFi 启用该服务后重试",
                            422, errors);
                }
                if (waiting.size() < 8) waiting.add(name + "（" + (state.isBlank() ? "未知状态" : state) + "）");
                var dependencies = referencedControllerServiceIds(component);
                boolean dependenciesReady = true;
                for (String dependencyId : dependencies) {
                    JsonNode dependency = visible.get(dependencyId);
                    if (dependency == null) throw new NifiException("控制器服务依赖已移除或不在当前流程可见范围：" + name,
                            409, dependencyId);
                    String dependencyState = dependency.path("state").asText();
                    if ("ENABLED".equals(dependencyState)) continue;
                    if ((!requested.contains(dependencyId) || observeOnly.contains(dependencyId))
                            && ("DISABLED".equals(dependencyState) || "DISABLING".equals(dependencyState))) {
                        throw new NifiException("依赖控制器服务未启用：" + dependency.path("name").asText(dependencyId)
                                + "（" + dependencyState + "）。该服务不属于本次可启用范围，请在 NiFi 启用后重试", 422, null);
                    }
                    dependenciesReady = false;
                }
                // NiFi enables services and refreshes dependent validation asynchronously.
                // A disabled pool is not a permanent dictionary configuration error.
                if (!dependenciesReady || controllerServiceValidationPending(component, dependencies)) continue;
                if (sent.contains(id) && "DISABLED".equals(state) && errors != null) {
                    throw new NifiException("控制器服务配置无效：" + name, 400, errors);
                }
                if (requested.contains(id) && !observeOnly.contains(id) && !sent.contains(id) && "DISABLED".equals(state)) {
                    if (!service.path("revision").path("version").canConvertToLong())
                        throw new NifiException("NiFi 未返回控制器服务版本", 502, null);
                    String owner = component.path("parentGroupId").asText();
                    if (owner.isBlank()) throw new NifiException("NiFi 未返回控制器服务所属流程组", 502, null);
                    activate.computeIfAbsent(owner, ignored -> mapper.createObjectNode()).set(id, service.path("revision"));
                }
            }
            if (!found.containsAll(pending)) throw new NifiException("部分控制器服务已移除或不在当前流程可见范围", 409, null);
            pending.removeAll(ready);
            if (pending.isEmpty()) return;
            for (var entry : activate.entrySet()) {
                ObjectNode body = mapper.createObjectNode().put("id", entry.getKey()).put("state", "ENABLED")
                        .put("disconnectedNodeAcknowledged", false);
                body.set("components", entry.getValue());
                put("/flow/process-groups/" + entry.getKey() + "/controller-services", body, JsonNode.class);
                entry.getValue().fieldNames().forEachRemaining(sent::add);
            }
            // The activation request may itself exceed the waiting budget. Confirm its
            // accepted result once; pending still describes the snapshot before this write.
            if (!activate.isEmpty()) continue;
            if (System.nanoTime() >= deadline)
                throw new NifiException("控制器服务未在" + timeoutMs / 1000 + "秒内全部就绪，仍有" + pending.size()
                        + "项：" + String.join("、", waiting) + (pending.size() > waiting.size() ? "等" : ""), 504, null);
            try { Thread.sleep(250L); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new NifiException("等待控制器服务就绪被中断", 503, null);
            }
        }
    }

    /** Read only descriptor-declared references; UUID-shaped ordinary properties are not dependencies. */
    private static Set<String> referencedControllerServiceIds(JsonNode component) {
        var result = new LinkedHashSet<String>();
        component.path("descriptors").fields().forEachRemaining(entry -> {
            if (entry.getValue().path("identifiesControllerService").asText("").isBlank()) return;
            String id = component.path("properties").path(entry.getKey()).asText("");
            if (!id.isBlank()) result.add(id);
        });
        return result;
    }

    private static boolean controllerServiceValidationPending(JsonNode component, Set<String> dependencies) {
        if ("VALIDATING".equals(component.path("validationStatus").asText())) return true;
        JsonNode errors = component.path("validationErrors");
        if (dependencies.isEmpty() || !errors.isArray() || errors.isEmpty()) return false;
        // NiFi 2.x may retain only the previous disabled-reference results for one validation cycle.
        // References have already been confirmed ENABLED above; all other errors remain fatal.
        for (JsonNode error : errors) {
            String text = error.asText();
            if (dependencies.stream().noneMatch(id -> text.contains("Controller Service with ID " + id + " is disabled")
                    || text.contains("Controller Service with ID " + id + " is not enabled"))) return false;
        }
        return true;
    }

    /**
     * Verifies a saved NiFi node through NiFi's root-flow API using the node's authentication settings.
     * Credentials stay in the configured node record and never pass through the browser.
     */
    public void testConnection(RuntimeNode node) {
        get(node.requireValidConnection(), "/flow/process-groups/root", JsonNode.class);
    }

    /** Reads NiFi system diagnostics for the node selected by the caller. */
    public JsonNode systemDiagnostics(RuntimeNode node) {
        return get(node.requireValidConnection(), "/system-diagnostics", JsonNode.class);
    }

    // ---------------------------------------------------------------------
    // Low-level HTTP
    // ---------------------------------------------------------------------

    /**
     * Relays a native NiFi UI/API request while keeping NiFi credentials on the server.
     */
    public ResponseEntity<byte[]> proxy(HttpMethod method, String path, HttpHeaders requestHeaders, byte[] body) {
        try {
            RestClient.RequestBodySpec spec = http().method(method).uri(path);
            requestHeaders.forEach((name, values) -> {
                if (isForwardableRequestHeader(name)) {
                    values.forEach(value -> spec.header(name, value));
                }
            });
            String auth = authHeader();
            if (auth != null) spec.header(HttpHeaders.AUTHORIZATION, auth);

            RestClient.RequestHeadersSpec<?> request = body == null || body.length == 0
                    ? spec
                    : spec.body(body);
            return request.exchange((outgoing, incoming) -> {
                HttpHeaders headers = new HttpHeaders();
                incoming.getHeaders().forEach((name, values) -> {
                    if (isForwardableResponseHeader(name)) {
                        headers.put(name, values);
                    }
                });
                return new ResponseEntity<>(incoming.getBody().readAllBytes(), headers, incoming.getStatusCode());
            }, false);
        } catch (ResourceAccessException e) {
            throw connect(method + " " + path, e);
        }
    }

    private static boolean isForwardableRequestHeader(String name) {
        return !name.equalsIgnoreCase(HttpHeaders.AUTHORIZATION)
                && !name.equalsIgnoreCase(HttpHeaders.HOST)
                && !name.equalsIgnoreCase(HttpHeaders.CONNECTION)
                && !name.equalsIgnoreCase(HttpHeaders.CONTENT_LENGTH)
                && !name.equalsIgnoreCase(HttpHeaders.ACCEPT_ENCODING)
                && !name.equalsIgnoreCase(HttpHeaders.ORIGIN)
                && !name.equalsIgnoreCase(HttpHeaders.REFERER);
    }

    private static boolean isForwardableResponseHeader(String name) {
        return !name.equalsIgnoreCase(HttpHeaders.CONNECTION)
                && !name.equalsIgnoreCase(HttpHeaders.CONTENT_LENGTH)
                && !name.equalsIgnoreCase(HttpHeaders.TRANSFER_ENCODING);
    }

    public <T> T get(String path, Class<T> type) {
        return get(selectedRuntimeNode(), path, type);
    }

    private <T> T get(RuntimeNode node, String path, Class<T> type) {
        try {
            var spec = http(node).get().uri(API_PREFIX + path).accept(MediaType.APPLICATION_JSON);
            String auth = authHeader(node);
            if (auth != null) spec.header(HttpHeaders.AUTHORIZATION, auth);
            return spec.retrieve().body(type);
        } catch (HttpStatusCodeException e) {
            throw wrap("GET " + path, e);
        } catch (ResourceAccessException e) {
            throw connect("GET " + path, e);
        }
    }

    public <T> T post(String path, Object body, Class<T> type) {
        try {
            var spec = http().post().uri(API_PREFIX + path)
                    .contentType(APPLICATION_JSON_UTF8)
                    .accept(MediaType.APPLICATION_JSON);
            String auth = authHeader();
            if (auth != null) spec.header(HttpHeaders.AUTHORIZATION, auth);
            return spec.body(jsonBody(body)).retrieve().body(type);
        } catch (HttpStatusCodeException e) {
            throw wrap("POST " + path, e);
        } catch (ResourceAccessException e) {
            throw connect("POST " + path, e);
        }
    }

    public <T> T put(String path, Object body, Class<T> type) {
        return put(selectedRuntimeNode(), path, body, type);
    }

    <T> T put(RuntimeNode node, String path, Object body, Class<T> type) {
        try {
            var spec = http(node).put().uri(API_PREFIX + path)
                    .contentType(APPLICATION_JSON_UTF8)
                    .accept(MediaType.APPLICATION_JSON);
            String auth = authHeader(node);
            if (auth != null) spec.header(HttpHeaders.AUTHORIZATION, auth);
            return spec.body(jsonBody(body)).retrieve().body(type);
        } catch (HttpStatusCodeException e) {
            throw wrap("PUT " + path, e);
        } catch (ResourceAccessException e) {
            throw connect("PUT " + path, e);
        }
    }

    public void delete(String path) {
        try {
            var spec = http().delete().uri(API_PREFIX + path);
            String auth = authHeader();
            if (auth != null) spec.header(HttpHeaders.AUTHORIZATION, auth);
            spec.retrieve().toBodilessEntity();
        } catch (HttpStatusCodeException e) {
            throw wrap("DELETE " + path, e);
        } catch (ResourceAccessException e) {
            throw connect("DELETE " + path, e);
        }
    }

    // ---------------------------------------------------------------------
    // Revision-aware PUT (auto-retry on 409)
    // ---------------------------------------------------------------------

    /**
     * Fetch the entity at {@code entityPath}, merge its current revision into {@code body},
     * then PUT to {@code putPath}. On 409, refetch revision and retry once.
     */
    public NifiEntity putWithRevision(String entityPath, String putPath, ObjectNode componentBody) {
        for (int attempt = 0; attempt < 2; attempt++) {
            NifiEntity current = get(entityPath, NifiEntity.class);
            RevisionDto rev = current.revision() == null
                    ? RevisionDto.initial(clientId)
                    : new RevisionDto(current.revision().version(), clientId, null);
            ObjectNode envelope = mapper.createObjectNode();
            envelope.set("revision", mapper.valueToTree(rev));
            envelope.set("component", componentBody);
            envelope.put("disconnectedNodeAcknowledged", false);
            try {
                return put(putPath, envelope, NifiEntity.class);
            } catch (NifiException e) {
                if (e.status() == 409 && attempt == 0) {
                    log.warn("PUT {} got 409, refetching revision and retrying once", putPath);
                    continue;
                }
                throw e;
            }
        }
        throw new NifiException("PUT " + putPath + " failed after revision retry", 409, null);
    }

    // ---------------------------------------------------------------------
    // Convenience operations
    // ---------------------------------------------------------------------

    public String getRootProcessGroupId() {
        String configured = selectedRuntimeNode().rootProcessGroupId();
        if (configured != null && !configured.isBlank() && !"root".equalsIgnoreCase(configured.trim())) {
            return configured.trim();
        }
        JsonNode node = get("/flow/process-groups/root", JsonNode.class);
        // structure: { processGroupFlow: { id: "..." } }
        JsonNode id = node.path("processGroupFlow").path("id");
        if (id.isMissingNode()) {
            throw new NifiException("Cannot find root process group id in response", 500, node.toString());
        }
        return id.asText();
    }

    public NifiEntity createProcessGroup(String parentId, String name, double x, double y) {
        return createProcessGroup(parentId, name, x, y, null);
    }

    public NifiEntity createProcessGroup(String parentId, String name, double x, double y, String comments) {
        ObjectNode component = mapper.createObjectNode();
        component.put("name", name);
        if (comments != null) component.put("comments", comments);
        ObjectNode pos = mapper.createObjectNode().put("x", x).put("y", y);
        component.set("position", pos);
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        return post("/process-groups/" + parentId + "/process-groups", envelope, NifiEntity.class);
    }

    public JsonNode getProcessGroup(String id) {
        return get("/process-groups/" + id, JsonNode.class);
    }

    public java.util.List<JsonNode> listProcessGroups(String parentId) {
        JsonNode root = get("/process-groups/" + parentId + "/process-groups", JsonNode.class);
        java.util.List<JsonNode> groups = new java.util.ArrayList<>();
        root.path("processGroups").forEach(groups::add);
        return groups;
    }

    /** Use NiFi's native search as a fast check for a generated ownership marker. */
    public Optional<Set<String>> findProcessGroupsByExactComment(String marker) {
        if (!marker.matches("data-elements:v1:[A-Za-z0-9_-]+:pipeline:[A-Za-z0-9_-]+")) return Optional.empty();
        JsonNode matches;
        try {
            matches = get("/flow/search-results?q=" + marker, JsonNode.class)
                    .path("searchResultsDTO").path("processGroupResults");
        } catch (NifiException error) {
            if (Set.of(400, 403, 404, 405, 501).contains(error.status())) return Optional.empty();
            throw error;
        }
        if (!matches.isArray()) return Optional.empty();
        String exactComment = "Comments: " + marker;
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode group : matches) {
            JsonNode fields = group.path("matches");
            String id = group.path("id").asText();
            if (!fields.isArray() || id.isBlank()) return Optional.empty();
            for (JsonNode field : fields) {
                if (exactComment.equals(field.asText())) ids.add(id);
            }
        }
        return Optional.of(ids);
    }

    /** Change display metadata without moving a manually arranged group. */
    public void updateProcessGroupMetadata(String id, String name, String comments) {
        JsonNode current = getProcessGroup(id);
        ObjectNode body = mapper.createObjectNode();
        body.set("revision", current.path("revision"));
        body.set("component", mapper.createObjectNode().put("id", id)
                .put("name", name).put("comments", comments));
        put("/process-groups/" + id, body, JsonNode.class);
    }

    public NifiEntity createProcessor(String pgId, String type, String name, double x, double y, Map<String, String> properties, String schedulingPeriod, String schedulingStrategy) {
        return createProcessor(pgId,type,name,x,y,properties,schedulingPeriod,schedulingStrategy,null);
    }

    /** Internal marker: remove from the wire name and declare a sensitive dynamic property. */
    public static final String SENSITIVE_DYNAMIC_PREFIX = "__sensitive__.";
    public NifiEntity createProcessor(String pgId, String type, String name, double x, double y, Map<String, String> properties, String schedulingPeriod, String schedulingStrategy,String comments) {
        ObjectNode component = mapper.createObjectNode();
        component.put("type", type);
        if (isLinewellDatabaseRecord(type)) {
            DatabaseRecordExtension selected = linewellDatabaseRecordExtension();
            if (!selected.type().equals(type)) throw new IllegalStateException("LinewellPutDatabaseRecord 类型与最新 Bundle 不一致：" + type);
            component.set("bundle", selected.bundle());
        }
        if(type.equals("com.linewell.dataelement.nifi.HaitongTransformRecord")||type.equals("com.linewell.dataelement.nifi.HaitongNormalizeJsonRecords"))component.set("bundle",mappingBundle());
        if(type.equals(DATE_TABLE_FETCH_TYPE))component.set("bundle",dateFetchBundle());
        component.put("name", name);
        ObjectNode pos = mapper.createObjectNode().put("x", x).put("y", y);
        component.set("position", pos);
        ObjectNode config = mapper.createObjectNode();
        if(comments!=null&&!comments.isBlank())config.put("comments",comments);
        if (schedulingPeriod != null) config.put("schedulingPeriod", schedulingPeriod);
        if (schedulingStrategy != null) config.put("schedulingStrategy", schedulingStrategy);
        if ("org.apache.nifi.processors.standard.MergeRecord".equals(type)) {
            config.put("concurrentlySchedulableTaskCount", 1).put("executionNode", "ALL");
        }
        ObjectNode props = mapper.createObjectNode();
        java.util.Set<String> sensitiveDynamic = new java.util.LinkedHashSet<>();
        Map<String,String> auditIntents=new java.util.LinkedHashMap<>();
        if (properties != null) {
            properties.forEach((key,value)->{
                if(key.startsWith(LINEWELL_AUDIT_INTENT_PREFIX))auditIntents.put(key,value);
                else if(key.startsWith(SENSITIVE_DYNAMIC_PREFIX)) {
                    String property=key.substring(SENSITIVE_DYNAMIC_PREFIX.length());
                    sensitiveDynamic.add(property);props.put(property,value);
                } else props.put(key,value);
            });
        }
        // Every generated ExecuteSQLRecord must preserve JDBC date/time and decimal
        // types as logical record types instead of relying on NiFi's false default.
        if (EXECUTE_SQL_RECORD_TYPE.equals(type)) {
            props.put(USE_AVRO_LOGICAL_TYPES, "true");
        }
        if (!props.isEmpty()) {
            config.set("properties", props);
        }
        if ("org.apache.nifi.processors.groovyx.ExecuteGroovyScript".equals(type) && props.has("ftps.password")) {
            sensitiveDynamic.add("ftps.password");sensitiveDynamic.add("ftps.trustStorePassword");
        }
        if(!sensitiveDynamic.isEmpty()) config.set("sensitiveDynamicPropertyNames",mapper.valueToTree(sensitiveDynamic));
        component.set("config", config);
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        if(auditIntents.isEmpty())return post("/process-groups/" + pgId + "/processors", envelope, NifiEntity.class);
        if(!type.endsWith(".LinewellPutDatabaseRecord"))throw new IllegalArgumentException("ODS数据库时间属性仅支持Linewell写入组件");
        JsonNode created=post("/process-groups/"+pgId+"/processors",envelope,JsonNode.class);
        String createdId=created.path("component").path("id").asText(created.path("id").asText());
        if(createdId.isBlank())throw new IllegalStateException("NiFi未返回新建Linewell处理器ID");
        Map<String,String> resolvedAudit=resolveAuditPropertyDescriptors(auditIntents,created.path("component").path("config").path("descriptors"));
        ObjectNode update=mapper.createObjectNode();update.set("revision",created.path("revision"));
        ObjectNode updatedComponent=update.putObject("component").put("id",createdId);
        ObjectNode updatedProperties=updatedComponent.putObject("config").putObject("properties");resolvedAudit.forEach(updatedProperties::put);
        return put("/processors/"+createdId,update,NifiEntity.class);
    }

    /** A single trigger may expand to many records, but the next trigger must wait for all of them. */
    public NifiEntity createSerialBatchGroup(String parentId, String name, double x, double y) {
        NifiEntity group = createProcessGroup(parentId, name, x, y);
        ObjectNode update = mapper.createObjectNode().put("id", group.id())
                .put("flowfileConcurrency", "SINGLE_FLOWFILE_PER_NODE");
        putWithRevision("/process-groups/" + group.id(), "/process-groups/" + group.id(), update);
        return group;
    }

    public NifiEntity createInputPort(String groupId, String name) {
        ObjectNode component = mapper.createObjectNode().put("name", name).put("type", "INPUT_PORT");
        component.set("position", mapper.createObjectNode().put("x", 160).put("y", 30));
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        return post("/process-groups/" + groupId + "/input-ports", envelope, NifiEntity.class);
    }

    public NifiEntity connectBatchTrigger(String parentId, String processorId, String childId, String portId) {
        ObjectNode component = mapper.createObjectNode();
        component.set("source", mapper.createObjectNode().put("id", processorId).put("type", "PROCESSOR").put("groupId", parentId));
        component.set("destination", mapper.createObjectNode().put("id", portId).put("type", "INPUT_PORT").put("groupId", childId));
        component.set("selectedRelationships", mapper.createArrayNode().add("success"));
        component.put("backPressureObjectThreshold", 1).put("backPressureDataSizeThreshold", "1 MB").put("loadBalanceStrategy", "DO_NOT_LOAD_BALANCE");
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        return post("/process-groups/" + parentId + "/connections", envelope, NifiEntity.class);
    }

    public void executeOnPrimaryNode(String processorId) {
        ObjectNode config = mapper.createObjectNode().put("executionNode", "PRIMARY").put("concurrentlySchedulableTaskCount", 1);
        ObjectNode update = mapper.createObjectNode().put("id", processorId);
        update.set("config", config);
        putWithRevision("/processors/" + processorId, "/processors/" + processorId, update);
    }

    public NifiEntity createControllerService(String pgId, String type, String name, Map<String, String> properties) {
        ObjectNode component = mapper.createObjectNode();
        component.put("type", type);
        if(type.equals("com.linewell.dataelement.nifi.JdbcHaitongDictionaryService")
                ||type.equals("com.linewell.dataelement.nifi.HaitongBinaryRecordReader")
                ||type.equals("com.linewell.dataelement.nifi.HaitongJdbcRecordReader")
                ||type.equals("com.linewell.dataelement.nifi.HaitongMongoRecordReader")
                ||type.equals("com.linewell.dataelement.nifi.HaitongWorkbookRecordReader"))component.set("bundle",mappingBundle());
        component.put("name", name);
        if (properties != null && !properties.isEmpty()) {
            ObjectNode props = mapper.createObjectNode();
            properties.forEach(props::put);
            component.set("properties", props);
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        return post("/process-groups/" + pgId + "/controller-services", envelope, NifiEntity.class);
    }

    public NifiEntity setProcessorRunStatus(String processorId, String state) {
        // state in {RUNNING, STOPPED, DISABLED}
        NifiEntity current = get("/processors/" + processorId, NifiEntity.class);
        // A process-group state change is asynchronous in NiFi.  The group can
        // already have started this processor between listing the flow and this
        // individual update; starting it a second time returns 409 although the
        // requested end state has been reached.
        if (hasComponentState(current, state)) return current;
        try {
            return putProcessorRunStatus(processorId, state, current);
        } catch (NifiException error) {
            if (error.status() != 409) throw error;
            // 409 can be either a revision race or a simultaneous group start.
            // Refresh once: success is idempotent when the requested state is
            // already present; otherwise retry with NiFi's latest revision.
            NifiEntity refreshed = get("/processors/" + processorId, NifiEntity.class);
            if (hasComponentState(refreshed, state)) return refreshed;
            log.info("Processor {} state update conflicted; retrying with the latest NiFi revision", processorId);
            return putProcessorRunStatus(processorId, state, refreshed);
        }
    }

    private NifiEntity putProcessorRunStatus(String processorId, String state, NifiEntity current) {
        ObjectNode envelope = mapper.createObjectNode();
        Long version = current.revision() == null ? 0L : current.revision().version();
        ObjectNode rev = mapper.createObjectNode();
        rev.put("version", version);
        rev.put("clientId", clientId);
        envelope.set("revision", rev);
        envelope.put("state", state);
        envelope.put("disconnectedNodeAcknowledged", false);
        return put("/processors/" + processorId + "/run-status", envelope, NifiEntity.class);
    }

    private static boolean hasComponentState(NifiEntity entity, String expectedState) {
        if (entity == null || entity.component() == null || expectedState == null) return false;
        Object state = entity.component().get("state");
        return state != null && expectedState.equalsIgnoreCase(String.valueOf(state));
    }

    public NifiEntity setControllerServiceRunStatus(String csId, String state) {
        // state in {ENABLED, DISABLED}
        ObjectNode envelope = mapper.createObjectNode();
        NifiEntity current = get("/controller-services/" + csId, NifiEntity.class);
        Long version = current.revision() == null ? 0L : current.revision().version();
        ObjectNode rev = mapper.createObjectNode();
        rev.put("version", version);
        rev.put("clientId", clientId);
        envelope.set("revision", rev);
        envelope.put("state", state);
        envelope.put("disconnectedNodeAcknowledged", false);
        return put("/controller-services/" + csId + "/run-status", envelope, NifiEntity.class);
    }

    /**
     * Block until the controller service reaches the given target state
     * (typically {@code ENABLED}). Returns true if the state was reached within
     * {@code timeoutMs}; false otherwise. Polls every 250 ms.
     */
    public boolean waitForControllerServiceState(String csId, String targetState, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                JsonNode entity = get("/controller-services/" + csId, JsonNode.class);
                String state = entity.path("component").path("state").asText("");
                if (targetState.equalsIgnoreCase(state)) return true;
            } catch (Exception ignored) { /* keep polling */ }
            try { Thread.sleep(250L); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    /**
     * Block until the controller service reaches {@code ENABLED}. Throws if it
     * falls back to {@code DISABLED} (configuration invalid) or times out. The
     * thrown exception carries NiFi's reported {@code validationErrors} so the
     * caller can surface them to the UI.
     */
    public void waitForControllerServiceEnabled(String csId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String lastState = "";
        java.util.List<String> validationErrors = java.util.List.of();
        while (System.currentTimeMillis() < deadline) {
            JsonNode entity;
            try {
                entity = get("/controller-services/" + csId, JsonNode.class);
            } catch (Exception e) {
                try { Thread.sleep(250L); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt();
                    throw new NifiException("Interrupted while waiting for CS " + csId, 500, null); }
                continue;
            }
            JsonNode comp = entity.path("component");
            lastState = comp.path("state").asText("");
            JsonNode ve = comp.path("validationErrors");
            if (ve.isArray() && !ve.isEmpty()) {
                java.util.List<String> errs = new java.util.ArrayList<>();
                ve.forEach(n -> errs.add(n.asText()));
                validationErrors = errs;
            }
            if ("ENABLED".equalsIgnoreCase(lastState)) return;
            if ("DISABLED".equalsIgnoreCase(lastState) && !validationErrors.isEmpty()) {
                throw new NifiException("Controller service " + csId
                        + " is DISABLED (invalid config): " + String.join("; ", validationErrors),
                        400, null);
            }
            try { Thread.sleep(250L); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt();
                throw new NifiException("Interrupted while waiting for CS " + csId, 500, null); }
        }
        String msg = "Controller service " + csId + " did not reach ENABLED within "
                + (timeoutMs / 1000) + "s (last state=" + lastState + ")";
        if (!validationErrors.isEmpty()) msg += "; validationErrors=" + String.join("; ", validationErrors);
        throw new NifiException(msg, 504, null);
    }

    /**
     * Mark the given relationships as auto-terminated on the processor (anything
     * not in {@code keepConnectedRelationships} that the processor supports).
     * Required because NiFi refuses to start a processor with an unconnected
     * non-terminated relationship.
     */
    public void autoTerminateUnusedRelationships(String processorId, java.util.Set<String> keepConnected) {
        JsonNode entity = get("/processors/" + processorId, JsonNode.class);
        JsonNode rels = entity.path("component").path("relationships");
        if (!rels.isArray() || rels.isEmpty()) return;
        java.util.List<String> autoTerm = new java.util.ArrayList<>();
        for (JsonNode r : rels) {
            String name = r.path("name").asText(null);
            if (name == null) continue;
            if (keepConnected != null && keepConnected.stream().anyMatch(name::equalsIgnoreCase)) continue;
            autoTerm.add(name);
        }
        if (autoTerm.isEmpty()) return;

        Long version = entity.path("revision").path("version").asLong(0L);
        ObjectNode envelope = mapper.createObjectNode();
        ObjectNode rev = mapper.createObjectNode();
        rev.put("version", version);
        rev.put("clientId", clientId);
        envelope.set("revision", rev);
        ObjectNode component = mapper.createObjectNode();
        component.put("id", processorId);
        ObjectNode config = mapper.createObjectNode();
        var arr = mapper.createArrayNode();
        autoTerm.forEach(arr::add);
        config.set("autoTerminatedRelationships", arr);
        component.set("config", config);
        envelope.set("component", component);
        envelope.put("disconnectedNodeAcknowledged", false);
        try {
            put("/processors/" + processorId, envelope, JsonNode.class);
        } catch (NifiException e) {
            log.warn("Auto-terminate relationships on {} failed: {}", processorId, e.getMessage());
        }
    }

    /**
     * Set entire process group state: state in {RUNNING, STOPPED}.
     */
    public JsonNode setProcessGroupState(String pgId, String state) {
        ObjectNode body = mapper.createObjectNode();
        body.put("id", pgId);
        body.put("state", state);
        body.put("disconnectedNodeAcknowledged", false);
        if("RUNNING".equals(state)){
            JsonNode flow=get("/process-groups/"+pgId+"/processors?includeDescendantGroups=true",JsonNode.class);
            JsonNode processors=flow.path("processors");
            boolean manual=false;ObjectNode selected=mapper.createObjectNode();
            for(JsonNode processor:processors){
                if(isManualBackfill(processor)){manual=true;continue;}
                if(!"DISABLED".equals(processor.path("component").path("state").asText()))selected.set(processor.path("id").asText(),processor.path("revision"));
            }
            if(manual)body.set("components",selected);
        }
        try {
            return put("/flow/process-groups/" + pgId, body, JsonNode.class);
        } catch (NifiException failure) {
            if (failure.status() < 500) throw failure;
            // A cluster response may fail after scheduling succeeded. Never repeat the write.
            try {
                JsonNode observed = observeProcessGroupState(pgId);
                if (state.equals(observed.path("state").asText())) {
                    log.info("NiFi group {} {} confirmed by readback after HTTP {}", pgId, state, failure.status());
                    return observed;
                }
            } catch (RuntimeException unavailable) { /* Preserve the scheduling failure when readback is unavailable. */ }
            throw failure;
        }
    }

    /** Read every descendant processor once; running threads alone do not prove the whole graph started. */
    public JsonNode observeProcessGroupState(String groupId) {
        JsonNode graph = get("/process-groups/" + groupId + "/processors?includeDescendantGroups=true", JsonNode.class);
        JsonNode processors = graph.path("processors");
        if (!processors.isArray() || processors.isEmpty()) throw new NifiException("NiFi 未返回可核验的处理器清单", 502, null);
        int running = 0, stopped = 0, invalid = 0, active = 0;
        for (JsonNode processor : processors) {
            JsonNode component = processor.path("component");
            String state = component.path("state").asText();
            active += processor.path("status").path("aggregateSnapshot").path("activeThreadCount").asInt();
            if ("DISABLED".equals(state)||isManualBackfill(processor)) continue;
            if ("RUNNING".equals(state)) running++;
            else if ("STOPPED".equals(state)) stopped++;
            else invalid++;
        }
        String state = running > 0 && stopped == 0 && invalid == 0 ? "RUNNING"
                : running == 0 && active == 0 ? "STOPPED" : "PARTIAL";
        return mapper.createObjectNode().put("state", state).put("running", running).put("stopped", stopped)
                .put("invalid", invalid).put("activeThreads", active).put("confirmedByReadback", true);
    }

    /** Start downstream in bulk and run full-table sources once, independently of the browser lifetime. */
    public void startWithOneShotSources(String pgId, java.util.Set<String> sourceIds) {
        startWithOneShotSources(pgId, sourceIds, false);
    }

    public boolean startWithOneShotSourcesIfPresent(String pgId, java.util.Set<String> sourceIds) {
        return startWithOneShotSources(pgId, sourceIds, true);
    }

    private boolean startWithOneShotSources(String pgId, java.util.Set<String> sourceIds, boolean allowNativeFallback) {
        if (sourceIds.isEmpty() || sourceIds.size() > 20) {
            throw new IllegalStateException("单次全量启动必须包含 1 至 20 个数据库来源");
        }
        if (!allowNativeFallback) requirePreviousRoundComplete(pgId);
        JsonNode processors = get("/flow/process-groups/" + pgId, JsonNode.class)
                .path("processGroupFlow").path("flow").path("processors");
        if (allowNativeFallback) {
            if (!processors.isArray()) throw new IllegalStateException("NiFi 未返回来源处理器清单");
            var actual = new java.util.LinkedHashSet<String>();
            for (JsonNode processor : processors) {
                String id = processor.path("id").asText();
                if (sourceIds.contains(id)) actual.add(id);
            }
            if (actual.isEmpty()) return false;
            sourceIds = actual;
            requirePreviousRoundComplete(pgId);
        }
        ObjectNode sources = mapper.createObjectNode();
        ObjectNode downstream = mapper.createObjectNode();
        for (JsonNode processor : processors) {
            String id = processor.path("id").asText();
            JsonNode component = processor.path("component");
            if(isManualBackfill(processor))continue;
            if (sourceIds.contains(id)) {
                if (!"STOPPED".equals(component.path("state").asText())) {
                    throw new IllegalStateException("全量来源尚未停止，请等待本轮结束：" + component.path("name").asText());
                }
                sources.set(id, processor.path("revision"));
            } else if (!"DISABLED".equals(component.path("state").asText())) {
                downstream.set(id, processor.path("revision"));
            }
        }
        if (sources.size() != sourceIds.size()) throw new IllegalStateException("全量来源的部署映射不完整，请重新保存并部署");
        if (!downstream.isEmpty()) scheduleComponents(pgId, "RUNNING", downstream);
        RuntimeNode runtimeNode = selectedRuntimeNode();
        // NiFi 2.9 accepts RUN_ONCE on the group endpoint but does not execute it.
        // Its native processor endpoint is required. Revisions were prefetched
        // with the one flow-tree read; never read each processor again here.
        sources.fields().forEachRemaining(entry -> {
            ObjectNode body = mapper.createObjectNode().put("state", "RUN_ONCE").put("disconnectedNodeAcknowledged", false);
            body.set("revision", entry.getValue());
            put(runtimeNode, "/processors/" + entry.getKey() + "/run-status", body, NifiEntity.class);
        });
        return true;
    }

    private void requirePreviousRoundComplete(String pgId) {
        JsonNode snapshot = getProcessGroupStatus(pgId).path("processGroupStatus").path("aggregateSnapshot");
        if (snapshot.path("queuedCount").asLong(-1) != 0 || snapshot.path("activeThreadCount").asInt(-1) != 0) {
            throw new IllegalStateException("上一轮全量仍有排队数据或活跃线程，请处理完成后再启动新一轮");
        }
    }

    private void scheduleComponents(String pgId, String state, ObjectNode components) {
        ObjectNode body = mapper.createObjectNode().put("id", pgId).put("state", state).put("disconnectedNodeAcknowledged", false);
        body.set("components", components);
        put("/flow/process-groups/" + pgId, body, JsonNode.class);
    }

    /**
     * NiFi normally starts every processor when a process group is set to
     * RUNNING.  Some installed NiFi versions can leave individual processors
     * STOPPED after a previous validation/runtime stop, while the parent group
     * reports RUNNING.  Resume those processors explicitly so a scheduled
     * source (notably GetSFTP/GetFTP) actually polls its remote directory.
     *
     * @return number of processors explicitly resumed
     */
    public int resumeStoppedProcessors(String pgId) {
        JsonNode flow = get("/flow/process-groups/" + pgId, JsonNode.class);
        if (flow == null || flow.isNull()) return 0;
        JsonNode processors = flow.path("processGroupFlow").path("flow").path("processors");
        if (!processors.isArray()) return 0;

        int resumed = 0;
        for (JsonNode processor : processors) {
            if(isManualBackfill(processor))continue;
            JsonNode component = processor.path("component");
            String processorId = component.path("id").asText("");
            String state = component.path("state").asText("");
            if (processorId.isBlank() || !"STOPPED".equalsIgnoreCase(state)) continue;
            try {
                setProcessorRunStatus(processorId, "RUNNING");
            } catch (NifiException error) {
                // The immediately preceding process-group RUNNING command may
                // still be applying.  A conflict is successful only when the
                // processor reaches RUNNING shortly afterwards; otherwise it
                // remains a genuine start failure and is surfaced to the user.
                if (error.status() != 409 || !waitForProcessorState(processorId, "RUNNING", 2_000L)) {
                    throw error;
                }
                log.info("Processor {} was started by the process-group transition after a 409 conflict", processorId);
            }
            resumed++;
        }
        return resumed;
    }
    public static boolean isManualBackfill(JsonNode entity){
        return entity.path("component").path("config").path("comments").asText().contains(MANUAL_BACKFILL_MARKER);
    }

    private boolean waitForProcessorState(String processorId, String targetState, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (hasComponentState(get("/processors/" + processorId, NifiEntity.class), targetState)) return true;
            } catch (NifiException ignored) {
                // Keep waiting through the short state transition window.
            }
            try { Thread.sleep(200L); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public NifiEntity createConnection(String pgId, String sourceId, String sourceType,
                                       String destId, String destType,
                                       java.util.List<String> selectedRelationships) {
        return createConnection(pgId, sourceId, sourceType, destId, destType, selectedRelationships, false);
    }

    public NifiEntity createBufferedConnection(String pgId, String sourceId, String destId, String destType,
                                               List<String> selectedRelationships) {
        return createConnection(pgId, sourceId, "PROCESSOR", destId, destType, selectedRelationships, true);
    }

    private NifiEntity createConnection(String pgId, String sourceId, String sourceType, String destId, String destType,
                                        List<String> selectedRelationships, boolean buffered) {
        ObjectNode component = mapper.createObjectNode();

        ObjectNode source = mapper.createObjectNode();
        source.put("id", sourceId);
        source.put("type", sourceType);   // "PROCESSOR" / "OUTPUT_PORT" / etc.
        source.put("groupId", pgId);
        component.set("source", source);

        ObjectNode dest = mapper.createObjectNode();
        dest.put("id", destId);
        dest.put("type", destType);
        dest.put("groupId", pgId);
        component.set("destination", dest);

        var relsNode = mapper.createArrayNode();
        if (selectedRelationships != null) {
            selectedRelationships.forEach(relsNode::add);
        }
        component.set("selectedRelationships", relsNode);
        if (buffered) {
            component.put("flowFileExpiration", "0 sec")
                    .put("backPressureObjectThreshold", 10_000)
                    .put("backPressureDataSizeThreshold", "1 GB")
                    .put("loadBalanceStrategy", "DO_NOT_LOAD_BALANCE");
        }

        ObjectNode envelope = mapper.createObjectNode();
        envelope.set("revision", mapper.valueToTree(RevisionDto.initial(clientId)));
        envelope.set("component", component);
        return post("/process-groups/" + pgId + "/connections", envelope, NifiEntity.class);
    }

    /** Configure retries on the writer's own input queue using the creation revision. */
    public List<String> configureWriteFailureRetries(NifiEntity processor) {
        JsonNode snapshot = mapper.valueToTree(processor);
        List<String> failures = new java.util.ArrayList<>();
        snapshot.path("component").path("relationships").forEach(relationship -> {
            String name = relationship.path("name").asText();
            if ("failure".equals(name) || "retry".equals(name)) failures.add(name);
        });
        if (failures.isEmpty()) throw new IllegalStateException("Hive HDFS 写入组件没有可保留的 failure/retry 关系");
        ObjectNode update = mapper.createObjectNode().put("id", processor.id());
        ObjectNode config = update.putObject("config").put("retryCount", 3);
        failures.forEach(config.putArray("retriedRelationships")::add);
        putLayoutSnapshot("/processors/" + processor.id(), snapshot, update);
        return List.copyOf(failures);
    }

    /** One batch snapshot covers the whole candidate; no per-processor reads. */
    public void requireValidGeneratedProcessGroup(String pgId) {
        requireValidProcessors(pgId, java.util.Set.of());
    }

    public void requireValidProcessors(String pgId, java.util.Set<String> selected) {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (true) {
            JsonNode processors = get("/process-groups/" + pgId + "/processors?includeDescendantGroups=true", JsonNode.class).path("processors");
            if (!processors.isArray() || processors.isEmpty()) throw new IllegalStateException("候选流程未生成完整处理器链路");
            java.util.List<String> invalid = new java.util.ArrayList<>();
            java.util.Set<String> remaining = new java.util.HashSet<>(selected);
            boolean validating = false;
            for (JsonNode entity : processors) {
                String id = entity.path("id").asText();
                if (!selected.isEmpty() && !remaining.remove(id)) continue;
                JsonNode component = entity.path("component");
                String status = component.path("validationStatus").asText();
                if ("VALIDATING".equals(status)) { validating = true; continue; }
                if ("VALID".equals(status) && component.path("validationErrors").isEmpty()) continue;
                java.util.List<String> details = new java.util.ArrayList<>();
                component.path("validationErrors").forEach(error -> details.add(error.asText()));
                invalid.add(component.path("name").asText() + "：" + (details.isEmpty() ? "原生组件尚未通过校验（" + status + "）" : String.join("；", details)));
            }
            if (!remaining.isEmpty()) throw new IllegalStateException("候选流程缺少待校验处理器");
            if (!invalid.isEmpty()) throw new IllegalStateException("候选流程校验失败，未替换旧流程：" + String.join("；", invalid));
            if (!validating) return;
            if (System.currentTimeMillis() >= deadline) throw new IllegalStateException("候选流程仍在校验中，未替换旧流程，请稍后重试");
            try { Thread.sleep(200); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("候选流程校验被中断", interrupted); }
        }
    }

    /** A redeploy must not destroy records retained in success or failure queues. */
    public void requireEmptyQueuesForRedeploy(String pgId) {
        try {
            getProcessGroup(pgId);
        } catch (NifiException e) {
            if (e.status() == 404) return;
            throw e;
        }
        setProcessGroupState(pgId, "STOPPED");
        waitForAllProcessorsStopped(pgId, 30_000L);
        JsonNode snapshot = getProcessGroupStatus(pgId).path("processGroupStatus").path("aggregateSnapshot");
        long queued = snapshot.path("queuedCount").asLong(snapshot.path("flowFilesQueued").asLong(-1));
        if (queued != 0) {
            throw new IllegalStateException(queued < 0
                    ? "无法确认旧流程队列为空，已保留流程并中止重新部署"
                    : "旧流程还有 " + queued + " 条排队数据（含失败重试数据），已保留流程并中止重新部署，请先处理队列");
        }
    }

    public JsonNode getProcessGroupStatus(String pgId) {
        // recursive=true gives status of nested processors as well.
        return get("/flow/process-groups/" + pgId + "/status?recursive=true", JsonNode.class);
    }

    /** One bounded read of the whole node, with one expired-token retry. */
    public JsonNode getRuntimeRootStatus(RuntimeNode node) {
        var client = RestClient.builder().baseUrl(node.baseUrl()).requestFactory(
                com.linewell.dataelement.integration.nifi.canvas.config.NifiClientConfig.createRequestFactory(
                        node.skipTlsVerification(), Duration.ofSeconds(3), Duration.ofSeconds(5))).build();
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = node.isAnonymousHttp() ? null : runtimeToken(node, client);
            try {
                String root = node.rootProcessGroupId() == null || node.rootProcessGroupId().isBlank() ? "root" : node.rootProcessGroupId();
                var requestSpec = client.get().uri(API_PREFIX + "/flow/process-groups/" + root + "/status?recursive=true");
                if (token != null) requestSpec.headers(headers -> headers.setBearerAuth(token));
                return requestSpec.exchange((request, response) -> {
                            if (response.getStatusCode().isError()) throw new NifiException("NiFi 状态读取失败（HTTP " + response.getStatusCode().value() + "）", response.getStatusCode().value(), null);
                            byte[] bytes = response.getBody().readNBytes(16 * 1024 * 1024 + 1);
                            if (bytes.length > 16 * 1024 * 1024) throw new IllegalStateException("NiFi 状态响应超过 16 MB 上限");
                            return mapper.readTree(bytes);
                        });
            } catch (NifiException e) {
                if (token == null || e.status() != 401 || attempt != 0) throw e;
                tokens.computeIfPresent(node.tokenCacheKey(), (key, cached) -> cached.token.equals(token) ? null : cached);
            }
        }
        throw new IllegalStateException("无法读取 NiFi 状态");
    }

    private String runtimeToken(RuntimeNode node, RestClient client) {
        // The runtime service already serializes reads per node. Do not take
        // the legacy client's global token lock: another offline node may hold it.
        TokenHolder cached = tokens.get(node.tokenCacheKey());
        if (cached != null && cached.expiresAt.isAfter(Instant.now())) return cached.token;
        var form = new LinkedMultiValueMap<String, String>(); form.add("username", node.username()); form.add("password", node.password());
        String token = client.post().uri(API_PREFIX + "/access/token").contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(String.class);
        if (token == null || token.isBlank()) throw new IllegalStateException("NiFi 未返回认证信息");
        tokens.put(node.tokenCacheKey(), new TokenHolder(token.trim(), Instant.now().plus(TOKEN_TTL)));
        return token.trim();
    }

    public JsonNode getProcessor(String processorId) {
        return get("/processors/" + processorId, JsonNode.class);
    }

    public void deleteProcessGroup(String pgId) {
        // Need version + clientId as query params
        NifiEntity current = get("/process-groups/" + pgId, NifiEntity.class);
        Long version = current.revision() == null ? 0L : current.revision().version();
        delete("/process-groups/" + pgId + "?version=" + version + "&clientId=" + clientId);
    }

    // ---------------------------------------------------------------------
    // Cleanup helpers (PG teardown must be ordered: stop → drain → disable CS → delete)
    // ---------------------------------------------------------------------

    /** List direct child connections of a PG. Returns array of connection JSON entities. */
    public java.util.List<JsonNode> listConnections(String pgId) {
        JsonNode root = get("/process-groups/" + pgId + "/connections", JsonNode.class);
        java.util.List<JsonNode> out = new java.util.ArrayList<>();
        JsonNode arr = root.path("connections");
        if (arr.isArray()) arr.forEach(out::add);
        return out;
    }

    /** List direct child controller services of a PG. */
    public java.util.List<JsonNode> listControllerServices(String pgId) {
        // Direct service metadata is sufficient; omit the potentially large graph of its users.
        JsonNode root = get("/flow/process-groups/" + pgId + "/controller-services?includeAncestorGroups=false&includeDescendantGroups=false&includeReferencingComponents=false",
                JsonNode.class);
        java.util.List<JsonNode> out = new java.util.ArrayList<>();
        JsonNode arr = root.path("controllerServices");
        if (arr.isArray()) arr.forEach(out::add);
        return out;
    }

    /**
     * Resolves a processor's fully-qualified type from the extensions that are
     * installed on the selected NiFi node. The canvas stores a stable product
     * name (for example {@code PutHDFS}) so it does not need to know the
     * extension's Java package name.
     */
    public java.util.Optional<String> findProcessorType(String simpleTypeName) {
        if (simpleTypeName == null || simpleTypeName.isBlank()) {
            return java.util.Optional.empty();
        }
        if (isLinewellDatabaseRecord(simpleTypeName)) return java.util.Optional.of(linewellDatabaseRecordExtension().type());
        JsonNode types = extensionTypes("/flow/processor-types", "processorTypes");
        if (!types.isArray()) {
            return java.util.Optional.empty();
        }
        for (JsonNode processor : types) {
            String type = processor.path("type").asText("").trim();
            if (simpleTypeName.equals(type) || type.endsWith("." + simpleTypeName)) {
                return java.util.Optional.of(type);
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * Issue a flowfile-queue drop request and poll until {@code finished=true}.
     * NiFi rejects deletion of connections / PGs whose queues still hold data.
     */
    public void dropFlowFiles(String connectionId, long timeoutMs) {
        JsonNode created = post("/flowfile-queues/" + connectionId + "/drop-requests",
                mapper.createObjectNode(), JsonNode.class);
        String dropId = created.path("dropRequest").path("id").asText(null);
        if (dropId == null) throw new NifiException("drop-request returned no id for connection " + connectionId, 502, null);
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                JsonNode req = get("/flowfile-queues/" + connectionId + "/drop-requests/" + dropId, JsonNode.class);
                if (req.path("dropRequest").path("finished").asBoolean(false)) return;
                try { Thread.sleep(300L); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt();
                    throw new NifiException("Interrupted while dropping FlowFiles on " + connectionId, 500, null); }
            }
            throw new NifiException("Drop request did not finish within " + (timeoutMs/1000) + "s on " + connectionId, 504, null);
        } finally {
            try { delete("/flowfile-queues/" + connectionId + "/drop-requests/" + dropId); }
            catch (Exception ignored) { /* best-effort cleanup */ }
        }
    }

    /** Wait until every processor in the PG (recursive) reports STOPPED or DISABLED. */
    public void waitForAllProcessorsStopped(String pgId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonNode status = get("/flow/process-groups/" + pgId + "/status?recursive=true", JsonNode.class);
            int running = status.path("processGroupStatus").path("aggregateSnapshot")
                    .path("activeThreadCount").asInt(0);
            JsonNode snap = status.path("processGroupStatus").path("aggregateSnapshot");
            // Some versions also expose "processorStatusSnapshots"; rely on activeThreadCount as primary.
            if (running == 0 && snap.path("queuedCount").isMissingNode()) return;
            // Cross-check via /flow/process-groups/{id} for any RUNNING processor.
            JsonNode flow = get("/flow/process-groups/" + pgId, JsonNode.class);
            boolean anyRunning = false;
            for (JsonNode p : flow.path("processGroupFlow").path("flow").path("processors")) {
                String s = p.path("component").path("state").asText("");
                if ("RUNNING".equalsIgnoreCase(s) || "STARTING".equalsIgnoreCase(s)) { anyRunning = true; break; }
            }
            if (!anyRunning && running == 0) return;
            try { Thread.sleep(500L); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt();
                throw new NifiException("Interrupted while waiting for processors to stop", 500, null); }
        }
        throw new NifiException("Not all processors in PG " + pgId + " stopped within " + (timeoutMs/1000) + "s", 504, null);
    }

    public boolean allProcessorsStoppedByState(String pgId) {
        JsonNode flow = get("/flow/process-groups/" + pgId, JsonNode.class);
        JsonNode processors = flow.path("processGroupFlow").path("flow").path("processors");
        if (!processors.isArray()) return true;
        for (JsonNode processor : processors) {
            String state = processor.path("component").path("state").asText("");
            if ("RUNNING".equalsIgnoreCase(state) || "STARTING".equalsIgnoreCase(state)) {
                return false;
            }
        }
        return true;
    }

    public String activeThreadSummary(String pgId) {
        JsonNode status = get("/flow/process-groups/" + pgId + "/status?recursive=true", JsonNode.class);
        java.util.List<String> rows = new java.util.ArrayList<>();
        JsonNode processors = status.path("processGroupStatus").path("aggregateSnapshot").path("processorStatusSnapshots");
        if (processors.isArray()) {
            for (JsonNode item : processors) {
                JsonNode snap = item.path("processorStatusSnapshot");
                int active = snap.path("activeThreadCount").asInt(0);
                if (active > 0) {
                    rows.add(snap.path("name").asText(snap.path("id").asText()) + " activeThreads=" + active);
                }
            }
        }
        return String.join("; ", rows);
    }

    public void terminateActiveProcessorThreads(String pgId) {
        JsonNode status = get("/flow/process-groups/" + pgId + "/status?recursive=true", JsonNode.class);
        JsonNode processors = status.path("processGroupStatus").path("aggregateSnapshot").path("processorStatusSnapshots");
        if (!processors.isArray()) return;
        for (JsonNode item : processors) {
            JsonNode snap = item.path("processorStatusSnapshot");
            int active = snap.path("activeThreadCount").asInt(0);
            String processorId = snap.path("id").asText("");
            if (active <= 0 || processorId.isBlank()) {
                continue;
            }
            try {
                delete("/processors/" + processorId + "/threads");
                log.warn("Requested termination of {} active thread(s) on processor {}", active, processorId);
            } catch (Exception e) {
                log.warn("Terminate active threads failed for processor {}: {}", processorId, e.getMessage());
            }
        }
    }

    /** Wait until the controller service reaches DISABLED. */
    public void waitForControllerServiceDisabled(String csId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            try {
                JsonNode entity = get("/controller-services/" + csId, JsonNode.class);
                last = entity.path("component").path("state").asText("");
                if ("DISABLED".equalsIgnoreCase(last)) return;
            } catch (Exception ignored) { /* keep polling */ }
            try { Thread.sleep(250L); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt();
                throw new NifiException("Interrupted while waiting for CS " + csId + " to disable", 500, null); }
        }
        throw new NifiException("Controller service " + csId + " did not reach DISABLED within "
                + (timeoutMs/1000) + "s (last state=" + last + ")", 504, null);
    }

    /**
     * Full ordered teardown of a PG: stop → wait STOPPED → drain queues → disable CS
     * → wait DISABLED → delete PG. Throws on any unrecoverable failure so the caller
     * can fail-fast and avoid creating orphan PGs alongside the old one.
     */
    public void cleanupProcessGroup(String pgId) {
        // If PG no longer exists in NiFi, treat as already cleaned up.
        try {
            get("/process-groups/" + pgId, JsonNode.class);
        } catch (NifiException e) {
            if (e.status() == 404) {
                log.info("Cleanup PG {}: not found in NiFi, treating as already deleted", pgId);
                return;
            }
            throw e;
        }
        log.info("Cleanup PG {}: stopping", pgId);
        try { setProcessGroupState(pgId, "STOPPED"); }
        catch (Exception e) { log.warn("Stop PG {} failed (continuing): {}", pgId, e.getMessage()); }
        waitForAllProcessorsStopped(pgId, 30_000L);

        log.info("Cleanup PG {}: draining connection queues", pgId);
        for (JsonNode conn : listConnections(pgId)) {
            String cid = conn.path("id").asText(null);
            if (cid == null) continue;
            try { dropFlowFiles(cid, 30_000L); }
            catch (Exception e) { log.warn("Drop queue on connection {} failed (continuing): {}", cid, e.getMessage()); }
        }

        log.info("Cleanup PG {}: disabling controller services", pgId);
        java.util.List<JsonNode> services = listControllerServices(pgId);
        java.util.List<String> csIds = new java.util.ArrayList<>();
        for (JsonNode cs : services) {
            String id = cs.path("id").asText(null);
            if (id == null) continue;
            csIds.add(id);
            try { setControllerServiceRunStatus(id, "DISABLED"); }
            catch (Exception e) { log.warn("Disable CS {} failed (continuing): {}", id, e.getMessage()); }
        }
        for (String id : csIds) {
            try { waitForControllerServiceDisabled(id, 30_000L); }
            catch (Exception e) { log.warn("CS {} did not disable in time (continuing): {}", id, e.getMessage()); }
        }

        log.info("Cleanup PG {}: deleting", pgId);
        deleteProcessGroup(pgId);
        log.info("Cleanup PG {} done", pgId);
    }

    /**
     * Recursively cleanup a process group tree by root/parent pg id.
     * Deletes child PGs first, then deletes the parent PG itself.
     */
    public void cleanupProcessGroupTree(String parentPgId) {
        java.util.LinkedHashSet<String> postOrder = new java.util.LinkedHashSet<>();
        collectProcessGroupPostOrder(parentPgId, postOrder);
        for (String pgId : postOrder) {
            cleanupProcessGroup(pgId);
        }
    }

    private byte[] jsonBody(Object body) {
        try {
            return mapper.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new IllegalStateException("Serialize NiFi request body failed", e);
        }
    }

    private void collectProcessGroupPostOrder(String pgId, java.util.LinkedHashSet<String> out) {
        JsonNode flow = get("/flow/process-groups/" + pgId, JsonNode.class);
        JsonNode groups = flow.path("processGroupFlow").path("flow").path("processGroups");
        if (groups.isArray()) {
            for (JsonNode g : groups) {
                String childId = g.path("id").asText(null);
                if (childId == null || childId.isBlank()) continue;
                collectProcessGroupPostOrder(childId, out);
            }
        }
        out.add(pgId);
    }

    // ---------------------------------------------------------------------
    // Bulletins (runtime errors / warnings)
    // ---------------------------------------------------------------------

    /**
     * Returns the bulletin board scoped to the given process group, only including
     * bulletins newer than {@code afterId}.
     */
    public JsonNode getBulletinBoard(String pgId, long afterId) {
        StringBuilder qs = new StringBuilder("/flow/bulletin-board?groupId=").append(pgId);
        if (afterId > 0) qs.append("&after=").append(afterId);
        return get(qs.toString(), JsonNode.class);
    }

    /** Clear bulletins through the cutoff for components in this group and its children. */
    public int clearGroupBulletins(String pgId, Instant cutoff) {
        // A Leafy node can be ahead of this server. Include every bulletin already visible in this snapshot.
        JsonNode snapshot = getBulletinBoard(pgId, 0L).path("bulletinBoard").path("bulletins");
        for (JsonNode item : snapshot) {
            String timestamp = item.path("bulletin").path("timestampIso").asText("");
            if (timestamp.isBlank()) continue;
            try {
                Instant afterBulletin = Instant.parse(timestamp).plusMillis(1);
                if (afterBulletin.isAfter(cutoff)) cutoff = afterBulletin;
            } catch (DateTimeParseException ignored) {
                // Older responses can lack a parseable ISO timestamp; use the local cutoff for those rows.
            }
        }
        JsonNode result = post("/flow/process-groups/" + pgId + "/bulletins/clear-requests",
                Map.of("id", pgId, "fromTimestamp", cutoff.toString()), JsonNode.class);
        JsonNode count = result == null ? null : result.get("bulletinsCleared");
        if (count == null || !count.isIntegralNumber() || count.asInt() < 0) {
            throw new NifiException("NiFi 未返回告警清理结果", 502, null);
        }
        return count.asInt();
    }

    // ---------------------------------------------------------------------
    // Provenance / Lineage
    // ---------------------------------------------------------------------

    /**
     * Submit a provenance lineage query rooted at a given event id and return the
     * lineage entity (which may be still processing — caller polls until finished).
     * NiFi 2.x wraps the request body inside lineage.request.
     */
    public JsonNode submitLineage(String eventId, String clusterNodeId) {
        ObjectNode req = mapper.createObjectNode();
        ObjectNode l = mapper.createObjectNode();
        ObjectNode inner = mapper.createObjectNode();
        inner.put("lineageRequestType", "FLOWFILE");
        inner.put("eventId", eventId);
        if (clusterNodeId != null) inner.put("clusterNodeId", clusterNodeId);
        l.set("request", inner);
        req.set("lineage", l);
        return post("/provenance/lineage", req, JsonNode.class);
    }

    public JsonNode getLineage(String lineageId) {
        return getLineage(lineageId, null);
    }

    public JsonNode getLineage(String lineageId, String clusterNodeId) {
        return get(lineagePath(lineageId, clusterNodeId), JsonNode.class);
    }

    public void deleteLineage(String lineageId) {
        deleteLineage(lineageId, null);
    }

    public void deleteLineage(String lineageId, String clusterNodeId) {
        try { delete(lineagePath(lineageId, clusterNodeId)); }
        catch (NifiException ignored) { /* best effort cleanup */ }
    }

    private static String lineagePath(String lineageId, String clusterNodeId) {
        String path = "/provenance/lineage/" + lineageId;
        // A clustered query is owned by the event's node. NiFi requires that
        // identifier for polling and deletion, not only for the initial POST.
        return clusterNodeId == null || clusterNodeId.isBlank() ? path : path
                + "?clusterNodeId=" + java.net.URLEncoder.encode(clusterNodeId, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Submit a provenance search query (latest events for a component). */
    public JsonNode submitProvenance(String componentId, int maxResults) {
        ObjectNode req = mapper.createObjectNode();
        ObjectNode p = mapper.createObjectNode();
        // NiFi 2.x ProvenanceDTO requires the actual filter inside `request`.
        ObjectNode request = mapper.createObjectNode();
        request.put("maxResults", Math.max(1, maxResults));
        request.put("componentId", componentId);
        p.set("request", request);
        req.set("provenance", p);
        return post("/provenance", req, JsonNode.class);
    }

    /** Processor searches must use the field ID advertised by this NiFi node.
     * A top-level request.componentId is not a ProvenanceRequestDTO filter. */
    public JsonNode submitProcessorProvenance(String processorId, int maxResults) {
        if (processorId == null || processorId.isBlank()) throw new IllegalArgumentException("Processor id is required");
        String cacheKey = selectedRuntimeNode().tokenCacheKey();
        ProvenanceProcessorField cached = provenanceProcessorFields.get(cacheKey);
        if (cached == null || cached.expiresAt().isBefore(Instant.now())) {
            JsonNode options = get("/provenance/search-options", JsonNode.class);
            String fieldId = null;
            for (JsonNode field : options.path("provenanceOptions").path("searchableFields")) {
                String name = field.path("field").asText("");
                if ("processorId".equalsIgnoreCase(name) || "componentId".equalsIgnoreCase(name)) {
                    fieldId = field.path("id").asText(null);
                    break;
                }
            }
            if (fieldId == null || fieldId.isBlank()) {
                throw new NifiException("当前 NiFi 未提供处理器事件筛选，不能执行无范围的血缘查询", 422, null);
            }
            cached = new ProvenanceProcessorField(fieldId, Instant.now().plus(Duration.ofMinutes(5)));
            provenanceProcessorFields.put(cacheKey, cached);
        }
        ObjectNode request = mapper.createObjectNode();
        request.put("maxResults", Math.max(1, Math.min(maxResults, 100)));
        request.put("incrementalResults", false);
        request.putObject("searchTerms").putObject(cached.id()).put("value", processorId).put("inverse", false);
        ObjectNode body = mapper.createObjectNode();
        body.putObject("provenance").set("request", request);
        return post("/provenance", body, JsonNode.class);
    }

    private record ProvenanceProcessorField(String id, Instant expiresAt) {}

    public JsonNode getProvenance(String provenanceId) {
        return get("/provenance/" + provenanceId, JsonNode.class);
    }

    public void deleteProvenance(String provenanceId) {
        try { delete("/provenance/" + provenanceId); }
        catch (NifiException ignored) { /* best effort cleanup */ }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private NifiException wrap(String op, HttpStatusCodeException e) {
        HttpStatusCode code = e.getStatusCode();
        String body = e.getResponseBodyAsString();
        // 404 is often a benign "resource gone" — let callers decide; log at debug.
        if (code.value() == 404) {
            log.debug("{} -> 404 : {}", op, trim(body, 500));
        } else {
            log.warn("{} -> {} : {}", op, code.value(), trim(body, 500));
        }
        return new NifiException(op + " failed: " + code, code.value(), body);
    }

    private NifiException connect(String op, ResourceAccessException e) {
        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        log.warn("{} -> NiFi unreachable: {}", op, msg);
        return new NifiException(op + " failed: NiFi unreachable - " + msg, 502, null);
    }

    private static String trim(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    private record TokenHolder(String token, Instant expiresAt) {}
}
