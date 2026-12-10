<template>
  <div class="native-editor-frame">
    <div ref="host" class="native-editor-host" :class="`native-editor-${kind}`" />
    <div v-if="loading || loadError" class="native-editor-status" role="status" aria-live="polite">
      <div class="native-editor-status__bar">
        <el-button v-if="kind === 'haitong'" link @click="closeCanvas">返回任务列表</el-button>
        <span /> <span /> <span />
      </div>
      <div class="native-editor-status__content">
        <template v-if="loadError">
          <strong>画布未能加载</strong>
          <p>请重新加载页面后重试，已保存的任务内容会保留。</p>
          <el-button type="primary" @click="reloadPage">重新加载页面</el-button>
        </template>
        <template v-else>
          <span class="native-editor-status__spinner" aria-hidden="true" />
          <strong>正在打开任务画布</strong>
          <p>正在准备画布组件，请稍候</p>
        </template>
      </div>
    </div>
  </div>
</template>
<script setup lang="ts">
import {AuthStorage} from '@/utils/auth';
const props = defineProps<{kind: 'haitong' | 'yunti'; pipelineId?: string; tid?: string; accessTaskId?: string; flowId?: string}>();
const host = ref<HTMLElement>();
const loading = ref(true);
const loadError = ref(false);
let dispose: (() => void) | undefined;
let revision = 0;
const closeCanvas = () => window.dispatchEvent(new CustomEvent('haitong:nifi-close-requested'));
const reloadPage = () => window.location.reload();
async function load() {
  const current = ++revision;
  dispose?.(); dispose = undefined;
  if (!host.value) return;
  loading.value = true;
  loadError.value = false;
  try {
    const module = props.kind === 'haitong' ? await import('@lite/haitong-editor') : await import('@lite/yunti-editor');
    if (current !== revision || !host.value) return;
    const token = AuthStorage.getAccessToken();
    dispose = props.kind === 'haitong'
      ? (module.mount as typeof import('@lite/haitong-editor').mount)(host.value, {pipelineId: props.pipelineId, tid: props.tid, accessTaskId: props.accessTaskId}, token)
      : (module.mount as typeof import('@lite/yunti-editor').mount)(host.value, props.flowId || '', token);
  } catch {
    if (current === revision) loadError.value = true;
  } finally {
    if (current === revision) loading.value = false;
  }
}
onMounted(load);
watch(() => [props.kind, props.pipelineId, props.tid, props.accessTaskId, props.flowId, AuthStorage.getSessionRevision()], load);
onBeforeUnmount(() => {revision++; dispose?.();});
</script>
<style scoped>
.native-editor-frame {position:relative; width:100%; height:100%; min-width:0; min-height:480px; overflow:hidden;}
.native-editor-host {width:100%; height:100%; min-width:0; overflow:hidden;}
.native-editor-host :deep(> .ant-app) {height:100%;}
.native-editor-status {position:absolute; inset:0; z-index:1; background:var(--el-bg-color,#fff); color:var(--el-text-color-primary,#303133);}
.native-editor-status__bar {display:flex; align-items:center; gap:12px; height:56px; padding:0 24px; border-bottom:1px solid var(--el-border-color-lighter,#ebeef5);}
.native-editor-status__bar span {width:96px; height:16px; border-radius:4px; background:var(--el-fill-color,#f0f2f5);}
.native-editor-status__bar span:first-child {width:180px; margin-right:auto;}
.native-editor-status__content {display:flex; flex-direction:column; align-items:center; justify-content:center; gap:14px; height:calc(100% - 56px); padding:24px;}
.native-editor-status__content strong {font-size:16px; font-weight:600;}
.native-editor-status__content p {margin:0 0 6px; color:var(--el-text-color-secondary,#909399); font-size:13px;}
.native-editor-status__spinner {width:30px; height:30px; border:3px solid var(--el-color-primary-light-8,#d9ecff); border-top-color:var(--el-color-primary,#409eff); border-radius:50%; animation:editor-spin .9s linear infinite;}
@keyframes editor-spin {to {transform:rotate(360deg);}}
@media(prefers-reduced-motion:reduce) {.native-editor-status__spinner {animation:none;}}
</style>
