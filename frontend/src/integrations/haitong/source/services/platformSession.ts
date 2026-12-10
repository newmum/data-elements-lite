import { reportRandomId } from '../report/core/browserId';
import { getBridgeToken,getSessionRevision,setBridgeToken,waitForToken } from '../nifi/api/bridgeSession';
import {sourcePlatformBaseUrl,sourcePlatformHomeUrl,haitongLoginUrl,appDocumentPath} from './platformLocation';
import { deploymentHome, deploymentLanding, standaloneDeployment } from '../app/deployment';

/** A trusted platform credential changed: stop this request and rebuild the standalone workspace. */
export function reconcilePlatformSessionToken(token:string,expectedRevision=getSessionRevision()):boolean {
  if(expectedRevision!==getSessionRevision())return false;
  const current=getBridgeToken();
  if(window.parent!==window&&current!==token)return false;
  if(current&&current!==token){
    // Embedded integrations retain their explicit parent INIT/SET_TOKEN identity.
    if(window.parent===window)setBridgeToken(token||null);
    return false;
  }
  return true;
}

/** Authentication and tenant authorization remain owned by the shared backend. */
export function getPortalBaseUrl(): URL {
  const portalEnv = import.meta.env ?? {};
  return sourcePlatformBaseUrl(window.location.href,portalEnv.VITE_SOURCE_PLATFORM_HOME_URL,portalEnv.DEV);
}

/** Deployment mode selects the home application; the login method only selects the session. */
export function getPlatformHomeUrl(): string {
  if (standaloneDeployment) return new URL(`#${deploymentLanding || deploymentHome}`, window.location.href).href;
  return sourcePlatformHomeUrl(getPortalBaseUrl().href);
}

/** Direct access has its own login page; an iframe still uses its parent INIT. */
export function getPlatformLoginUrl(): string {
  return haitongLoginUrl(window.location.href);
}

const LOGIN_REDIRECT_KEY = 'haitong:platform-login-redirect';
let loginRedirectPending = false;

/** Avoid a redirect loop if the platform sends us straight back with the same invalid session. */
export function redirectToPlatformLogin(): boolean {
  if (loginRedirectPending || window.parent !== window) return false;
  try {
    const previous = JSON.parse(sessionStorage.getItem(LOGIN_REDIRECT_KEY) || 'null') as { at?: number } | null;
    if (previous && Date.now() - Number(previous.at) < 60_000) return false;
    sessionStorage.setItem(LOGIN_REDIRECT_KEY, JSON.stringify({ at: Date.now() }));
  } catch { /* Storage may be disabled; the in-memory guard still prevents repeated redirects. */ }
  loginRedirectPending = true;
  const loginUrl = getPlatformLoginUrl();
  setBridgeToken(null);
  window.location.replace(loginUrl);
  return true;
}

/** Match the source platform's optional deployment namespace without copying credentials. */
function platformStorageKey(key: string): string {
  const prefix = ((import.meta.env ?? {}).VITE_SOURCE_PLATFORM_STORAGE_PREFIX || '').trim();
  return prefix ? `data-elements:${prefix}:${key}` : key;
}

function nativeLoginActive():boolean{
  try{return sessionStorage.getItem('haitong:local-login')==='true';}catch{return false;}
}

/** Persist only the existing backend token, in the same optional namespace as the platform. */
export function acceptHaitongLogin(token:string):void{
  if(window.parent!==window)throw new Error('嵌入画布请使用原系统登录');
  if(!token.trim())throw new Error('登录服务未返回有效会话');
  localStorage.removeItem(platformStorageKey('token'));
  localStorage.removeItem(platformStorageKey('remember_me'));
  sessionStorage.setItem(platformStorageKey('token'),JSON.stringify(token));
  sessionStorage.setItem('haitong:local-login','true');
  sessionStorage.removeItem('haitong:platform-bridge');
  sessionStorage.removeItem(LOGIN_REDIRECT_KEY);
  loginRedirectPending=false;
  setBridgeToken(token);
}

/** Cross-origin platform hand-off is optional, never a dependency of direct login. */
function usePlatformBridge(portal:URL):boolean{
  if(nativeLoginActive()||window.location.hash?.startsWith('#/login'))return false;
  try{
    const referrer=typeof document==='undefined'?'':document.referrer;
    const source=referrer?new URL(referrer):undefined;
    const base=appDocumentPath(portal.pathname);
    if(source?.origin===portal.origin&&(base==='/'||appDocumentPath(source.pathname)===base)){
      sessionStorage.setItem('haitong:platform-bridge','true');
    }
    return sessionStorage.getItem('haitong:platform-bridge')==='true';
  }catch{return false;}
}

function sameOriginToken(): string {
  try {
    const remember = localStorage.getItem(platformStorageKey('remember_me')) === 'true';
    const raw = (remember ? localStorage : sessionStorage).getItem(platformStorageKey('token')) || '';
    if (!raw) return '';
    try {
      const parsed: unknown = JSON.parse(raw);
      return typeof parsed === 'string' ? parsed.trim() : '';
    } catch {
      return raw.trim();
    }
  } catch {
    return '';
  }
}

let bridge: Promise<HTMLIFrameElement> | undefined;
let loggingOut: Promise<void> | undefined;

