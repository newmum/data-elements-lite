package com.linewell.lite;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class Inputs {
  private Inputs() {}

  public static String id() {
    return UUID.randomUUID().toString();
  }

  public static String text(JsonNode node, String key, int max, boolean required) {
    JsonNode value = node.path(key);
    if (!value.isMissingNode() && !value.isNull() && !value.isTextual())
      throw ApiFailure.bad(key + " 须为文本");
    String result = value.asText("").strip();
    if (result.length() > max || (required && result.isEmpty()) || result.indexOf('\0') >= 0)
      throw ApiFailure.bad(key + " 不正确");
    return result;
  }

  public static int positive(int value, int max, String label) {
    if (value < 1 || value > max) throw ApiFailure.bad(label + " 超出范围");
    return value;
  }

  public static String identifier(String name) {
    if (name == null
        || name.isBlank()
        || name.length() > 128
        || name.chars().anyMatch(c -> Character.isISOControl(c))
        || name.contains("${")
        || name.contains("#{")) throw ApiFailure.bad("数据库标识符不正确");
    return name;
  }

  public static List<String> ids(JsonNode value, int max) {
    if (!value.isArray() || value.isEmpty() || value.size() > max)
      throw ApiFailure.bad("请选择 1 至 " + max + " 项");
    List<String> values = new ArrayList<>();
    for (JsonNode item : value) {
      if (!item.isTextual()
          || item.asText().length() > 64
          || item.asText().isBlank()
          || values.contains(item.asText())) throw ApiFailure.bad("标识为空、重复或超长");
      values.add(item.asText());
    }
    return values;
  }

  public static String marks(int count) {
    if (count < 1 || count > 100) throw new IllegalArgumentException("Batch size");
    return String.join(",", java.util.Collections.nCopies(count, "?"));
  }

  public static List<String> identifiers(JsonNode value, int max) {
    if (!value.isArray() || value.isEmpty() || value.size() > max)
      throw ApiFailure.bad("请选择 1 至 " + max + " 项");
    var result = new ArrayList<String>();
    for (var item : value) {
      if (!item.isTextual()) throw ApiFailure.bad("标识符须为文本");
      String name = identifier(item.asText());
      if (result.contains(name)) throw ApiFailure.bad("标识符重复");
      result.add(name);
    }
    return result;
  }

  public static String like(String value) {
    return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }
}
