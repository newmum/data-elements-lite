import { apiClient } from './client';
import {preciseJsonResponse} from '../utils/preciseJson.ts';
import { isRecordLookup, previewInlineRecordLookup, type RecordLookup } from '../utils/recordLookup';

let fieldMappingApiUnavailable = false;

export interface FieldMeta {
  name: string;
  path?: string;
  type?: string;
  logicalType?: string;
  nullable?: boolean;
  isPk?: boolean;
  hasDefault?: boolean;
  sensitive?: boolean;
  length?: number; precision?: number; scale?: number;
}

export interface MappingIssue {
  path: string;
  value?: unknown;
  message: string;
  severity: 'ERROR' | 'WARN';
  code: string;
  suggestions?: string[];
}

export interface ValidationResponse {
  valid: boolean;
  errors: MappingIssue[];
  warnings: MappingIssue[];
  schemaCompare?: { sourceFields: FieldMeta[]; targetFields: FieldMeta[] };
}

export interface PreviewResponse {
  resultRows: Record<string, unknown>[];
  rowResults: { rowIndex: number; success: boolean; errors: string[] }[];
  stats: Record<string, unknown>;
}

export interface RecommendResponse {
  spec: FieldMappingSpec;
  recommendations: Array<{
    id: string;
    from: string;
    to: string;
    fromType?: string;
    toType?: string;
    reason: string;
    confidence: number;
  }>;
}

export interface CompileResponse {
  mode: string;
  query: string | null;
  plan?: { executionPlan: UnifiedMappingDraft; planHash: string; engineVersion: string; outputFields: string[]; dictionaryGroupCount: number };
  nifiComponentConfig: Record<string, unknown>;
}

