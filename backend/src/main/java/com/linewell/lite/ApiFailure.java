package com.linewell.lite;

public final class ApiFailure extends RuntimeException {
  public final int status;

  public ApiFailure(int status, String message) {
    super(message);
    this.status = status;
  }

  public static ApiFailure bad(String message) {
    return new ApiFailure(400, message);
  }

  public static ApiFailure missing() {
    return new ApiFailure(404, "记录不存在或没有访问权限");
  }

  public static ApiFailure conflict(String message) {
    return new ApiFailure(409, message);
  }
}
