import request from "@/utils/request";
import { useSettingStore } from "@/store";
const AUTH_BASE_URL = "/portal/sso/auth";

const AuthAPI = {
  /** 登录接口*/
  login(data: LoginFormData) {
    const formData = {
      // 表单/历史缓存的运行时类型不一定与 TS 类型一致，账号只按文本发送。
      account: String(data.username ?? "").trim(),
      password: data.password,
      appId: useSettingStore().appId,
    };
    return request<any, LoginResult>({
      url: `${AUTH_BASE_URL}/login`,
      method: "post",
      data: formData,
    });
  },

  /** 退出登录接口 */
  logout() {
    return request({
      url: `${AUTH_BASE_URL}/logout`,
      method: "post",
    });
  },

  /** SSO 统一认证登录 GET 请求，通过 ticket 或 code 参数认证 */
  ssoLogin(params: { ticket?: string; code?: string }) {
    return request<any, { token: string }>({
      url: `${AUTH_BASE_URL}/redeem`,
      method: "get",
      params,
    });
  },
};

export default AuthAPI;

/** 登录表单数据 */
export interface LoginFormData {
  /** 用户名 */
  username: string;
  /** 密码 */
  password: string;
  /** 验证码缓存key */
  captchaKey: string;
  /** 验证码 */
  captchaCode: string;
  /** 记住我 */
  rememberMe: boolean;
}

/** 登录响应 */
export interface LoginResult {
  /** 访问令牌 */
  token: string;
  /** 登录首页 */
  url: string;
}

/** 验证码信息 */
export interface CaptchaInfo {
  /** 验证码缓存key */
  captchaKey: string;
  /** 验证码图片Base64字符串 */
  captchaBase64: string;
}