export interface UnifiedMappingDraft {
  schemaVersion: '2.0';
  executionEngine?: 'JAVA_RECORD';
  policies: Record<string, unknown>;
  dictionaryBindings?: Record<string, Record<string, unknown>>;
  rules: UnifiedMappingRule[];
  [key: string]: unknown;
}
export interface UnifiedMappingRule {
  [key:string]:unknown;
  ruleId: string; enabled?: boolean; comment?: string; onError?: string;
  input: { kind: string; name?: string; value?: unknown; expression?: string; generator?: string };
  target: { name: string; logicalType?: string; nullable?: boolean; length?: number; precision?: number; scale?: number };
  steps: { stepId?: string; operator: string; args?: Record<string, unknown>; onError?:string; defaultValue?:unknown; uiRole?:string; [key:string]:unknown }[];
  defaultValue?:unknown;
  when?: unknown; then?: unknown; else?: unknown;
}
export async function fieldMappingCapabilities() {
  return (await apiClient.get<{ engineVersion: string; functions: { name: string; previewSupported: boolean; runtimeSupported: boolean; parameterSchema: FunctionParameter[]; additionalParametersAllowed: boolean }[] }>('/map/field/caps')).data;
}
export interface FunctionParameter { index: number; name: string; type: string; required: boolean; defaultValue: unknown; choices: string[] }
export type FunctionParameterSchema = FunctionParameter[] & { additionalParametersAllowed?: boolean };
export interface MappingTableRef { datasourceId: string; tableId?: string; table?: string }
export interface MappingTargetRef { nodeId: string; label?: string; reference: MappingTableRef }
export interface MappingTargetSnapshot extends MappingTargetRef { fields: (FieldMeta & { comment?: string; physicalType?: string })[]; hash?: string }
export interface MappingSchemaContract extends Record<string, unknown> {
  source?: (FieldMeta & { comment?: string; physicalType?: string })[];
  target?: (FieldMeta & { comment?: string; physicalType?: string })[];
  targets?: MappingTargetSnapshot[];
}
export interface MappingVersionRow { tid: string; node_id?: string; plan_revision?: number; draft_revision?: number; plan_hash?: string; resource_key?: string; version_no?: number; created_time: string }
export const mappingVersions = {
  dictionaryTables: async (params:{datasourceId:string;search?:string;page?:number;size?:number}) => (await apiClient.get<{rows:{tid:string;table_name:string;table_name_cn?:string}[];total:number;page:number;size:number}>('/map/dict/tables',{params})).data,
  dictionaryColumns: async (datasourceId:string,tableId:string) => (await apiClient.get<FieldMeta[]>('/map/dict/fields',{params:{datasourceId,tableId}})).data,
  plans: async (params: Record<string,unknown>) => (await apiClient.get<{rows:MappingVersionRow[];total:number}>('/map/plan/list',{params})).data,
  plan: async (id: string,pipelineId: string) => (await apiClient.get<UnifiedMappingDraft>(`/map/plan/detail?id=${encodeURIComponent(id)}`,{params:{pipelineId}})).data,
  templates: async (params: Record<string,unknown>) => (await apiClient.get<{rows:MappingVersionRow[];total:number}>('/map/template/list',{params})).data,
  saveTemplate: async (name:string,spec:UnifiedMappingDraft) => (await apiClient.post('/map/template/save',{name,spec})).data,
  importTemplate: async (id:string,body:Record<string,unknown>) => (await apiClient.post<UnifiedMappingDraft>(`/map/template/import?id=${encodeURIComponent(id)}`,body)).data,
  snapshot: async (name:string,definition:Record<string,unknown>) => (await apiClient.post<{id:string;hash:string;version:number}>('/map/dict/snapshot',{name,definition})).data,
  schema: async (sourceRef?:MappingTableRef,targetRef?:MappingTableRef,verifyPhysical=false,targetRefs:MappingTargetRef[]=[]) => (await apiClient.post<MappingSchemaContract>('/map/field/schema',{sourceRef,targetRef,verifyPhysical,...(targetRefs.length?{targetRefs}:{})})).data,
  sample: async (spec:UnifiedMappingDraft,sourceRef:MappingTableRef,limit:number) => (await apiClient.post<PreviewResponse&{sampleRows:Record<string,unknown>[]}>('/map/field/sample',{spec,sourceRef,limit},{transformResponse:[preciseJsonResponse]})).data,
  upgrade: async (pipelineId:string,nodeId:string,expectedPlanHash:string) => {const pipeline=(await apiClient.get<{updatedAt:number}>(`/flow/manage/detail?id=${encodeURIComponent(pipelineId)}`)).data;return (await apiClient.post('/map/run/upgrade',{pipelineId,nodeId,expectedUpdatedAt:pipeline.updatedAt,expectedPlanHash,start:true})).data;},
  startPublished: async (pipelineId:string) => {const pipeline=(await apiClient.get<{updatedAt:number}>(`/flow/manage/detail?id=${encodeURIComponent(pipelineId)}`)).data;return (await apiClient.post('/map/run/start',{pipelineId,expectedUpdatedAt:pipeline.updatedAt})).data;},
};

export interface TransformSpec {
  fn: string;
  args?: unknown[];
  onError?: 'NULL' | 'SKIP_ROW' | 'KEEP_ORIGINAL';
}

export interface LookupSpec extends RecordLookup {
  sql?: string;
  resultColumn?: string;
  dataSource?: string | Record<string, unknown>;
  onMissing?: 'NULL' | 'KEEP_SOURCE' | 'FAIL';
}

export type MappingRule = {
  from?: string;
  fromList?: string[];
  constant?: string | number | boolean | null;
  expression?: string;
  lookup?: LookupSpec;
  when?: string;
  then?: MappingRule;
  else?: MappingRule;
  to?: string;
  transform?: TransformSpec;
  comment?: string;
  enabled?: boolean;
  sourceType?: string;
  targetType?: string;
  targetNullable?: boolean;
  targetLength?: number;
  targetPrecision?: number;
  targetScale?: number;
};

