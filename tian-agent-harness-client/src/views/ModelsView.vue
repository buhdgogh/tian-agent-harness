<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import * as api from '../api/settings'
import { errorText } from '../api/java'
import { newId } from '../api/workbench'
import PageHeading from '../components/PageHeading.vue'

type Category = 'llm' | 'embedding' | 'free'
type Endpoint = Pick<api.ModelProvider, 'id' | 'baseUrl' | 'protocol'>
interface Row extends api.ModelProvider {
  key: string
  apiKey: string
  draft?: true
  presetId: string
  savedEndpoint?: Endpoint
}
const chatPresets = [
  { id: 'deepseek', label: 'DeepSeek', url: 'https://api.deepseek.com', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'kimi', label: 'Kimi（月之暗面）', url: 'https://api.moonshot.cn/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'kimi-global', label: 'Kimi（国际站）', url: 'https://api.moonshot.ai/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'qwen', label: '通义千问（阿里云百炼）', url: 'https://dashscope.aliyuncs.com/compatible-mode/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'dashscope', label: '阿里云百炼（原生）', url: 'https://dashscope.aliyuncs.com', protocol: 'DASHSCOPE' },
  { id: 'glm', label: '智谱 GLM', url: 'https://open.bigmodel.cn/api/paas/v4', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'zai', label: 'Z.AI（国际站）', url: 'https://api.z.ai/api/paas/v4', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'minimax', label: 'MiniMax', url: 'https://api.minimax.io/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'ark', label: '火山方舟（豆包）', url: 'https://ark.cn-beijing.volces.com/api/v3', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'siliconflow', label: '硅基流动', url: 'https://api.siliconflow.cn/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'openai', label: 'OpenAI', url: 'https://api.openai.com/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'anthropic', label: 'Anthropic（Claude）', url: 'https://api.anthropic.com', protocol: 'ANTHROPIC' },
  { id: 'gemini', label: 'Google Gemini', url: 'https://generativelanguage.googleapis.com/v1beta/openai', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'grok', label: 'xAI（Grok）', url: 'https://api.x.ai/v1', protocol: 'OPENAI_COMPATIBLE' },
  { id: 'openrouter', label: 'OpenRouter', url: 'https://openrouter.ai/api/v1', protocol: 'OPENAI_COMPATIBLE' },
] as const satisfies readonly { id: string; label: string; url: string; protocol: api.ModelProtocol }[]
const tabs: { id: Category; label: string }[] = [
  { id: 'llm', label: 'LLM 模型' }, { id: 'embedding', label: 'Embedding 模型' }, { id: 'free', label: '免费模型' },
]
const category = ref<Category>('llm')
const rows = ref<Row[]>([])
const freeModels = ref<string[]>([])
const hasOpenCodeKey = ref(false)
const openCodeKey = ref('')
const clearOpenCodeKey = ref(false)
const notice = ref('')
const error = ref('')
const version = ref('')
const saving = ref(false)
const loading = ref(false)
const visible = computed(() => rows.value.filter(row => (row.protocol === 'OPENAI_EMBEDDING') === (category.value === 'embedding')))

function canReuseKey(row: Row): boolean {
  const saved = row.savedEndpoint
  return row.hasApiKey && !!saved && saved.id === row.id
    && saved.baseUrl === row.baseUrl && saved.protocol === row.protocol
}

function selectPreset(row: Row, id: string) {
  row.presetId = id
  const preset = chatPresets.find(item => item.id === id)
  if (!preset || (row.baseUrl === preset.url && row.protocol === preset.protocol)) return
  row.baseUrl = preset.url
  row.protocol = preset.protocol
  row.apiKey = ''
  row.workspaceId = undefined
  row.reasoningEffort = undefined
}

function apply(settings: api.ModelSettings) {
  version.value = settings.version
  rows.value = settings.providers.map(row => ({
    ...row, key: row.id, apiKey: '',
    presetId: chatPresets.find(item => item.protocol === row.protocol && item.url === row.baseUrl.replace(/\/+$/, ''))?.id ?? '',
    savedEndpoint: { id: row.id, baseUrl: row.baseUrl, protocol: row.protocol },
  }))
  freeModels.value = settings.openCodeFree.models
  hasOpenCodeKey.value = settings.openCodeFree.hasApiKey
  openCodeKey.value = ''
  clearOpenCodeKey.value = false
}
async function load() {
  loading.value = true
  notice.value = ''; error.value = ''
  try { apply(await api.getModelProviders()) } catch (failure) { version.value = ''; error.value = errorText(failure) }
  finally { loading.value = false }
}
function add() {
  const existing = visible.value.find(row => row.draft
    && (!row.model.trim() || !row.baseUrl.trim() || !row.apiKey.trim() || !row.id.trim()))
  if (existing) {
    revealDraft(existing)
    return
  }

  const embedding = category.value === 'embedding'
  const id = (embedding ? 'embed-' : 'chat-') + newId().slice(0, 8)
  const row: Row = {
    id, key: id, model: '', baseUrl: '', enabled: true, apiKey: '', presetId: '', hasApiKey: false, priority: 0, draft: true,
    protocol: embedding ? 'OPENAI_EMBEDDING' : 'OPENAI_COMPATIBLE',
  }
  rows.value.push(row)
  revealDraft(row)
}

function revealDraft(row: Row) {
  nextTick(() => {
    const form = document.getElementById('model-draft-' + row.key)
    if (form instanceof HTMLDetailsElement) form.open = true
    form?.scrollIntoView({ block: 'nearest' })
    const selector = row.protocol !== 'OPENAI_EMBEDDING' && !row.baseUrl ? '[data-model-vendor]' : '[data-model-name]'
    form?.querySelector<HTMLElement>(selector)?.focus({ preventScroll: true })
  })
}
async function save() {
  notice.value = ''; error.value = ''
  const ids = new Set<string>()
  for (const row of rows.value) {
    const { id, model, baseUrl } = row
    if (!id.trim() || !model.trim() || !baseUrl.trim()) { error.value = '请补全所有分类中新增模型的标识、名称和 Base URL。'; return }
    if (ids.has(id)) { error.value = '模型标识不能重复。'; return }
    ids.add(id)
    if (!row.apiKey.trim() && !canReuseKey(row)) {
      error.value = '请为 ' + model + ' 填写 API Key。新增模型或更改提供商标识、地址、协议时需要重新填写。'
      return
    }
  }
  if (!version.value || saving.value) return
  saving.value = true
  try {
    apply(await api.saveModelProviders({
      version: version.value,
      providers: rows.value.map(({ key, draft, presetId, savedEndpoint, ...provider }) => provider),
      openCodeFree: { apiKey: openCodeKey.value, clear: clearOpenCodeKey.value },
    }))
    notice.value = '模型配置已保存。'
  } catch (failure) {
    error.value = errorText(failure)
  } finally {
    saving.value = false
  }
}
watch(category, () => { notice.value = '' })
onMounted(load)
</script>

<template>
  <main class="page stack settings-page">
    <PageHeading title="模型" />
    <div class="row spread">
      <div class="tabs settings-segments" aria-label="模型分类">
        <button v-for="tab in tabs" :key="tab.id" type="button" :aria-pressed="tab.id === category" @click="category = tab.id">{{ tab.label }}</button>
      </div>
      <button v-if="category !== 'free' && version" type="button" @click="add">＋ {{ category === 'llm' ? '添加聊天模型' : '添加嵌入模型' }}</button>
    </div>
    <p v-if="loading" class="muted" role="status">正在加载模型…</p>
    <button v-else-if="!version" type="button" class="settings-retry" @click="load">重新加载</button>
    <p v-if="!version && error" class="error" role="alert">{{ error }}</p>
    <form v-if="version" class="form-stack" @submit.prevent="save">
      <template v-if="category !== 'free'">
        <p v-if="!visible.length" class="empty panel">此分类暂无模型。</p>
        <details v-for="row in visible" :key="row.key" :id="'model-draft-' + row.key" class="panel settings-disclosure"
          :open="!!row.draft" @invalid.capture="($event.currentTarget as HTMLDetailsElement).open = true">
          <summary class="settings-summary">
            <span class="settings-summary-text">
              <strong>{{ row.model || '新模型' }}</strong>
              <small v-if="row.baseUrl" class="muted">{{ row.baseUrl }}</small>
            </span>
            <span class="badge" :data-neutral="!row.enabled || !!row.draft">{{ row.draft ? '未保存' : row.enabled ? '已启用' : '已停用' }}</span>
          </summary>
          <div class="form-stack settings-detail">
            <div v-if="category === 'llm'" class="form-grid">
              <label class="field">厂商
                <select data-model-vendor :value="row.presetId" @change="selectPreset(row, ($event.target as HTMLSelectElement).value)">
                  <option value="">自定义</option>
                  <option v-for="preset in chatPresets" :key="preset.id" :value="preset.id">{{ preset.label }}</option>
                </select>
              </label>
              <label class="field">接口协议
                <select v-model="row.protocol" :disabled="!!row.presetId" @change="row.apiKey = ''">
                  <option value="OPENAI_COMPATIBLE">OpenAI 兼容</option>
                  <option value="ANTHROPIC">Anthropic</option>
                  <option value="DASHSCOPE">DashScope 原生</option>
                </select>
              </label>
            </div>
            <div class="form-grid">
              <label class="field">模型名称<input v-model.trim="row.model" data-model-name required /></label>
              <label class="field">Base URL<input v-model.trim="row.baseUrl" type="text" required :readonly="!!row.presetId" placeholder="https://example.com/v1" @change="row.apiKey = ''" /></label>
              <label class="field">API Key<input v-model="row.apiKey" type="password" autocomplete="off" :placeholder="canReuseKey(row) ? '密钥已保存' : '输入 API Key'" /></label>
            </div>
            <label class="field inline"><input v-model="row.enabled" type="checkbox" />启用</label>
            <details class="settings-disclosure settings-inline" @invalid.capture="($event.currentTarget as HTMLDetailsElement).open = true">
              <summary class="settings-summary">高级设置</summary>
              <div class="form-grid">
                <label class="field">提供商标识<input v-model.trim="row.id" required pattern="[A-Za-z0-9_-]+" maxlength="48" /></label>
                <span v-if="category === 'embedding'" class="field">接口协议 <span class="muted">OpenAI 兼容嵌入</span></span>
                <label v-if="category === 'llm'" class="field">优先级<input v-model.number="row.priority" type="number" min="0" /></label>
                <label v-if="row.protocol === 'DASHSCOPE'" class="field">Workspace ID<input v-model.trim="row.workspaceId" /></label>
                <label v-if="row.protocol === 'OPENAI_COMPATIBLE'" class="field">Reasoning effort<input v-model.trim="row.reasoningEffort" /></label>
                <label v-if="row.protocol === 'OPENAI_COMPATIBLE'" class="field inline"><input v-model="row.streamUsage" type="checkbox" />请求流式 Token 用量</label>
              </div>
            </details>
            <div class="settings-actions">
              <button type="button" class="danger" @click="rows = rows.filter(item => item.key !== row.key)">{{ row.draft ? '取消添加' : '移除模型' }}</button>
            </div>
          </div>
        </details>
      </template>
      <section v-else class="panel stack">
        <div class="row spread">
          <h2>OpenCode 免费模型</h2>
          <span class="badge" :data-neutral="!hasOpenCodeKey">{{ hasOpenCodeKey ? '密钥已配置' : '待配置密钥' }}</span>
        </div>
        <label class="field">共用 OpenCode API Key<input v-model="openCodeKey" type="password" autocomplete="off" :disabled="clearOpenCodeKey" :placeholder="hasOpenCodeKey ? '密钥已保存' : '输入 API Key'" /></label>
        <label v-if="hasOpenCodeKey" class="field inline"><input v-model="clearOpenCodeKey" type="checkbox" />清除已保存的 Key</label>
        <details v-if="freeModels.length" class="settings-disclosure settings-inline">
          <summary class="settings-summary">可用模型（{{ freeModels.length }}）</summary>
          <div class="row"><span v-for="model in freeModels" :key="model" class="badge">{{ model }}</span></div>
        </details>
      </section>
      <div class="settings-actions settings-footer">
        <span v-if="error" class="error" role="alert">{{ error }}</span>
        <span v-else-if="notice" class="notice" role="status">{{ notice }}</span>
        <button type="submit" class="primary settings-save" :disabled="saving">保存模型配置</button>
      </div>
    </form>
  </main>
</template>
