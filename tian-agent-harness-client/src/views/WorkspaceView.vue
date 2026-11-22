<script setup lang="ts">
import { onMounted, ref } from 'vue'
import PageHeading from '../components/PageHeading.vue'
import WorkspaceTree from '../components/WorkspaceTree.vue'
import { STANDALONE_WORKSPACE, useWorkspaceStore } from '../stores/workspace'

const store = useWorkspaceStore()
const location = store.at(STANDALONE_WORKSPACE)
const command = ref('')
onMounted(() => { void store.refreshSandbox(STANDALONE_WORKSPACE).catch(() => {}) })
</script>

<template>
  <main class="page stack">
    <PageHeading title="工作区" detail="选择目录即可使用；每条命令自动创建受限进程，工作区文件持续共享。">
      <button type="button" :disabled="store.checking" @click="store.check">检测原生沙箱</button>
    </PageHeading>
    <section class="panel stack" aria-label="原生沙箱状态">
      <div class="row spread">
        <h2>Windows 原生沙箱</h2>
        <span class="badge">{{ store.checking ? '检测中' : store.nativeSandbox?.available ? 'AppContainer 可用' : '未连接' }}</span>
      </div>
      <p class="muted" role="status">{{ store.nativeSandbox?.detail || '正在检查 Windows AppContainer…' }}</p>
    </section>
    <section class="panel stack" aria-label="工作区目录">
      <div>
        <h2>授权目录</h2>
        <p class="muted">文件操作与命令共用此目录。命令写入会保留，下一条命令可以继续读取和修改。</p>
      </div>
      <code v-if="location.path">{{ location.path }}</code>
      <p v-else class="muted">尚未选择目录</p>
      <div class="row">
        <button type="button" :disabled="!!location.pending" @click="store.choose(STANDALONE_WORKSPACE)">选择目录</button>
        <span v-if="location.path" class="muted">受限进程按需创建，无需启动沙箱</span>
      </div>
      <p v-if="location.sandbox" class="row" role="status">
        <span class="badge">工作区已授权</span>
        <span>{{ location.sandbox.engine }}</span>
      </p>
      <p v-if="location.error" class="error" role="alert">{{ location.error }}</p>
    </section>
    <div v-if="location.path" class="columns">
      <section class="panel stack" aria-label="文件树">
        <div class="row spread"><h2>工作区文件</h2><button type="button" :disabled="!!location.pending" @click="location.revision++">刷新</button></div>
        <div class="file-scroll"><WorkspaceTree :workspace-id="STANDALONE_WORKSPACE" path="" :revision="location.revision" /></div>
      </section>
      <form class="panel form-stack" @submit.prevent="store.execute(STANDALONE_WORKSPACE, command)">
        <h2>原生沙箱命令</h2>
        <label class="field">Shell 命令<textarea v-model="command" rows="3" placeholder="例如：echo hello" /></label>
        <div><button type="submit" class="primary" :disabled="!command.trim() || !!location.pending">{{ location.pending === 'exec' ? '执行中…' : '执行' }}</button></div>
        <div v-if="location.result" class="stack" aria-live="polite">
          <p><span class="badge">退出码 {{ location.result.exitCode }}</span></p>
          <p v-if="location.result.truncated" class="muted">部分输出超过显示上限。</p>
          <div><h3>标准输出</h3><pre>{{ location.result.stdout || '（无输出）' }}</pre></div>
          <div><h3>标准错误</h3><pre>{{ location.result.stderr || '（无输出）' }}</pre></div>
        </div>
      </form>
    </div>
  </main>
</template>

<style scoped>
.file-scroll { max-height: 45vh; overflow: auto; }
pre { margin: .35rem 0 0; padding: .55rem; max-height: 28vh; overflow: auto; background: #f2f6f6; border-radius: .35rem; }
</style>
