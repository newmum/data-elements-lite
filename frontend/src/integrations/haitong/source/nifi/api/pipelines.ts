import axios from 'axios';
import { useEffect } from 'react';
import { subscribeRuntimeStatus } from './runtimeStatusStream';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { apiClient as api, BACKGROUND_REQUEST_OPTIONS } from './client';
import { hiveMetadataConfigError, normalizeProbeResponse, requireListResponse } from './response';
import type { CanvasDsl } from '@haitong/types/dsl';
import { getTid } from './iframeBridge';
import { getBridgeToken, getSessionRevision, useSessionRevision, useTokenReady, waitForToken } from './bridgeSession';
import { isPlatformAuthenticationFailure } from '../../api/platformApi';
import { redirectToPlatformLogin } from '../../services/platformSession';
import { acceptDeploymentResult } from '../utils/deploymentCache';
import type { TaskChain } from '../types/taskChain';
import { useCanvasStore } from '../stores/canvasStore';
import { sameDesignDsl, preservesIncrementalFields } from '../utils/pipelineVersion';
import { withHiveHdfsMergeDefaults } from '../utils/hiveSinkPolicy';
import { useTaskChainStore } from '../stores/taskChainStore';
import { useErrorPanelStore } from '../stores/errorPanelStore';
import { flowActionFailure, type FlowAction } from '../utils/flowActionFailure';
import { recoverDeployment, uncertainDeployment } from '../utils/deploymentRecovery';

async function performFlowAction<T>(id: string | null, action: FlowAction, execute: () => Promise<T>): Promise<T> {
  const revision = getSessionRevision();
  try {
    const result = await execute();
    if (revision === getSessionRevision()) useErrorPanelStore.getState().clearFailures(id, action);
    return result;
  } catch (error) {
    if (revision === getSessionRevision()) useErrorPanelStore.getState().record(id, action, flowActionFailure(error, action),
      useCanvasStore.getState().currentPipelineId === id);
    throw error;
  }
}

function requireEditableTask(id?: string) {
  const selectedId = id || useCanvasStore.getState().currentPipelineId;
  const chain = useTaskChainStore.getState().chain;
  if (chain?.readOnly && chain.selectedPipelineId === selectedId) {
    throw new Error('当前任务仅可查看已保存画布，请先修复任务关联并重新打开');
  }
}

/** One bounded, authorized read contains every related design; no per-task loading loop. */
export async function fetchTaskChain(selection: { accessTaskId?: string; pipelineId?: string }): Promise<TaskChain> {
  const path = selection.accessTaskId ? '/flow/chain/task' : `/flow/chain/flow?id=${encodeURIComponent(selection.pipelineId ?? '')}`;
  return (await api.get<TaskChain>(path, { params: selection.accessTaskId ? { accessTaskId: selection.accessTaskId } : undefined })).data;
}

export async function fetchTaskChainNative(accessTaskId: string): Promise<TaskChain> {
  return (await api.get<TaskChain>('/flow/chain/native', { params: { accessTaskId } })).data;
}

export type PipelineStatus =
  | 'DRAFT'
  | 'SAVED'
  | 'DEPLOYING'
  | 'RUNNING'
  | 'STOPPING'
  | 'STOPPED'
  | 'DEPLOY_FAILED'
  | 'RUN_ERROR'
  | 'WAITING_AUTHORIZATION';

export type ErrorLevel = 'ERROR' | 'WARNING';
export type ErrorPhase = 'VALIDATION' | 'DEPLOYMENT' | 'RUNTIME';

export interface FlowError {
  id: string;
  level: ErrorLevel;
  phase: ErrorPhase;
  nodeId?: string | null;
  nodeLabel?: string | null;
  fieldKey?: string | null;
  message: string;
  detail?: string | null;
  suggestion?: string | null;
  occurredAt: string; // ISO instant
}