export interface FieldMappingSpec {
  version: '1.0';
  passthroughUnmapped?: boolean;
  passthroughCaseSensitive?: boolean;
  exclude?: string[];
  onMissingSource?: 'NULL' | 'SKIP_ROW' | 'FAIL';
  onTypeMismatch?: 'CAST' | 'SKIP_ROW' | 'FAIL';
  defaultLocale?: string;
  mappings: MappingRule[];
  schemaContract?: MappingSchemaContract;
}

export const emptyFieldMappingSpec = (): FieldMappingSpec => ({
  version: '1.0',
  passthroughUnmapped: false,
  passthroughCaseSensitive: true,
  onMissingSource: 'NULL',
  onTypeMismatch: 'CAST',
  defaultLocale: 'zh-CN',
  mappings: [],
});

export async function migrateFieldMapping(spec: unknown) {
  if (fieldMappingApiUnavailable) return normalizeLocalSpec(spec);
  try {
    const { data } = await apiClient.post<FieldMappingSpec>('/map/field/convert', { spec });
    return data;
  } catch (error) {
    if (isNotFound(error)) return normalizeLocalSpec(spec);
    throw error;
  }
}

export async function validateFieldMapping(spec: FieldMappingSpec | UnifiedMappingDraft, sourceSchema: FieldMeta[] = [], targetSchema: FieldMeta[] = []) {
  try {
    const { data } = await apiClient.post<ValidationResponse>('/map/field/check', { spec, sourceSchema, targetSchema });
    return data;
  } catch (error) {
    if (isNotFound(error)) throw new Error('正式规则校验服务不可用；草稿仍可编辑，请恢复后端服务后重试');
    throw error;
  }
}

export async function previewFieldMapping(spec: FieldMappingSpec | UnifiedMappingDraft, sampleRows: Record<string, unknown>[]) {
  try {
    const { data } = await apiClient.post<PreviewResponse>('/map/field/preview', { spec, sampleRows },{transformResponse:[preciseJsonResponse]});
    return data;
  } catch (error) {
    if (isNotFound(error)) throw new Error('正式预览服务不可用；本次没有生成转换结果');
    throw error;
  }
}

export async function recommendFieldMapping(sourceSchema: FieldMeta[], targetSchema: FieldMeta[]) {
  if (fieldMappingApiUnavailable) return recommendLocal(sourceSchema, targetSchema);
  try {
    const { data } = await apiClient.post<RecommendResponse>('/map/field/recommend', { sourceSchema, targetSchema });
    return data;
  } catch (error) {
    if (isNotFound(error)) return recommendLocal(sourceSchema, targetSchema);
    throw error;
  }
}

export async function compileFieldMapping(spec: FieldMappingSpec | UnifiedMappingDraft, sourceSchema: FieldMeta[] = [], targetSchema: FieldMeta[] = []) {
  try {
    const { data } = await apiClient.post<CompileResponse>('/map/field/compile', { spec, sourceSchema, targetSchema });
    return data;
  } catch (error) {
    if (isNotFound(error)) throw new Error('正式计划编译服务不可用；请恢复后端后再编译');
    throw error;
  }
}

function isNotFound(error: unknown) {
  const notFound = typeof error === 'object'
    && error !== null
    && 'response' in error
    && (error as { response?: { status?: number } }).response?.status === 404;
  if (notFound) fieldMappingApiUnavailable = true;
  return notFound;
}

function normalizeLocalSpec(raw: unknown): FieldMappingSpec {
  if (typeof raw === 'string' && raw.trim()) {
    try {
      return normalizeLocalSpec(JSON.parse(raw));
    } catch {
      return emptyFieldMappingSpec();
    }
  }
  if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
    const object = raw as Record<string, unknown>;
    if (object.version === '1.0' && Array.isArray(object.mappings)) {
      return { ...emptyFieldMappingSpec(), ...object, mappings: object.mappings.map((rule) => normalizeRuleLocal(rule as MappingRule)) };
    }
    const mappings = Object.entries(object)
      .filter(([from, to]) => typeof to === 'string' && normalizePathLocal(from) !== '/source_field')
      .map(([from, to]) => ({ from: normalizePathLocal(from), to: normalizePathLocal(String(to)) }));
    return { ...emptyFieldMappingSpec(), mappings };
  }
  return emptyFieldMappingSpec();
}

