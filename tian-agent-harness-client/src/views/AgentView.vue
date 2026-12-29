<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import * as api from '../api/workbench'
import { errorCode, errorText } from '../api/java'
import { getAgentPresets, getModelProviders, savedModelSettings, type AgentPreset, type ModelSettings } from '../api/settings'
import { useSessionStore } from '../stores/sessions'
import { useWorkspaceStore } from '../stores/workspace'
import MarkdownMessage from '../components/MarkdownMessage.vue'
import ModelUsage from '../components/ModelUsage.vue'
import KnowledgeImport from '../components/KnowledgeImport.vue'
import WorkspaceChangesCard from '../components/WorkspaceChangesCard.vue'
import SessionAttachments from '../components/SessionAttachments.vue'
import RunsView from './RunsView.vue'
import { conversationContext } from '../utils/conversationContext'

const WikiView = defineAsyncComponent(() => import('./WikiView.vue'))
const props = defineProps<{ knowledgeOnly?: boolean }>()
const route = useRoute()
const router = useRouter()
const sessions = useSessionStore()
const workspace = useWorkspaceStore()
const spaces = ref<api.Space[]>([])
const prompts = ref<AgentPreset[]>([])
const skills = ref<AgentPreset[]>([])
const models = ref<{ id: string; label: string }[]>([])
const chatId = ref(api.newId())
const spaceId = ref('')
const modelId = ref('')
const skillIds = ref<string[]>([])
const composer = ref<HTMLTextAreaElement>()
const messageList = ref<HTMLDivElement>()
const followingLatest = ref(true)
const draft = ref('')
const permissionMode = ref<api.PermissionMode>('workspaceWrite')
const permissionModes = [
  { value: 'viewOnly', label: '仅可查看', description: '只允许浏览目录和读取文件' },
  { value: 'workspaceWrite', label: '工作区内可修改', description: '可以通过文件工具改动工作区，不能运行命令' },
  { value: 'full', label: '完全权限', description: '可以修改工作区，并经确认在沙箱中运行命令和测试' },
  { value: 'review', label: '帮我审查', description: '只读检查相关代码并给出审查意见' },
] satisfies { value: api.PermissionMode; label: string; description: string }[]
const allowsWrite = computed(() => permissionMode.value === 'workspaceWrite' || permissionMode.value === 'full')
const allowsCommands = computed(() => permissionMode.value === 'full')
const notice = ref('')
const undoing = ref('')
async function undoChanges(item: api.ChatMessage) {
  const changes = item.changes
  if (!changes || changes.undone || undoing.value || busy.value) return
  const id = chatId.value
  undoing.value = changes.id
  notice.value = ''
  try {
    await api.undoWorkspaceChanges(changes.id)
    changes.undone = true
    workspace.at(id).revision++
    await sessions.save(id)
  } catch (error) {
    notice.value = errorText(error)
  } finally {
    undoing.value = ''
  }
}
const attachments = ref<InstanceType<typeof SessionAttachments>>()
const javaNotice = ref('')
const loadingJava = ref(false)
const collapsedGroups = ref(new Set<string>())
const activeRun = computed(() => sessions.runs.get(chatId.value))
const busy = computed(() => Boolean(activeRun.value))
const loadingHistory = computed(() => sessions.opening.has(chatId.value))
const localBusy = computed(() => activeRun.value?.local ?? false)
const phase = computed(() => activeRun.value?.phase ?? '')
const promptClosed = ref(false)
const composing = ref(false)
let composerObserver: ResizeObserver | undefined
let autoSelectHistory = true
const targetDialog = ref<{ workspaceId: string; write: boolean; commands: boolean; inferred: string } | null>(null)
const workspaceToolLabels: Record<string, string> = {
  workspace_exec: '执行命令', workspace_list: '浏览目录', workspace_read: '读取文件', workspace_write: '创建文件',
  workspace_replace: '修改文件', workspace_delete: '删除文件', workspace_test: '运行测试',
}

const mirroredWorkspaceTools = new Set(['LIST', 'READ', 'WRITE', 'REPLACE', 'DELETE', 'TEST'])
const toolAudit = ref<Record<string, api.RunEvent[]>>({})
const fetchingAudit = new Set<string>()

function appendStage(message: api.ChatMessage, text: string) {
  const entries = message.executionTimeline ??= []
  const last = entries.at(-1)
  if (last?.kind === 'stage' && last.text === text) return
  entries.push({ kind: 'stage', text })
  const steps = message.steps ??= []
  steps.push(text)
}

function executionEntries(message: api.ChatMessage): api.ExecutionEntry[] {
  return message.executionTimeline ?? [
    ...(message.steps ?? []).map(text => ({ kind: 'stage', text } as const)),
    ...(message.receipts ?? []).map((receipt, receiptIndex) => ({ kind: 'tool', name: receipt.operation, receiptIndex } as const)),
  ]
}

async function loadToolAudit(message: api.ChatMessage, event: Event) {
  if (!(event.currentTarget instanceof HTMLDetailsElement) || !event.currentTarget.open
    || !message.runId || !message.outcome || toolAudit.value[message.runId] || fetchingAudit.has(message.runId)) return
  const id = message.runId
  fetchingAudit.add(id)
  try {
    const run = await api.getAgentRun(id)
    if (run) toolAudit.value[id] = run.events.filter(entry => entry.kind === '工具')
  } catch {
    // The full run page can retry when the backend is reachable again.
  } finally {
    fetchingAudit.delete(id)
  }
}

function toolAuditEvent(message: api.ChatMessage, name: string) {
  const matches = toolAudit.value[message.runId || '']?.filter(event => event.name === name)
  const calls = message.executionTimeline?.filter(entry => entry.kind === 'tool' && !entry.call && entry.name === name)
  return matches?.length === 1 && calls?.length === 1 ? matches[0] : undefined
}

const visibleSessions = computed(() => sessions.sessions.filter(item => Boolean(item.knowledgeOnly) === Boolean(props.knowledgeOnly)))
const sessionGroups = computed(() => {
  const groups = new Map<string, { path: string; label: string; sessions: api.Session[] }>()
  for (const session of visibleSessions.value) {
    const path = session.workspacePath || ''
    const key = props.knowledgeOnly ? session.spaceId : normalizePath(path)
    let group = groups.get(key)
    if (!group) {
      const label = props.knowledgeOnly
        ? spaces.value.find(space => space.id === session.spaceId)?.name || '知识库对话'
        : path ? directoryName(path) : '普通对话'
      group = { path, label, sessions: [] }
      groups.set(key, group)
    }
    group.sessions.push(session)
  }
  return [...groups.entries()]
})
const currentSession = computed(() => visibleSessions.value.find(item => item.id === chatId.value))
const messages = computed(() => currentSession.value ? sessions.messages(chatId.value) : [])
const conversationTab = ref<'chat' | 'runs' | 'wiki'>('chat')
const selectedLog = ref('')
const sessionLogs = computed(() => messages.value.flatMap((message, index, thread) => {
  if (message.role !== 'assistant' || !(message.runId || message.taskId || message.steps?.length || message.receipts?.length || message.workspaceAuthorization)) return []
  const previous = thread[index - 1]
  const title = previous?.role === 'user' ? previous.content.trim().slice(0, 90) : ''
  return [{ ...message, title: title || '运行记录' }]
}).reverse())

function showLogs(id = '') {
  selectedLog.value = id
  conversationTab.value = 'runs'
}
function showChat() {
  conversationTab.value = 'chat'
  void nextTick(() => {
    resizeComposer()
    if (followingLatest.value) jumpToLatest()
  })
}
watch(chatId, () => {
  followingLatest.value = true
  permissionMode.value = 'workspaceWrite'
  conversationTab.value = 'chat'
  selectedLog.value = ''
})
const selectedSpace = computed(() => spaces.value.find(item => item.id === spaceId.value))
function chooseKnowledge(event: Event) {
  const value = (event.target as HTMLSelectElement).value
  if (value === spaceId.value) return
  spaceId.value = value
  newChat()
  void router.replace({ query: { spaceId: value } })
}

