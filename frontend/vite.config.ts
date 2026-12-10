import vue from '@vitejs/plugin-vue';
import react from '@vitejs/plugin-react';
import {defineConfig, loadEnv} from 'vite';
import AutoImport from 'unplugin-auto-import/vite';
import Components from 'unplugin-vue-components/vite';
import {ElementPlusResolver} from 'unplugin-vue-components/resolvers';
import UnoCSS from 'unocss/vite';
import {resolve} from 'node:path';
import {readdirSync, readFileSync} from 'node:fs';
import {name, version, engines, dependencies, devDependencies} from './package.json';

export default defineConfig(({mode}) => {
  const env = loadEnv(mode, process.cwd());
  const backend = env.VITE_APP_API_URL || 'http://127.0.0.1:8091';
  // The embedded editors use independent React versions. Prebundle each physical
  // entry so development imports receive ESM rather than raw CommonJS files.
  let browserResolve: ReturnType<import('vite').ResolvedConfig['createResolver']>;
  const editorImports = ['haitong', 'yunti'].flatMap(library => {
    const names = new Set(['react', 'react/jsx-runtime', 'react/jsx-dev-runtime', 'react-dom', 'react-dom/client']);
    const collect = (directory: string) => {
      for (const item of readdirSync(directory, {withFileTypes: true})) {
        if (item.name === 'node_modules') continue;
        const file = resolve(directory, item.name);
        if (item.isDirectory()) collect(file);
        else if (/\.[cm]?[jt]sx?$/.test(item.name)) {
          for (const match of readFileSync(file, 'utf8').matchAll(/(?:\bfrom\s*|\bimport\s*\(?\s*)['"]([^'"]+)['"]/g)) {
            const name = match[1];
            if (!/^(?:[./]|@\/|@haitong\/|@yunti\/|node:)/.test(name) && !/\.(?:css|scss|less|svg)$/.test(name)) names.add(name);
          }
        }
      }
    };
    collect(resolve(__dirname, `src/integrations/${library}`));
    return [...names].map(name => ({name, importer: resolve(__dirname, `src/integrations/${library}/mount.tsx`)}));
  });
  return {
    base: './',
    resolve: {alias: {
      '@': resolve(__dirname, 'src'),
      '@haitong': resolve(__dirname, 'src/integrations/haitong/source/nifi'),
      '@yunti': resolve(__dirname, 'src/integrations/yunti/source'),
    }},
    plugins: [
      vue(), react(),
      {name:'editor-dependency-isolation', enforce: 'pre', async resolveId(source, importer) {
        if (!importer) return;
        if (!/^(?:@[^/]+\/[^/]+|[a-zA-Z][\w.-]*)(?:\/|$)/.test(source)) return;
        const library = importer.replaceAll('\\','/').match(/\/integrations\/(haitong|yunti)\//)?.[1];
        if (!/^(react|react-dom)(\/|$)/.test(source) && (!library || /^(?:[./]|@\/|@haitong\/|@yunti\/|node:)/.test(source) || /\.(?:css|scss|less|svg)$/.test(source))) return;
        if (importer.startsWith('\0')) return;
        const entry = await browserResolve(source, importer.split('?')[0]);
        if (!entry) return;
        const optimizer = this.environment?.depsOptimizer;
        const normalize = (file: string) => file.replaceAll('\\', '/');
        const optimized = optimizer && Object.values(optimizer.metadata.optimized)
          .find((item: any) => normalize(item.src) === normalize(entry));
        return optimized ? optimizer.getOptimizedDepId(optimized) : entry;
      }, async configResolved(config) {
        config.resolve.dedupe = config.resolve.dedupe.filter(name => !['react','react-dom'].includes(name));
        for (const environment of Object.values(config.environments)) {
          environment.resolve.dedupe = environment.resolve.dedupe.filter(name => !['react','react-dom'].includes(name));
        }
        browserResolve = config.createResolver();
        const entries = await Promise.all(editorImports.map(async ({name, importer}) => {
          try { return await browserResolve(name, importer); } catch { return undefined; }
        }));
        config.optimizeDeps.include = [...new Set([
          ...(config.optimizeDeps.include || []).filter(name => !['react','react-dom','react/jsx-runtime','react/jsx-dev-runtime'].includes(name)),
          ...entries.filter((entry): entry is string => !!entry && !entry.startsWith('\0')),
        ])];
      }},
      UnoCSS(),
      AutoImport({exclude: [/node_modules/, /src[\\/]integrations[\\/]/], imports: ['vue', '@vueuse/core', 'pinia', 'vue-router'], resolvers: [ElementPlusResolver({importStyle: 'css'})], vueTemplate: true, dts: false}),
      Components({dirs: ['src/components', 'src/**/components'], resolvers: [ElementPlusResolver({importStyle: 'css'})], dts: false}),
    ],
    css: {preprocessorOptions: {scss: {additionalData: '@use "@/styles/variables.scss" as *;'}}},
    optimizeDeps: {include: ['element-plus/es/components/alert/style/css', 'element-plus/es/components/descriptions/style/css', 'element-plus/es/components/descriptions-item/style/css']},
    server: {host: '127.0.0.1', port: 3010, strictPort: true, proxy: {
      '/dev-api': {target: backend, changeOrigin: true, rewrite: path => path.replace(/^\/dev-api/, '')},
      ...Object.fromEntries(['/nifi', '/ods', '/dws', '/api', '/dst', '/sym', '/portal'].map(path => [path, {target: backend, changeOrigin: true}])),
    }},
    build: {rollupOptions: {output: {manualChunks: {
            // 拆分node_modules下的大型依赖
            vue: ["vue", "vue-router", "pinia", "@vueuse/core"],
            "element-plus": ["element-plus"],
            echarts: ["echarts"],
            "antv-g2": ["@antv/g2"],
            "antv-g6": ["@antv/g6"],
            "antv-s2": ["@antv/s2", "@antv/s2-vue"],
            "antv-x6": ["@antv/x6", "@antv/x6-vue-shape"],
            exceljs: ["exceljs"],
            "@form-create_element-ui": ["@form-create/element-ui"],
            "ace-builds": ["ace-builds"],
            "vxe-table": [
              "vxe-pc-ui",
              "vxe-table",
              "@vxe-ui/plugin-export-xlsx",
              "@vxe-ui/plugin-render-element",
            ],
          }}}, assetsDir: 'static', sourcemap: false, reportCompressedSize: false, chunkSizeWarningLimit: 2000},
    define: {__APP_INFO__: JSON.stringify({pkg: {name, version, engines, dependencies, devDependencies}, buildTimestamp: Date.now()})},
  };
});
