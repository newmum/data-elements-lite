import { useMemo, useState } from 'react';
import { Input, Popover } from 'antd';
import {
  SearchOutlined,
  DatabaseOutlined,
  FunctionOutlined,
  BranchesOutlined,
  CloudUploadOutlined,
  AppstoreOutlined,
  FilterOutlined,
  SwapOutlined,
  ConsoleSqlOutlined,
} from '@ant-design/icons';
import { useComponentManifests } from '@haitong/api/manifests';
import type { ComponentCategory, ComponentManifest } from '@haitong/types/manifest';
import { COMPONENT_ICONS } from './databaseIcons';
import { compareCanvasManifests } from './manifestOrder';
import { getNifiOverlayContainer } from './overlayContainer';

const CAT_ICON: Record<ComponentCategory, React.ReactNode> = {
  source: <DatabaseOutlined />,
  transform: <FunctionOutlined />,
  branch: <BranchesOutlined />,
  sink: <CloudUploadOutlined />,
};

const MANIFEST_ICON: Record<string, React.ReactNode> = {
  'transform.filter': <FilterOutlined />,
  'transform.field-mapping': <SwapOutlined />,
  'transform.field-enrichment': <SwapOutlined />,
  'transform.sql': <ConsoleSqlOutlined />,
};

interface NodeSelectorContentProps {
  onSelect: (manifest: ComponentManifest) => void;
  defaultCategory?: ComponentCategory;
}

function SelectorContent({ onSelect, defaultCategory = 'source' }: NodeSelectorContentProps) {
  const { data: manifests = [], isLoading, isError } = useComponentManifests();
  const [keyword, setKeyword] = useState('');


  const filtered = useMemo(
    () =>
      manifests
        .filter((m) => new Set(['source.mysql','source.oracle','source.dameng','source.gbase8a','source.gbase8s','transform.field-enrichment','sink.jdbc']).has(m.key))
        // Existing transform.field-mapping nodes stay executable and editable,
        // but new flows use the unified field-enrichment component so users do
        // not have to choose between two overlapping mapping components.
        .filter((m) => m.key !== 'transform.field-mapping')
        .filter(
          (m) =>
            !keyword ||
            m.label.toLowerCase().includes(keyword.toLowerCase()) ||
            m.key.toLowerCase().includes(keyword.toLowerCase()),
        )
        .sort(compareCanvasManifests),
    [manifests, keyword],
  );

  return (
    <div className="node-selector">
      <div className="node-selector__search">
        <Input
          allowClear
          autoFocus
          prefix={<SearchOutlined />}
          placeholder="搜索节点…"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
        />
      </div>
      <div className="node-selector__grid">
        {filtered.length === 0 ? (
          <div
            style={{
              gridColumn: '1 / -1',
              color: 'var(--text-tertiary)',
              padding: '16px 8px',
              fontSize: 12,
              lineHeight: 1.6,
            }}
          >
            {isLoading ? (
              <div style={{ textAlign: 'center' }}>正在加载组件清单…</div>
            ) : isError || manifests.length === 0 ? (
              <div style={{ textAlign: 'center', color: '#ff4d4f' }}>
                无法加载组件清单<br />
                请确认后端服务已启动
              </div>
            ) : (
              <div style={{ textAlign: 'center' }}>暂无匹配组件</div>
            )}
          </div>
        ) : (
          filtered.map((m) => (
            <div
              key={m.key}
              className={`node-selector__card node-selector__card--${m.category}`}
              role="button"
              tabIndex={0}
              onClick={() => onSelect(m)}
              onKeyDown={event => {
                if (event.key === 'Enter' || event.key === ' ') {
                  event.preventDefault();
                  onSelect(m);
                }
              }}
              title={m.description ?? m.key}
            >
              <div className="node-selector__card-icon">
                {COMPONENT_ICONS[m.key] ?? COMPONENT_ICONS[m.category] ?? MANIFEST_ICON[m.key] ?? CAT_ICON[m.category] ?? <AppstoreOutlined />}
              </div>
              <div className="node-selector__card-label">{m.label}</div>
            </div>
          ))
        )}
      </div>
    </div>
  );
}

interface NodeSelectorProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onSelect: (manifest: ComponentManifest) => void;
  defaultCategory?: ComponentCategory;
  children: React.ReactElement;
  placement?:
    | 'top' | 'bottom' | 'left' | 'right'
    | 'topLeft' | 'topRight' | 'bottomLeft' | 'bottomRight'
    | 'leftTop' | 'leftBottom' | 'rightTop' | 'rightBottom';
}

export default function NodeSelector({
  open,
  onOpenChange,
  onSelect,
  defaultCategory,
  children,
  placement = 'rightTop',
}: NodeSelectorProps) {
  return (
    <Popover
      open={open}
      onOpenChange={onOpenChange}
      trigger="click"
      placement={placement}
      autoAdjustOverflow
      arrow={false}
      align={{ offset: [0, 0], overflow: { adjustX: true, adjustY: true, shiftX: true, shiftY: true } }}
      getPopupContainer={getNifiOverlayContainer}
      classNames={{ root: 'node-selector-popover' }}
      destroyOnHidden
      styles={{ body: { padding: 0 } }}
      content={
        <SelectorContent
          defaultCategory={defaultCategory}
          onSelect={(m) => {
            onSelect(m);
            onOpenChange(false);
          }}
        />
      }
    >
      {children}
    </Popover>
  );
}
