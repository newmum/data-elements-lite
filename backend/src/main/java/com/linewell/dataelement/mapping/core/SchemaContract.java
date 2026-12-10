package com.linewell.dataelement.mapping.core;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;

/** Schema checks concern declared fields, never values inferred from a sample. */
public final class SchemaContract {
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
  private static final JsonFactory JSON_TEXT =
      JsonFactory.builder()
          .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
          .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
          .streamReadConstraints(
              StreamReadConstraints.builder()
                  .maxDocumentLength(RecordBudget.RECORD_BYTES)
                  .maxStringLength((int) RecordBudget.RECORD_BYTES)
                  .maxNumberLength((int) RecordBudget.RECORD_BYTES)
                  .maxNameLength((int) RecordBudget.RECORD_BYTES)
                  .build())
          .build();

  public record Field(
      String name, String logicalType, boolean nullable, int length, int precision, int scale) {}

  public record Difference(String field, String code, String message) {}

  private SchemaContract() {}

  public static List<Field> read(JsonNode schema) {
    if (schema == null || schema.isMissingNode() || schema.isNull()) return List.of();
    if (!schema.isArray() || schema.size() > 2000)
      throw new MappingException("INVALID_SCHEMA", "Schema须为最多2000个字段的数组");
    List<Field> fields = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (JsonNode node : schema) {
      String name = ValueTypes.recordField(node.path("name").asText());
      if (!names.add(name))
        throw new MappingException("SCHEMA_DUPLICATE_FIELD", "Schema包含重复字段：" + name);
      String type =
          ValueTypes.type(node.path("logicalType").asText(node.path("type").asText("ANY")));
      int precision = node.path("precision").asInt(0), scale = node.path("scale").asInt(0);
      // Oracle JDBC reports scale -127 for an unqualified NUMBER. It is
      // floating decimal metadata, not a request to round to 10^127.
      if (type.equals("DECIMAL") && (precision == 0 || scale == -127)) {
        precision = 0;
        scale = 0;
      }
      fields.add(
          new Field(
              name,
              type,
              node.path("nullable").asBoolean(true),
              node.path("length").asInt(0),
              precision,
              scale));
    }
    return List.copyOf(fields);
  }

  public static ArrayNode document(List<Field> fields) {
    ArrayNode result = JSON.createArrayNode();
    fields.stream()
        .sorted(Comparator.comparing(Field::name))
        .forEach(field -> result.add(JSON.valueToTree(field)));
    return result;
  }

  public static List<Difference> compare(
      List<Field> expected, List<Field> actual, boolean allowAdditional, Set<String> optional) {
    Map<String, Field> observed = new LinkedHashMap<>();
    for (Field field : actual)
      if (observed.put(field.name(), field) != null)
        throw new MappingException("SCHEMA_DUPLICATE_FIELD", "Reader包含重复字段：" + field.name());
    List<Difference> result = new ArrayList<>();
    Set<String> declared = new HashSet<>();
    for (Field field : expected) {
      declared.add(field.name());
      Field found = observed.get(field.name());
      if (found == null) {
        if (!optional.contains(field.name()))
          result.add(new Difference(field.name(), "SCHEMA_FIELD_MISSING", "已声明字段不存在"));
        continue;
      }
      if (!field.logicalType().equals("ANY") && !field.logicalType().equals(found.logicalType()))
        result.add(new Difference(field.name(), "SCHEMA_TYPE_CHANGED", "逻辑类型发生变化"));
      if (!field.nullable() && found.nullable())
        result.add(new Difference(field.name(), "SCHEMA_NULLABILITY_CHANGED", "非空字段变为可空"));
      if (field.length() > 0 && found.length() > 0 && field.length() != found.length())
        result.add(new Difference(field.name(), "SCHEMA_LENGTH_CHANGED", "字段长度发生变化"));
      if (field.precision() > 0
          && found.precision() > 0
          && (field.precision() != found.precision() || field.scale() != found.scale()))
        result.add(new Difference(field.name(), "SCHEMA_PRECISION_CHANGED", "数值精度发生变化"));
    }
    if (!allowAdditional)
      for (String name : observed.keySet())
        if (!declared.contains(name))
          result.add(new Difference(name, "SCHEMA_FIELD_ADDED", "Schema增加了未声明字段"));
    return List.copyOf(result);
  }

  public static void requireInput(MappingEngine.Plan plan, List<Field> actual) {
    requireInput(plan, actual, false);
  }