export interface FlowStatusPayload {
  runtimeRevision?: string;
  runtimeLabel?: string;
  runtimeFresh?: boolean;
  runtimeState?: string;
  runtimeObservedAt?: number;
  runtimeMessage?: string;
  id: string;
  name: string;
  status: PipelineStatus;
  deployed: boolean;
  processGroupId?: string | null;
  lastDeployedHash?: string | null;
  currentHash?: string | null;
  lastDeployedAt?: number | null;
  lastStoppedAt?: number | null;
  errors: FlowError[];
  nifiStatus?: any;
  nifiStatusError?: string;
  nodeMapping?: {
    candidate?: { processGroupId: string; designHash: string };
    primaryProcessorIds?: Record<string, string>;
    processorIdToCanvasNode?: Record<string, string>;
    edgeProcessorEndpoints?: Record<string, {
      sourceProcessorId?: string;
      targetProcessorId?: string;
      connectionId?: string;
    }>;
  } | null;
}

export interface PipelineSummary {
  id: string;
  name: string;
  description?: string | null;
  createdAt?: number | null;
  updatedAt?: number | null;
  nodeCount?: number;
  nifiProcessGroupId?: string | null;
}

export interface PipelineRuntimeSummary {
  seq: number;
  id: string;
  taskName: string;
  currentStatus?: PipelineStatus;
  processGroupId?: string | null;
  latestRunTime?: number | null;
  endTime?: number | null;
  executionTimeMs?: number | null;
  scheduleFrequency?: string | null;
  syncMode?: string | null;
  sourceDatabase?: string | null;
  sourceTables?: string | null;
  targetDatabase?: string | null;
  targetTable?: string | null;
  sourceNodeName?: string | null;
  targetNodeName?: string | null;
  activeThreads?: number;
  queuedCount?: number;
  queued?: string | null;
  inputCount?: number;
  outputCount?: number;
  bytesRead?: string | null;
  bytesWritten?: string | null;
  bytesSent?: string | null;
  running?: boolean;
  nifiStatusError?: string | null;
}

export interface Pipeline {
  designHash?: string;
  id: string;
  name: string;
  description?: string | null;
  createdAt?: number | null;
  updatedAt?: number | null;
  dsl: CanvasDsl;
  nodeMapping?: FlowStatusPayload['nodeMapping'];
  nifiProcessGroupId?: string | null;
  status?: PipelineStatus;
  lastDeployedHash?: string | null;
  lastDeployedAt?: number | null;
}

export interface DeploymentResult {
  retainedStoppedGroups?: string[];
  pipeline?: Pipeline;
  processGroupId?: string;
  started?: boolean;
  mode?: string;
}

const KEY = ['pipelines'] as const;

export function usePipelinePage(page:number,size:number,sort:{sortField?:string;sortDir?:string}={},keyword='') {
  const tokenReady=useTokenReady(),sessionRevision=useSessionRevision();
  return useQuery({enabled:tokenReady,queryKey:[...KEY,'page',sessionRevision,page,size,sort,keyword],queryFn:async({signal})=>{
    const result=(await api.get<{list:PipelineSummary[];total:number}>('/flow/manage/page',{params:{page,size,...sort,...(keyword?{q:keyword}:{})},signal})).data;
    if(!Array.isArray(result.list)||!Number.isFinite(result.total))throw new Error('流程分页响应不完整');
    return result;
  }});
}
export function usePipelineList(enabled = true) {
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  return useQuery({
    enabled: tokenReady && enabled,
    queryKey: [...KEY, sessionRevision],
    queryFn: async () => requireListResponse<PipelineSummary>((await api.get<unknown>('/flow/manage/list')).data, '流程列表'),
  });
}

export function usePipelineRuntimeList() {
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  return useQuery({
    enabled: tokenReady,
    queryKey: ['pipeline-runtime-list', sessionRevision],
    queryFn: async () => requireListResponse<PipelineRuntimeSummary>((await api.get<unknown>('/run/state/list')).data, '流程运行列表'),
  });
}

export function usePipeline(id: string | null, allowNetwork = true) {
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  return useQuery({
    enabled: tokenReady && !!id && allowNetwork,
    queryKey: ['pipeline', id, sessionRevision],
    queryFn: async ({ signal }) => {
      // Task-chain reads seed this exact query with the authorized saved design.
      // Do not revisit the legacy detail route when selecting or focusing a related task.
      if (!allowNetwork) throw new Error('关联任务设计由只读链路快照提供，请重新打开画布刷新');
      return (await api.get<Pipeline>(`/flow/manage/detail?id=${encodeURIComponent(id ?? '')}`, { signal })).data;
    },
    staleTime: allowNetwork ? 5_000 : Infinity,
    refetchOnMount: allowNetwork,
    refetchOnWindowFocus: allowNetwork,
    refetchOnReconnect: allowNetwork,
  });
}

