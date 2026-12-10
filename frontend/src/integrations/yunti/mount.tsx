import {createRoot} from 'react-dom/client';
import {ConfigProvider, App} from 'antd';
import zhCN from 'antd/locale/zh_CN';
import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {MemoryRouter, Routes, Route} from 'react-router-dom';
import FlowEditorPage from './source/pages/flow-editor/FlowEditorPage';
import {lightTheme} from './source/theme/tokens';
import {setEmbeddedToken} from './source/services/embeddedSession';
import './source/app/global.css';

export function mount(element: HTMLElement, flowId: string, token: string) {
  const queryClient = new QueryClient({defaultOptions: {queries: {retry: 1, refetchOnWindowFocus: false, staleTime: 30_000}}});
  setEmbeddedToken(token);
  const root = createRoot(element);
  root.render(<ConfigProvider theme={lightTheme} locale={zhCN}><App style={{height:'100%'}}><QueryClientProvider client={queryClient}>
    <MemoryRouter initialEntries={['/editor/' + encodeURIComponent(flowId)]}><Routes><Route path="/editor/:flowId" element={<FlowEditorPage />} /></Routes></MemoryRouter>
  </QueryClientProvider></App></ConfigProvider>);
  return () => {root.unmount(); queryClient.clear(); setEmbeddedToken(null);};
}