const scopeName = computed(() => selectedSpace.value?.name || '已选知识库')
const location = computed(() => workspace.at(chatId.value))
const workspaceLabel = computed(() => currentSession.value?.workspacePath || location.value.path)
const canChooseFolder = computed(() => !props.knowledgeOnly && !workspaceLabel.value && !location.value.sandbox
  && !currentSession.value?.sharedChatId && !messages.value.length)
const workspaceName = computed(() => directoryName(workspaceLabel.value))
const otherWorkspaces = computed(() => {
  const dirs = new Map<string, { id: string; label: string; path: string }>()
  for (const session of [...sessions.sessions].reverse()) {
    const path = workspace.at(session.id).path
    if (!session.knowledgeOnly && path && !samePath(path, workspaceLabel.value || '') && !dirs.has(path.toLowerCase())) {
      dirs.set(path.toLowerCase(), { id: session.id, label: path.split(/[\\/]/).filter(Boolean).at(-1) || path, path })
    }
  }
  return [...dirs.values()]
})
const promptTerm = computed(() => draft.value.match(/(?:^|\s)\/([^\s/]*)$/u)?.[1]?.toLowerCase())
const matchingPrompts = computed(() => promptClosed.value || promptTerm.value === undefined
  ? [] : prompts.value.filter(item => item.name.toLowerCase().includes(promptTerm.value ?? '')))

function trackScroll() {
  const viewport = messageList.value
  if (viewport && conversationTab.value === 'chat') {
    followingLatest.value = viewport.scrollHeight - viewport.clientHeight - viewport.scrollTop <= 64
  }
}

function jumpToLatest() {
  const viewport = messageList.value
  if (!viewport) return
  followingLatest.value = true
  viewport.scrollTop = viewport.scrollHeight
}

watch([messageList, chatId, () => messages.value.length, () => messages.value.at(-1)?.content, phase], () => {
  if (conversationTab.value === 'chat' && followingLatest.value) jumpToLatest()
}, { flush: 'post' })

function resizeComposer() {
  const input = composer.value
  if (!input) return
  input.style.height = 'auto'
  input.style.height = input.scrollHeight + 'px'
}

watch(draft, resizeComposer, { flush: 'post' })

function composerKeydown(event: KeyboardEvent) {
  // IME Enter confirms a Chinese candidate; it must not submit the conversation.
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || composing.value || event.keyCode === 229) return
  event.preventDefault()
  if (!targetDialog.value) void send()
}

function directoryName(path: string): string {
  return path.split(/[\\/]/).filter(Boolean).at(-1) || path
}

function normalizePath(path: string): string {
  const normalized = path.replaceAll('\\', '/').replace(/\/$/u, '')
  return /^[a-z]:/iu.test(normalized) ? normalized.toLowerCase() : normalized
}

function samePath(left: string, right: string): boolean {
  return normalizePath(left) === normalizePath(right)
}