export function useSavePipeline() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (p: Partial<Pipeline> & { name: string; dsl: CanvasDsl; copy?: boolean }) => {
      requireEditableTask(p.id);
      return performFlowAction(p.id ?? useCanvasStore.getState().currentPipelineId, 'save', async () => {
        const revision = getSessionRevision();
        const dsl = withHiveHdfsMergeDefaults(p.dsl);
        if (p.id) {
          const stored = qc.getQueryData<Pipeline>(['pipeline', p.id, revision]);
          if (stored && stored.name === p.name && sameDesignDsl(stored.dsl, dsl)) return stored;
          const saved = (await api.post<Pipeline>(`/flow/manage/save?id=${encodeURIComponent(p.id)}`, { ...p, dsl }, {
            params: stored?.designHash ? { expectedDesignHash: stored.designHash }
              : stored?.updatedAt ? { expectedUpdatedAt: stored.updatedAt } : undefined,
          })).data;
          if (revision !== getSessionRevision()) throw new Error('登录会话已切换，请重新打开画布');
          if (!preservesIncrementalFields(dsl, saved.dsl)) throw new Error('保存响应改变了主增量字段，画布配置已保留，请核对后端版本后重试');
          return saved;
        }
        const saved = (await api.post<Pipeline>('/flow/manage/create', { ...p, dsl }, {
          params: p.copy ? undefined : { catalogTid: getTid() || undefined },
        })).data;
        if (revision !== getSessionRevision()) throw new Error('登录会话已切换，请重新打开画布');
        if (!preservesIncrementalFields(dsl, saved.dsl)) throw new Error('保存响应改变了主增量字段，画布配置已保留，请核对后端版本后重试');
        return saved;
      });
    },
    onSuccess: async (data, submitted) => {
      const revision = getSessionRevision();
      await qc.cancelQueries({ queryKey: ['pipeline', data.id, revision] });
      if (revision !== getSessionRevision()) return;
      const canvas = useCanvasStore.getState();
      if (submitted.id && canvas.currentPipelineId === submitted.id) canvas.acceptDeployment(submitted.dsl, data.dsl);
      qc.setQueryData(['pipeline', data.id, revision], data);
      void qc.invalidateQueries({ queryKey: [...KEY, revision] });
    },
  });
}

export function useDeletePipeline() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => {
      requireEditableTask(id);
      await api.post(`/flow/manage/delete?id=${encodeURIComponent(id)}`, undefined, BACKGROUND_REQUEST_OPTIONS);
      return id;
    },
    onSuccess: (id) => {
      qc.removeQueries({ queryKey: ['pipeline', id] });
      qc.removeQueries({ queryKey: ['task-chain', id] });
      return qc.invalidateQueries({ queryKey: KEY });
    },
  });
}

export function useDeployPipeline() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, catalogTid, preserveExisting = true, forceRebuild = false, discardQueueFor }: {
      id: string; catalogTid?: string | null; preserveExisting?: boolean; forceRebuild?: boolean; discardQueueFor?: string;
    }) => {
      requireEditableTask(id);
      return performFlowAction(id, 'deploy', async () => {
        const revision = getSessionRevision();
        const before = (await api.get<Pipeline>(`/flow/manage/detail?id=${encodeURIComponent(id)}`, BACKGROUND_REQUEST_OPTIONS)).data;
        if (revision !== getSessionRevision()) throw new Error('登录会话已切换，请重新打开流程后部署');
        let result: DeploymentResult | undefined;
        try {
          result = (await api.post<DeploymentResult>(`/run/life/deploy?id=${encodeURIComponent(id)}`, {
            catalogTid, preserveExisting, forceRebuild,
          }, { ...BACKGROUND_REQUEST_OPTIONS, timeout: 300_000, params: discardQueueFor ? { discardQueueFor } : undefined })).data;
        } catch (error) {
          if (!uncertainDeployment(error)) throw error;
          result = await recoverDeployment(before,
            async () => (await api.get<Pipeline>(`/flow/manage/detail?id=${encodeURIComponent(id)}`, BACKGROUND_REQUEST_OPTIONS)).data,
            () => revision === getSessionRevision(), () => new Promise(resolve => setTimeout(resolve, 2000)));
          if (!result) throw error;
        }
        if (!result || result.pipeline?.id !== id) {
          throw Object.assign(new Error('部署接口未返回有效的流程结果，请刷新状态确认执行结果'), { payload: result });
        }
        return result;
      });
    },
    onSuccess: async (data, { id }) => {
      const revision = getSessionRevision();
      await acceptDeploymentResult(qc, data, id, revision, () => revision === getSessionRevision());
    },
    onError: (_, { id }) => {
      qc.invalidateQueries({ queryKey: ['pipeline-errors', id] });
      qc.invalidateQueries({ queryKey: ['pipeline-status', id] });
    },
  });
}

