import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Button,
  Tooltip,
  Popover,
  Modal,
  Input,
  App as AntdApp,
  Dropdown,
  List,
  Empty,
  Alert,
  Checkbox,
  type MenuProps,
} from 'antd';
import {
  SaveOutlined,
  PlayCircleOutlined,
  PauseCircleOutlined,
  DownOutlined,
  EditOutlined,
  // DeleteOutlined,
  LoadingOutlined,
  MoreOutlined,
  FileAddOutlined,
  FolderOpenOutlined,
  CopyOutlined,
  ImportOutlined,
  ExportOutlined,
  ClearOutlined,
  EditFilled,
  LineChartOutlined,
  CloseOutlined,
  LinkOutlined,
  ArrowLeftOutlined,
} from '@ant-design/icons';
import { useCanvasStore } from '@haitong/stores/canvasStore';
import { requestIntegratedCanvasClose, getTid } from '@haitong/api/iframeBridge';
import {
  useSavePipeline,
  useStartPipeline,
  useStopPipeline,
  // useDeletePipeline,
  useDeployPipeline,
  useActivateCandidate,
  useFlowStatus,
  useLiveFlowBulletins,
  usePipelineList,
  usePipeline,
  type PipelineStatus,
  getNifiUiLink,
  previewRuntimeAttributes,
  applyRuntimeAttributes,
} from '@haitong/api/pipelines';
import { resolveNifiNativeUiUrl } from '@haitong/api/nifiNativeUrl';
import { useErrorPanelStore } from '@haitong/stores/errorPanelStore';
import { flowActionFailure } from '../utils/flowActionFailure';
import type { FlowStatusPayload } from '@haitong/api/pipelines';
import { appConfig, isChengtianIntegration } from '@haitong/config/appConfig';
import { getNifiOverlayContainer } from './overlayContainer';
import { getSessionRevision, useSessionRevision } from '@haitong/api/bridgeSession';
import CanvasThemeToggle from './CanvasThemeToggle';
import SyncSettingsEditor from './SyncSettingsEditor';
import NifiAttributeSyncDialog from './NifiAttributeSyncDialog';
import { useComponentManifests } from '@haitong/api/manifests';
import { syncSettings, syncSettingsPatch, syncSettingsError, needsCleanupConfirmation, syncModeLabel, sameSavedContent, type SyncSettings } from '../utils/syncSettings';
import { sameDesignDsl } from '../utils/pipelineVersion';
import { planSaveSync, saveSyncMode } from '../utils/saveSyncPlan';
import type { CanvasDsl } from '@haitong/types/dsl';
import { useTaskChainStore } from '../stores/taskChainStore';
import { buildFlowRuntimeMetrics } from '../runtime/runtimeMetrics';
import { canvasLifecycle, runtimeReflectsStopReceipt } from '../runtime/canvasLifecycle';
import { nativeDetailsAccess } from '../utils/nativeDetailsAccess';

function BusyIndicator() {
  return <span className="canvas-action-spinner" aria-hidden="true" />;
}

interface StatusViz {
  color: string;
  label: string;
  clickable: boolean;
  spinning?: boolean;
}

function vizFor(status: PipelineStatus | undefined, errorCount: number): StatusViz {
  switch (status) {
    case 'DRAFT':         return { color: '#bfbfbf', label: '草稿',     clickable: false };
    case 'SAVED':         return { color: '#bfbfbf', label: '已保存',   clickable: false };
    case 'DEPLOYING':     return { color: '#1677ff', label: '部署中…',  clickable: false, spinning: true };
    case 'STOPPING':      return { color: '#fa8c16', label: '停止中…',  clickable: false, spinning: true };
    case 'RUNNING':       return { color: '#52c41a', label: '运行中',   clickable: false };
    case 'STOPPED':       return { color: '#8c8c8c', label: '已停止',   clickable: false };
    case 'DEPLOY_FAILED': return { color: '#ff4d4f', label: errorCount > 0 ? `部署失败 (${errorCount})` : '部署失败', clickable: true };
    case 'RUN_ERROR':     return { color: '#ff4d4f', label: errorCount > 0 ? `运行异常 (${errorCount})` : '运行异常', clickable: true };
    case 'WAITING_AUTHORIZATION': return { color: '#722ed1', label: '待执行授权', clickable: false };
    default:              return { color: '#bfbfbf', label: '未保存',   clickable: false };
  }
}

function numericMetric(value: unknown): number {
  if (typeof value === 'number') return value;
  if (typeof value !== 'string') return 0;
  const n = Number(value.replace(/,/g, ''));
  return Number.isFinite(n) ? n : 0;
}

function aggregateRoot(status: unknown): any {
  const raw = status as any;
  return raw?.processGroupStatus?.aggregateSnapshot ?? raw?.aggregateSnapshot ?? raw;
}

function walkStatusGroups(root: any, visit: (group: any) => void) {
  if (!root) return;
  visit(root);
  for (const group of root.processGroupStatusSnapshots ?? []) {
    walkStatusGroups(group?.processGroupStatusSnapshot ?? group, visit);
  }
}

function statusWorkScore(payload?: FlowStatusPayload): number {
  const root = aggregateRoot(payload?.nifiStatus);
  let score = numericMetric(root?.flowFilesTransferred)
    + numericMetric(root?.flowFilesReceived)
    + numericMetric(root?.flowFilesSent);
  walkStatusGroups(root, (group) => {
    for (const processor of group?.processorStatusSnapshots ?? []) {
      const snapshot = processor?.processorStatusSnapshot ?? processor;
      score += numericMetric(snapshot?.flowFilesIn);
      score += numericMetric(snapshot?.flowFilesOut);
    }
  });
  return score;
}

function statusIsSettled(payload?: FlowStatusPayload) {
  if (!payload || payload.status !== 'RUNNING' || payload.errors?.length) return false;
  const root = aggregateRoot(payload.nifiStatus);
  if (!root) return false;
  let activeThreads = numericMetric(root.activeThreadCount);
  let queuedCount = numericMetric(root.queuedCount ?? root.flowFilesQueued);
  walkStatusGroups(root, (group) => {
    activeThreads += numericMetric(group?.activeThreadCount);
    queuedCount += numericMetric(group?.queuedCount ?? group?.flowFilesQueued);
    for (const connection of group?.connectionStatusSnapshots ?? []) {
      const snapshot = connection?.connectionStatusSnapshot ?? connection;
      queuedCount += numericMetric(snapshot?.queuedCount ?? snapshot?.flowFilesQueued);
    }
    for (const processor of group?.processorStatusSnapshots ?? []) {
      const snapshot = processor?.processorStatusSnapshot ?? processor;
      activeThreads += numericMetric(snapshot?.activeThreadCount);
    }
  });
  return activeThreads === 0 && queuedCount === 0;
}

