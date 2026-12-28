<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import * as api from '../api/settings'
import { errorText } from '../api/java'
import { newId } from '../api/workbench'
import PageHeading from '../components/PageHeading.vue'

interface Row extends api.McpServer {
  key: string
  token: string
  clearToken: boolean
  note: string
  error: string
}
const rows = ref<Row[]>([])
const loadError = ref('')
function rowFrom(server?: api.McpServer): Row {
  return { id: '', url: '', enabled: true, hasToken: false, tools: [], ...server, key: server?.id ?? newId(), token: '', clearToken: false, note: '', error: '' }
}
function add() {
  let row = rows.value.find(item => !item.id)
  if (!row) {
    row = rowFrom()
    rows.value.unshift(row)
  }
  const key = row.key
  nextTick(() => {
    const form = document.getElementById('mcp-draft-' + key) as HTMLDetailsElement | null
    if (form) form.open = true
    form?.scrollIntoView({ block: 'nearest' })
    form?.querySelector<HTMLInputElement>('input')?.focus({ preventScroll: true })
  })
}
async function load() {
  loadError.value = ''
  try {
    const servers = await api.getMcpServers()
    rows.value = [...rows.value.filter(row => !row.id), ...servers.map(rowFrom)]
  } catch (failure) {
    loadError.value = errorText(failure)
  }
}
async function act(row: Row, work: () => Promise<void>) {
  row.error = ''; row.note = ''
  try { await work() } catch (error) { row.error = errorText(error) }
}
function discover(row: Row) {
  return act(row, async () => {
    row.tools = await api.discoverMcpTools(row.url, row.tools, row.token, row.id || undefined)
    row.note = '已发现工具，可逐项授权。'
  })
}
function save(row: Row) {
  return act(row, async () => {
    const url = new URL(row.url)
    if (!['https:', 'http:'].includes(url.protocol)) throw new Error('请输入 HTTP 或 HTTPS 端点。')
    const input: api.McpServerUpdate = { url: row.url, enabled: row.enabled, token: row.token, clearToken: row.clearToken, tools: row.tools }
    const saved = row.id ? await api.saveMcpServer(row.id, input) : await api.importMcpServer(input)
    Object.assign(row, saved, { token: '', clearToken: false, note: 'MCP 配置已保存。' })
  })
}
async function remove(row: Row) {
  if (row.id && !window.confirm('删除此 MCP 服务？')) return
  if (row.id) { try { await api.deleteMcpServer(row.id) } catch (failure) { row.error = errorText(failure); return } }
  rows.value = rows.value.filter(item => item.key !== row.key)
}
onMounted(load)
</script>

<template>
  <main class="page stack settings-page">
    <PageHeading title="MCP 服务">
      <button type="button" class="primary" @click="add">＋ 导入服务</button>
    </PageHeading>
    <div v-if="loadError" class="row spread"><p class="error" role="alert">{{ loadError }}</p><button type="button" @click="load">重新加载</button></div><p v-else-if="!rows.length" class="empty panel">暂无 MCP 服务。</p>
    <details v-for="row in rows" :key="row.key" :id="'mcp-draft-' + row.key" class="panel settings-disclosure" :open="!row.id">
      <summary class="settings-summary">
        <span class="settings-summary-text">
          <strong>{{ row.url || '新 MCP 服务' }}</strong>
          <small v-if="row.id" class="muted">授权 {{ row.tools.filter(tool => tool.enabled).length }} 项工具</small>
        </span>
        <span class="badge" :data-neutral="!row.enabled || !row.id">{{ !row.id ? '未保存' : row.enabled ? '已启用' : '已停用' }}</span>
      </summary>
      <form class="form-stack settings-detail" @submit.prevent="save(row)">
        <div class="form-grid">
          <label class="field">MCP 端点<input v-model.trim="row.url" type="url" placeholder="https://example.com/mcp" required /></label>
          <label class="field">Bearer Token<input v-model="row.token" type="password" autocomplete="off" :disabled="row.clearToken" :placeholder="row.hasToken ? 'Token 已保存' : '可选'" /></label>
        </div>
        <div class="row">
          <label class="field inline"><input v-model="row.enabled" type="checkbox" :disabled="!row.id" />启用</label>
          <label v-if="row.hasToken" class="field inline"><input v-model="row.clearToken" type="checkbox" />清除 Token</label>
          <button type="button" :disabled="!row.url" @click="discover(row)">预览工具</button>
        </div>
        <fieldset v-if="row.tools.length" class="settings-tool-list stack">
          <legend>工具授权</legend>
          <label v-for="tool in row.tools" :key="tool.name" class="field inline">
            <input v-model="tool.enabled" type="checkbox" /><span><strong>{{ tool.name }}</strong><small v-if="tool.description" class="muted">{{ tool.description }}</small></span>
          </label>
        </fieldset>
        <div class="settings-actions">
          <span v-if="row.note" class="notice" role="status">{{ row.note }}</span>
          <button type="button" :class="{ danger: row.id }" @click="remove(row)">{{ row.id ? '删除配置' : '取消' }}</button>
          <button type="submit" class="primary settings-save">保存</button>
        </div>
        <p v-if="row.error" class="error" role="alert">{{ row.error }}</p>
      </form>
    </details>
  </main>
</template>