function validateLocal(spec: FieldMappingSpec, sourceSchema: FieldMeta[], targetSchema: FieldMeta[]): ValidationResponse {
  const errors: MappingIssue[] = [];
  const warnings: MappingIssue[] = [];
  const sourceSet = new Set(sourceSchema.map((field) => normalizePathLocal(field.path ?? field.name)).filter(Boolean));
  const targetSet = new Set(targetSchema.map((field) => normalizePathLocal(field.path ?? field.name)).filter(Boolean));

  spec.mappings.forEach((mapping, index) => {
    if (mapping.enabled === false) return;
    const path = `mappings[${index}]`;
    if (!mapping.to) errors.push(issue(`${path}.to`, '目标字段不能为空', 'EMPTY_TARGET'));
    if (mapping.to && !isSimpleRecordPath(mapping.to)) errors.push(issue(`${path}.to`, '目标字段只支持数据库字段名或一级 RecordPath', 'INVALID_TARGET'));
    if (mapping.lookup && !isRecordLookup(mapping.lookup) && !mapping.lookup.sql?.trim()) {
      errors.push(issue(`${path}.lookup.sql`, '字典查询映射的 SQL 查询语句不能为空', 'EMPTY_LOOKUP_SQL'));
    }
    if (!mapping.from && !mapping.fromList?.length && !('constant' in mapping) && !mapping.expression && !mapping.lookup && !mapping.when) {
      errors.push(issue(path, '请配置源字段、常量、表达式、字典查询或条件规则', 'EMPTY_SOURCE'));
    }
    pathsFromRuleLocal(mapping).forEach((from) => {
      if (!isSimpleRecordPath(from)) errors.push(issue(`${path}.from`, '源字段只支持数据库字段名或一级 RecordPath', 'INVALID_SOURCE'));
      if (sourceSet.size > 0 && !sourceSet.has(normalizePathLocal(from))) warnings.push(issue(`${path}.from`, `源字段 ${displayPathLocal(from)} 不在当前源字段列表中`, 'SOURCE_NOT_FOUND', 'WARN'));
    });
    if (mapping.to && targetSet.size > 0 && !targetSet.has(normalizePathLocal(mapping.to))) {
      warnings.push(issue(`${path}.to`, `目标字段 ${displayPathLocal(mapping.to)} 不在当前目标字段列表中`, 'TARGET_NOT_FOUND', 'WARN'));
    }
  });

  return { valid: errors.length === 0, errors, warnings, schemaCompare: { sourceFields: sourceSchema, targetFields: targetSchema } };
}

function previewLocal(spec: FieldMappingSpec, sampleRows: Record<string, unknown>[]): PreviewResponse {
  const rows = sampleRows.length ? sampleRows : [{}];
  const resultRows = rows.map((row) => {
    const out: Record<string, unknown> = {};
    spec.mappings.forEach((mapping) => {
      if (mapping.enabled === false || !mapping.to) return;
      const target = displayPathLocal(mapping.to);
      if ('constant' in mapping) out[target] = mapping.constant;
      else if (mapping.expression) out[target] = renderExpressionLocal(mapping.expression, row);
      else if (mapping.lookup) out[target] = previewLookupLocal(mapping.lookup, row, mapping.from);
      else if (mapping.fromList?.length) out[target] = mapping.fromList.map((from) => row[displayPathLocal(from)] ?? '').join(String(mapping.transform?.args?.[0] ?? ''));
      else if (mapping.from) out[target] = row[displayPathLocal(mapping.from)] ?? null;
    });
    return out;
  });
  return { resultRows, rowResults: rows.map((_, rowIndex) => ({ rowIndex, success: true, errors: [] })), stats: { fallback: true, rows: rows.length } };
}