export function useActivateCandidate() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, processGroupId }: { id: string; processGroupId: string }) => {
      requireEditableTask(id);
      return performFlowAction(id, 'deploy', async () =>
        (await api.post<DeploymentResult>(`/run/life/activate?id=${encodeURIComponent(id)}`, { processGroupId })).data);
    },
    onSuccess: async (data, { id }) => {
      const revision = getSessionRevision();
      await acceptDeploymentResult(qc, data, id, revision, () => revision === getSessionRevision());
    },
  });
}

export interface AttributeChange {
  nodeId: string;
  nodeLabel?: string;
  field: string;
  label?: string;
  processorId: string | null;
  currentValue: string | null;
  designValue: string | null;
  status: string;
  message?: string;
}

export async function previewRuntimeAttributes(id: string) {
  requireEditableTask(id);
  return (await api.get<{ processGroupId: string; changes: AttributeChange[] }>(`/run/node/attrs?id=${encodeURIComponent(id)}`)).data;
}

export async function applyRuntimeAttributes(id: string, processGroupId: string,
  selections: Array<Pick<AttributeChange, 'nodeId' | 'field' | 'processorId' | 'currentValue' | 'designValue'> & { keepNative: boolean }>) {
  requireEditableTask(id);
  return (await api.post<AttributeChange[]>(`/run/node/attrs?id=${encodeURIComponent(id)}`, { processGroupId, selections })).data;
}

export interface ConnectionTestResult {
  success: boolean;
  url?: string;
  product?: string;
  version?: string;
  elapsedMs?: number;
  error?: string;
}

export async function getNifiUiLink(id: string) {
  requireEditableTask(id);
  return (await api.get<{ url: string; processGroupId: string; directNode: boolean; reusesBrowserSession: boolean; authenticatedByBackend: boolean; readOnly: boolean }>(`/flow/manage/link?id=${encodeURIComponent(id)}`)).data;
}

export interface ProbedColumn {
  columnName: string;
  columnComment?: string;
  dataType?: string;
  typeName?: string;
  columnSize?: number;
  decimalDigits?: number;
  nullable?: boolean | null;
  primaryKey?: boolean | null;
  ordinalPosition?: number;
  defaultValue?: string | null;
}

export interface ColumnsProbeResult {
  success: boolean;
  table?: string;
  url?: string;
  columns: ProbedColumn[];
  error?: string;
}

export interface MetadataTable {
  tableName: string;
  tableComment?: string;
  schemaName?: string;
  tableType?: string;
  rowCount?: number;
  columnCount?: number;
}

export interface TablesProbeResult {
  success: boolean;
  url?: string;
  tables: MetadataTable[];
  total?: number;
  error?: string;
}

export async function testConnection(
  manifestKey: string,
  config: Record<string, unknown>,
): Promise<ConnectionTestResult> {
  const { data } = await api.post<ConnectionTestResult>('/catalog/probe/connect', { manifestKey, config }, { timeout: 45000 });
  return normalizeProbeResponse<ConnectionTestResult>(data, '连接测试');
}

export async function probeColumns(
  manifestKey: string,
  config: Record<string, unknown>,
  table: string,
): Promise<ColumnsProbeResult> {
  const configError = hiveMetadataConfigError(manifestKey, config);
  if (configError) return { success: false, error: configError, columns: [] };
  const { data } = await api.post<ColumnsProbeResult>(
    '/catalog/probe/columns',
    { manifestKey, config, table },
    { timeout: 45000 },
  );
  return normalizeProbeResponse<ColumnsProbeResult>(data, '字段探查', 'columns');
}