function inferTarget(message: string): { workspaceId: string; inferred: string } | null {
  const normalize = (value: string) => value.normalize('NFKC').toLowerCase().replace(/\s+/gu, '').replaceAll('\\', '/')
  const text = normalize(message)
  const defaultLabel = normalize(workspaceName.value)
  const labels = [...text.matchAll(/工作区(?:编号)?([0-9]+|[一二三四五六七八九十]+)|工作区[“「"'《]([^”」"'》]+)[”」"'》]/gu)]
    .map(match => match[1] ? '工作区' + match[1] : match[2])
  const matches = otherWorkspaces.value.filter(target => {
    const folder = normalize(target.label)
    const directory = normalize(target.path).replace(/\/$/u, '')
    return text.includes(directory + '/') || text.endsWith(directory)
      || (folder !== defaultLabel && (labels.includes(folder) || labels.includes('工作区' + folder)
        || (!folder.startsWith('工作区') && ['工作区' + folder, folder + '工作区'].some(phrase => text.includes(phrase)))))
  })
  const external = labels.filter(label => label !== defaultLabel && '工作区' + label !== defaultLabel)
  if (matches.length === 1 && external.every(label => [normalize(matches[0].label), '工作区' + normalize(matches[0].label)].includes(label))) {
    return { workspaceId: matches[0].id, inferred: matches[0].label }
  }
  const defaultPath = normalize(workspaceLabel.value || '').replace(/\/$/u, '')
  const externalPath = [...text.matchAll(/[a-z]:\/[^\s，。；、！？“”"'<>|]+/gu)]
    .some(match => match[0] !== defaultPath && !match[0].startsWith(defaultPath + '/'))
  if (matches.length || external.length || externalPath || /其他工作区|另一个工作区|外部工作区|工作区外|跨工作区/u.test(text)) {
    return { workspaceId: '', inferred: external.join('、') || '其他工作区' }
  }
  return null
}

function requestTarget() {
  const detected = inferTarget(draft.value)
  targetDialog.value = { workspaceId: detected?.workspaceId || '', inferred: detected?.inferred || '',
    write: /修改|创建|编辑|新建|写入|删除|保存|生成|修复|重构|改动|更新|实现|\/write\b|\b(?:write|edit|fix|create|update)\b/iu.test(draft.value),
    commands: /执行命令|跑.{0,5}测试|运行|编译|验证|\/exec\b|\btest\b/iu.test(draft.value) }
}

function confirmTarget() {
  const target = targetDialog.value
  if (!target) return
  targetDialog.value = null
  void send({ workspaceId: target.workspaceId || undefined, access: { write: target.write && allowsWrite.value, commands: target.commands && allowsCommands.value } })
}

function select(session: api.Session) {
  autoSelectHistory = false
  targetDialog.value = null
  chatId.value = session.id
  spaceId.value = session.spaceId
  modelId.value = session.modelProviderId || ''
  void sessions.openShared(session)
  draft.value = ''
  notice.value = ''
}
function newChat() {
  autoSelectHistory = false
  targetDialog.value = null
  chatId.value = api.newId()
  if (!props.knowledgeOnly) spaceId.value = ''
  draft.value = ''
  notice.value = ''
  nextTick(() => composer.value?.focus())
}
function toggleGroup(key: string) {
  if (collapsedGroups.value.has(key)) collapsedGroups.value.delete(key)
  else collapsedGroups.value.add(key)
}

async function chooseFolder() {
  if (!canChooseFolder.value || location.value.pending || !sessions.canSave()) return
  const id = chatId.value
  const folder = location.value
  notice.value = ''
  await workspace.choose(id)
  if (!folder.path) return

  const session = sessions.ensure({ id, title: '新会话', spaceId: spaceId.value })
  session.workspacePath = folder.path
  collapsedGroups.value.delete(normalizePath(folder.path))
  try {
    await sessions.save(id)
  } catch (error) {
    if (chatId.value === id) notice.value = errorText(error)
  }
  if (chatId.value === id) void nextTick(() => composer.value?.focus())
}
async function removeSession() {
  const session = currentSession.value
  if (!session || busy.value || loadingHistory.value || location.value.pending) return
  if (!window.confirm(session.sharedChatId ? '删除此共享会话？Web 端中的记录也会删除。' : '删除此会话并清理它的沙箱？')) return
  try {
    if (!session.knowledgeOnly) await workspace.release(session.id)
    await sessions.remove(session.id)
    if (chatId.value === session.id) newChat()
  } catch (error) {
    if (chatId.value === session.id) notice.value = errorText(error)
  }
}
function insertPrompt(prompt: AgentPreset) {
  draft.value = draft.value.replace(/\/[^\s/]*$/u, () => prompt.content)
  nextTick(() => composer.value?.focus())
}

function updateModelChoices(settings: ModelSettings) {
  const choices = settings.providers.filter(row => row.enabled && row.hasApiKey && row.protocol !== 'OPENAI_EMBEDDING')
    .sort((left, right) => left.priority - right.priority).map(row => ({ id: row.id, label: row.model }))
  if (settings.openCodeFree?.hasApiKey) {
    choices.push(...settings.openCodeFree.models.map(model => ({ id: 'opencode-free:' + model, label: model })))
  }
  models.value = choices
  if (!choices.some(model => model.id === modelId.value)) modelId.value = ''
}

watch(savedModelSettings, settings => {
  if (settings) updateModelChoices(settings)
}, { flush: 'sync' })

async function refreshJava() {
  if (loadingJava.value) return
  loadingJava.value = true
  javaNotice.value = ''
  try {
    const lastSaved = savedModelSettings.value
    const knowledgeRequest = api.getKnowledgeSpaces()
    void knowledgeRequest.then(
      items => sessions.refreshShared(['', ...items.filter(item => !item.deleting).map(item => item.id)]),
      () => sessions.refreshShared(['']),
    ).then(() => { if (currentSession.value) void sessions.openShared(currentSession.value) })
    const [knowledge, modelSettings, skillList, promptList] = await Promise.allSettled([
      knowledgeRequest, getModelProviders(), getAgentPresets('skills'), getAgentPresets('prompt-templates'),
    ])
    const failure = [knowledge, modelSettings, skillList, promptList].find(item => item.status === 'rejected')
    if (failure?.status === 'rejected') javaNotice.value = errorText(failure.reason)
    if (knowledge.status === 'fulfilled') {
      spaces.value = knowledge.value.filter(space => !space.deleting)
      if (!currentSession.value && !selectedSpace.value) spaceId.value = ''
    }
    if (modelSettings.status === 'fulfilled' && lastSaved === savedModelSettings.value) {
      updateModelChoices(modelSettings.value)
    }
    if (skillList.status === 'fulfilled') {
      skills.value = skillList.value.filter(item => item.enabled)
      skillIds.value = skillIds.value.filter(id => skills.value.some(skill => skill.id === id))
    }
    if (promptList.status === 'fulfilled') prompts.value = promptList.value.filter(item => item.enabled)
  } finally {
    loadingJava.value = false
  }
}

function unconfirmedCommand(message: api.ChatMessage): string | undefined {
  if (!message.recovery || !message.outcome || message.outcome === 'completed') return
  const latest = message.executionTimeline?.filter(entry => entry.kind === 'tool' && entry.name === 'workspace_test').at(-1)
  if (latest?.kind === 'tool' && latest.receiptIndex == null) return latest.call?.command || undefined
}

function outcomeLabel(message: api.ChatMessage): string {
  if (message.recovery?.confirmation || unconfirmedCommand(message)) return '需要确认'
  if (message.recovery && message.outcome && message.outcome !== 'completed') return '已中断'
  switch (message.outcome) {
    case 'completed': return message.receipts?.some(item => !item.ok) ? '执行结束 · 有工具失败' : '已完成'
    case 'failed': return '执行失败'
    case 'stopped': return '已停止'
    case 'incomplete': return '结果未确认'
    default: return ''
  }
}

function elapsedLabel(milliseconds?: number): string {
  if (milliseconds == null || !Number.isFinite(milliseconds)) return ''
  const seconds = Math.floor(milliseconds / 1000)
  if (!seconds) return '用时不到 1 秒'
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor(seconds / 60) % 60
  return '用时 ' + (hours ? hours + ' 小时 ' : '') + (minutes ? minutes + ' 分 ' : '') + seconds % 60 + ' 秒'
}

function hasExecutionDetails(item: api.ChatMessage): boolean {
  return Boolean(item.executionTimeline?.length || item.steps?.length || item.receipts?.length || item.outputDirectory || item.targetWorkspace)
}

function confirmedResult(receipts: api.WorkspaceReceipt[]): string {
  const successful = receipts.filter(item => item.ok)
  const written = [...new Set(successful.filter(item => item.operation === 'workspace_write' || item.operation === 'workspace_replace').map(item => item.path))]
  const tests = receipts.filter(item => item.operation === 'workspace_test')
  const parts: string[] = []
  if (written.length) parts.push('已写入 ' + written.join('、'))
  if (tests.length) parts.push('测试通过 ' + tests.filter(item => item.ok).length + '/' + tests.length + ' 项')
  if (!parts.length) {
    const read = new Set(successful.filter(item => item.operation === 'workspace_read').map(item => item.path)).size
    const listed = successful.filter(item => item.operation === 'workspace_list').length
    if (read) parts.push('已读取 ' + read + ' 个文件')
    if (listed) parts.push('已浏览目录 ' + listed + ' 次')
  }
  return parts.length ? parts.join('，') + '。' : '暂无成功操作的沙箱回执。'
}

function localRequest(message: string): boolean {
  return /^(?:\/(?:exec|ls|read|write)(?:\s|$)|执行命令：|读取文件：|列出目录：|写入文件：)/u.test(message.trimStart())
}
async function stopAnswer(id = chatId.value) {
  const request = sessions.runs.get(id)
  if (!request || request.local) return
  request.polling.abort()
  try { await api.cancelAgent(request.id) }
  catch (error) { if (chatId.value === id) notice.value = errorText(error) }
}
async function ensureAttachmentSession(): Promise<string> {
  if (!sessions.canSave()) throw new Error('桌面会话库未连接，请先恢复存储。')
  const session = sessions.ensure({ id: chatId.value, title: '附件会话', spaceId: spaceId.value, knowledgeOnly: props.knowledgeOnly })
  await sessions.save(session.id)
  return session.sharedChatId || session.id
}
function attachmentUploaded() {
  const session = currentSession.value
  if (session) { session.sharedChatId ||= session.id; sessions.schedule(session.id) }
}
async function send(target?: api.WorkspaceTargetRequest, resume?: api.ChatMessage, retryOperation?: string) {
  const recovery = resume?.recovery
  if (resume && !recovery) return
  target = recovery?.target ?? target
  if (attachments.value?.pending) { notice.value = '请等待附件上传或解析完成后再发送。'; return }
  const message = recovery ? "/resume " + recovery.id : draft.value
  const compact = message.trim()
  if (busy.value || loadingHistory.value || (!props.knowledgeOnly && location.value.pending) || !compact) return
  if (!target && !props.knowledgeOnly && workspaceLabel.value && inferTarget(compact)) {
    requestTarget()
    return
  }
  if (!sessions.canSave()) {
    notice.value = '桌面会话库未连接，请重试存储后再发送。'
    return
  }
  const local = localRequest(message)
  if (props.knowledgeOnly && (!selectedSpace.value || local)) {
    notice.value = local ? '请在 Agent 问答中执行工作区操作。' : '请选择可用的知识库后再提问。'
    return
  }
  const workspaceState = location.value
  const canRouteWorkspace = !props.knowledgeOnly

  const session = sessions.ensure({
    id: chatId.value, title: compact.slice(0, 32), spaceId: spaceId.value, knowledgeOnly: props.knowledgeOnly,
  })
  const thread = sessions.messages(session.id)
  const provider = recovery ? recovery.modelProviderId : modelId.value || undefined
  session.modelProviderId = provider
  const chosenSkills = [...skillIds.value]
  const mode = recovery ? recovery.permissionMode : props.knowledgeOnly ? undefined : permissionMode.value
  const recentRequests = canRouteWorkspace ? thread.filter(item => item.role === 'user').slice(-3).map(item => item.content.slice(0, 700)) : undefined
  const recentMessages = canRouteWorkspace ? conversationContext(thread) : undefined
  if (!thread.length) {
    if (!session.sharedChatId) session.title = compact.slice(0, 32)
    session.spaceId = spaceId.value
  }
  if (!props.knowledgeOnly && !session.workspacePath && workspaceState.path) session.workspacePath = workspaceState.path
  notice.value = ''
  if (!recovery) draft.value = ''
  const localOnly = local || !!target
  const started = performance.now()
  followingLatest.value = true
  if (!resume) thread.push({ id: api.newId(), role: 'user', content: message, localOnly },
    { id: api.newId(), role: 'assistant', content: '', steps: [], executionTimeline: [], localOnly })
  const output = resume ?? thread[thread.length - 1]
  const input = thread[thread.indexOf(output) - 1]
  output.outcome = undefined
  output.outcomeDetail = undefined
  output.steps ??= []
  output.executionTimeline ??= []
  let firstResumedDelta = Boolean(resume)
  let confirmationReceived = false
  sessions.runs.set(session.id, {
    id: recovery?.requestId ?? api.newId(), messageId: output.id, polling: new AbortController(), local,
    phase: local ? '准备 Windows 原生工作区操作' : canRouteWorkspace ? '判断是否使用工作区' : '检查 Java 服务并识别意图',
  })
  const request = sessions.runs.get(session.id)!
  let task: api.TaskRecord | undefined

  try {
    await sessions.save(session.id)
    request.polling.signal.throwIfAborted()
    await api.streamAgentDispatch({
      requestId: request.id, message, chatId: session.id, sharedChatId: session.sharedChatId || undefined, spaceId: session.spaceId || undefined,
      modelProviderId: provider, skillIds: chosenSkills, knowledgeOnly: props.knowledgeOnly, recentRequests, recentMessages,
      permissionMode: mode, targetWorkspace: target, retryOperation,
    }, ({ event, data }) => {
      sessions.schedule(session.id)
      switch (event) {
        case 'run': output.runId = data.runId; break
        case 'workspace_checkpoint':
          output.recovery = { id: data.id, requestId: request.id, permissionMode: mode, modelProviderId: provider,
            target, confirmation: recovery?.confirmation }
          void sessions.save(session.id).catch(() => {})
          break
        case 'workspace_confirmation':
          confirmationReceived = true
          if (output.recovery?.id === data.id) {
            output.recovery.confirmation = data
            void sessions.save(session.id).catch(() => {})
          }
          break
        case 'workspace_authorization': output.workspaceAuthorization = data; break
        case 'usage': output.usage = data; break
        case 'workspace_ready':
          workspaceState.sandbox = data
          workspaceState.error = ''
          if (data.defaultWorkspace) output.outputDirectory = data.workspacePath
          break
        case 'target_workspace_ready': output.targetWorkspace = data; output.workspace = true; break
        case 'workspace_cleanup_failed': output.cleanupWarning = data.message; break
        case 'workspace_changes':
          output.changes = data
          if (input?.role === 'user') input.localOnly = true
          output.localOnly = true
          break
        case 'workspace_tool':
          output.executionTimeline?.push({ kind: 'tool', name: data.operation, call: data })
          break
        case 'workspace_receipt': {
          const receipts = output.receipts ??= []
          const receiptIndex = receipts.push(data) - 1
          const entry = data.requestId ? output.executionTimeline?.find(item => item.kind === 'tool' && item.call?.requestId === data.requestId) : undefined
          if (entry?.kind === 'tool') entry.receiptIndex = receiptIndex
          else output.executionTimeline?.push({ kind: 'tool', name: data.operation, receiptIndex })
          break
        }
        case 'route':
          output.workspace = data.strategy === 'WORKSPACE_TEAM'
          if (output.workspace) {
            if (input?.role === 'user') input.localOnly = true
            output.localOnly = true
          }
          output.route = output.workspace ? (data.workspaceRoles?.length === 1 ? '工作区 Agent' : '工作区多 Agent')
            : data.strategy === 'SANDBOX' ? 'Windows 原生工作区' : data.requiresWorkflow ? '工作流' : data.strategy || 'Java Agent'
          break
        case 'thinking':
          request.phase = data.name?.trim() || (data.step ? '执行第 ' + data.step + ' 步' : '准备任务')
          appendStage(output, request.phase)
          break
        case 'tools': {
          // Desktop brokers publish the actual invocation with a request ID.
          for (const name of data.names) {
            if (!name.trim() || (output.workspace && mirroredWorkspaceTools.has(name))) continue
            output.executionTimeline?.push({ kind: 'tool', name })
          }
          break
        }
        case 'delta':
          if (firstResumedDelta) { output.content = ''; firstResumedDelta = false }
          output.content += data.text
          break
        case 'task':
          task = data
          output.taskId = data.id
          request.phase = '等待 Java 工作流'
          break
        case 'done':
          output.sources = data.sources
          if (!task && data.status === 'FAILED') output.outcome = 'failed'
          break
      }
    })
    if (!local) javaNotice.value = ''
    if (task) {
      const result = await api.waitForTask(task, request.polling.signal, status => {
        request.phase = status.stage || '工作流进度 ' + (status.progress ?? 0) + '%'
        appendStage(output, request.phase)
      })
      if (result.status === 'COMPLETED' && result.result && typeof result.result === 'object' && Array.isArray(result.result.sources)) {
        output.sources = result.result.sources as api.KnowledgeSource[]
      }
      const text = api.taskDone(result) ? api.taskText(result) : '工作流仍在运行，可打开关联任务查看进度。'
      output.content += (output.content ? '\n\n' : '') + text
      if (result.status === 'FAILED') output.outcome = 'failed'
      else if (['CANCELLED', 'CANCELED'].includes(result.status)) output.outcome = 'stopped'
      else if (!api.taskDone(result)) output.outcome = 'incomplete'
    }
    output.outcome ??= 'completed'
    if (output.outcome === 'completed') output.recovery = undefined
    if ((!output.localOnly || (output.workspace && !target && !local)) && output.outcome === 'completed') session.sharedChatId ||= session.id
    if (!output.content.trim() && !output.receipts?.length) output.outcomeDetail = '本轮没有返回可展示的结果。'
  } catch (error) {
    const code = errorCode(error)
    const declined = code === 'target_workspace_declined'
    const cancelled = request.polling.signal.aborted || code === 'agent_cancelled' || declined
    const interrupted = ['java_unavailable', 'java_timeout', 'java_response', 'agent_delivery_incomplete'].includes(code)
    output.outcome = confirmationReceived || interrupted || (recovery && !cancelled) ? 'incomplete' : cancelled ? 'stopped' : 'failed'
    output.outcomeDetail = declined ? errorText(error) : cancelled
      ? (task ? '已停止等待，后台工作流状态可在运行日志中查看。' : '已停止后续执行。下方保留已收到的执行结果。')
      : errorText(error)
    if (!cancelled && !local && (interrupted || code === 'java_unauthorized')) javaNotice.value = output.outcomeDetail
  } finally {
    output.elapsedMs = Math.round(performance.now() - started)
    if (!target && (local || output.workspace)) {
      workspaceState.revision++
      if (!local && !workspaceState.sandbox) void workspace.refreshSandbox(session.id).catch(() => {})
    }
    await sessions.save(session.id).catch(() => {})
    sessions.runs.delete(session.id)
    if (output.outcome === 'completed' && !output.localOnly) void sessions.openShared(session)
  }
}
onMounted(() => {
  resizeComposer()
  let previousWidth = -1
  composerObserver = new ResizeObserver(entries => {
    const width = entries[0]?.contentRect.width
    if (width === undefined || width === previousWidth) return
    previousWidth = width
    resizeComposer()
  })
  if (composer.value) composerObserver.observe(composer.value)
  const requested = route.query.spaceId
  if (props.knowledgeOnly && typeof route.query.question === 'string') draft.value = route.query.question.slice(0, 1000)
  if (typeof requested === 'string') spaceId.value = requested
  else if (!props.knowledgeOnly && autoSelectHistory && !route.query.sessionId && visibleSessions.value[0]) select(visibleSessions.value[0])
  if (props.knowledgeOnly && route.query.view === 'wiki') conversationTab.value = 'wiki'
  void refreshJava()
})
watch(() => route.query.new, requested => {
  if (props.knowledgeOnly || requested !== '1') return
  newChat()
  const query = { ...route.query }
  delete query.new
  delete query.sessionId
  void router.replace({ query })
}, { immediate: true })
watch(() => route.query.sessionId, requested => {
  if (typeof requested !== 'string') return
  const session = visibleSessions.value.find(item => item.id === requested)
  if (session) select(session)
}, { immediate: true })
onBeforeUnmount(() => composerObserver?.disconnect())
watch(visibleSessions, items => {
  if (!props.knowledgeOnly && autoSelectHistory && !currentSession.value && !draft.value && items.length && !route.query.spaceId && !workspace.at(chatId.value).path) select(items[0])
}, { flush: 'post' })
</script>

<template>
  <main class="agent-page">
    <Teleport to="#desktop-session-list">
      <section class="session-rail" aria-label="会话列表">
        <div class="row spread session-heading">
          <h2>{{ knowledgeOnly ? '知识库会话' : '会话' }}</h2>
          <button class="session-refresh" type="button" :disabled="loadingJava || sessions.syncing" @click="refreshJava">
            {{ sessions.syncing ? '同步中…' : '同步历史' }}
          </button>
        </div>
        <div v-if="knowledgeOnly" class="row session-heading">
          <button type="button" class="session-refresh" :disabled="!selectedSpace" @click="newChat">新建问答</button>
        </div>
        <p v-if="!visibleSessions.length" class="muted">暂无会话</p>
        <div v-else class="session-list">
          <section v-for="[key, group] in sessionGroups" :key="key" class="session-group" :aria-label="group.label">
            <div class="session-group-header">
              <button type="button" class="session-group-toggle" :aria-expanded="!collapsedGroups.has(key)"
                :title="group.path || group.label" @click="toggleGroup(key)">
                <span class="group-chevron" aria-hidden="true"></span>
                <span v-if="group.path" class="folder-icon" aria-hidden="true"></span>
                <span class="truncate">{{ group.label }}</span>
              </button>
            </div>
            <div v-if="!collapsedGroups.has(key)" class="session-group-items">
              <button v-for="session in group.sessions" :key="session.id" type="button" class="item-button session-item"
                :aria-pressed="session.id === chatId" :disabled="location.pending === 'choose'" :title="session.title" @click="select(session)">
                <span class="truncate">{{ session.title }}</span>
                <span v-if="sessions.runs.has(session.id)" class="badge">运行中</span>
                <span v-else-if="session.sharedChatId" class="badge">共享</span>
              </button>
            </div>
          </section>
        </div>
        <button v-if="currentSession" type="button" class="danger session-delete" :disabled="busy || loadingHistory || !!location.pending" @click="removeSession">删除当前会话</button>
      </section>
    </Teleport>
    <header v-if="knowledgeOnly || currentSession || messages.length" class="conversation-heading">
      <div v-if="knowledgeOnly" class="row spread knowledge-toolbar">
        <select :value="spaceId" aria-label="选择知识库" :disabled="loadingJava || !spaces.length" @change="chooseKnowledge">
          <option value="" disabled>选择知识库</option>
          <option v-if="spaceId && !selectedSpace" :value="spaceId" disabled>当前知识库不可用</option>
          <option v-for="space in spaces" :key="space.id" :value="space.id">{{ space.name }}</option>
        </select>
        <div class="row knowledge-tools">
          <RouterLink class="button" :to="{ path: '/knowledge-base', query: selectedSpace ? { spaceId } : {} }">{{ selectedSpace ? '管理文档' : '管理知识库' }}</RouterLink>
          <KnowledgeImport v-if="selectedSpace" :space="selectedSpace" />
        </div>
      </div>
      <h1 v-else class="truncate" :title="currentSession?.title">{{ currentSession?.title || '当前对话' }}</h1>
      <nav class="conversation-tabs" aria-label="当前会话视图">
        <button type="button" :aria-pressed="conversationTab === 'chat'" @click="showChat">对话</button>
        <button v-if="knowledgeOnly" type="button" :aria-pressed="conversationTab === 'wiki'" :disabled="!selectedSpace"
          @click="conversationTab = 'wiki'">Wiki</button>
        <button v-if="!knowledgeOnly || currentSession" type="button" :aria-pressed="conversationTab === 'runs'" @click="showLogs()">运行日志</button>
        <span v-if="workspaceLabel" class="conversation-folder truncate" :title="workspaceLabel">{{ workspaceName }}</span>
      </nav>
    </header>
    <RunsView v-if="conversationTab === 'runs'" :key="chatId"
      :session-logs="sessionLogs" :selected-log="selectedLog" :busy="busy" />
    <section v-if="knowledgeOnly && conversationTab === 'wiki'" class="knowledge-wiki" aria-label="知识库 Wiki">
      <WikiView v-if="selectedSpace" :key="spaceId" :embedded-space-id="spaceId" />
      <p v-else class="empty">选择可用的知识库后查看 Wiki。</p>
    </section>
    <section v-show="conversationTab === 'chat'" class="conversation" :class="{ 'is-start': !messages.length }" aria-label="当前会话">
      <div v-if="javaNotice" class="java-notice row spread" role="status">
        <span>{{ javaNotice }}</span>
        <button type="button" :disabled="loadingJava" @click="refreshJava">重新连接服务</button>
      </div>
      <p v-if="sessions.historyError" class="muted" role="status">共享历史暂不可用，已保存的对话仍可查看。{{ sessions.historyError }}</p>
      <p v-if="loadingHistory" class="muted" role="status">正在同步会话历史…</p>
      <header v-if="!messages.length" class="agent-welcome">
        <h1>{{ knowledgeOnly ? (selectedSpace ? '向「' + scopeName + '」提问' : '向知识库提问') : '今天想完成什么？' }}</h1>
      </header>
      <div v-if="messages.length" ref="messageList" class="message-scroll" aria-label="对话消息" tabindex="0" @scroll.passive="trackScroll">
        <div class="messages chat-width">
          <article v-for="item in messages" :key="item.id" class="chat-message" :data-role="item.role"
            :aria-label="item.role === 'user' ? '你' : '助手'">
            <p v-if="item.role === 'user'" class="message-text user-bubble">{{ item.content.trimEnd() }}</p>
            <template v-else>
              <p v-if="busy && activeRun?.messageId === item.id && !item.outcome" class="row turn-progress" role="status">
                <span class="spinner" aria-hidden="true"></span>{{ phase }}
              </p>
              <details v-if="hasExecutionDetails(item)" class="execution-fold">
                <summary>
                  <span v-if="item.outcome" :data-outcome="item.outcome">{{ outcomeLabel(item) }}</span>
                  <span v-else>执行详情</span>
                  <span v-if="item.elapsedMs != null">{{ elapsedLabel(item.elapsedMs) }}</span>
                  <span v-if="item.steps?.length">{{ item.steps.length }} 个步骤</span>
                  <span v-if="item.receipts?.length">{{ item.receipts.length }} 条工具回执</span>
                </summary>
                <div class="execution-body">
                  <p v-if="item.route" class="muted">{{ item.route }}</p>
                  <p v-if="item.outputDirectory" class="target-path">
                    默认文件目录 <code>{{ item.outputDirectory }}</code>
                  </p>
                  <p v-if="item.targetWorkspace" class="target-path">
                    本轮工作区 <code>{{ item.targetWorkspace.path }}</code> · {{ item.targetWorkspace.write ? '读写' : '只读' }}
                    · {{ item.targetWorkspace.commands ? '允许命令' : '禁止命令' }}
                  </p>
                  <p v-if="!item.executionTimeline && item.steps?.length && item.receipts?.length" class="muted">
                    这条历史回复的阶段和回执分别保存。
                  </p>
                  <ol class="execution-timeline" aria-label="执行时间线">
                    <li v-for="(entry, index) in executionEntries(item)" :key="index" :data-kind="entry.kind">
                      <span v-if="entry.kind === 'stage'" class="execution-stage">{{ entry.text }}</span>
                      <details v-else class="execution-tool" @toggle="entry.receiptIndex == null && loadToolAudit(item, $event)">
                        <summary>
                          <span>{{ workspaceToolLabels[entry.name] || entry.name }}</span>
                          <small v-if="entry.receiptIndex != null">
                            {{ item.receipts?.[entry.receiptIndex]?.ok ? '成功' : '失败' }}
                          </small>
                        </summary>
                        <template v-if="entry.receiptIndex != null && item.receipts?.[entry.receiptIndex]">
                          <template v-for="receipt in [item.receipts[entry.receiptIndex]]" :key="entry.receiptIndex">
                            <p v-if="receipt.path"><code>{{ receipt.path }}</code></p>
                            <p v-if="receipt.command"><code>{{ receipt.command }}</code></p>
                            <p v-if="receipt.exitCode != null">退出码 {{ receipt.exitCode }}</p>
                            <small v-if="receipt.truncated" class="muted">输出已截断</small>
                            <pre v-if="receipt.stdout || receipt.stderr || receipt.error">{{ [receipt.stdout, receipt.stderr, receipt.error].filter(Boolean).join('\n') }}</pre>
                            <p v-if="receipt.command && receipt.exitCode == null && !receipt.error" class="muted">命令输出见下方回复。</p>
                          </template>
                        </template>
                        <template v-else-if="entry.call">
                          <p v-if="entry.call.path"><code>{{ entry.call.path }}</code></p>
                          <p v-if="entry.call.command"><code>{{ entry.call.command }}</code></p>
                          <p class="muted">{{ item.outcome ? '未收到本次工具回执。' : '等待工具回执…' }}</p>
                        </template>
                        <template v-else>
                          <p v-for="audit in [toolAuditEvent(item, entry.name)]" :key="entry.name" class="muted">
                            <template v-if="audit">{{ audit.status }} · {{ audit.elapsedMs }} 毫秒<span v-if="audit.reason"> · {{ audit.reason }}</span></template>
                            <template v-else>{{ item.outcome ? '暂无可对应的详细回执，可查看本次运行日志。' : '工具调用已报告。' }}</template>
                          </p>
                        </template>
                      </details>
                    </li>
                  </ol>
                </div>
              </details>
              <p v-else-if="item.outcome" class="turn-meta">
                <span :data-outcome="item.outcome">{{ outcomeLabel(item) }}</span>
                <span v-if="item.elapsedMs != null">{{ elapsedLabel(item.elapsedMs) }}</span>
              </p>
              <div v-if="item.recovery && item.outcome && item.outcome !== 'completed'" class="turn-meta stack" role="status">
                <template v-if="item.recovery.confirmation">
                  <strong>需要确认</strong>
                  <span>{{ item.recovery.confirmation.message }}</span>
                  <code v-if="item.recovery.confirmation.command">{{ item.recovery.confirmation.command }}</code>
                  <span v-if="item.recovery.confirmation.retryKey">请先检查原命令是否生效。重试会重新打开命令授权框。</span>
                  <button v-if="item.recovery.confirmation.retryKey" type="button" class="secondary" :disabled="busy"
                    @click="send(undefined, item, item.recovery.confirmation.retryKey)">重新授权并重试命令</button>
                </template>
                <template v-else-if="unconfirmedCommand(item)">
                  <strong>需要确认</strong>
                  <span>当前会话未收到命令回执。先查询后端检查点，确认是否已经保存结果。</span>
                  <code>{{ unconfirmedCommand(item) }}</code>
                  <button type="button" class="secondary" :disabled="busy" @click="send(undefined, item)">核对并继续</button>
                </template>
                <template v-else>
                  <strong>可继续</strong>
                  <span>从检查点继续，跳过已有持久化结果的步骤。</span>
                  <button type="button" class="secondary" :disabled="busy" @click="send(undefined, item)">继续本轮任务</button>
                </template>
              </div>
              <p v-if="item.workspaceAuthorization && !item.targetWorkspace" class="muted">
                目标工作区授权 {{ item.workspaceAuthorization.status === 'approved' ? '已通过 · 仅本轮有效' : '未通过' }}
                <code v-if="item.workspaceAuthorization.path">{{ item.workspaceAuthorization.path }}</code>
              </p>
              <p v-if="item.cleanupWarning" class="error" role="alert">{{ item.cleanupWarning }}</p>
              <MarkdownMessage v-if="item.content.trim()" :content="item.content" />
              <p v-if="item.outcomeDetail" class="muted">{{ item.outcomeDetail }}</p>
              <p v-if="item.receipts?.length && (!item.content.trim() || item.outcome !== 'completed')" class="message-text">
                {{ confirmedResult(item.receipts) }}
              </p>
              <WorkspaceChangesCard v-if="item.changes?.files.length" :changes="item.changes"
                :undo-disabled="busy || !!undoing" @undo="undoChanges(item)" />
              <section v-if="item.sources?.length" class="message-sources stack" aria-label="回答引用">
                <h3>引用来源 <span class="badge">{{ item.sources.length }}</span></h3>
                <details v-for="(source, index) in item.sources" :key="index" class="source-entry">
                  <summary><span class="badge">{{ String(source.reference || index + 1).replace(/^\[|\]$/g, '') }}</span> {{ source.source }}</summary>
                  <blockquote v-if="source.excerpt">{{ source.excerpt }}</blockquote>
                  <RouterLink v-if="currentSession?.spaceId && source.source"
                    :to="{ path: '/knowledge-base', query: { spaceId: currentSession.spaceId, q: source.source } }">在文档中按来源名查找</RouterLink>
                </details>
              </section>
              <footer v-if="item.taskId || item.runId" class="message-actions">
                <button type="button" class="message-run-link" @click="showLogs(item.id)">查看本次运行</button>
              </footer>
            </template>
          </article>
        </div>
      </div>
      <div class="composer-area chat-width">
        <button v-if="messages.length && !followingLatest" type="button" class="jump-to-latest"
          aria-label="回到最新消息" title="回到最新消息" @click="jumpToLatest">↓</button>
        <div v-if="canChooseFolder || (!knowledgeOnly && currentSession?.spaceId)"
          class="composer-context" aria-label="会话范围">
          <button v-if="canChooseFolder" type="button" class="composer-chip directory-picker"
            :disabled="!!location.pending || !sessions.canSave()" @click="chooseFolder">
            <span class="folder-icon" aria-hidden="true"></span>
            {{ location.pending === 'choose' ? '正在选择…' : '选择工作目录' }}
          </button>
          <span v-if="canChooseFolder" class="muted default-directory-note">默认保存到 runtime</span>
          <span v-if="currentSession?.spaceId" class="composer-chip truncate" :title="scopeName">{{ scopeName }}</span>
        </div>
        <form class="agent-composer" @submit.prevent="targetDialog ? undefined : send()">
          <div v-if="matchingPrompts.length" class="prompt-picker row" aria-label="可插入的 Prompt">
            <button v-for="prompt in matchingPrompts" :key="prompt.id" type="button" @click="insertPrompt(prompt)">{{ prompt.name }}</button>
          </div>
          <textarea ref="composer" v-model="draft" rows="2" aria-label="输入消息" title="Enter 发送，Shift + Enter 换行"
            :placeholder="knowledgeOnly ? (selectedSpace ? '就当前知识库提问' : '先选择一个知识库') : '描述你想完成的任务，输入 / 插入 Prompt'"
            @input="promptClosed = false; targetDialog = null" @keydown="composerKeydown"
            @compositionstart="composing = true" @compositionend="composing = false"
            @keydown.esc="promptClosed = true; targetDialog = null" />
          <section v-if="targetDialog" class="target-permission stack" aria-label="本轮工作区授权" role="region">
            <strong>本轮使用其他工作区</strong>
            <p v-if="targetDialog.inferred" class="muted">消息中的目标为 {{ targetDialog.inferred }}，请核对目录。</p>
            <label class="field">执行目录
              <select v-model="targetDialog.workspaceId">
                <option value="">从本机选择目录…</option>
                <option v-for="target in otherWorkspaces" :key="target.id" :value="target.id">{{ target.path }}</option>
              </select>
            </label>
            <div class="row">
              <label><input :checked="targetDialog.write && allowsWrite" :disabled="!allowsWrite"
                @change="targetDialog.write = ($event.target as HTMLInputElement).checked" type="checkbox" /> 允许修改文件</label>
              <label><input :checked="targetDialog.commands && allowsCommands" :disabled="!allowsCommands"
                @change="targetDialog.commands = ($event.target as HTMLInputElement).checked" type="checkbox" /> 允许运行命令或测试</label>
            </div>
            <div class="row">
              <button type="button" class="primary" :disabled="!draft.trim()" @click="confirmTarget">继续授权</button>
              <button type="button" @click="targetDialog = null">取消</button>
            </div>
          </section>
          <div class="composer-bar">
            <div class="composer-options" aria-label="会话选项">
              <SessionAttachments ref="attachments" :chat-id="currentSession?.sharedChatId || chatId" :space-id="spaceId"
                :ensure-chat-id="ensureAttachmentSession" :disabled="busy || loadingHistory || !sessions.canSave()" @uploaded="attachmentUploaded" />
              <select v-if="!knowledgeOnly" v-model="permissionMode" class="composer-chip permission-select"
                aria-label="工作区权限" :title="permissionModes.find(mode => mode.value === permissionMode)?.description"
                :disabled="busy || !!targetDialog">
                <option v-for="mode in permissionModes" :key="mode.value" :value="mode.value" :title="mode.description">{{ mode.label }}</option>
              </select>
              <details v-if="skills.length" class="composer-skills">
                <summary class="composer-chip">Skills{{ skillIds.length ? ' · ' + skillIds.length : '' }}</summary>
                <div class="skills-panel stack">
                  <label v-for="skill in skills" :key="skill.id" class="field inline">
                    <input v-model="skillIds" type="checkbox" :value="skill.id" :disabled="busy || (skillIds.length >= 5 && !skillIds.includes(skill.id))" />
                    {{ skill.name }}
                  </label>
                </div>
              </details>
            </div>
            <div class="composer-submit">
              <select v-model="modelId" class="composer-chip model-select" aria-label="切换模型" :disabled="busy">
                <option value="">模型 · 自动选择</option>
                <option v-for="model in models" :key="model.id" :value="model.id">{{ model.label }}</option>
              </select>
              <button v-if="busy && !localBusy" class="send-action" type="button" @click="stopAnswer()">停止等待</button>
              <button v-else-if="busy" class="send-action" type="button" disabled>沙箱执行中</button>
              <button v-else type="submit" class="send-action primary" :disabled="attachments?.pending || loadingHistory || !!targetDialog || !draft.trim() || (knowledgeOnly ? !selectedSpace : !!location.pending)"
                aria-label="发送" title="发送（Enter），Shift + Enter 换行">↑</button>
            </div>
          </div>
          <div v-if="!knowledgeOnly && workspace.nativeSandbox && !workspace.nativeSandbox.available" class="workspace-preview">
            <RouterLink to="/workspace">查看本地执行状态</RouterLink>
          </div>
        </form>
        <div v-if="busy || messages.at(-1)?.usage" class="composer-metrics">
          <ModelUsage :usage="messages.at(-1)?.usage" :busy="busy" />
        </div>
        <p v-if="knowledgeOnly && !loadingJava && currentSession && !selectedSpace && !javaNotice" class="muted composer-note">
          此会话的知识库不可用，请新建会话后选择其他知识库。
        </p>
        <p v-else-if="knowledgeOnly && !loadingJava && !spaces.length && !javaNotice" class="muted composer-note">
          当前没有可用知识库。<RouterLink to="/knowledge-base">管理知识库</RouterLink>
        </p>
        <p v-if="!knowledgeOnly && location.error" class="error composer-note" role="alert">{{ location.error }}</p>
        <p v-if="notice" class="error composer-note" role="alert">{{ notice }}</p>
      </div>
    </section>
  </main>
</template>

<style scoped>
.target-permission { padding: .75rem; border-block: 1px solid var(--line, #ddd); }
.target-permission select { max-width: 100%; }
.target-path { overflow-wrap: anywhere; }
.agent-page { display: flex; flex-direction: column; flex: 1; min-height: 0; }
.session-rail { display: flex; flex: 1; flex-direction: column; gap: .45rem; min-width: 0; min-height: 0; padding-top: .45rem; }
.session-group-toggle, .session-refresh {
  display: flex; align-items: center; gap: .45rem; min-width: 0; padding: .4rem .45rem;
  border: 1px solid transparent; background: transparent; text-align: left;
}
.session-group-toggle:hover, .session-refresh:hover { background: #e8efed; }
.conversation-heading { flex: none; min-width: 0; padding: .85rem clamp(.8rem, 3vw, 2rem) 0; border-bottom: 1px solid var(--line); }
.knowledge-toolbar select { max-width: min(100%, 20rem); }
.knowledge-tools { margin-left: auto; }
.knowledge-wiki { min-height: 0; min-width: 0; flex: 1; overflow: auto; }
.knowledge-wiki > .empty { padding: 1rem; }
.conversation-heading h1 { font-size: 1.08rem; font-weight: 650; }
.conversation-tabs { display: flex; align-items: center; gap: 1rem; padding-top: .35rem; }
.conversation-folder { margin-left: auto; color: var(--muted); font-size: .85rem; }
.directory-picker { border-color: var(--line); }
.default-directory-note { font-size: .8rem; }
.conversation-tabs button { border: 0; border-radius: 0; border-bottom: 2px solid transparent; padding: .45rem .15rem; background: transparent; color: var(--muted); }
.conversation-tabs button[aria-pressed="true"] { color: var(--brand); border-bottom-color: var(--brand); }
.message-run-link { border-color: transparent; background: transparent; color: var(--muted); padding: .25rem .45rem; font-size: .82rem; }
.message-run-link:hover { color: var(--brand); }
.agent-page > :deep(.session-runs) { flex: 1; min-height: 0; width: 100%; }
.composer-context, .composer-submit { display: flex; align-items: center; flex-wrap: wrap; gap: .4rem; }
.composer-context { padding: 0 .25rem .5rem; }
.composer-context .composer-chip { max-width: min(100%, 20rem); background: transparent; }
.composer-submit { justify-content: flex-end; margin-left: auto; }
.composer-submit .send-action.primary { border-radius: 50%; min-width: 2.5rem; min-height: 2.5rem; }
.session-heading { gap: .25rem; padding-inline: .35rem; }
.session-heading h2, .session-refresh { font-size: .78rem; color: var(--muted); }
.session-list { display: grid; align-content: start; gap: .45rem; min-height: 0; overflow: auto; }
.session-group { min-width: 0; }
.session-group-header { display: flex; align-items: center; min-width: 0; }
.session-group-toggle { flex: 1; color: var(--muted); font-size: .82rem; font-weight: 600; }
.group-chevron { width: .4rem; height: .4rem; flex: none; margin-inline: .12rem; border-right: 1px solid currentColor; border-bottom: 1px solid currentColor; transform: rotate(-45deg); }
.session-group-toggle[aria-expanded='true'] .group-chevron { transform: rotate(45deg) translateY(-.08rem); }
.folder-icon { position: relative; display: inline-block; flex: none; width: .95rem; height: .7rem; border: 1px solid currentColor; border-radius: .12rem; }
.folder-icon::before { position: absolute; content: ''; left: 0; top: -.25rem; width: .38rem; height: .23rem; border: 1px solid currentColor; border-bottom: 0; border-radius: .12rem .12rem 0 0; }
.session-group-items { display: grid; gap: .12rem; padding-left: .75rem; }
.session-item { display: flex; align-items: center; justify-content: space-between; gap: .35rem; min-width: 0; padding: .36rem .45rem; border-color: transparent; background: transparent; font-size: .84rem; }
.session-item .badge { flex: none; }
.session-delete { margin-top: auto; }
.conversation { display: flex; flex-direction: column; flex: 1; min-width: 0; min-height: 0; padding: 0 clamp(.75rem, 3vw, 2rem); }
.conversation.is-start { overflow: auto; background: radial-gradient(ellipse at 50% 43%, #f1f8f6, transparent 62%); }
.java-notice { align-self: center; width: min(100%, 1040px); padding: .45rem 0; color: var(--muted); font-size: .85rem; }
.agent-welcome { padding: 1.5rem 0 1.1rem; margin-top: auto; text-align: center; }
.agent-welcome h1 { font-size: clamp(1.5rem, 3.7vw, 2.5rem); font-weight: 650; letter-spacing: -.045em; }
.chat-width { width: min(100%, 980px); margin-inline: auto; }
.message-scroll { flex: 1; min-height: 0; overflow: auto; overscroll-behavior: contain; scrollbar-gutter: stable both-edges; }
.messages { display: grid; gap: 1.7rem; padding: 1.4rem .4rem 1.8rem; }
.chat-message { min-width: 0; display: grid; gap: .75rem; font-size: .98rem; }
.chat-message[data-role='user'] { justify-self: end; max-width: min(84%, 48rem); }
.chat-message[data-role='assistant'] { padding-inline: .2rem; }
.user-bubble { padding: .72rem 1rem; border-radius: 1.15rem 1.15rem .4rem 1.15rem; background: var(--brand-soft); line-height: 1.65; overflow-wrap: anywhere; }
.turn-meta, .turn-progress, .execution-fold summary { color: var(--muted); font-size: .86rem; }
.turn-meta, .execution-fold > summary { display: flex; align-items: baseline; flex-wrap: wrap; column-gap: .6rem; }
.turn-meta [data-outcome="failed"], .execution-fold [data-outcome="failed"] { color: #9a3434; }
.execution-fold { border-bottom: 1px solid var(--line); padding-bottom: .45rem; }
.execution-fold > summary { list-style: none; cursor: pointer; padding-block: .2rem; font-weight: 550; }
.execution-fold > summary::after { content: '›'; margin-left: auto; font-size: 1rem; }
.execution-fold[open] > summary::after { transform: rotate(90deg); }
.execution-body { display: grid; gap: .55rem; padding: .2rem .6rem .45rem; border-left: 2px solid #e0ebe8; font-size: .88rem; }
.message-actions { display: flex; align-items: center; }
.message-text { white-space: pre-wrap; overflow-wrap: anywhere; }
.message-sources { overflow-wrap: anywhere; }
.source-entry { padding: .55rem .7rem; border: 1px solid var(--line); border-radius: var(--radius-control); }
.source-entry summary { font-weight: 550; overflow-wrap: anywhere; }
.source-entry blockquote { white-space: pre-wrap; margin-bottom: .4rem; }
.composer-area { position: relative; flex: none; padding: .5rem .4rem .75rem; }
.jump-to-latest { position: absolute; bottom: calc(100% + .25rem); right: 1rem; z-index: 1; border-radius: 50%; width: 2.35rem; height: 2.35rem; padding: 0; background: var(--surface); box-shadow: 0 3px 12px #213e381a; }
.composer-metrics { display: flex; justify-content: center; padding-top: .4rem; }
.is-start .composer-area { max-width: 960px; margin-bottom: auto; }
.agent-composer { position: relative; display: grid; gap: .5rem; padding: .75rem .85rem .7rem; border: 1px solid var(--line); border-radius: 1.35rem; background: var(--surface); box-shadow: var(--shadow-float); transition: border-color var(--motion-fast), box-shadow var(--motion-fast); }
.agent-composer:focus-within { border-color: #87b7ab; box-shadow: 0 0 0 3px #16836c1a, var(--shadow-float); }
.agent-composer textarea { width: 100%; min-height: 4rem; max-height: min(32vh, 14rem); padding: .35rem .38rem; border: 0; outline: none; resize: none; background: transparent; overflow-y: auto; overscroll-behavior-y: contain; }
.composer-bar { display: flex; align-items: center; gap: .45rem; justify-content: space-between; min-width: 0; }
.permission-select { max-width: 100%; }
.composer-options { display: flex; align-items: center; flex-wrap: wrap; gap: .35rem; min-width: 0; }
.composer-chip { display: inline-flex; align-items: center; gap: .35rem; min-width: 0; max-width: min(100%, 15rem); border: 1px solid transparent; border-radius: .68rem; padding: .38rem .6rem; color: var(--muted); background-color: var(--surface-soft); text-decoration: none; font-size: .86rem; }
select.composer-chip { display: inline-block; padding-inline-end: 1.85rem; text-overflow: ellipsis; }
@supports (appearance: base-select) and selector(::picker(select)) {
  select.composer-chip { display: inline-flex; padding-inline-end: .55rem; }
}
.composer-chip:hover, .composer-chip:focus-visible { color: var(--ink); background-color: var(--brand-soft); }
.truncate { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.send-action { flex: none; padding: .38rem .65rem; border-radius: .6rem; }
.send-action.primary { display: grid; place-items: center; min-width: 2.2rem; min-height: 2.2rem; padding: 0; font-size: 1.35rem; line-height: 1; }
.composer-skills { position: relative; }
.composer-skills summary { list-style: none; }
.skills-panel, .prompt-picker { position: absolute; left: 0; bottom: calc(100% + .55rem); z-index: 2; width: max-content; max-width: min(100%, 24rem); padding: .55rem; border: 1px solid var(--line); border-radius: var(--radius-control); background: var(--surface); box-shadow: var(--shadow-float); }
.skills-panel { width: max-content; max-width: min(230px, 50vw); margin: 0; }
.workspace-preview { padding-top: .4rem; border-top: 1px solid var(--line); font-size: .85rem; }
.workspace-preview span { min-width: 0; }
.composer-note { margin: .38rem 0 0; font-size: .85rem; }
ol { margin: .3rem 0 0; padding-left: 1.35rem; }

.execution-timeline { display: grid; gap: .55rem; list-style: none; padding: 0; margin: 0; }
.execution-timeline > li { position: relative; padding-left: 1.1rem; min-width: 0; }
.execution-timeline > li::before { position: absolute; top: .56rem; left: .15rem; content: ''; width: .34rem; height: .34rem; background: #73978c; border-radius: 50%; }
.execution-timeline > li[data-kind="tool"]::before { border-radius: .06rem; background: #9caeb1; }
.execution-stage { font-weight: 600; }
.execution-tool summary { cursor: pointer; overflow-wrap: anywhere; }
.execution-tool summary small { margin-left: .45rem; color: var(--muted); }
.execution-tool :is(p, pre) { margin: .25rem 0; overflow-wrap: anywhere; }
.execution-tool pre { white-space: pre-wrap; background: #f3f7f6; padding: .5rem .65rem; border-radius: .4rem; }
.spinner { width: 1rem; height: 1rem; border: 2px solid #acd2c8; border-top-color: var(--brand); border-radius: 50%; animation: spin .8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .spinner { animation: none; } }
@media (max-width: 760px) {
  .agent-page { grid-template-columns: minmax(0, 1fr); }
  .composer-bar { flex-wrap: wrap; }
}
</style>