function recommendLocal(sourceSchema: FieldMeta[], targetSchema: FieldMeta[]): RecommendResponse {
  const recommendations = targetSchema.flatMap((target) => {
    const targetName = normalizeNameLocal(target.name);
    const scored = sourceSchema
      .map((source) => ({ source, score: scoreNameLocal(source.name, target.name) }))
      .sort((a, b) => b.score.confidence - a.score.confidence);
    const best = scored[0];
    if (!best || best.score.confidence < 0.55) return [];
    const exact = normalizeNameLocal(best.source.name) === targetName;
    return [{
      id: `${best.source.name}->${target.name}`,
      from: normalizePathLocal(best.source.path ?? best.source.name),
      to: normalizePathLocal(target.path ?? target.name),
      fromType: best.source.type,
      toType: target.type,
      reason: exact ? '字段名完全一致' : best.score.reason,
      confidence: exact ? 0.98 : best.score.confidence,
    }];
  });
  return { spec: { ...emptyFieldMappingSpec(), mappings: recommendations.map((item) => ({ from: item.from, to: item.to })) }, recommendations };
}

function compileLocal(spec: FieldMappingSpec, sourceSchema: FieldMeta[], targetSchema: FieldMeta[]): CompileResponse {
  if (spec.mappings.some((mapping) => mapping.enabled !== false && isRecordLookup(mapping.lookup))) {
    throw new Error('多值翻译需要后端服务生成 NiFi 记录处理组件');
  }
  const columns = spec.mappings
    .filter((mapping) => mapping.enabled !== false && mapping.to)
    .map((mapping) => `${selectExpressionLocal(mapping)} AS ${quoteIdentifierLocal(displayPathLocal(mapping.to))}`);
  const query = columns.length ? `SELECT ${columns.join(', ')} FROM FLOWFILE` : 'SELECT * FROM FLOWFILE';
  return { mode: 'QUERY_RECORD', query, nifiComponentConfig: { 'Record Reader': 'JsonTreeReader', 'Record Writer': 'JsonRecordSetWriter', fallback: true, sourceSchema, targetSchema } };
}

function normalizeRuleLocal(rule: MappingRule): MappingRule {
  return {
    ...rule,
    from: rule.from ? normalizePathLocal(rule.from) : rule.from,
    to: rule.to ? normalizePathLocal(rule.to) : rule.to,
    fromList: rule.fromList?.map(normalizePathLocal).filter(Boolean),
  };
}

function pathsFromRuleLocal(rule: MappingRule) {
  const paths: string[] = [];
  if (rule.from) paths.push(rule.from);
  rule.fromList?.forEach((path) => paths.push(path));
  if (rule.lookup?.sql) lookupFieldRefsLocal(rule.lookup.sql).forEach((path) => paths.push(path));
  return paths;
}

function selectExpressionLocal(rule: MappingRule) {
  if ('constant' in rule) return literalLocal(rule.constant);
  if (rule.lookup?.sql) return lookupExpressionLocal(rule.lookup, rule.from);
  if (rule.fromList?.length) return `CONCAT(${rule.fromList.map((path) => quoteIdentifierLocal(displayPathLocal(path))).join(', ')})`;
  if (rule.expression) return literalLocal(rule.expression);
  if (rule.from) return quoteIdentifierLocal(displayPathLocal(rule.from));
  return 'NULL';
}

function lookupFieldRefsLocal(sql: string) {
  const paths: string[] = [];
  const re = /\$\{field:([^}]+)}/g;
  let match: RegExpExecArray | null;
  while ((match = re.exec(sql))) paths.push(normalizePathLocal(match[1]));
  return paths;
}