export async function probeRegisteredMysqlColumns(datasourceId: string, tables: string[]): Promise<ColumnsProbeResult[]> {
  const { data } = await api.post('/catalog/probe/columns', { manifestKey: 'source.mysql', datasourceId, tables }, { timeout: 45000 });
  const batch = normalizeProbeResponse<{ success: boolean; error?: string; results?: unknown[] }>(data, '批量字段探查');
  if (!batch.success) throw new Error(batch.error);
  if (!Array.isArray(batch.results) || batch.results.length !== tables.length) {
    throw new Error('批量字段探查返回的表数与请求不一致');
  }
  return batch.results.map((item, index) => {
    const result = normalizeProbeResponse<ColumnsProbeResult>(item, '字段探查', 'columns');
    if (!result.success || result.table !== tables[index]) throw new Error(result.error ?? '批量字段探查返回了其他表');
    return result;
  });
}

export async function probeTables(
  manifestKey: string,
  config: Record<string, unknown>,
  keyword = '',
  limit = 200,
): Promise<TablesProbeResult> {
  const configError = hiveMetadataConfigError(manifestKey, config);
  if (configError) return { success: false, error: configError, tables: [] };
  const { data } = await api.post<TablesProbeResult>(
    '/catalog/probe/tables',
    { manifestKey, config, keyword, limit },
    { timeout: 45000 },
  );
  return normalizeProbeResponse<TablesProbeResult>(data, '表元数据探查', 'tables');
}

export function useStopPipeline() {
  return useMutation({
    mutationFn: async (id: string) => {
      requireEditableTask(id);
      return performFlowAction(id, 'stop', async () => (await api.post<{
        state: 'STOPPED' | 'STOPPING'; stoppedAt?: number; warning?: string;
      }>(`/run/life/stop?id=${encodeURIComponent(id)}`)).data);
    },
  });
}

export function fetchProcessorStatusPage(id:string,query:Record<string,unknown>) {return api.get(`/run/state/nodes?id=${encodeURIComponent(id)}`,{params:query}).then(r=>r.data);}

export function fetchPipelineStatus(id: string) {
  return api.get(`/run/state/status?id=${encodeURIComponent(id)}`).then((r) => r.data);
}

export function useStartPipeline() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ id, force = false, confirmCleanup = false }: { id: string; force?: boolean; confirmCleanup?: boolean }) => {
      requireEditableTask(id);
      return performFlowAction(id, 'start', async () => (await api.post(`/run/life/start?id=${encodeURIComponent(id)}`, undefined, { params: { force, confirmCleanup } })).data);
    },
    onSuccess: (_, { id }) => {
      qc.invalidateQueries({ queryKey: ['pipeline-status', id] });
      qc.invalidateQueries({ queryKey: KEY });
    },
  });
}

export function useFlowStatus(id: string | null, intervalMs = 3000) {
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  const qc = useQueryClient();
  useEffect(() => {
    if (import.meta.env.MODE === 'flow-lite' || !tokenReady || !id) return;
    let metricsAt = 0;
    return subscribeRuntimeStatus(event => {
      const current = qc.getQueryData<FlowStatusPayload>(['pipeline-status', id, sessionRevision]);
      if (event.transportAvailable === false) {
        if (current) qc.setQueryData<FlowStatusPayload>(['pipeline-status', id, sessionRevision], { ...current,
          runtimeFresh: false, runtimeState: 'UNKNOWN', runtimeLabel: '状态待确认', runtimeMessage: event.message });
        return;
      }
      if (!current || (current.runtimeFresh !== false && current.runtimeRevision === event.revision && event.observedAt - metricsAt < intervalMs)) return;
      metricsAt = event.observedAt;
      void qc.invalidateQueries({ queryKey: ['pipeline-status', id, sessionRevision] }, { cancelRefetch: false });
    });
  }, [id, tokenReady, sessionRevision, qc, intervalMs]);
  return useQuery<FlowStatusPayload>({
    enabled: tokenReady && !!id,
    queryKey: ['pipeline-status', id, sessionRevision],
    queryFn: async ({ signal }) => (await api.get<FlowStatusPayload>(import.meta.env.MODE === 'flow-lite'
      ? `/pipelines/${encodeURIComponent(id ?? '')}/status` : `/run/state/status?id=${encodeURIComponent(id ?? '')}`, { ...BACKGROUND_REQUEST_OPTIONS, signal })).data,
    refetchInterval: import.meta.env.MODE === 'flow-lite' ? intervalMs : false,
  });
}

