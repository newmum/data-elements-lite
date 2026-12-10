package com.linewell.lite;

import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiErrors {
  @ExceptionHandler(ApiFailure.class)
  ResponseEntity<?> expected(ApiFailure failure) {
    return response(failure.status, failure.getMessage());
  }

  @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
  ResponseEntity<?> bad(Exception failure) {
    return response(400, "请求参数格式不正确");
  }

  @ExceptionHandler(DuplicateKeyException.class)
  ResponseEntity<?> duplicate(Exception failure) {
    return response(409, "名称或编码已存在，请刷新后重试");
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<?> unexpected(Exception failure) {
    String trace = UUID.randomUUID().toString();
    System.getLogger(getClass().getName())
        .log(
            System.Logger.Level.ERROR,
            "Request failed [{0}]: {1}",
            trace,
            failure.getClass().getSimpleName());
    return ResponseEntity.status(500)
        .body(Map.of("message", "操作失败，请联系管理员并提供追踪编号", "traceId", trace));
  }

  private ResponseEntity<?> response(int code, String message) {
    return ResponseEntity.status(code).body(Map.of("message", message));
  }
}
