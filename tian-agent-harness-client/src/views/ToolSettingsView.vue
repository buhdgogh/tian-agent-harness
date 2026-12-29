<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import * as api from '../api/settings'
import { errorText } from '../api/java'
import PageHeading from '../components/PageHeading.vue'
import { useSessionStore } from '../stores/sessions'
import { STANDALONE_WORKSPACE, useWorkspaceStore } from '../stores/workspace'

defineProps<{ embedded?: boolean }>()
const sessions = useSessionStore()
const workspaces = useWorkspaceStore()
let configuredUrl = ''
const tools: { id: api.ToolCredential; title: string; label: string; detail: string }[] = [
  { id: 'mineru', title: 'MinerU 文档解析', label: 'MinerU Token', detail: '未配置时可走本地 Tika 解析。' },
  { id: 'search', title: 'SearchAPI 网页搜索', label: 'SearchAPI Key', detail: '网页搜索使用当前账号配置的 Key。' },
]
const labels: Record<api.CredentialStatus, string> = { PERSONAL: '已配置', DEVELOPMENT: '开发配置', UNCONFIGURED: '未配置' }
const status = ref<Record<api.ToolCredential, api.CredentialStatus>>()
const inputs = reactive({ mineru: '', search: '' })
const baseUrl = ref('http://127.0.0.1:18080/api/')
const token = ref('')
const clearToken = ref(false)
const hasToken = ref(false)
const notice = ref('')
const accessNotice = ref('')
const toolError = ref('')
const accessError = ref('')
const saving = ref(false)
const savingAccess = ref(false)

async function loadTools() {
  toolError.value = ''
  try { status.value = await api.getToolSettings() }
  catch (failure) { status.value = undefined; toolError.value = errorText(failure) }
}
async function load() {
  accessError.value = ''
  try {
    const settings = await api.getDesktopAccess()
    configuredUrl = settings.baseUrl
    baseUrl.value = settings.baseUrl
    hasToken.value = settings.hasToken
  } catch (failure) { accessError.value = errorText(failure) }
  await loadTools()
}
async function update(id: api.ToolCredential, clear: boolean) {
  if (saving.value) return
  saving.value = true
  notice.value = ''; toolError.value = ''
  try {
    if (clear) await api.clearToolCredential(id)
    else await api.saveToolCredential(id, inputs[id])
    inputs[id] = ''
    notice.value = clear ? '个人凭据已清除。' : '凭据已保存。'
    await loadTools()
  } catch (failure) { toolError.value = errorText(failure) }
  finally { saving.value = false }
}
async function saveAccess() {
  if (savingAccess.value) return
  savingAccess.value = true
  accessNotice.value = ''; accessError.value = ''
  try {
    let endpoint: URL
    try { endpoint = new URL(baseUrl.value) }
    catch { throw new Error('请输入完整的 HTTP/HTTPS 服务地址。') }
    if (!['http:', 'https:'].includes(endpoint.protocol) || !endpoint.hostname || endpoint.username || endpoint.password
      || baseUrl.value.includes('?') || baseUrl.value.includes('#') || /[\\\u0000-\u001f\u007f]/u.test(baseUrl.value)
      || endpoint.port === '0') {
      throw new Error('请输入有效的 HTTP/HTTPS 服务地址，不要包含用户名、密码、查询参数或片段。')
    }
    const path = endpoint.pathname.replace(/\/+$/u, '')
    endpoint.pathname = path.endsWith('/api') ? path + '/' : path + '/api/'
    baseUrl.value = endpoint.href
    const switching = baseUrl.value !== configuredUrl || Boolean(token.value.trim()) || clearToken.value
    if (switching) {
      if (sessions.runs.size) throw new Error('请等待当前会话执行结束后再更改访问配置。')
      await sessions.flush()
      await Promise.all([...sessions.sessions.map(session => workspaces.release(session.id)), workspaces.release(STANDALONE_WORKSPACE)])
    }
    const settings = await api.saveDesktopAccess(baseUrl.value, token.value, clearToken.value)
    configuredUrl = settings.baseUrl
    baseUrl.value = settings.baseUrl
    if (switching) {
      sessions.reset()
      await sessions.load()
    }
    hasToken.value = settings.hasToken
    token.value = ''
    clearToken.value = false
    accessNotice.value = '访问配置已保存到本机。'
    await loadTools()
  } catch (failure) { accessError.value = errorText(failure) }
  finally { savingAccess.value = false }
}
onMounted(load)
</script>

<template>
  <main class="page stack settings-page">
    <PageHeading title="服务连接">
      <RouterLink class="button" :to="embedded ? { query: { ...$route.query, settings: 'health' } } : '/health'">查看服务状态</RouterLink>
    </PageHeading>
    <form class="panel form-stack" aria-label="服务连接" @submit.prevent="saveAccess">
      <label class="field">
        服务地址
        <input v-model.trim="baseUrl" type="url" maxlength="2048" required aria-describedby="service-address-hint" placeholder="https://agent.example.com/api" />
        <small id="service-address-hint" class="muted">支持本机或远程 HTTP/HTTPS 地址，自动补齐 /api。</small>
      </label>
      <label class="field">
        访问令牌
        <input v-model="token" type="password" autocomplete="off" :disabled="clearToken"
          :placeholder="hasToken ? '已保存，留空保留当前令牌' : '按服务要求填写'" />
      </label>
      <label v-if="hasToken" class="field inline"><input v-model="clearToken" type="checkbox" />清除已保存的令牌</label>
      <p v-if="accessError" class="error" role="alert">{{ accessError }}</p>
      <div class="settings-actions">
        <span v-if="accessNotice" class="notice" role="status">{{ accessNotice }}</span>
        <button type="submit" class="primary settings-save" :disabled="savingAccess">保存连接</button>
      </div>
    </form>
    <section class="stack" aria-label="可选工具凭据">
      <div class="row spread">
        <h2>可选工具凭据</h2>
        <button v-if="toolError || accessError" type="button" @click="load">重试加载</button>
      </div>
      <p v-if="toolError" class="error" role="alert">{{ toolError }}</p>
      <p v-if="notice" class="notice" role="status">{{ notice }}</p>
      <details v-for="tool in tools" :key="tool.id" class="panel settings-disclosure">
        <summary class="settings-summary">
          <strong class="settings-summary-text">{{ tool.title }}</strong>
          <span v-if="status" class="badge" :data-neutral="status[tool.id] === 'UNCONFIGURED'">{{ labels[status[tool.id]] }}</span>
        </summary>
        <form class="form-stack settings-detail" @submit.prevent="update(tool.id, false)">
          <p class="muted">{{ tool.detail }}</p>
          <label class="field">{{ tool.label }}<input v-model="inputs[tool.id]" type="password" autocomplete="off" required /></label>
          <div class="settings-actions">
            <button v-if="status?.[tool.id] === 'PERSONAL'" type="button" :disabled="saving" @click="update(tool.id, true)">清除</button>
            <button type="submit" class="primary settings-save" :disabled="saving || !status || !inputs[tool.id].trim()">保存凭据</button>
          </div>
        </form>
      </details>
    </section>
  </main>
</template>