export function useFlowErrors(id: string | null) {
  const statusQuery = useFlowStatus(id);
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  return useQuery<FlowError[]>({
    enabled: tokenReady && !!id,
    queryKey: ['pipeline-errors', id, sessionRevision],
    queryFn: ({ signal }) => readFlowErrorHistory(id ?? '', signal),
    refetchInterval: () => {
      const status = statusQuery.data?.status;
      return status === 'RUNNING' ? 3000 : 30000;
    },
  });
}

export async function readFlowErrorHistory(id: string, signal: AbortSignal) {
  const response = await api.get<unknown>(`/run/event/errors?id=${encodeURIComponent(id)}`, { ...BACKGROUND_REQUEST_OPTIONS, signal });
  return requireListResponse<FlowError>(response.data, '流程错误列表');
}

export interface LiveFlowBulletin {
  id: string;
  level: 'ERROR' | 'WARNING';
  sourceId?: string;
  sourceName: string;
  message: string;
  timestamp: string;
}

export async function readLiveFlowBulletins(id: string, signal: AbortSignal) {
  const response = await api.get<unknown>(import.meta.env.MODE === 'flow-lite'
    ? `/pipelines/${encodeURIComponent(id)}/bulletins/live` : `/run/event/live?id=${encodeURIComponent(id)}`, { ...BACKGROUND_REQUEST_OPTIONS, signal });
  return requireListResponse<LiveFlowBulletin>(response.data, 'NiFi 当前告警');
}

/** A single authorized read covers all nodes in the selected, deployed flow. */
export function useLiveFlowBulletins(id: string | null, deployed: boolean, poll = true) {
  const tokenReady = useTokenReady();
  const sessionRevision = useSessionRevision();
  return useQuery<LiveFlowBulletin[]>({
    enabled: poll && tokenReady && !!id && deployed,
    queryKey: ['pipeline-live-bulletins', id, sessionRevision],
    queryFn: ({ signal }) => readLiveFlowBulletins(id ?? '', signal),
    refetchInterval: 5000,
  });
}

export function useClearFlowErrors() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (id: string) => {
      const revision = getSessionRevision();
      // Capture before submitting so diagnostics arriving during the request are not hidden.
      const history = [
        ...(qc.getQueryData<FlowError[]>(['pipeline-errors', id, revision]) ?? []),
        ...(qc.getQueryData<FlowStatusPayload>(['pipeline-status', id, revision])?.errors ?? []),
        ...useErrorPanelStore.getState().failures.filter(row => row.pipelineId === id).map(row => row.error),
      ];
      const bulletins = qc.getQueryData<LiveFlowBulletin[]>(['pipeline-live-bulletins', id, revision]) ?? [];
      let result = { historyCleared: false, bulletinsCleared: 0, nativeCleared: false };
      try {
        const { data } = await api.post<Partial<typeof result>>(`/run/event/clear?id=${encodeURIComponent(id)}`);
        result = { historyCleared: data?.historyCleared === true, bulletinsCleared: data?.bulletinsCleared ?? 0,
          nativeCleared: data?.nativeCleared === true || (data?.nativeCleared === undefined && data?.historyCleared === true) };
      } catch (error) {
        const status = (error as { response?: { status?: number } }).response?.status;
        if (status && status < 500 && status !== 405) throw error;
        // A native API outage must not make the already displayed canvas diagnostics impossible to clear.
      }
      if (revision !== getSessionRevision()) throw new Error('登录状态已变化，请在当前会话重试');
      useErrorPanelStore.getState().dismiss(id, history, bulletins);
      void Promise.all([
        qc.invalidateQueries({ queryKey: ['pipeline-errors', id, revision] }),
        qc.invalidateQueries({ queryKey: ['pipeline-status', id, revision] }),
        qc.invalidateQueries({ queryKey: ['pipeline-live-bulletins', id, revision] }),
      ]);
      return result;
    },
  });
}

