package com.linewell.lite.security;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.context.SaHolder;
import com.linewell.lite.Databases;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.ssssssss.magicapi.core.context.MagicUser;
import org.ssssssss.magicapi.core.exception.MagicLoginException;
import org.ssssssss.magicapi.core.interceptor.AuthorizationInterceptor;

/** Connect the native Magic editor login to the existing Lite account and session. */
@Component
public final class LiteMagicAuthorization implements AuthorizationInterceptor {
  private static final String REQUEST_USER = LiteMagicAuthorization.class.getName() + ".requestUser";
  private final Databases database;

  public LiteMagicAuthorization(Databases database) { this.database = database; }

  @Override public boolean requireLogin() { return true; }

  private Map<String, Object> account(String column, String value, boolean password) throws MagicLoginException {
    var rows = database.jdbc.queryForList("SELECT u.id,u.user_name" + (password ? ",u.password" : "")
        + " FROM rm_user_t u WHERE u." + column + "=? AND u.deleted=0 AND u.status=0"
        + " AND EXISTS (SELECT 1 FROM rm_user_role_rela_t ur JOIN rm_role_t r ON r.id=ur.role_id"
        + " WHERE ur.user_id=u.id AND r.app_id='LITE' AND r.deleted=0 AND r.status=0 AND r.code_num IN ('ROOT','ADMIN'))", value);
    if (rows.size() != 1) throw new MagicLoginException("账号未登录或没有编辑权限");
    return rows.getFirst();
  }

  @Override public MagicUser login(String username, String password) throws MagicLoginException {
    if (username == null || username.length() > 80 || password == null || password.length() > 1024)
      throw new MagicLoginException("用户名或密码错误");
    var user = account("user_name", username.trim(), true);
    if (!Passwords.matches(password, (String) user.get("password")))
      throw new MagicLoginException("用户名或密码错误");
    StpUtil.login(user.get("id").toString());
    StpUtil.getTokenSession().set("appId", "LITE");
    var editor = new MagicUser(user.get("id").toString(), user.get("user_name").toString(),
        StpUtil.getTokenValue(), StpUtil.getTokenTimeout());
    SaHolder.getStorage().set(REQUEST_USER, editor);
    return editor;
  }

  @Override public MagicUser getUserByToken(String token) throws MagicLoginException {
    String value = token == null || token.isBlank() ? StpUtil.getTokenValue() : token;
    // The SDK checks the same authenticated actor for every tree entry. Resolve
    // that actor once per HTTP request; resource iteration performs no account reads.
    if (SaHolder.getStorage().get(REQUEST_USER) instanceof MagicUser verified
        && verified.getToken().equals(value)) return verified;
    Object id = value == null ? null : StpUtil.getLoginIdByToken(value);
    if (id == null) throw new MagicLoginException("登录已失效，请重新登录");
    var user = account("id", id.toString(), false);
    var editor = new MagicUser(id.toString(), user.get("user_name").toString(), value, StpUtil.getTokenTimeout(value));
    SaHolder.getStorage().set(REQUEST_USER, editor);
    return editor;
  }

  @Override public void logout(String token) {
    SaHolder.getStorage().delete(REQUEST_USER);
    if (token != null && !token.isBlank()) StpUtil.logoutByTokenValue(token);
  }
}