  public static void requireInput(
      MappingEngine.Plan plan, List<Field> actual, boolean sqlTimestampText) {
    JsonNode contract = plan.document().path("schemaContract");
    List<Field> expected = read(contract.path("source"));
    Set<String> optional = new HashSet<>();
    for (JsonNode rule : plan.document().path("rules"))
      if (rule.path("sourceOptional").asBoolean()
          && rule.path("input").path("kind").asText().equals("FIELD"))
        optional.add(rule.path("input").path("name").asText());
    if (expected.isEmpty()) return;
    // Reader schema and record evaluation must resolve the same physical JSON field.
    var names = plan.sourceNames(actual.stream().map(Field::name).toList());
    Set<String> declaredNames = new HashSet<>();
    expected.forEach(field -> declaredNames.add(field.name()));
    Map<String, String> renamed = new HashMap<>();
    for (Field field : expected) {
      String physical = names.resolve(field.name());
      if (physical != null && !physical.equals(field.name()) && !declaredNames.contains(physical)) {
        String previous = renamed.putIfAbsent(physical, field.name());
        if (previous != null && !previous.equals(field.name()))
          throw new MappingException("AMBIGUOUS_FIELD", "Reader字段同时匹配多个已声明来源字段");
      }
    }
    actual =
        actual.stream()
            .map(
                field ->
                    new Field(
                        renamed.getOrDefault(field.name(), field.name()),
                        field.logicalType(),
                        field.nullable(),
                        field.length(),
                        field.precision(),
                        field.scale()))
            .toList();
    Map<String, String> declaredTypes = new HashMap<>();
    expected.forEach(field -> declaredTypes.put(field.name(), field.logicalType()));
    // JSON transports binary values as integer arrays or Base64. Values are still validated on
    // conversion.
    actual =
        actual.stream()
            .map(
                field ->
                    "BINARY".equals(declaredTypes.get(field.name()))
                            && Set.of("ARRAY", "STRING").contains(field.logicalType())
                        ? new Field(
                            field.name(),
                            "BINARY",
                            field.nullable(),
                            field.length(),
                            field.precision(),
                            field.scale())
                        : field)
            .toList();
    Set<String> jsonText = jsonTextSources(contract.path("source"));
    // Native JDBC JSON/JSONB is a JSON string carrier. Keep the SQL type in
    // the contract; referenced values are syntax-checked without rewriting.
    actual =
        actual.stream()
            .map(
                field ->
                    jsonText.contains(field.name()) && "STRING".equals(field.logicalType())
                        ? new Field(
                            field.name(),
                            declaredTypes.get(field.name()),
                            field.nullable(),
                            field.length(),
                            field.precision(),
                            field.scale())
                        : field)
            .toList();
    // JSON has no SQL TIME scalar; even an all-NULL TIME column is inferred as STRING.
    // Only an explicitly declared native clock field receives this carrier allowance.
    Set<String> timeText = timeTextSources(contract.path("source"));
    actual =
        actual.stream()
            .map(
                field ->
                    timeText.contains(field.name()) && "STRING".equals(field.logicalType())
                        ? new Field(
                            field.name(),
                            "TIME",
                            field.nullable(),
                            field.length(),
                            field.precision(),
                            field.scale())
                        : field)
            .toList();
    Set<String> jdbcMillisFields = new HashSet<>();
    for (JsonNode field : contract.path("source"))
      if (field.path("dateContainsTime").asBoolean()
          && ValueTypes.type(field.path("physicalType").asText()).equals("DATE"))
        jdbcMillisFields.add(field.path("name").asText());
    // JsonTreeReader sees the JSON carrier, not the original JDBC DATE type.
    // Only declared Oracle DATE fields get this scalar transport allowance;
    // per-value temporal conversion still rejects invalid values.
    actual =
        actual.stream()
            .map(
                field ->
                    jdbcMillisFields.contains(field.name())
                            && Set.of("DATE", "DATETIME", "INSTANT")
                                .contains(declaredTypes.getOrDefault(field.name(), ""))
                            && Set.of(
                                    "INT",
                                    "LONG",
                                    "DOUBLE",
                                    "DECIMAL",
                                    "STRING",
                                    "DATE",
                                    "DATETIME",
                                    "INSTANT")
                                .contains(field.logicalType())
                        ? new Field(
                            field.name(),
                            declaredTypes.get(field.name()),
                            field.nullable(),
                            field.length(),
                            field.precision(),
                            field.scale())
                        : field)
            .toList();
    actual =
        actual.stream()
            .map(
                field ->
                    field.logicalType().equals("DATETIME")
                            && "INSTANT".equals(declaredTypes.get(field.name()))
                        ? new Field(
                            field.name(),
                            "INSTANT",
                            field.nullable(),
                            field.length(),
                            field.precision(),
                            field.scale())
                        : field)
            .toList();
    // The configured JSON codec transports timestamps and explicitly registered SQL
    // date-only fields as text. Per-value parsing still validates the calendar date.
    if (sqlTimestampText) {
      Set<String> timestamps = new HashSet<>();
      for (JsonNode field : contract.path("source"))
        if (Set.of("DATETIME", "INSTANT")
                .contains(ValueTypes.type(field.path("physicalType").asText()))
            && Set.of("DATETIME", "INSTANT")
                .contains(declaredTypes.getOrDefault(field.path("name").asText(), "")))
          timestamps.add(field.path("name").asText());
      for (JsonNode field : contract.path("source"))
        if ("DATE".equals(ValueTypes.type(field.path("physicalType").asText()))
            && "DATE".equals(declaredTypes.get(field.path("name").asText()))
            && "DATE".equals(field.path("registeredFormat").asText()))
          timestamps.add(field.path("name").asText());
      actual =
          actual.stream()
              .map(
                  field ->
                      timestamps.contains(field.name()) && "STRING".equals(field.logicalType())
                          ? new Field(
                              field.name(),
                              declaredTypes.get(field.name()),
                              field.nullable(),
                              field.length(),
                              field.precision(),
                              field.scale())
                          : field)
              .toList();
    }
    if (!contract.path("enforceReaderNullability").asBoolean(false)) {
      Map<String, Boolean> nullable = new HashMap<>();
      expected.forEach(field -> nullable.put(field.name(), field.nullable()));
      actual =
          actual.stream()
              .map(
                  field ->
                      new Field(
                          field.name(),
                          field.logicalType(),
                          nullable.getOrDefault(field.name(), field.nullable()),
                          field.length(),
                          field.precision(),
                          field.scale()))
              .toList();
    }
    List<Difference> differences =
        compare(
            expected,
            actual,
            contract.path("allowAdditionalSourceFields").asBoolean(true),
            optional);
    if (!differences.isEmpty())
      throw new MappingException(
          "SCHEMA_DRIFT", differences.getFirst().code() + "：" + differences.getFirst().field());
  }