export interface LineageResponse {
  anchorEventId?: string;
  nodes: any[];
  links: any[];
  events?: any[];
  message?: string;
}

export async function fetchLineage(id: string, nodeId: string, maxEvents = 10): Promise<LineageResponse> {
  const { data } = await api.post<LineageResponse>(
    `/run/node/lineage?id=${encodeURIComponent(id)}&nodeId=${encodeURIComponent(nodeId)}&maxEvents=${maxEvents}`,
  );
  return data;
}

export interface TemplateRequest {
  tid: string;
}

export interface TemplateResponse {
  id?: string;
  name: string;
  dsl: CanvasDsl;
  status: string;
}

export async function fetchPipelineTemplate(tid: string): Promise<TemplateResponse> {
  const { data } = await api.post<TemplateResponse>('/flow/canvas/template', { tid });
  return data;
}

/**
 * 请求生成单组件模板并获取配置回填数据
 * POST /nifi/flow/flow/canvas/node
 *
 * 响应拦截器已自动解包 { code, data } 包装层，data 即为业务对象。
 *
 * @param key - 来源库的 manifestKey，如 "source.mysql"
 * @param tableId - 选中数据表的 id
 * @returns { config, manifestKey } — config 可直接合并到节点配置；manifestKey 可能不同于入参 key（如达梦接口返回 source.dameng）
 */
export async function fetchNodeTemplate(
  key: string,
  tableId: string,
): Promise<{ config: Record<string, unknown>; manifestKey?: string }> {
  const { data } = await api.post<any>(
    '/flow/canvas/node',
    { key, tableId },
  );

  // 接口返回结构: { manifestKey: "source.dameng", config: { host, port, ... } }
  if (data && typeof data === 'object' && !Array.isArray(data)) {
    if ('config' in data && data.config && typeof data.config === 'object') {
      return {
        config: data.config as Record<string, unknown>,
        manifestKey: typeof data.manifestKey === 'string' ? data.manifestKey : undefined,
      };
    }
    // 兼容扁平返回值（无 config 嵌套层）
    return { config: data as Record<string, unknown> };
  }
  return { config: {} };
}

// ---------- 已配置任务回填 ----------

export interface AccessTaskDetail {
  data: {
    [key: string]: unknown;
  };
  msg: string;
  success: boolean;
}

/**
 * 查询已配置的访问任务详情（用于画布回填）
 * POST /ods/job/manage/detail，入参 { tid }
 */
export async function fetchAccessTaskDetail(tid: string): Promise<AccessTaskDetail> {
  const dataassetsApi = import.meta.env.VITE_APP_DATAASSETS_API || '/dev-api';
  const requestRevision = getSessionRevision();
  const token = await waitForToken();
  if ((requestRevision !== 0 && requestRevision !== getSessionRevision()) || token !== getBridgeToken()) {
    throw new Error('登录会话已切换，请重试');
  }
  const revision = getSessionRevision();
  let data: AccessTaskDetail;
  try {
    const response = await axios.post<AccessTaskDetail>(
      `${dataassetsApi}/ods/job/manage/detail`,
      { tid },
      {
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
          token,
        },
      },
    );
    data = response.data;
  } catch (cause) {
    if (axios.isAxiosError(cause) && isPlatformAuthenticationFailure(cause.response?.data, cause.response?.status)) {
      redirectToPlatformLogin();
    }
    throw cause;
  }
  if (revision !== getSessionRevision()) throw new Error('登录会话已切换，旧任务结果已丢弃');
  if (isPlatformAuthenticationFailure(data)) {
    redirectToPlatformLogin();
    throw new Error('数据中台登录已失效，正在前往登录页');
  }
  return data;
}

/**
 * 根据 pipelineId 获取画布 DSL 并回填
 * GET /nifi/flow/manage/detail?id=<pipelineId>
 */
export async function fetchPipelineById(pipelineId: string): Promise<Pipeline> {
  const { data } = await api.get<Pipeline>(`/flow/manage/detail?id=${encodeURIComponent(pipelineId)}`);
  return data;
}
