import {signalCanvasSelectionChange} from './bridgeSession';

type CanvasSelection = {pipelineId?: string | null; tid?: string | null; accessTaskId?: string | null};
let current: CanvasSelection = {};
const identifier = (value?: string | null) => value?.trim() || null;

/** The Vue host selects the saved task directly; selection never supplies authorization. */
export function setCanvasSelection(selection: CanvasSelection) {
  current = {
    pipelineId: identifier(selection.pipelineId), tid: identifier(selection.tid),
    accessTaskId: identifier(selection.accessTaskId),
  };
  signalCanvasSelectionChange();
}
export function getTid(): string | null { return current.tid ?? null; }
export function getAccessTaskId(): string | null { return current.accessTaskId ?? null; }
export function getPipelineId(): string | null { return current.pipelineId ?? null; }

type HostUser = {orgPath?: string; roles?: string[]};
const hostUser = () => (window as Window & {$user?: HostUser}).$user;
export function getOrgPath(): string | null { return hostUser()?.orgPath || null; }
export function getIsAdmin(): boolean { return hostUser()?.roles?.some(role => ['ROOT', 'ADMIN'].includes(role)) ?? false; }

export function requestIntegratedCanvasClose() {
  window.dispatchEvent(new CustomEvent('haitong:nifi-close-requested'));
}