export default function Toolbar() {
  const renderSessionRevision = useSessionRevision();
  const isCurrentSession = () => renderSessionRevision === getSessionRevision();
  const toDsl = useCanvasStore((s) => s.toDsl);
  const loadDsl = useCanvasStore((s) => s.loadDsl);
  const clear = useCanvasStore((s) => s.clear);
  const currentPipelineId = useCanvasStore((s) => s.currentPipelineId);
  const currentPipelineName = useCanvasStore((s) => s.currentPipelineName);
  const setCurrentPipeline = useCanvasStore((s) => s.setCurrentPipeline);
  const taskChain = useTaskChainStore((s) => s.chain);
  const readOnlySnapshot = Boolean(taskChain?.readOnly && taskChain.selectedPipelineId === currentPipelineId);
  const hasTaskChain = Boolean(taskChain && taskChain.items.length > 1 && taskChain.items.some(item => item.pipeline.id === currentPipelineId));
  const hasSelectedChainTask = Boolean(taskChain?.items.some(item => item.taskId && item.pipeline.id === currentPipelineId));
  const [nativeChecking, setNativeChecking] = useState(false);
  const canvasMode = useCanvasStore((s) => s.canvasMode);
  const setCanvasMode = useCanvasStore((s) => s.setCanvasMode);
  const syncCompletion = useCanvasStore((s) => s.syncCompletion);
  const setSyncCompletion = useCanvasStore((s) => s.setSyncCompletion);
  const { message, modal, notification } = AntdApp.useApp();

  const save = useSavePipeline();
  const start = useStartPipeline();
  const stop = useStopPipeline();
  const deploy = useDeployPipeline();
  const activate = useActivateCandidate();
  // const del = useDeletePipeline();
  const openErrorPanel = useErrorPanelStore((s) => s.open);

  const statusQuery = useFlowStatus(currentPipelineId, 3000);
  const liveBulletins = useLiveFlowBulletins(currentPipelineId, statusQuery.data?.deployed === true, false);
  const { status: liveStatus, stoppedWithInvalidProcessors } = canvasLifecycle(statusQuery.data);
  const errorCount = statusQuery.data?.errors?.length ?? 0;
  const [optimisticStatus, setOptimisticStatus] = useState<PipelineStatus | null>(null);
  const stopConfirmedAt = useRef(0);
  const [redeploy, setRedeploy] = useState<{ id: string; groupId?: string; reason: string; saved?: CanvasDsl }>();
  const [redeployError, setRedeployError] = useState('');
  const effectiveStatus: PipelineStatus = optimisticStatus ?? liveStatus ?? (currentPipelineId ? 'SAVED' : 'DRAFT');
  const viz = useMemo(() => {
    const current = vizFor(effectiveStatus, errorCount);
    if (stoppedWithInvalidProcessors && effectiveStatus === 'STOPPED') {
      return { ...current, label: '已停止 · 配置异常', color: '#faad14', clickable: errorCount > 0 };
    }
    if (!optimisticStatus && statusQuery.data?.runtimeLabel) return { ...current,
      label: statusQuery.data.runtimeLabel,
      color: ['UNKNOWN', 'MISSING'].includes(statusQuery.data.runtimeState || '') ? '#faad14' : current.color };
    return current;
  }, [effectiveStatus, errorCount, optimisticStatus, statusQuery.data?.runtimeLabel, statusQuery.data?.runtimeState, stoppedWithInvalidProcessors]);

  const isRunning = effectiveStatus === 'RUNNING' || effectiveStatus === 'RUN_ERROR';
  const isTransitioning = effectiveStatus === 'DEPLOYING' || effectiveStatus === 'STOPPING';
  const nativeDetails = nativeDetailsAccess(currentPipelineId, statusQuery.data, statusQuery);
  const canOpenNative = nativeDetails.canOpen;

  useEffect(() => {
    const nextMode = isRunning || readOnlySnapshot ? 'MONITOR' : 'EDIT';
    if (canvasMode !== nextMode) setCanvasMode(nextMode);
  }, [canvasMode, isRunning, readOnlySnapshot, setCanvasMode]);

  const [editingName, setEditingName] = useState(false);
  const [nameDraft, setNameDraft] = useState('');

  const [openSaveAs, setOpenSaveAs] = useState(false);
  const [saveAsDraft, setSaveAsDraft] = useState('');
  const [openOpener, setOpenOpener] = useState(false);
  const [pendingOpenId, setPendingOpenId] = useState<string | null>(null);
  const list = usePipelineList(openOpener);
  const pendingOpen = usePipeline(pendingOpenId);
  const currentPipelineQuery = usePipeline(currentPipelineId, !hasSelectedChainTask);
  const [attributeSyncOpen, setAttributeSyncOpen] = useState(false);
  const [startDialogOpen, setStartDialogOpen] = useState(false);
  const [startDraft, setStartDraft] = useState<SyncSettings>(() => syncSettings());
  const [cleanupAcknowledged, setCleanupAcknowledged] = useState(false);
  const [cleanupDialogOpen, setCleanupDialogOpen] = useState(false);
  const [activeAction, setActiveAction] = useState<'save' | 'start' | 'deploy' | null>(null);
  const actionLock = useRef(false);
  const setOperationBusy = useTaskChainStore(state => state.setOperationBusy);
  const canvasNodes = useCanvasStore(s => s.nodes);
  const canvasEdges = useCanvasStore(s => s.edges);
  const runtimeMetrics = useMemo(() => buildFlowRuntimeMetrics(statusQuery.data, canvasNodes, canvasEdges),
    [statusQuery.data, canvasNodes, canvasEdges]);
  const sourceNodes = Object.values(canvasNodes).filter(node => node.category === 'source');
  const sourceNode = sourceNodes[0];
  const { data: componentManifests } = useComponentManifests();
  const supportsSyncSettings = Boolean(componentManifests?.find(item => item.key === sourceNode?.manifestKey)
    ?.compile?.processors?.some(processor => processor.type.endsWith('.GenerateTableFetch')));
  const currentMode = sourceNode ? syncSettings(sourceNode.config).syncMode : undefined;
  const targetNames = Object.values(canvasNodes).filter(node => node.category === 'sink')
    .map(node => `${node.label}（${String(node.config.dbType ?? node.manifestKey.replace('sink.', ''))}）：${String(node.config.table ?? node.config.tableName ?? '未配置表名')}`);
  const otherSourcesNeedCleanup = sourceNodes.slice(1).some(node => needsCleanupConfirmation(syncSettings(node.config)));

  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const completionWatchRef = useRef<{ pipelineId: string; baseline: number; armedAt: number; syncMode: string; bulletinIds: Set<string> } | null>(null);
  const completionNotifiedRef = useRef<string | null>(null);
  const completionErrorNotifiedRef = useRef<string | null>(null);

  useEffect(() => {
    setOptimisticStatus(null);
    stopConfirmedAt.current = 0;
    setRedeploy(undefined);
    setStartDialogOpen(false);
    setAttributeSyncOpen(false);
    setCleanupDialogOpen(false);
    setEditingName(false);
    completionWatchRef.current = null;
    completionNotifiedRef.current = null;
    completionErrorNotifiedRef.current = null;
  }, [currentPipelineId]);

  useEffect(() => {
    if (statusQuery.data?.errors?.length
      && syncCompletion?.pipelineId === statusQuery.data.id) {
      setSyncCompletion(null);
    }
  }, [statusQuery.data, syncCompletion, setSyncCompletion]);

  useEffect(() => {
    if (!optimisticStatus || !liveStatus) return;
    if (optimisticStatus === 'STOPPED') {
      // The tenant-wide runtime snapshot can still describe the moment before the stop receipt.
      if (runtimeReflectsStopReceipt(statusQuery.data, stopConfirmedAt.current)) {
        setOptimisticStatus(null);
      }
      return;
    }
    if (liveStatus === optimisticStatus) {
      setOptimisticStatus(null);
      return;
    }
    if (optimisticStatus === 'RUNNING' && (liveStatus === 'RUN_ERROR' || liveStatus === 'DEPLOY_FAILED')) {
      setOptimisticStatus(null);
    }
  }, [optimisticStatus, liveStatus, statusQuery.data]);

  const deploySavedPipeline = async (id: string, name: string, submitted: CanvasDsl,
    catalogTid: string | null = taskChain?.items.find(item => item.pipeline.id === id)?.sourceTableId || getTid(),
    forceRebuild = false, discardQueueFor?: string) => {
    const result = await deploy.mutateAsync({ id, catalogTid, preserveExisting: !isChengtianIntegration && !forceRebuild, forceRebuild, discardQueueFor });
    if (!isCurrentSession()) return;
    if (result.mode === 'candidate-created') {
      message.success('候选流程已部署为停止态，可从保存旁的菜单切换。');
      return;
    }
    if (useCanvasStore.getState().currentPipelineId === id && result.pipeline?.id === id) {
      const accepted = useCanvasStore.getState().acceptDeployment(submitted, result.pipeline.dsl);
      if (!accepted) message.info('已部署保存时的版本；部署期间新增的修改保留在画布中，请保存后再启动。');
    }
    if (result.retainedStoppedGroups?.length) {
      message.warning('新流程已部署。旧流程已停止，队列或旧流程清理尚未完成。');
    } else {
      message.success(isChengtianIntegration ? `设计已保存并发布：${name}。外部执行需另行授权。` : `已保存并部署:${name}`);
    }
  };

  const requestRedeploy = (id: string, groupId: string | null | undefined, reason: string, saved?: CanvasDsl) => {
    if (!isCurrentSession() || useCanvasStore.getState().currentPipelineId !== id) return;
    setRedeployError('');
    setRedeploy({ id, groupId: groupId || undefined, reason, saved });
  };

  const reportSaveOrDeployFailure = (error: any, deploymentAttempted: boolean, action: string, failedPipelineId = currentPipelineId) => {
    if (!isCurrentSession() || useCanvasStore.getState().currentPipelineId !== failedPipelineId) return;
    const diagnostic = flowActionFailure(error, deploymentAttempted ? 'deploy' : 'save');
    message.error(`${deploymentAttempted ? '画布已保存，同步或部署未完成' : `${action}失败`}：${diagnostic.message}`);
    openErrorPanel();
  };

  // 首次保存部署流程。已有流程仅同步已支持且未发生原生侧冲突的属性。
  const syncSavedPipeline = async (saved: NonNullable<typeof currentPipelineQuery.data>, previousDsl?: CanvasDsl,
    catalogTid?: string | null) => {
    const mode = saveSyncMode(saved.nifiProcessGroupId, saved.nodeMapping, saved.lastDeployedHash);
    if (mode === 'deploy') {
      await deploySavedPipeline(saved.id, saved.name, saved.dsl, catalogTid);
      return;
    }
    if (mode === 'missing-mapping') {
      requestRedeploy(saved.id, saved.nifiProcessGroupId, '画布已保存。现有流程缺少完整的组件关联，需要重新部署才能应用这份设计。', saved.dsl);
      return;
    }
    const preview = await previewRuntimeAttributes(saved.id);
    if (!isCurrentSession()) return;
    const { automatic: changed, unresolved, needsRedeploy, redeployReasons } = planSaveSync(previousDsl, saved.dsl, preview.changes);
    if (needsRedeploy) {
      requestRedeploy(saved.id, saved.nifiProcessGroupId,
        `画布已保存。${redeployReasons.join('，') || '当前设计需要重新生成原生流程'}，重新部署后生效。`, saved.dsl);
      return;
    }
    for (let offset = 0; offset < changed.length; offset += 100) {
      const selections = changed.slice(offset, offset + 100).map(row => ({
        nodeId: row.nodeId, field: row.field, processorId: row.processorId,
        currentValue: row.currentValue, designValue: row.designValue, keepNative: false,
      }));
      const results = await applyRuntimeAttributes(saved.id, preview.processGroupId, selections);
      if (!isCurrentSession()) return;
      if (results.some(row => row.status !== 'SYNCED')) {
        message.warning('设计已保存，部分 NiFi 属性未同步，请重新核对。');
        setAttributeSyncOpen(true);
        return;
      }
    }
    if (unresolved.length) {
      message.warning('设计已保存，部分 NiFi 属性需要核对后才能同步。');
      setAttributeSyncOpen(true);
    } else {
      message.success('流程已保存，支持的 NiFi 属性已同步');
    }
  };

  const doSaveInPlace = async () => {
    if (!isCurrentSession()) return;
    if (actionLock.current || readOnlySnapshot || save.isPending || deploy.isPending || isTransitioning) return;
    if (currentPipelineId && currentPipelineName) {
      actionLock.current = true;
      setOperationBusy(true);
      setActiveAction('save');
      let deploymentAttempted = false;
      try {
        // Let the busy state paint before serialization, especially on older workstations.
        await new Promise<void>(resolve => window.requestAnimationFrame(() => window.setTimeout(resolve, 0)));
        if (!isCurrentSession()) return;
        const previousDsl = currentPipelineQuery.data?.dsl;
        const dsl = toDsl();
        const saved = await save.mutateAsync({ id: currentPipelineId, name: currentPipelineName, dsl });
        if (!isCurrentSession()) return;
        if (useCanvasStore.getState().currentPipelineId === currentPipelineId) setCurrentPipeline(saved.id, saved.name);
        deploymentAttempted = true;
        if (isChengtianIntegration) await deploySavedPipeline(saved.id, saved.name, saved.dsl);
        else await syncSavedPipeline(saved, previousDsl);
      } catch (e: any) {
        reportSaveOrDeployFailure(e, deploymentAttempted, '保存');
      } finally {
        actionLock.current = false;
        setOperationBusy(false);
        setActiveAction(null);
      }
    } else {
      setSaveAsDraft(currentPipelineName ?? '');
      setOpenSaveAs(true);
    }
  };

  // ---- Ctrl+S / Cmd+S ----
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && (e.key === 's' || e.key === 'S')) {
        e.preventDefault();
        doSaveInPlace();
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [currentPipelineId, currentPipelineName, renderSessionRevision, currentPipelineQuery.data, readOnlySnapshot, isRunning, isTransitioning]);

  const startOptionsForDsl = (dsl = toDsl()): SyncSettings => {
    const source = dsl.nodes.find((node) => node.category === 'source');
    const config = source?.config ?? {};
    return syncSettings(config);
  };

  const startDeployedPipeline = async (pipelineId: string, options: SyncSettings, cleanup: boolean, confirmed = cleanup) => {
    const bulletinIds = new Set((liveBulletins.data ?? []).map(bulletin => bulletin.id));
    const result = await start.mutateAsync({ id: pipelineId, force: cleanup, confirmCleanup: confirmed });
    if (!isCurrentSession()) return;
    setOptimisticStatus('RUNNING');
    completionWatchRef.current = result?.oneShot === true
      ? { pipelineId, baseline: statusWorkScore(statusQuery.data), armedAt: Date.now(), syncMode: options.syncMode, bulletinIds }
      : null;
    completionNotifiedRef.current = null;
    completionErrorNotifiedRef.current = null;
    setSyncCompletion(null);
    message.success('NiFi 流程已启动');
  };

  const savedPipeline = currentPipelineQuery.data;
  const candidate = savedPipeline?.nodeMapping?.candidate;
  const requireSavedDesign = () => {
    if (!currentPipelineId || !savedPipeline || !sameDesignDsl(toDsl(), savedPipeline.dsl)) {
      message.info('请先保存流程设计。');
      return false;
    }
    return true;
  };

  const deployDesign = async () => {
    if (!isCurrentSession() || !redeploy || redeploy.id !== currentPipelineId || actionLock.current
      || readOnlySnapshot || !currentPipelineName || isRunning || isTransitioning) return;
    actionLock.current = true;
    setOperationBusy(true);
    setActiveAction('deploy');
    setRedeployError('');
    try {
      const submitted = toDsl();
      const saved = redeploy.saved && sameDesignDsl(redeploy.saved, submitted)
        ? { id: redeploy.id, name: currentPipelineName, dsl: redeploy.saved }
        : await save.mutateAsync({ id: redeploy.id, name: currentPipelineName, dsl: submitted });
      if (!isCurrentSession()) return;
      await deploySavedPipeline(saved.id, saved.name, saved.dsl, undefined, true, redeploy.groupId);
      if (isCurrentSession()) setRedeploy(undefined);
    } catch (error) {
      if (isCurrentSession()) {
        const diagnostic = flowActionFailure(error, 'deploy');
        setRedeployError([diagnostic.message, diagnostic.detail].filter(Boolean).join('。'));
      }
    } finally {
      actionLock.current = false;
      setOperationBusy(false);
      setActiveAction(null);
    }
  };

  const activatePreparedCandidate = () => {
    if (!candidate || !currentPipelineId || actionLock.current) return;
    const id = currentPipelineId;
    modal.confirm({
      title: '切换到候选 NiFi 流程',
      content: '候选流程将成为平台启停的对象。旧流程组、队列和状态保留在 NiFi。',
      okText: '切换',
      cancelText: '取消',
      onOk: async () => {
        actionLock.current = true;
        setOperationBusy(true);
        setActiveAction('deploy');
        try {
          await activate.mutateAsync({ id, processGroupId: candidate.processGroupId });
          if (isCurrentSession()) message.success('已切换到候选流程');
        } catch (error) {
          if (isCurrentSession()) message.error(flowActionFailure(error, 'deploy').message);
        } finally {
          actionLock.current = false;
          setOperationBusy(false);
          setActiveAction(null);
        }
      },
    });
  };

  const openAdvancedSettings = () => {
    setStartDraft(startOptionsForDsl());
    setCleanupAcknowledged(false);
    setStartDialogOpen(true);
  };

  const applyAdvancedSettings = () => {
    if (!isCurrentSession()) return;
    if (!sourceNode) { message.warning('请先配置来源节点'); return; }
    const error = supportsSyncSettings ? syncSettingsError(sourceNode.config, startDraft) : undefined;
    if (error) { message.warning(error); return; }
    if (sourceNodes.length > 1 && startDraft.syncMode === 'PERIODIC_FULL') {
      message.warning('定时全量仅支持单个数据库来源，请将多来源拆分为独立任务'); return;
    }
    const changed = !sameSavedContent(syncSettings(sourceNode.config), startDraft);
    if (changed && supportsSyncSettings) {
      useCanvasStore.getState().updateNodeConfig(sourceNode.id, syncSettingsPatch(sourceNode.config, startDraft));
      message.success('高级设置已更新，请保存后部署设计。');
    }
    setStartDialogOpen(false);
  };

  const handleStart = async (cleanup = false, confirmed = cleanup) => {
    if (!isCurrentSession() || actionLock.current || isRunning || isTransitioning || readOnlySnapshot) return;
    if (!currentPipelineId) { message.info('请先部署流程。'); return; }
    if (cleanup && (!cleanupAcknowledged || !requireSavedDesign())) return;
    actionLock.current = true;
    setOperationBusy(true);
    setActiveAction('start');
    try {
      await startDeployedPipeline(currentPipelineId, startOptionsForDsl(savedPipeline?.dsl), cleanup, confirmed);
      setCleanupDialogOpen(false);
    } catch (e: any) {
      message.destroy('start-flow');
      if (!confirmed && e?.response?.data?.error === 'cleanup-confirmation-required') {
        modal.confirm({
          title: '确认启动已部署流程',
          content: '已部署流程配置了目标表清空策略。请核对当前运行版本及目标表后再启动。',
          okText: '确认启动',
          cancelText: '取消',
          onOk: () => handleStart(false, true),
        });
      } else {
        message.error(`启动失败：${e?.response?.data?.message ?? e?.response?.data?.error ?? e?.message ?? e}`);
        openErrorPanel();
      }
    } finally {
      actionLock.current = false;
      setOperationBusy(false);
      setActiveAction(null);
    }
  };

  useEffect(() => {
    const watch = completionWatchRef.current;
    const data = statusQuery.data;
    if (!watch || !data || data.id !== watch.pipelineId) return;

    const newBulletin = liveBulletins.data?.some(bulletin => bulletin.level === 'ERROR' && !watch.bulletinIds.has(bulletin.id));
    if (data.errors?.length || newBulletin) {
      if (completionErrorNotifiedRef.current !== watch.pipelineId) {
        completionErrorNotifiedRef.current = watch.pipelineId;
        notification.error({
          message: '本次同步出现异常',
          description: '流程运行时产生错误，请打开错误详情查看具体节点与日志。',
          placement: 'topRight',
          duration: 8,
        });
        openErrorPanel();
      }
      return;
    }

    if (Date.now() - watch.armedAt < 2000) return;
    const currentScore = statusWorkScore(data);
    if (
      completionNotifiedRef.current !== watch.pipelineId
      && currentScore > watch.baseline
      && liveBulletins.isSuccess
      && liveBulletins.dataUpdatedAt >= watch.armedAt
      && statusIsSettled(data)
    ) {
      completionNotifiedRef.current = watch.pipelineId;
      completionWatchRef.current = null;
      const root = aggregateRoot(data.nifiStatus);
      const sent = numericMetric(root?.flowFilesSent);
      const out = numericMetric(root?.flowFilesOut);
      const transferred = numericMetric(root?.flowFilesTransferred);
      const flowFiles = Math.max(sent, out, transferred);
      const completedAt = Date.now();
      setSyncCompletion({
        pipelineId: watch.pipelineId,
        at: completedAt,
        flowFiles: flowFiles > 0 ? flowFiles : undefined,
        bytes: typeof root?.bytesSent === 'string' ? root.bytesSent : undefined,
        message: `本次全量同步已完成，完成时间 ${new Date(completedAt).toLocaleString()}${flowFiles > 0 ? `，处理 ${flowFiles} 个流文件` : ''}`,
      });
      notification.success({
        message: '本次全量同步已完成',
        description: flowFiles > 0
          ? `${new Date(completedAt).toLocaleString()}，已处理 ${flowFiles} 个流文件。`
          : `${new Date(completedAt).toLocaleString()}，当前队列 ${root?.queued ?? '0 (0 bytes)'}。`,
        placement: 'topRight',
        duration: 10,
      });
      if (watch.syncMode === 'FULL') {
        stop.mutateAsync(watch.pipelineId).catch(() => undefined);
      }
    }
  }, [statusQuery.data, liveBulletins.data, liveBulletins.dataUpdatedAt, liveBulletins.isSuccess, notification, openErrorPanel, setSyncCompletion, stop]);

  const handleStop = async () => {
    if (!isCurrentSession()) return;
    if (!currentPipelineId || stop.isPending) return;
    const id = currentPipelineId;
    const stillCurrent = () => isCurrentSession() && useCanvasStore.getState().currentPipelineId === id;
    setOperationBusy(true);
    try {
      const result = await stop.mutateAsync(id);
      if (!stillCurrent()) return;
      if (result?.state === 'STOPPING') {
        message.info(result.warning || 'NiFi 正在停止');
      } else if (result?.state === 'STOPPED') {
        stopConfirmedAt.current = Number(result.stoppedAt) || Number(statusQuery.data?.runtimeObservedAt || 0) + 1;
        setOptimisticStatus('STOPPED');
        message.success('已停止');
      } else {
        message.warning('停止结果待确认，正在刷新 NiFi 状态。');
      }
      void statusQuery.refetch();
    } catch (e: any) {
      if (!stillCurrent()) return;
      setOptimisticStatus(null);
      message.error(`停止失败: ${e?.response?.data?.error ?? e?.message ?? e}`);
    } finally {
      setOperationBusy(false);
    }
  };

  const handleOpenNifi = async () => {
    if (!isCurrentSession()) return;
    if (!currentPipelineId || !canOpenNative) {
      message.warning(nativeDetails.tooltip);
      return;
    }
    // The native NiFi URL is resolved asynchronously. Open a blank tab while
    // the click still has user activation; otherwise Chromium treats the later
    // window.open call as a popup and silently blocks it.
    const nativeWindow = window.open('', '_blank');
    if (!nativeWindow) {
      message.error('浏览器拦截了原生 NiFi 页面，请允许本页面打开新窗口后重试');
      return;
    }
    setNativeChecking(true);
    nativeWindow.opener = null;
    try {
      const target = await getNifiUiLink(currentPipelineId);
      if (!isCurrentSession()) { nativeWindow.close(); return; }
      // Only the deployed task's node decides navigation. No default-node or
      // platform read-only proxy fallback: the native application handles login.
      if (!target.directNode) throw new Error('当前服务尚未提供完整 NiFi 地址，请更新服务后重试');
      const nifiUiUrl = resolveNifiNativeUiUrl(target.url);
      nativeWindow.location.replace(nifiUiUrl);
    } catch (error: any) {
      nativeWindow.close();
      message.error(error?.response?.data?.error ?? error?.message ?? '当前流程尚未部署到 NiFi');
    } finally {
      setNativeChecking(false);
    }
  };

  // ---- Name dropdown ----
  const renameInline = () => {
    if (!isCurrentSession()) return;
    const name = nameDraft.trim();
    if (!name) {
      message.warning('名称不能为空');
      return;
    }
    if (currentPipelineId) {
      const dsl = toDsl();
      let deploymentAttempted = false;
      save
        .mutateAsync({ id: currentPipelineId, name, dsl })
        .then(async (saved) => {
          if (!isCurrentSession()) return;
          if (useCanvasStore.getState().currentPipelineId === currentPipelineId) setCurrentPipeline(saved.id, saved.name);
          if (isChengtianIntegration) {
            deploymentAttempted = true;
            await deploySavedPipeline(saved.id, saved.name, saved.dsl);
          } else message.success('流程名称已保存');
        })
        .catch((e) => {
          reportSaveOrDeployFailure(e, deploymentAttempted, '重命名');
        });
    } else {
      setCurrentPipeline(currentPipelineId, name);
    }
    setEditingName(false);
  };

  // const handleDelete = () => {
  //   if (!currentPipelineId) {
  //     modal.confirm({
  //       title: '清空画布?',
  //       content: '当前画布尚未保存,所有节点与连线将被移除。',
  //       okType: 'danger',
  //       onOk: () => clear(),
  //     });
  //     return;
  //   }
  //   modal.confirm({
  //     title: '删除流程?',
  //     content: '将永久删除该流程及其所有错误记录(部署到 NiFi 的资源也会一并撤除)。',
  //     okType: 'danger',
  //     okText: '删除',
  //     onOk: async () => {
  //       try {
  //         await del.mutateAsync(currentPipelineId);
  //         setCurrentPipeline(null, null);
  //         clear();
  //         message.success('已删除');
  //       } catch (e: any) {
  //         message.error(`删除失败: ${e?.message ?? e}`);
  //       }
  //     },
  //   });
  // };

  const nameMenu: MenuProps['items'] = [
    { key: 'rename', icon: <EditOutlined />, label: '重命名', onClick: () => {
      setNameDraft(currentPipelineName ?? '未命名流程');
      setEditingName(true);
    }},
    // { type: 'divider' },
    // { key: 'delete', icon: <DeleteOutlined />, danger: true, label: '删除流程', onClick: handleDelete },
  ];

  // ---- Open existing ----
  useEffect(() => {
    if (pendingOpenId && pendingOpen.data) {
      const p: any = pendingOpen.data;
      loadDsl(p.dsl);
      setCurrentPipeline(p.id, p.name);
      setOptimisticStatus(null);
      message.success(`已打开:${p.name}`);
      setPendingOpenId(null);
      setOpenOpener(false);
    }
    // Show error if pipeline load failed
    if (pendingOpenId && pendingOpen.isError && !pendingOpen.isLoading) {
      message.error('打开流程失败，请重试');
      setPendingOpenId(null);
    }
  }, [pendingOpenId, pendingOpen.data, pendingOpen.isError, pendingOpen.isLoading, loadDsl, setCurrentPipeline, message]);

  // ---- More menu actions ----
  const handleNew = () => {
    const proceed = () => {
      setOptimisticStatus(null);
      clear();
      message.info('已新建空白画布');
    };
    if ((toDsl().nodes ?? []).length > 0) {
      modal.confirm({
        title: '新建流程?',
        content: '将清空当前画布(未保存的修改会丢失)。',
        onOk: proceed,
      });
    } else {
      proceed();
    }
  };

  const handleSaveAs = () => {
    setSaveAsDraft((currentPipelineName ?? '未命名流程') + ' 副本');
    setOpenSaveAs(true);
  };

  const handleExport = () => {
    const dsl = toDsl();
    const payload = { name: currentPipelineName ?? '未命名流程', dsl };
    const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${payload.name}.json`;
    a.click();
    URL.revokeObjectURL(url);
    message.success('已导出 JSON');
  };

  const handleImportClick = () => fileInputRef.current?.click();
  const handleImportFile = async (file: File) => {
    try {
      const text = await file.text();
      const obj = JSON.parse(text);
      const dsl = obj.dsl ?? obj;
      if (!dsl || !Array.isArray(dsl.nodes)) {
        throw new Error('JSON 缺少 dsl.nodes');
      }
      loadDsl(dsl);
      if (obj.name) setCurrentPipeline(null, obj.name);
      message.success('已导入 JSON(未保存)');
    } catch (e: any) {
      message.error(`导入失败: ${e?.message ?? e}`);
    }
  };

  const handleClearCanvas = () => {
    modal.confirm({
      title: '清空画布?',
      content: '所有节点与连线将被移除(后端流程不会被删除)。',
      okType: 'danger',
      onOk: () => clear(),
    });
  };

  const handleCloseTab = () => {
    requestIntegratedCanvasClose();
  };

  const moreMenu: MenuProps['items'] = [
    { key: 'new',     icon: <FileAddOutlined />,    label: '新建流程',     onClick: handleNew },
    { key: 'open',    icon: <FolderOpenOutlined />, label: '打开…',        onClick: () => setOpenOpener(true) },
    { key: 'saveAs',  icon: <CopyOutlined />,       label: '另存为…',      onClick: handleSaveAs },
    { type: 'divider' },
    { key: 'import',  icon: <ImportOutlined />,     label: '导入 JSON',    onClick: handleImportClick },
    { key: 'export',  icon: <ExportOutlined />,     label: '导出 JSON',    onClick: handleExport },
    { type: 'divider' },
    { key: 'clear',   icon: <ClearOutlined />, danger: true, label: '清空画布', onClick: handleClearCanvas },
  ];

  return (
    <div className="coze-toolbar">
      <Tooltip title="返回">
        <Button
          type="text"
          aria-label="返回并关闭流程画布"
          icon={<ArrowLeftOutlined />}
          className="coze-toolbar__back"
          onClick={handleCloseTab}
        />
      </Tooltip>
      <span className="coze-toolbar__brand">
        <span className="coze-toolbar__logo" aria-hidden="true">
          <svg viewBox="0 0 36 36" focusable="false">
            <path className="coze-toolbar__logo-sail" d="M8 25.5c6.2-9 12.5-13.3 19.8-14.8-1.8 7.2-6.6 12.2-14.3 15.1-2.2.8-4 .7-5.5-.3Z" />
            <path className="coze-toolbar__logo-current" d="M7.5 22.8c4.8-2.2 8.9-2 12.6.5 3 2 5.9 2 8.9-.1" />
            <path className="coze-toolbar__logo-current is-second" d="M8.2 27.3c3.2-1.1 6.1-.7 8.7 1 2.5 1.6 5.9 1.2 10.3-1.1" />
            <circle cx="12.8" cy="15" r="2.1" />
            <circle cx="21.6" cy="13.1" r="2.1" />
            <circle cx="18.4" cy="23.7" r="2.1" />
            <path className="coze-toolbar__logo-link" d="M14.8 14.6l4.7-.9M19 21.8l2-6.7" />
          </svg>
        </span>
        <span>{appConfig.brandName}</span>
      </span>
      <span style={{ width: 1, height: 20, background: '#f0f0f0', margin: '0 8px' }} />

      <div className="coze-toolbar__pipeline">
        {editingName ? (
          <Input
            autoFocus
            size="small"
            style={{ width: 220 }}
            value={nameDraft}
            onChange={(e) => setNameDraft(e.target.value)}
            onPressEnter={renameInline}
            onBlur={renameInline}
          />
        ) : (
          <Dropdown menu={{ items: nameMenu }} trigger={['click']}>
            <span className="coze-toolbar__name" title={currentPipelineName ?? '未命名流程'}>
              <span className="coze-toolbar__name-label">{currentPipelineName ?? '未命名流程'}</span>
              <DownOutlined className="coze-toolbar__name-arrow" />
            </span>
          </Dropdown>
        )}
        <Tooltip title={`${viz.clickable ? '点击查看错误详情' : viz.label}${supportsSyncSettings && currentMode ? `；同步方式：${syncModeLabel(currentMode)}` : ''}`}>
          <span
            onClick={() => { if (viz.clickable) openErrorPanel(); }}
            style={{
              fontSize: 12,
              color: viz.color,
              display: 'inline-flex',
              alignItems: 'center',
              gap: 4,
              cursor: viz.clickable ? 'pointer' : 'default',
              marginTop: 2,
              userSelect: 'none',
              minWidth: 0,
              whiteSpace: 'nowrap',
              overflow: 'hidden',
            }}
          >
            {viz.spinning
              ? <BusyIndicator />
              : <span style={{ display: 'inline-block', flexShrink: 0, width: 8, height: 8, borderRadius: '50%', background: viz.color }} />}
            <span style={{ overflow: 'hidden', textOverflow: 'ellipsis' }}>
              {viz.label}
              {viz.clickable && <span style={{ fontSize: 11, opacity: 0.7 }}> · 查看详情</span>}
              {supportsSyncSettings && currentMode && <span style={{ color: '#64748b' }}> · {syncModeLabel(currentMode)}</span>}
            </span>
          </span>
        </Tooltip>
      </div>

      <div style={{ flex: 1 }} />

      <Popover trigger={['hover', 'click']} placement="bottom" getPopupContainer={getNifiOverlayContainer}
        overlayClassName="canvas-runtime-popover" title={isRunning ? '运行监控' : '流量概览'}
        content={<div className="canvas-runtime-metrics" aria-label="当前任务运行指标">
          <div><span>状态</span><strong>{viz.label}</strong></div>
          <div><span>队列</span><strong>{runtimeMetrics.totals.queued}</strong></div>
          <div><span>线程</span><strong>{runtimeMetrics.totals.activeThreads}</strong></div>
          <div><span>瓶颈</span><strong>{runtimeMetrics.bottleneckEdgeIds.length}</strong></div>
          <div><span>输入</span><strong>{runtimeMetrics.totals.flowFilesIn}</strong></div>
          <div><span>输出</span><strong>{runtimeMetrics.totals.flowFilesOut}</strong></div>
          {runtimeMetrics.nifiStatusError && <p className="canvas-runtime-metrics__warning">实时流量暂不可用</p>}
          {statusQuery.isError && <p className="canvas-runtime-metrics__warning">运行状态暂不可用，已保存画布仍可编辑</p>}
        </div>}>
        <button type="button" className={`coze-toolbar__state${isRunning ? ' is-running' : ''}`} aria-label="查看当前任务运行指标">
          {isRunning ? <LineChartOutlined /> : <EditFilled />}
          {isRunning ? '监控状态' : '编辑状态'}
        </button>
      </Popover>

      <div className="coze-toolbar__actions" style={{ display: 'inline-flex', gap: 8 }}>
        <CanvasThemeToggle />
        <Tooltip title={isChengtianIntegration ? '外部运行端尚未配置到当前租户，画布只保存和发布设计版本' : nativeDetails.tooltip}>
          <span><Button className="coze-toolbar__action" icon={nativeChecking ? <BusyIndicator /> : <LinkOutlined />} disabled={isChengtianIntegration || nativeChecking || !canOpenNative} onClick={handleOpenNifi}>详情</Button></span>
        </Tooltip>
        <div className="canvas-save-actions">
        <Tooltip title={`${hasTaskChain ? `当前操作任务：${currentPipelineName}；` : ''}${isChengtianIntegration ? '保存并发布设计版本 (Ctrl+S)' : '保存并同步到 NiFi (Ctrl+S)'}`}>
          <Button
            className="coze-toolbar__action canvas-save-action"
            aria-busy={activeAction === 'save' || save.isPending || deploy.isPending}
            icon={activeAction === 'save' || save.isPending || deploy.isPending ? <BusyIndicator /> : <SaveOutlined />}
            disabled={readOnlySnapshot || !!activeAction || save.isPending || deploy.isPending || isTransitioning || (isChengtianIntegration && isRunning)}
            onClick={doSaveInPlace}
          >
            {activeAction === 'save' || save.isPending ? '保存中' : '保存'}
          </Button>
        </Tooltip>

        {!isChengtianIntegration && <Dropdown trigger={['click']} getPopupContainer={getNifiOverlayContainer}
          menu={{ items: [
            { key: 'deploy', label: '重新部署流程', disabled: isRunning || !currentPipelineId, onClick: () => {
              if (currentPipelineId) requestRedeploy(currentPipelineId,
                savedPipeline?.nifiProcessGroupId ?? statusQuery.data?.processGroupId, '系统将使用当前画布配置重建 NiFi 流程。');
            } },
            ...(candidate ? [{ key: 'activate', label: '切换到候选流程', disabled: isRunning, onClick: activatePreparedCandidate }] : []),
          ] }}>
          <Button className="coze-toolbar__action canvas-save-menu" aria-label="保存操作" disabled={readOnlySnapshot || !!activeAction || save.isPending || isTransitioning}>
            <DownOutlined />
          </Button>
        </Dropdown>}
        </div>

        {isRunning || effectiveStatus === 'STOPPING' || (stop.isPending && effectiveStatus !== 'STOPPED') ? (
          <Button
            danger
            className="coze-toolbar__action"
            aria-busy={stop.isPending || effectiveStatus === 'STOPPING'}
            icon={stop.isPending || effectiveStatus === 'STOPPING' ? <BusyIndicator /> : <PauseCircleOutlined />}
            disabled={readOnlySnapshot || stop.isPending || isTransitioning}
            onClick={handleStop}
          >
            {stop.isPending || effectiveStatus === 'STOPPING' ? '停止中' : '停止'}
          </Button>
        ) : (
          <div className="canvas-start-actions">
            <Button type="primary" className="coze-toolbar__action canvas-start-actions__main"
              aria-busy={activeAction === 'start' || start.isPending}
              icon={activeAction === 'start' || start.isPending ? <BusyIndicator /> : <PlayCircleOutlined />}
              disabled={readOnlySnapshot || isChengtianIntegration || !!activeAction || save.isPending || deploy.isPending || isTransitioning}
              onClick={() => void handleStart()}>
              {isChengtianIntegration ? '等待授权' : activeAction === 'start' || start.isPending ? '启动中' : '启动'}
            </Button>
            <Dropdown trigger={['click']} placement="bottomRight" getPopupContainer={getNifiOverlayContainer}
              menu={{ items: [
                { key: 'advanced', label: '高级设置', icon: <EditOutlined />, onClick: openAdvancedSettings },
                ...(savedPipeline?.dsl.nodes.some(node => node.category === 'source' && syncSettings(node.config).deleteTargetData)
                  ? [{ key: 'cleanup', label: '清空目标数据并启动', danger: true, onClick: () => {
                    setCleanupAcknowledged(false);
                    setCleanupDialogOpen(true);
                  } }] : []),
              ] }}>
              <Button type="primary" className="canvas-start-actions__more" aria-label="启动高级设置菜单"
                icon={<DownOutlined />} disabled={isChengtianIntegration || !!activeAction || isTransitioning || save.isPending || deploy.isPending} />
            </Dropdown>
          </div>
        )}

        <Dropdown menu={{ items: moreMenu }} trigger={['click']} placement="bottomRight">
          <Button icon={<MoreOutlined />} />
        </Dropdown>

        <Tooltip title="关闭页签">
          <Button icon={<CloseOutlined />} onClick={handleCloseTab} />
        </Tooltip>
      </div>

      <Modal title="重新部署流程" open={Boolean(redeploy)} width={480} centered
        getContainer={getNifiOverlayContainer} confirmLoading={activeAction === 'deploy'}
        styles={{ body: { maxHeight: 'min(55vh, 420px)', overflowY: 'auto', overflowWrap: 'anywhere' } }}
        maskClosable={false} closable={activeAction !== 'deploy'} keyboard={activeAction !== 'deploy'}
        okText="重新部署" cancelText="取消"
        okButtonProps={{ disabled: isRunning || isTransitioning || readOnlySnapshot }}
        cancelButtonProps={{ disabled: activeAction === 'deploy' }}
        onCancel={() => { if (activeAction !== 'deploy') setRedeploy(undefined); }}
        onOk={() => void deployDesign()}>
        <p style={{ margin: '0 0 14px' }}>{redeploy?.reason}</p>
        {redeploy?.groupId && <Alert showIcon type="warning" message="重新部署会清空旧队列"
          description="新流程通过检查后，系统会清理旧流程中尚未处理和等待重试的数据。这些排队数据无法恢复。" />}
        {isRunning && <p style={{ margin: '12px 0 0' }}>请先停止当前流程，再重新部署。</p>}
        {redeployError && <Alert style={{ marginTop: 12 }} type="error" showIcon message={redeployError} />}
      </Modal>

      {attributeSyncOpen && currentPipelineId && <NifiAttributeSyncDialog pipelineId={currentPipelineId}
        onClose={() => setAttributeSyncOpen(false)} />}

      <Modal title="启动高级设置" className="canvas-sync-modal" open={startDialogOpen} width={760} style={{ top: 32 }}
        onCancel={() => setStartDialogOpen(false)} onOk={applyAdvancedSettings}
        okText="应用设置" cancelText="取消"
        getContainer={getNifiOverlayContainer} styles={{ body: { maxHeight: 'min(65vh, calc(100vh - 240px))', overflowY: 'auto' } }}>
        {sourceNodes.length > 1 && <div className="canvas-sync-source">来源：{sourceNode?.label}（其他来源在各自节点中设置）</div>}
        {supportsSyncSettings ? <SyncSettingsEditor value={startDraft} onChange={setStartDraft}
          targetNames={targetNames} />
          : <Empty description="当前来源使用原生接入配置，可在来源节点中修改。" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
        {otherSourcesNeedCleanup && <Alert type="warning" showIcon style={{ marginTop: 12 }} message="其他来源的已保存配置也要求清空目标表"
          description={<div>目标表：{targetNames.join('、')}</div>} />}
      </Modal>

      <Modal title="确认清空目标数据" open={cleanupDialogOpen} width={620}
        getContainer={getNifiOverlayContainer} onCancel={() => setCleanupDialogOpen(false)}
        onOk={() => void handleStart(true)} okText="确认并启动" cancelText="取消"
        okButtonProps={{ danger: true, disabled: !cleanupAcknowledged || !!activeAction,
          icon: activeAction === 'start' ? <BusyIndicator /> : undefined }}>
        <Alert type="warning" showIcon message="已保存的同步设置要求清空目标表"
          description={<><div>目标表：{targetNames.join('、') || '未配置目标表'}</div>
            <div>已有数据将被删除；清理失败时不会继续抽取。</div></>} />
        <Checkbox style={{ marginTop: 20 }} checked={cleanupAcknowledged}
          onChange={event => setCleanupAcknowledged(event.target.checked)}>我确认上述目标表及全部来源的清空范围</Checkbox>
      </Modal>

      <Modal
        getContainer={getNifiOverlayContainer}
        title={currentPipelineId ? '另存为' : '保存流程'}
        open={openSaveAs}
        onOk={async () => {
          if (!isCurrentSession() || actionLock.current) return;
          const name = saveAsDraft.trim();
          if (!name) { message.warning('请填写流程名称'); return; }
          actionLock.current = true;
          setOperationBusy(true);
          setActiveAction('save');
          let deploymentAttempted = false;
          let savedPipelineId = currentPipelineId;
          try {
            const isCopy = Boolean(currentPipelineId);
            const submitted = toDsl();
            const saved = await save.mutateAsync({ id: undefined, name, dsl: submitted, copy: isCopy });
            if (!isCurrentSession()) return;
            setCurrentPipeline(saved.id, saved.name);
            savedPipelineId = saved.id;
            if (!isCopy) {
              window.dispatchEvent(new CustomEvent('haitong:nifi-pipeline-saved', {
                detail: { pipelineId: saved.id },
              }));
            }
            setOpenSaveAs(false);
            deploymentAttempted = true;
            if (isChengtianIntegration) await deploySavedPipeline(saved.id, saved.name, submitted, isCopy ? null : getTid());
            else await syncSavedPipeline(saved, undefined, isCopy ? null : getTid());
          } catch (e: any) {
            message.destroy('start-flow');
            reportSaveOrDeployFailure(e, deploymentAttempted, '保存', savedPipelineId);
          } finally {
            actionLock.current = false;
            setOperationBusy(false);
            setActiveAction(null);
          }
        }}
        onCancel={() => {
          setOpenSaveAs(false);
        }}
        okText={deploy.isPending || save.isPending || activeAction === 'save' ? '保存中…' : '保存'}
        okButtonProps={{ disabled: save.isPending || deploy.isPending || !!activeAction,
          icon: save.isPending || deploy.isPending || activeAction === 'save' ? <BusyIndicator /> : undefined }}
        cancelButtonProps={{ disabled: save.isPending || deploy.isPending || !!activeAction }}
      >
        <Input
          placeholder="流程名称"
          value={saveAsDraft}
          onChange={(e) => setSaveAsDraft(e.target.value)}
          autoFocus
        />
      </Modal>

      <Modal
        getContainer={getNifiOverlayContainer}
        title="打开流程"
        open={openOpener}
        onCancel={() => setOpenOpener(false)}
        footer={null}
        width={520}
        styles={{ body: { maxHeight: 400, overflowY: 'auto' } }}
      >
        {list.isLoading ? (
          <div style={{ textAlign: 'center', padding: 24 }}><LoadingOutlined /> 加载中...</div>
        ) : !list.data || list.data.length === 0 ? (
          <Empty description="暂无已保存流程" />
        ) : (
          <List
            size="small"
            dataSource={list.data as any[]}
            renderItem={(p: any) => (
              <List.Item
                actions={[
                  <Button
                    key="open"
                    type="link"
                    loading={pendingOpenId === p.id && pendingOpen.isLoading}
                    disabled={!!pendingOpenId}
                    onClick={() => setPendingOpenId(p.id)}
                  >
                    {pendingOpenId === p.id && pendingOpen.isLoading ? '加载中' : '打开'}
                  </Button>,
                ]}
              >
                <List.Item.Meta
                  title={p.name}
                  description={
                    <span style={{ fontSize: 12, color: '#8c8c8c' }}>
                      {p.id} · {p.status ?? '-'}{p.updatedAt ? ` · ${new Date(p.updatedAt).toLocaleString()}` : ''}
                    </span>
                  }
                />
              </List.Item>
            )}
          />
        )}
      </Modal>

      <input
        ref={fileInputRef}
        type="file"
        accept="application/json,.json"
        style={{ display: 'none' }}
        onChange={(e) => {
          const f = e.target.files?.[0];
          if (f) handleImportFile(f);
          e.target.value = '';
        }}
      />
    </div>
  );
}
