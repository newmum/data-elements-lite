// 应用初始化在 mock 拦截器就绪后执行，避免首批设置和路由请求访问真实服务。
import { createApp } from "vue";
import App from "./App.vue";
import setupPlugins from "@/plugins";
import { useUserStoreHook } from "./store/modules/user-store";
import { AuthStorage } from "./utils/auth";

// Element Plus 基础样式（先加载，后用自定义主题覆盖）
import "element-plus/theme-chalk/index.css";
// 主题样式（自定义覆盖）
import "@/styles/index.scss";
import "uno.css";

// 过渡动画
import "animate.css";

import ElementPlus from "element-plus";

// Older copied links can retain a boolean as the document path. Keep the hash
// route and query while returning those links to this frontend's root entry.
if (/^\/true\/?$/.test(window.location.pathname)) {
  window.history.replaceState(window.history.state, "", `/${window.location.search}${window.location.hash}`);
}

declare global {
  interface Window {
    /** Low-code global navigation reads this value when opening the 祺智 suite. */
    __DATA_ELEMENTS_QIZHI_BASE_URL__?: string;
    __DATA_ELEMENTS_WANXIANG_BASE_URL__?: string;
    __DATA_ELEMENTS_HAITONG_BASE_URL__?: string;
    __DATA_ELEMENTS_SEARCH_BASE_URL__?: string;
    __DATA_ELEMENTS_IDAAS_BASE_URL__?: string;
    __DATA_ELEMENTS_FENGCHI_BASE_URL__?: string;
    __DATA_ELEMENTS_GET_PLATFORM_TOKEN__?: () => string;
  }
}

// Low-code bundles cannot read Vite's build-time environment directly. Publish
// the same addresses used by login recovery and the exact-origin session bridge.
// Low-code cannot read Vite's storage namespace; use the host's current session.
window.__DATA_ELEMENTS_GET_PLATFORM_TOKEN__ = () => AuthStorage.getAccessToken();

const app = createApp(App);

// 注册 Element Plus
app.use(ElementPlus);
// 注册插件
app.use(setupPlugins);
app.mount("#app");

// Capability-center logout is a framework event, not a feature-page action.
window.addEventListener("data-elements:platform-logout", () => {
  void useUserStoreHook()
    .resetAllState()
    .then(() => {
      window.location.replace(`${import.meta.env.BASE_URL}#/login`);
    });
});
