import { useEffect, useMemo, useState } from 'react';
import { Drawer, Segmented, Empty, Button, App as AntdApp, Tag, Tooltip, Alert } from 'antd';
import { CopyOutlined, AimOutlined, ClearOutlined, ReloadOutlined, CloseOutlined } from '@ant-design/icons';
import { useErrorPanelStore } from '@haitong/stores/errorPanelStore';
import { useCanvasStore } from '@haitong/stores/canvasStore';
import { getNifiOverlayContainer } from './overlayContainer';
import { mergeFlowErrors } from '../utils/flowActionFailure';
import { groupActiveFlowErrors } from '../runtime/activeFlowErrors';
import { visibleFlowErrors, visibleFlowBulletins } from '../runtime/dismissedFlowErrors';
import {
  useFlowErrors,
  useClearFlowErrors,
  useFlowStatus,
  useLiveFlowBulletins,
  type FlowError,
  type ErrorPhase,
} from '@haitong/api/pipelines';

type FilterValue = 'ALL' | ErrorPhase;

function relativeTime(iso: string): string {
  const t = new Date(iso).getTime();
  if (Number.isNaN(t)) return iso;
  const diff = Math.floor((Date.now() - t) / 1000);
  if (diff < 5) return '刚刚';
  if (diff < 60) return `${diff}秒前`;
  if (diff < 3600) return `${Math.floor(diff / 60)}分钟前`;
  if (diff < 86400) return `${Math.floor(diff / 3600)}小时前`;
  return new Date(iso).toLocaleString();
}

function bandColor(e: FlowError): string {
  if (e.level === 'WARNING') return '#faad14';
  switch (e.phase) {
    case 'VALIDATION': return '#fa8c16'; // 橙
    case 'DEPLOYMENT': return '#ff4d4f'; // 红
    case 'RUNTIME':    return '#cf1322'; // 深红
  }
}

function phaseLabel(p: ErrorPhase): string {
  return p === 'VALIDATION' ? '配置错误' : p === 'DEPLOYMENT' ? '部署错误' : '运行错误';
}

