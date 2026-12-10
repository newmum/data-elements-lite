import type { ReactNode } from 'react';
import { normalizeSourceManifestKey } from './registeredDatasourceType';
import dameng from '../icons/dameng.svg';
import gbase from '../icons/gbase8a.svg';
import mysql from '../icons/mysql.svg';
import oracle from '../icons/oracle.svg';

interface ProcessIconSpec {
  bg: string;
  fg?: string;
  kind: 'filter' | 'mapping' | 'sql' | 'code' | 'sink' | 'transform' | 'branch';
  label: string;
}

// Local assets keep vendor colors and work without an Internet connection.
// Provenance and redistribution notices live in docs/data-elements-haitong.md#source-icon-assets.
function DatabaseBrandIcon({ src, name, cropMark = false }: { src: string; name: string; cropMark?: boolean }) {
  return (
    <span className="database-brand-icon" title={name}>
      <img src={src} alt={`${name} 图标`} draggable={false}
        className={cropMark ? 'database-brand-icon__image database-brand-icon__image--mark' : 'database-brand-icon__image'} />
    </span>
  );
}

function ProcessSvgIcon({ bg, fg = '#fff', kind, label }: ProcessIconSpec) {
  const icon = (() => {
    switch (kind) {
      case 'code':
        return <path d="m14 12-6 8 6 8m12-16 6 8-6 8m-4-18-4 20" fill="none" stroke={fg} strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round" />;
      case 'filter':
        return <path d="M10 11h20l-7.2 8.4v7.2l-5.6 2.8v-10L10 11Z" fill="none" stroke={fg} strokeWidth="2.4" strokeLinejoin="round" />;
      case 'mapping':
        return <path d="M10 14h7m6 0h7M10 26h7m6 0h7m-6-12-6 12m0-12 6 12" fill="none" stroke={fg} strokeWidth="2.3" strokeLinecap="round" />;
      case 'sql':
        return <path d="M10 13h20M10 20h14M10 27h20" fill="none" stroke={fg} strokeWidth="2.4" strokeLinecap="round" />;
      case 'sink':
        return <path d="M12 15c0-3 16-3 16 0v10c0 3-16 3-16 0V15Zm0 0c0 3 16 3 16 0m-16 5c0 3 16 3 16 0" fill="none" stroke={fg} strokeWidth="2.1" />;
      case 'branch':
        return <path d="M12 20h7m0 0 5-6m-5 6 5 6m0-12h4m-4 12h4" fill="none" stroke={fg} strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" />;
      default:
        return <path d="M12 13h16v6H12v-6Zm0 10h16v6H12v-6Z" fill="none" stroke={fg} strokeWidth="2.2" strokeLinejoin="round" />;
    }
  })();
  return (
    <svg viewBox="0 0 40 40" width="34" height="34" aria-hidden="true" focusable="false">
      <rect x="2" y="2" width="36" height="36" rx="8" fill={bg} />
      <circle cx="31" cy="9" r="4" fill="rgba(255,255,255,0.28)" />
      {icon}
      <text x="20" y="35" textAnchor="middle" fontSize="5.5" fontWeight="700" fill={fg} fontFamily="Arial, sans-serif">
        {label}
      </text>
    </svg>
  );
}

export const DATA_SOURCE_ICONS: Record<string, ReactNode> = {
  'source.mysql': <DatabaseBrandIcon src={mysql} name="MySQL" />,
  'source.oracle': <DatabaseBrandIcon src={oracle} name="Oracle" />,
  'source.dameng': <DatabaseBrandIcon src={dameng} name="达梦" />,
  'source.gbase8a': <DatabaseBrandIcon src={gbase} name="GBase 8a" />,
  'source.gbase8s': <DatabaseBrandIcon src={gbase} name="GBase 8s" />,
};

export const COMPONENT_ICONS: Record<string, ReactNode> = {
  ...DATA_SOURCE_ICONS,
  'transform.field-mapping': <ProcessSvgIcon bg="#6366f1" kind="mapping" label="GOV" />,
  'transform.field-enrichment': <ProcessSvgIcon bg="#6366f1" kind="mapping" label="GOV" />,
  'sink.jdbc': <ProcessSvgIcon bg="#16a34a" kind="sink" label="JDBC" />,
  transform: <ProcessSvgIcon bg="#6366f1" kind="transform" label="TRANS" />,
  sink: <ProcessSvgIcon bg="#16a34a" kind="sink" label="SINK" />,
  branch: <ProcessSvgIcon bg="#f59e0b" fg="#111827" kind="branch" label="BRANCH" />,
};

export function getComponentIcon(key: string, dbType?: unknown): ReactNode {
  if (key === 'sink.jdbc' && dbType) {
    const sourceKey = normalizeSourceManifestKey(String(dbType));
    if (sourceKey && DATA_SOURCE_ICONS[sourceKey]) return DATA_SOURCE_ICONS[sourceKey];
  }
  return COMPONENT_ICONS[key];
}