  static Set<String> jsonTextSources(JsonNode fields) {
    Set<String> names = new HashSet<>();
    for (JsonNode field : fields)
      if (Set.of("JSON", "JSONB").contains(ValueTypes.type(field.path("logicalType").asText()))
          && Set.of("JSON", "JSONB").contains(ValueTypes.type(field.path("physicalType").asText())))
        names.add(field.path("name").asText());
    return Set.copyOf(names);
  }

  static Set<String> timeTextSources(JsonNode fields) {
    Set<String> names = new HashSet<>();
    for (JsonNode field : fields) {
      String physical = field.path("physicalType").asText().trim().toUpperCase(Locale.ROOT);
      if ("TIME".equals(ValueTypes.type(field.path("logicalType").asText()))
          && physical.matches("TIME(?:\\([0-9]+\\))?(?:\\s+WITHOUT\\s+TIME\\s+ZONE)?"))
        names.add(field.path("name").asText());
    }
    return Set.copyOf(names);
  }

  static void requireTimeText(Object value) {
    if (value == null
        || value == ValueTypes.MISSING
        || value instanceof java.time.LocalTime
        || value instanceof java.sql.Time) return;
    if (value instanceof String text) {
      try {
        java.time.LocalTime.parse(text, java.time.format.DateTimeFormatter.ISO_LOCAL_TIME);
        return;
      } catch (java.time.format.DateTimeParseException invalid) {
        /* Preserve the original value in diagnostics. */
      }
    }
    throw new MappingException("DATE_INVALID", "已登记TIME来源字段需要有效的不含日期和时区的时间值");
  }