export default function ErrorPanel() {
  const visible = useErrorPanelStore((s) => s.visible);
  const close = useErrorPanelStore((s) => s.close);
  const failures = useErrorPanelStore((s) => s.failures);
  const failureSequence = useErrorPanelStore((s) => s.failureSequence);
  const pipelineId = useCanvasStore((s) => s.currentPipelineId);
  const dismissed = useErrorPanelStore(s => pipelineId ? s.dismissed[pipelineId] : undefined);
  const nodes = useCanvasStore((s) => s.nodes);
  const focusNode = useCanvasStore((s) => s.focusNode);
  const openDrawer = useCanvasStore((s) => s.openDrawer);
  const { message } = AntdApp.useApp();
  const [filter, setFilter] = useState<FilterValue>('ALL');
  const [height, setHeight] = useState(420);

  const errorsQuery = useFlowErrors(pipelineId);
  const status = useFlowStatus(pipelineId);
  const bulletins = useLiveFlowBulletins(pipelineId, status.data?.deployed === true, false);
  const clearMut = useClearFlowErrors();

  const history = useMemo(() => visibleFlowErrors(mergeFlowErrors(errorsQuery.data ?? [],
    failures.filter(row => row.pipelineId === pipelineId).map(row => row.error)), dismissed), [errorsQuery.data, failures, pipelineId, dismissed]);
  const live = useMemo(() => {
    const alerts = visibleFlowBulletins(bulletins.data ?? [], dismissed);
    const mapped = Object.values(groupActiveFlowErrors(status.data, alerts, new Set(Object.keys(nodes)))).flat();
    const byId = new Map(mapped.map(error => [error.id, error]));
    return alerts.map((alert): FlowError => byId.get(`live-${alert.id}`) ?? ({
      id: `live-${alert.id}`, phase: 'RUNTIME', level: alert.level,
      nodeLabel: alert.sourceName, message: alert.message, occurredAt: alert.timestamp,
    }));
  }, [bulletins.data, status.data, nodes, dismissed]);
  const list = useMemo(() => [...live, ...history.filter(row => !live.some(alert =>
    row.phase === 'RUNTIME' && row.nodeLabel === alert.nodeLabel && alert.message.startsWith(row.message)))], [live, history]);
  useEffect(() => { if (visible) setFilter('ALL'); }, [visible, failureSequence, pipelineId]);
  const counts = useMemo(() => {
    const c: Record<FilterValue, number> = { ALL: list.length, VALIDATION: 0, DEPLOYMENT: 0, RUNTIME: 0 };
    for (const e of list) c[e.phase]++;
    return c;
  }, [list]);
  const filtered = filter === 'ALL' ? list : list.filter((e) => e.phase === filter);

  const copyToClipboard = async (text: string) => {
    if (navigator.clipboard && window.isSecureContext) {
      try {
        await navigator.clipboard.writeText(text);
        message.success('已复制错误信息');
        return;
      } catch {
        // clipboard API failed, fall back to execCommand
      }
    }
    // Fallback: use textarea + execCommand
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.style.position = 'fixed';
    textarea.style.opacity = '0';
    document.body.appendChild(textarea);
    textarea.select();
    try {
      document.execCommand('copy');
      message.success('已复制错误信息');
    } catch {
      message.error('复制失败');
    } finally {
      document.body.removeChild(textarea);
    }
  };

  const handleCopy = (e: FlowError) => {
    const txt = [
      `[${phaseLabel(e.phase)}/${e.level}] ${e.message}`,
      e.nodeLabel ? `节点: ${e.nodeLabel}` : null,
      e.fieldKey ? `字段: ${e.fieldKey}` : null,
      e.detail ? `详情: ${e.detail}` : null,
      e.suggestion ? `建议: ${e.suggestion}` : null,
      `时间: ${e.occurredAt}`,
    ].filter(Boolean).join('\n');
    copyToClipboard(txt);
  };

  const handleLocate = (e: FlowError) => {
    if (!e.nodeId) {
      message.info('该错误未关联到具体节点');
      return;
    }
    focusNode(e.nodeId);
    openDrawer(e.nodeId);
  };

  const handleClear = async () => {
    if (!pipelineId) return;
    try {
      const result = await clearMut.mutateAsync(pipelineId);
      message.success(result.nativeCleared ? '已清空错误记录和告警' : '已清空当前画布的错误记录与提示');
    } catch (err) {
      const failure = err as { response?: { data?: { message?: string } }; message?: string };
      message.error(failure?.response?.data?.message ?? failure?.message ?? '清空错误与告警失败');
    }
  };

  return (
    <>
    <Drawer
      getContainer={getNifiOverlayContainer}
      className="error-panel-drawer"
      title={
        <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
          <Tooltip title="同时显示 NiFi 当前公告与平台历史记录。">
            <span>错误与告警记录</span>
          </Tooltip>
          <Tag color="default">{counts.ALL}</Tag>
        </div>
      }
      placement="bottom"
      height={height}
      open={visible}
      onClose={close}
      closeIcon={null}
      mask={false}
      extra={(
        <div className="error-panel-actions">
          <Tooltip title="刷新">
            <Button size="small" aria-label="刷新错误记录" icon={<ReloadOutlined />} onClick={() => {
              void errorsQuery.refetch();
              if (status.data?.deployed) void bulletins.refetch();
            }} />
          </Tooltip>
          <Tooltip title="清空当前流程的错误记录、告警和节点提示，后续新错误仍会显示">
            <Button size="small" icon={<ClearOutlined />} danger onClick={handleClear} loading={clearMut.isPending}
              disabled={clearMut.isPending || !pipelineId || (history.length === 0 && live.length === 0)}>
              清空记录
            </Button>
          </Tooltip>
          <Tooltip title="关闭">
            <Button className="error-panel-close" size="small" type="text" aria-label="关闭错误与告警面板" icon={<CloseOutlined />} onClick={close} />
          </Tooltip>
        </div>
      )}
      styles={{ body: { padding: 12, display: 'flex', flexDirection: 'column', minHeight: 0 } }}
    >
      <div
        className="error-panel-resizer"
        onMouseDown={(event) => {
          event.preventDefault();
          const startY = event.clientY;
          const startHeight = height;
          const onMove = (moveEvent: MouseEvent) => {
            const next = startHeight + startY - moveEvent.clientY;
            setHeight(Math.min(Math.max(next, 260), Math.floor(window.innerHeight * 0.85)));
          };
          const onUp = () => {
            window.removeEventListener('mousemove', onMove);
            window.removeEventListener('mouseup', onUp);
          };
          window.addEventListener('mousemove', onMove);
          window.addEventListener('mouseup', onUp);
        }}
      />
      <Segmented
        value={filter}
        onChange={(v) => setFilter(v as FilterValue)}
        options={[
          { value: 'ALL',        label: `全部 (${counts.ALL})` },
          { value: 'DEPLOYMENT', label: `部署 (${counts.DEPLOYMENT})` },
          { value: 'RUNTIME',    label: `运行 (${counts.RUNTIME})` },
          { value: 'VALIDATION', label: `配置 (${counts.VALIDATION})` },
        ]}
        style={{ marginBottom: 12 }}
      />
      <div style={{ flex: 1, overflowY: 'auto' }}>
        {errorsQuery.isError && (
          <Alert type="error" showIcon message="错误列表加载失败" description={errorsQuery.error.message} style={{ marginBottom: 12 }} />
        )}
        {filtered.length === 0 ? (
          <Empty description={errorsQuery.isError ? '请重试加载' : errorsQuery.isFetching ? '正在加载错误记录…' : '暂无错误'} image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ marginTop: 32 }} />
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {filtered.map((e) => (
              <div
                key={e.id}
                className="error-panel-card"
                style={{
                  display: 'flex',
                  borderRadius: 6,
                  overflow: 'hidden',
                }}
              >
                <div style={{ width: 4, background: bandColor(e) }} />
                <div style={{ flex: 1, padding: '8px 12px' }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}>
                    <Tag color={e.level === 'ERROR' ? 'red' : 'orange'} style={{ margin: 0 }}>
                      {e.level === 'ERROR' ? '错误' : '警告'}
                    </Tag>
                    <Tag style={{ margin: 0 }}>{e.id.startsWith('live-') ? 'NiFi 告警' : phaseLabel(e.phase)}</Tag>
                    {e.nodeLabel && (
                      <Tag color="blue" style={{ margin: 0 }}>{e.nodeLabel}</Tag>
                    )}
                    {e.fieldKey && (
                      <Tag color="purple" style={{ margin: 0 }}>{e.fieldKey}</Tag>
                    )}
                    <span style={{ flex: 1 }} />
                    <Tooltip title={e.occurredAt}>
                      <span style={{ fontSize: 12, color: 'var(--text-tertiary)' }}>{relativeTime(e.occurredAt)}</span>
                    </Tooltip>
                  </div>
                  <div style={{ fontSize: 13, color: 'var(--text-primary)', wordBreak: 'break-word' }}>{e.message}</div>
                  {e.detail && (
                    <div style={{ fontSize: 12, color: 'var(--text-secondary)', marginTop: 4, wordBreak: 'break-word', whiteSpace: 'pre-wrap' }}>
                      {e.detail}
                    </div>
                  )}
                  {e.suggestion && (
                    <div style={{ fontSize: 12, color: 'var(--error-suggestion)', marginTop: 4, wordBreak: 'break-word' }}>
                      建议: {e.suggestion}
                    </div>
                  )}
                  <div style={{ marginTop: 6, display: 'flex', gap: 8 }}>
                    <Button size="small" icon={<CopyOutlined />} onClick={() => handleCopy(e)}>
                      复制错误
                    </Button>
                    {e.nodeId && (
                      <Button size="small" type="link" icon={<AimOutlined />} onClick={() => handleLocate(e)}>
                        定位到节点
                      </Button>
                    )}
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>
    </Drawer>
    </>
  );
}
