import type { CanvasDsl } from '../types/dsl';
import { syncSettings, syncSettingsError } from './syncSettings.ts';

/** Keep a saved watermark editable even while full sync is selected. */
export function incrementalFieldVisible(key: string, config: Record<string, unknown>): boolean {
  if (key !== 'initialValue') return true;
  return syncSettings(config).syncMode === 'INCREMENTAL' && config.initialStrategy === 'START_AT_VALUE';
}

export function mongoSyncMode(config: Record<string, unknown>) {
  return syncSettings({ ...config, syncMode: config.syncMode || 'FULL' }).syncMode;
}

export function mongoIncrementalConfigurationError(config: Record<string, unknown>): string | undefined {
  const mode = mongoSyncMode(config);
  if (mode === 'FULL') return;
  if (!['INCREMENTAL', 'FULL_THEN_INCR'].includes(mode)) return 'MongoDB同步方式只支持全量查询或时间字段增量';
  const field = String(config.incrementalColumn ?? '').trim();
  if (field.length > 128 || !/^[\p{L}_@][\p{L}\p{N}_@-]*(\.[\p{L}_@][\p{L}\p{N}_@-]*)*$/u.test(field))
    return 'MongoDB增量需要有效的时间字段名，支持嵌套文档路径';
  for (const key of ['lookbackSeconds', 'safetyLagSeconds']) {
    const value = config[key] ?? (key === 'lookbackSeconds' ? 5 : 1);
    if (!Number.isInteger(Number(value)) || Number(value) < 0 || Number(value) > 86400) return 'MongoDB回看与滞后秒数必须是0～86400的整数';
  }
  const batch = Number(config.batchSize ?? 1000);
  if (!Number.isInteger(batch) || batch < 1 || batch > 100000) return 'MongoDB增量单批最大条数必须是1～100000的整数';
  if (config.queryLimit != null && String(config.queryLimit).trim() && Number(config.queryLimit) !== 0)
    return 'MongoDB增量不允许单次文档总量截断，请清空单次最大文档数';
  try { if (Object.keys(JSON.parse(String(config.sortJson || '{}'))).length) return 'MongoDB增量固定按时间字段和_id升序，请清空自定义排序'; }
  catch { return 'MongoDB排序必须是有效的JSON文档'; }
  const initial = String(config.initialStrategy || 'START_AT_BEGINNING');
  if (!['START_AT_BEGINNING', 'START_AT_CURRENT_MAX', 'START_AT_VALUE'].includes(initial)) return 'MongoDB首次启动策略无效';
  if (mode === 'INCREMENTAL' && initial === 'START_AT_VALUE') {
    const value = String(config.initialValue ?? '');
    if (!/^\d{4}-\d{2}-\d{2}T.*(?:Z|[+-]\d{2}:\d{2})$/.test(value) || !Number.isFinite(Date.parse(value)))
      return 'MongoDB起始值必须是带时区的ISO时间，例如2026-01-01T00:00:00Z';
  }
}

/** Validate only the saved/user-edited configuration; never fetch or backfill registration values. */
export function incrementalConfigurationError(dsl: CanvasDsl): string | undefined {
  for (const node of dsl.nodes) {
    if (node.category !== 'source' || ['source.api', 'source.ftp', 'source.sftp', 'source.kafka', 'source.minio',
      'source.hdfs', 'source.hbase', 'source.elasticsearch', 'source.iotdb'].includes(node.manifestKey)) continue;
    const error = node.manifestKey === 'source.mongodb' ? mongoIncrementalConfigurationError(node.config)
      : syncSettingsError(node.config, syncSettings(node.config));
    if (error) return `${node.label}：${error}`;
  }
}
