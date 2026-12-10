import {createRoot} from 'react-dom/client';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {App, ConfigProvider} from 'antd';
import zhCN from 'antd/locale/zh_CN';
import {OceanTheme, useOceanTheme} from './source/design/theme';
import EditorPage from './source/nifi/pages/EditorPage';
import {setCanvasSelection} from './source/nifi/api/iframeBridge';
import {setBridgeToken} from './source/nifi/api/bridgeSession';
import {registerNifiQueryClient} from './source/nifi/api/querySession';
import {getNifiOverlayContainer} from './source/nifi/panels/overlayContainer';
import {nifiTheme} from './source/nifi/styles/theme';
import './source/nifi/styles/globals.css';
import './source/nifi/styles/haitong-integration.css';

function NativeCanvas() {
  const {dark, motion, reducedMotion} = useOceanTheme();
  return <div className="haitong-nifi-canvas nifi-workspace" style={{height: '100%'}}>
    <ConfigProvider locale={zhCN} theme={nifiTheme(dark, motion && !reducedMotion)} getPopupContainer={getNifiOverlayContainer}>
      <App style={{height: '100%'}}><EditorPage /></App>
    </ConfigProvider>
  </div>;
}

export function mount(element: HTMLElement, selection: {pipelineId?: string; tid?: string; accessTaskId?: string}, token: string) {
  const queryClient = new QueryClient();
  const stopSession = registerNifiQueryClient(queryClient);
  setBridgeToken(token);
  setCanvasSelection(selection);
  const root = createRoot(element);
  root.render(<QueryClientProvider client={queryClient}><OceanTheme container={element}><NativeCanvas /></OceanTheme></QueryClientProvider>);
  return () => {
    root.unmount();
    stopSession();
    queryClient.clear();
    setCanvasSelection({});
  };
}