function lookupExpressionLocal(lookup: LookupSpec, sourceField?: string) {
  const sourceIdentifier = sourceField ? quoteIdentifierLocal(displayPathLocal(sourceField)) : '?';
  const resolved = (lookup.sql ?? '')
    .replace(/\$\{field:([^}]+)}/g, (_, field) => quoteIdentifierLocal(displayPathLocal(field)))
    .replace(/\?/g, sourceIdentifier);
  const trimmed = resolved.trim().replace(/;+\s*$/, '');
  return trimmed ? `(${trimmed})` : 'NULL';
}

function previewLookupLocal(lookup: LookupSpec, row: Record<string, unknown>, sourceField?: string) {
  if (isRecordLookup(lookup)) {
    if (lookup.query) throw new Error('多值字典翻译需要后端服务进行预览');
    return previewInlineRecordLookup(row[displayPathLocal(sourceField)], lookup);
  }
  const refs = lookupFieldRefsLocal(lookup.sql ?? '').map(displayPathLocal);
  const bound = refs.map((field) => `${field}=${row[field] ?? ''}`).join(', ');
  const column = lookup.resultColumn ? `.${lookup.resultColumn}` : '';
  return `「字典查询${column}${bound ? `（${bound}）` : ''}」`;
}

function renderExpressionLocal(expression: string, row: Record<string, unknown>) {
  return expression.replace(/\$\{field:([^}]+)}/g, (_, field) => String(row[displayPathLocal(field)] ?? ''));
}

function normalizePathLocal(value: string) {
  const raw = (value ?? '').trim();
  if (!raw) return '';
  if (raw.startsWith('/')) return raw;
  return `/${raw.replaceAll('.', '/')}`;
}

function displayPathLocal(value?: string) {
  const raw = (value ?? '').trim();
  return raw.startsWith('/') ? raw.slice(1) : raw;
}

function isSimpleRecordPath(value: string) {
  return /^\/?[A-Za-z_][A-Za-z0-9_]*$/.test(value.trim());
}

function normalizeNameLocal(value: string) {
  return value.toLowerCase().replace(/[^a-z0-9\u4e00-\u9fa5]/g, '');
}

function scoreNameLocal(source: string, target: string) {
  const a = normalizeNameLocal(source);
  const b = normalizeNameLocal(target);
  if (!a || !b) return { reason: '字段名相似', confidence: 0 };
  if (a === b) return { reason: /[\u4e00-\u9fa5]/.test(a) ? '中文名完全匹配' : '字段名完全一致', confidence: 1 };
  if (a.includes(b) || b.includes(a)) return { reason: /[\u4e00-\u9fa5]/.test(a + b) ? '中文名相似' : '字段名相似', confidence: 0.82 };
  const distance = levenshteinLocal(a, b);
  return { reason: /[\u4e00-\u9fa5]/.test(a + b) ? '中文名相似' : '字段名相似', confidence: Math.max(0, 1 - distance / Math.max(a.length, b.length)) };
}

function levenshteinLocal(a: string, b: string) {
  const costs = Array.from({ length: b.length + 1 }, (_, i) => i);
  for (let i = 1; i <= a.length; i++) {
    let previous = i - 1;
    costs[0] = i;
    for (let j = 1; j <= b.length; j++) {
      const current = costs[j];
      costs[j] = Math.min(costs[j] + 1, costs[j - 1] + 1, previous + (a[i - 1] === b[j - 1] ? 0 : 1));
      previous = current;
    }
  }
  return costs[b.length];
}

function quoteIdentifierLocal(value: string) {
  return `"${value.replaceAll('"', '""')}"`;
}

function literalLocal(value: unknown) {
  if (value === null || value === undefined) return 'NULL';
  if (typeof value === 'number') return String(value);
  if (typeof value === 'boolean') return value ? 'TRUE' : 'FALSE';
  return `'${String(value).replaceAll("'", "''")}'`;
}

function issue(path: string, message: string, code: string, severity: 'ERROR' | 'WARN' = 'ERROR'): MappingIssue {
  return { path, message, code, severity };
}