  static void requireJsonText(Object value) {
    if (value == null || value == ValueTypes.MISSING) return;
    if (!(value instanceof String text))
      throw new MappingException("TYPE_MISMATCH", "已登记JSON来源字段需要有效JSON文本载体");
    RecordBudget.record(text, "JSON来源字段");
    try (var parser = JSON_TEXT.createParser(text)) {
      if (parser.nextToken() == null)
        throw new MappingException("INVALID_JSON", "已登记JSON来源字段不能为空文本");
      parser.skipChildren();
      if (parser.nextToken() != null)
        throw new MappingException("INVALID_JSON", "已登记JSON来源字段包含多个JSON值");
    } catch (StreamConstraintsException tooLarge) {
      throw new MappingException("BUDGET_EXCEEDED", "JSON来源字段超过有界解析限制；原始数据保留");
    } catch (IOException malformed) {
      throw new MappingException("INVALID_JSON", "已登记JSON来源字段不是完整有效的JSON文本");
    }
  }

  public static void prepare(ObjectNode specification) {
    JsonNode contract = specification.path("schemaContract");
    List<Field> target = read(contract.path("target"));
    Map<String, Field> targets = new HashMap<>();
    target.forEach(field -> targets.put(field.name(), field));
    Map<String, String> sourceFormats = formats(contract.path("source")),
        targetFormats = formats(contract.path("target"));
    Map<String, JsonNode> sourcesByName = new HashMap<>(), physicalByName = new HashMap<>();
    contract.path("source").forEach(field -> sourcesByName.put(field.path("name").asText(), field));
    contract
        .path("target")
        .forEach(field -> physicalByName.put(field.path("name").asText(), field));
    for (JsonNode rule : specification.path("rules")) {
      if (!(rule.path("target") instanceof ObjectNode output)) continue;
      String targetName = output.path("name").asText();
      Field physical = targets.get(targetName);
      JsonNode source = sourcesByName.get(rule.path("input").path("name").asText()),
          column = physicalByName.get(targetName);
      boolean direct =
          rule.path("input").path("kind").asText().equals("FIELD") && !rule.hasNonNull("when");
      for (JsonNode step : rule.path("steps"))
        if (!step.path("operator").asText().equals("DIRECT")) direct = false;
      if (direct
          && column != null
          && BinaryValues.largeText(column.path("physicalType").asText())
          && ("BINARY".equals(ValueTypes.type(output.path("logicalType").asText()))
              || Set.of("STRING", "ANY")
                      .contains(ValueTypes.type(output.path("logicalType").asText("ANY")))
                  && (source != null
                          && "BINARY".equals(ValueTypes.type(source.path("logicalType").asText()))
                      || "BINARY"
                          .equals(
                              ValueTypes.type(rule.path("input").path("logicalType").asText()))))) {
        output.put("logicalType", "STRING").put("binaryEncoding", "BASE64");
      }
      String sourceFormat =
          rule.path("input").path("kind").asText().equals("FIELD")
              ? sourceFormats.getOrDefault(rule.path("input").path("name").asText(), "")
              : "";
      String targetFormat = targetFormats.getOrDefault(targetName, "");
      if (!sourceFormat.isBlank() && !targetFormat.isBlank() && !sourceFormat.equals(targetFormat))
        throw new MappingException("REGISTERED_FORMAT_CONFLICT", "来源与目标登记的统一格式不一致：" + targetName);
      String registered = sourceFormat.isBlank() ? targetFormat : sourceFormat;
      output.remove("registeredFormat");
      if (!registered.isBlank()) {
        if (physical != null
            && !physical.logicalType().equals(registered)
            && !(registered.equals("DATE") && physical.logicalType().equals("DATETIME")))
          throw new MappingException(
              "REGISTERED_FORMAT_TARGET_MISMATCH", "目标物理列无法承载登记的统一格式：" + targetName);
        output.put("logicalType", registered).put("registeredFormat", registered);
        // A cached parser's output precision must follow the saved registration too.
        for (JsonNode step : rule.path("steps"))
          if (step.path("operator").asText().equals("DATE_PARSE")
              && step.path("args") instanceof ObjectNode args) args.put("logicalType", registered);
      } else if (physical != null
          && output.path("logicalType").asText().equals("DATE")
          && physical.logicalType().equals("DATETIME"))
        for (JsonNode declared : contract.path("target"))
          if (declared.path("name").asText().equals(physical.name())
              && declared.path("dateContainsTime").asBoolean())
            output.put("logicalType", "DATETIME");
      if (physical == null) continue;
      if (physical.logicalType().equals("DECIMAL")
          && physical.precision() == 0
          && output.path("scale").asInt() == -127) output.put("precision", 0).put("scale", 0);
      if (!output.has("logicalType") || output.path("logicalType").asText().equals("ANY"))
        output.put("logicalType", physical.logicalType());
      if (!output.has("nullable")) output.put("nullable", physical.nullable());
      if (physical.length() > 0 && !output.has("length")) output.put("length", physical.length());
      if (physical.precision() > 0) {
        if (output.has("precision") && output.path("precision").asInt() == 0)
          output.put("precision", physical.precision()).put("scale", physical.scale());
        else {
          if (!output.has("precision")) output.put("precision", physical.precision());
          if (!output.has("scale")) output.put("scale", physical.scale());
        }
      }
    }
    Set<String> millisFields = new HashSet<>();
    for (JsonNode field : contract.path("source"))
      if (field.path("dateContainsTime").asBoolean()
          && ValueTypes.type(field.path("physicalType").asText()).equals("DATE"))
        millisFields.add(field.path("name").asText().toLowerCase(Locale.ROOT));
    for (JsonNode rule : specification.path("rules")) temporalInputUnits(rule, millisFields);
  }

