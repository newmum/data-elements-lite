const aliases: Record<string, string> = {dm: 'dameng', oracle12: 'oracle', 'oracle12+': 'oracle', gbase: 'gbase8a'};
const sourceKeys = new Set(['mysql', 'oracle', 'dameng', 'gbase8a', 'gbase8s']);
const typeKey = (raw?: string) => {
  const key = String(raw ?? '').trim().toLowerCase().replace(/[\s_-]+/g, '');
  return aliases[key] ?? key;
};

export function normalizeSourceManifestKey(raw?: string, _protocol?: string) {
  const key = typeKey(raw);
  return sourceKeys.has(key) ? `source.${key}` : undefined;
}

export function sinkDbType(raw?: string, _compatibleMode?: string) {
  const key = typeKey(raw);
  return ({mysql: 'MySQL', oracle: 'Oracle', dameng: 'DM', gbase8a: 'GBASE8A', gbase8s: 'GBASE8S'} as Record<string, string>)[key];
}

const defaults: Record<string, [string, number]> = {
  MySQL: ['mysql', 3306], Oracle: ['oracle:thin', 1521], DM: ['dm', 5236],
  GBASE8A: ['gbase', 5258], GBASE8S: ['gbasedbt-sqli', 9088],
};

export function buildJdbcUrl(raw?: string, host?: string, port?: string, database?: string, connectionType?: string) {
  const type = sinkDbType(raw);
  const endpoint = type && defaults[type];
  if (!host || !database || !endpoint) return undefined;
  const [protocol, defaultPort] = endpoint;
  const selectedPort = port || defaultPort;
  if (type === 'Oracle') return connectionType?.toUpperCase() === 'SID'
    ? `jdbc:oracle:thin:@${host}:${selectedPort}:${database}`
    : `jdbc:oracle:thin:@//${host}:${selectedPort}/${database}`;
  const url = `jdbc:${protocol}://${host}:${selectedPort}/${database}`;
  return type === 'MySQL' ? `${url}?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true` : url;
}
