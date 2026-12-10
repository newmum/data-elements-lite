import {AuthStorage} from '@/utils/auth';
import {useUserStoreHook} from '@/store/modules/user-store';
import {getBridgeToken, getSessionRevision, setBridgeToken} from '../nifi/api/bridgeSession';

/** The embedded editor uses its host's session; it has no separate login or platform bridge. */
export async function getPlatformSessionToken(): Promise<string> {
  return AuthStorage.getAccessToken();
}

export function reconcilePlatformSessionToken(token: string, expectedRevision = getSessionRevision()): boolean {
  return expectedRevision === getSessionRevision() && token === getBridgeToken()
    && token === AuthStorage.getAccessToken();
}

let loginRedirectPending = false;
export function redirectToPlatformLogin(): boolean {
  if (loginRedirectPending) return false;
  loginRedirectPending = true;
  const route = window.location.hash.slice(1) || '/';
  const login = new URL('./', window.location.href);
  login.hash = '/login?redirect=' + encodeURIComponent(route);
  setBridgeToken(null);
  void useUserStoreHook().resetAllState().finally(() => window.location.replace(login.href));
  return true;
}