  private static void temporalInputUnits(JsonNode rule, Set<String> millisFields) {
    if (rule.path("input").path("kind").asText().equals("FIELD")
        && millisFields.contains(rule.path("input").path("name").asText().toLowerCase(Locale.ROOT)))
      JdbcTemporalTypes.annotateMillisInput(rule);
    for (String branch : List.of("then", "else"))
      if (rule.has(branch)) temporalInputUnits(rule.path(branch), millisFields);
  }

  private static Map<String, String> formats(JsonNode fields) {
    Map<String, String> formats = new HashMap<>();
    for (JsonNode field : fields) {
      String value = field.path("registeredFormat").asText();
      if (Set.of("DATE", "DATETIME").contains(value))
        formats.put(field.path("name").asText(), value);
    }
    return formats;
  }

  public static void validatePlan(MappingEngine.Plan plan) {
    JsonNode document = plan.document(), contract = document.path("schemaContract");
    Set<String> source = new HashSet<>();
    read(contract.path("source")).forEach(field -> source.add(field.name()));
    Set<String> optional = new HashSet<>();
    for (JsonNode rule : document.path("rules"))
      if (rule.path("sourceOptional").asBoolean()
          && rule.path("input").path("logicalType").isTextual())
        optional.add(rule.path("input").path("name").asText());
    if (contract.path("source").isArray())
      for (String name : plan.sourceFields())
        if (!source.contains(name) && !optional.contains(name))
          throw new MappingException("SCHEMA_FIELD_MISSING", "规则引用的来源字段不属于Schema：" + name);
    Map<String, Field> target = new HashMap<>();
    read(contract.path("target")).forEach(field -> target.put(field.name(), field));
    if (!contract.path("target").isArray()) return;
    Set<String> registeredDates = new HashSet<>();
    for (JsonNode rule : document.path("rules"))
      if (rule.path("target").path("registeredFormat").asText().equals("DATE"))
        registeredDates.add(rule.path("target").path("name").asText());
    for (var output : plan.outputContracts().entrySet()) {
      Field physical = target.get(output.getKey());
      if (physical == null)
        throw new MappingException("TARGET_NOT_FOUND", "规则输出不属于目标Schema：" + output.getKey());
      boolean registeredDate =
          output.getValue().logicalType().equals("DATE")
              && physical.logicalType().equals("DATETIME")
              && registeredDates.contains(output.getKey());
      if (!physical.logicalType().equals("ANY")
          && !physical.logicalType().equals(output.getValue().logicalType())
          && !registeredDate)
        throw new MappingException("TARGET_TYPE_MISMATCH", "规则输出类型与物理目标不一致：" + output.getKey());
      if (!physical.nullable() && output.getValue().nullable())
        throw new MappingException(
            "TARGET_NULLABILITY_MISMATCH", "物理目标非空，规则须配置非空输出：" + output.getKey());
      if (physical.precision() > 0
          && (physical.precision() != output.getValue().precision()
              || physical.scale() != output.getValue().scale()))
        throw new MappingException(
            "TARGET_PRECISION_MISMATCH", "规则小数精度与物理目标不一致：" + output.getKey());
    }
    for (JsonNode physical : contract.path("target")) {
      String name = physical.path("name").asText();
      if (!physical.path("nullable").asBoolean(true)
          && !physical.path("hasDefault").asBoolean()
          && !plan.outputFields().contains(name)
          && !(plan.passthrough() && source.contains(name) && !plan.excludes().contains(name)))
        throw new MappingException("TARGET_REQUIRED", "非空目标字段缺少赋值：" + name);
    }
  }
}