function platformBridge(portal: URL): Promise<HTMLIFrameElement> {
  if (!bridge) bridge = new Promise((resolve, reject) => {
    const frame = document.createElement('iframe');
    frame.hidden = true;
    frame.title = '数据中台登录态同步';
    frame.referrerPolicy = 'no-referrer';
    const timeout = window.setTimeout(() => {
      frame.remove();
      bridge = undefined;
      reject(new Error('无法连接数据中台会话，请检查平台地址后重试'));
    }, 10_000);
    frame.onload = () => { window.clearTimeout(timeout); resolve(frame); };
    frame.src = new URL('capability-session.html', portal).href;
    document.body.appendChild(frame);
  });
  return bridge;
}

/** Request the current platform token through its existing exact-origin bridge. */
export async function getPlatformSessionToken(): Promise<string> {
  if (loggingOut) { await loggingOut; throw new Error('正在退出登录'); }
  // An embedded canvas belongs to its authenticated parent INIT, not another tab's storage.
  if (window.parent !== window) return waitForToken();
  const localToken=sameOriginToken();
  if(localToken||nativeLoginActive())return localToken;
  const portal = getPortalBaseUrl();
  if (portal.origin === window.location.origin||!usePlatformBridge(portal)) return '';
  const frame = await platformBridge(portal);
  return new Promise((resolve, reject) => {
    const nonce = reportRandomId();
    const dispose = () => {
      window.clearTimeout(timeout);
      window.removeEventListener('message', receive);
    };
    const receive = (event: MessageEvent) => {
      if (event.origin !== portal.origin || event.source !== frame.contentWindow ||
          event.data?.type !== 'data-elements:session-response' || event.data.nonce !== nonce) return;
      dispose();
      resolve(typeof event.data.token === 'string' ? event.data.token.trim() : '');
    };
    const timeout = window.setTimeout(() => {
      dispose();
      frame.remove();
      bridge = undefined;
      reject(new Error('平台会话同步失败，请返回数据中台登录后重试'));
    }, 8_000);
    window.addEventListener('message', receive);
    frame.contentWindow?.postMessage({ type: 'data-elements:session-request', nonce }, portal.origin);
  });
}

/** Ask the platform to invalidate the shared server session, then return to its login page. */
export function logoutPlatformSession(): Promise<void> {
  if (loggingOut) return loggingOut;
  loggingOut = (async () => {
    const portal = getPortalBaseUrl();
    if (window.parent===window && (nativeLoginActive() || portal.origin === window.location.origin)) {
      const env=import.meta.env??{};
      const base=(env.VITE_DATA_ELEMENTS_API_BASE_URL||(env.DEV?'/dev-api':'/prod-api')).replace(/\/$/,'');
      const response = await fetch(`${base}/portal/sso/auth/logout`, { method: 'POST', headers: { token: sameOriginToken() } });
      const result = await response.json();
      if (!response.ok || ![0, 200].includes(Number(result.code))) throw new Error(result.message || '退出登录失败，请重试');
      for (const storage of [localStorage, sessionStorage]) {
        storage.removeItem(platformStorageKey('token'));
        storage.removeItem(platformStorageKey('remember_me'));
      }
      sessionStorage.removeItem(LOGIN_REDIRECT_KEY);
      sessionStorage.removeItem('haitong:local-login');
      sessionStorage.removeItem('haitong:platform-bridge');
      setBridgeToken(null);
      window.location.replace(getPlatformLoginUrl());
      return;
    }
    const frame = await platformBridge(portal);
    await new Promise<void>((resolve, reject) => {
      const nonce = reportRandomId();
      const dispose = () => { window.clearTimeout(timeout); window.removeEventListener('message', receive); };
      const receive = (event: MessageEvent) => {
        if (event.origin !== portal.origin || event.source !== frame.contentWindow ||
            event.data?.type !== 'data-elements:logout-response' || event.data.nonce !== nonce) return;
        dispose();
        if (event.data.success === true) resolve();
        else reject(new Error(event.data.message || '退出登录失败，请重试'));
      };
      const timeout = window.setTimeout(() => { dispose(); frame.remove(); bridge = undefined; reject(new Error('退出登录服务响应超时，请重试')); }, 30_000);
      window.addEventListener('message', receive);
      frame.contentWindow?.postMessage({ type: 'data-elements:logout-request', nonce }, portal.origin);
    });
    setBridgeToken(null);
    window.location.replace(getPlatformLoginUrl());
  })().catch(error => { loggingOut = undefined; throw error; });
  return loggingOut;
}

let latestSync: Promise<void> | undefined;

/** Keep the original NiFi request client in step with the platform session. */
export async function syncNifiPlatformSession(): Promise<void> {
  // Embedded integrations keep their existing INIT/SET_TOKEN contract.
  if (window.parent !== window) return;
  const request: Promise<void> = getPlatformSessionToken().then(
    token => {
      // A page-level caller may arrive while the shell is refreshing the session.
      // Wait for the current refresh before it decides whether to redirect to login.
      if (latestSync !== request) return latestSync;
      setBridgeToken(token || null);
    },
    error => {
      if (latestSync !== request) return latestSync;
      setBridgeToken(null);
      throw error;
    },
  );
  latestSync = request;
  return request;
}

export function startPlatformSessionSync(): () => void {
  if (window.parent !== window) return () => {};
  const refresh = () => { void syncNifiPlatformSession().catch(() => { /* Requests display their own session error. */ }); };
  const onVisible = () => { if (document.visibilityState === 'visible') refresh(); };
  refresh();
  window.addEventListener('focus', refresh);
  document.addEventListener('visibilitychange', onVisible);
  return () => {
    window.removeEventListener('focus', refresh);
    document.removeEventListener('visibilitychange', onVisible);
  };
}
