<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import * as api from '../api/workbench'
import { errorText } from '../api/java'
import { getModelProviders, savedModelSettings, type ModelProvider } from '../api/settings'
import KnowledgeImport from '../components/KnowledgeImport.vue'
import KnowledgeRetrieval from '../components/KnowledgeRetrieval.vue'
import PageHeading from '../components/PageHeading.vue'

const route = useRoute()
const router = useRouter()
const spaces = ref<api.Space[]>([])
const embeddings = ref<ModelProvider[]>([])
const spaceId = computed(() => typeof route.query.spaceId === 'string' ? route.query.spaceId : '')
const retrieval = computed(() => route.query.view === 'search')
const libraryFilter = ref('')
const documentFilter = ref('')
const documentId = computed(() => typeof route.query.document === 'string' ? route.query.document : '')
const libraryItems = computed(() => spaces.value.filter(item => item.name.toLowerCase().includes(libraryFilter.value.trim().toLowerCase())))
const files = ref<api.KnowledgeFile[]>([])
const filesLoading = ref(false)
const filesError = ref('')
const embeddingError = ref('')
let filesRequest = 0
let poll: ReturnType<typeof setTimeout> | undefined
const filteredFiles = computed(() => {
  const keyword = documentFilter.value.trim().toLowerCase()
  return files.value.filter(file => file.name.toLowerCase().includes(keyword))
})
const selectedIds = ref(new Set<string>())
const selectedFiles = computed(() => filteredFiles.value.filter(file => selectedIds.value.has(file.id)))
const allSelected = computed(() => filteredFiles.value.length > 0 && selectedFiles.value.length === filteredFiles.value.length)
const deleteDialog = ref<HTMLDialogElement>()
const pendingDeletion = ref<{ spaceId: string; files: api.KnowledgeFile[] }>()
const deletingFiles = ref(false)
const deleteProgress = ref({ finished: 0, total: 0 })
const deleteFailures = ref<{ id: string; name: string; error: string }[]>([])

watch([spaceId, documentFilter], () => { selectedIds.value.clear() })
watch(spaceId, () => {
  deleteFailures.value = []
  deleteDialog.value?.close()
})

function toggleFile(id: string, event: Event) {
  if ((event.target as HTMLInputElement).checked) selectedIds.value.add(id)
  else selectedIds.value.delete(id)
}
function toggleAll(event: Event) {
  selectedIds.value = (event.target as HTMLInputElement).checked
    ? new Set(filteredFiles.value.map(file => file.id))
    : new Set()
}

const locatedFile = computed(() => files.value.find(file => file.id === documentId.value))
const documentTable = ref<HTMLDivElement>()
watch([locatedFile, documentTable], ([file, table]) => {
  if (file && table) table.querySelector('.located-document')?.scrollIntoView({ block: 'nearest' })
}, { flush: 'post' })

function indexState(file: api.KnowledgeFile) {
  switch (file.status?.toLowerCase()) {
    case 'indexed': case 'completed': return 'ready'
    case 'indexed_degraded': return 'degraded'
    case 'failed': case 'index_failed': case 'completed_with_errors': case 'interrupted': case 'cancelled': return 'failed'
    case 'queued': case 'pending': case 'parsing': case 'processing': case 'running': case 'indexing': case 'parsing_indexing': return 'pending'
    default: return 'unknown'
  }
}
const indexLabel = { ready: '可检索', degraded: '部分可检索', pending: '索引中', failed: '处理异常', unknown: '状态未知' }
const readyCount = computed(() => files.value.filter(file => ['ready', 'degraded'].includes(indexState(file))).length)
const pendingCount = computed(() => files.value.filter(file => indexState(file) === 'pending').length)
async function openLibrary(id: string) {
  await router.push({ path: '/knowledge-base', query: id ? { spaceId: id } : {} })
}
watch(savedModelSettings, settings => {
  if (!settings) return
  embeddings.value = settings.providers.filter(item => item.protocol === 'OPENAI_EMBEDDING' && item.enabled && item.hasApiKey)
  embeddingError.value = ''
})
const createDialog = ref<HTMLDialogElement>()
const creation = reactive({ name: '', medical: false, embeddingProviderId: '' })
const accountName = ref('')
const creating = ref(false)
const loading = ref(false)
const notice = ref('')
const error = ref('')
const creationError = ref('')
const space = computed(() => spaces.value.find(item => item.id === spaceId.value))

async function perform(action: () => Promise<void>) {
  notice.value = ''
  error.value = ''
  try { await action() } catch (failure) { error.value = errorText(failure) }
}
async function refreshFiles(background = false) {
  const id = spaceId.value
  if (!space.value || space.value.deleting) return
  clearTimeout(poll)
  const request = ++filesRequest
  if (!background) filesLoading.value = true
  filesError.value = ''
  try {
    const rows = await api.getKnowledgeFiles(id)
    if (request !== filesRequest) return
    files.value = rows
    if (pendingCount.value) poll = setTimeout(() => void refreshFiles(true), 3500)
  } catch (failure) {
    if (request === filesRequest) filesError.value = errorText(failure)
  } finally {
    if (request === filesRequest) filesLoading.value = false
  }
}
watch([spaceId, space], () => {
  filesRequest++
  clearTimeout(poll)
  files.value = []
  filesLoading.value = false
  filesError.value = ''
  notice.value = ''
  documentFilter.value = typeof route.query.q === 'string' ? route.query.q : ''
  accountName.value = ''
  void refreshFiles()
}, { immediate: true })
watch(() => route.query.q, value => { documentFilter.value = typeof value === 'string' ? value : '' })
onBeforeUnmount(() => { filesRequest++; clearTimeout(poll) })

function openCreation() {
  Object.assign(creation, { name: '', medical: false, embeddingProviderId: '' })
  creationError.value = ''
  createDialog.value?.showModal()
}
async function create() {
  if (creating.value || !creation.name.trim() || !creation.embeddingProviderId) return
  creating.value = true
  creationError.value = ''
  try {
    const item = await api.createKnowledgeSpace({ ...creation })
    spaces.value.push(item)
    createDialog.value?.close()
    await router.push({ path: '/knowledge-chat', query: { spaceId: item.id } })
  } catch (failure) {
    creationError.value = errorText(failure)
  } finally {
    creating.value = false
  }
}
function removeSpace() {
  return perform(async () => {
    if (deletingFiles.value || !space.value || !window.confirm('删除此知识库及其文档？')) return
    await api.deleteKnowledgeSpace(spaceId.value, accountName.value)
    spaces.value = await api.getKnowledgeSpaces()
    await openLibrary('')
    notice.value = '已删除知识库。'
  })
}
function requestDeletion(target: api.KnowledgeFile[]) {
  if (!target.length || !space.value || space.value.deleting || deletingFiles.value || !deleteDialog.value) return
  pendingDeletion.value = { spaceId: spaceId.value, files: [...target] }
  deleteDialog.value.showModal()
}

async function deleteDocuments() {
  const request = pendingDeletion.value
  if (!request || request.spaceId !== spaceId.value || deletingFiles.value) return
  deletingFiles.value = true
  deleteDialog.value?.close()
  deleteProgress.value = { finished: 0, total: request.files.length }
  deleteFailures.value = []
  notice.value = ''
  const removed = new Set<string>()
  const failures: typeof deleteFailures.value = []
  try {
    for (const file of request.files) {
      try {
        await api.deleteKnowledgeFile(request.spaceId, file.id)
        removed.add(file.id)
      } catch (failure) {
        failures.push({ id: file.id, name: file.name, error: errorText(failure) })
      }
      deleteProgress.value.finished++
    }
    if (spaceId.value !== request.spaceId) return
    files.value = files.value.filter(file => !removed.has(file.id))
    for (const id of removed) selectedIds.value.delete(id)
    for (const failure of failures) selectedIds.value.add(failure.id)
    deleteFailures.value = failures
    notice.value = removed.size ? '已删除 ' + removed.size + ' 份文档。' : ''
    await refreshFiles()
  } finally {
    deletingFiles.value = false
  }
}
async function loadCatalog() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    const [knowledge, models] = await Promise.allSettled([api.getKnowledgeSpaces(), getModelProviders()])
    if (knowledge.status === 'fulfilled') {
      spaces.value = knowledge.value
    } else {
      error.value = errorText(knowledge.reason)
    }
    if (models.status === 'fulfilled') {
      embeddings.value = models.value.providers.filter(item => item.protocol === 'OPENAI_EMBEDDING' && item.enabled && item.hasApiKey)
      embeddingError.value = ''
    } else {
      embeddingError.value = errorText(models.reason)
    }
  } finally {
    loading.value = false
  }
}
onMounted(loadCatalog)
</script>

<template>
  <main class="page stack knowledge-home">
    <PageHeading title="知识库">
      <button type="button" :class="{ primary: !spaceId }" :disabled="loading" @click="openCreation">＋ 创建知识库</button>
    </PageHeading>

    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <div v-if="error" class="panel row spread" role="alert">
      <span class="error">{{ error }}</span>
      <button type="button" :disabled="loading" @click="loadCatalog">重新加载</button>
    </div>
    <p v-if="loading && !spaces.length" class="empty" role="status">正在加载知识库…</p>

    <section v-if="!spaceId && !loading && !error" class="stack" aria-label="知识库列表">
      <input v-if="spaces.length > 4" v-model="libraryFilter" type="search" aria-label="搜索知识库" placeholder="搜索知识库名称" class="library-filter" />
      <div v-if="libraryItems.length" class="library-grid">
        <article v-for="item in libraryItems" :key="item.id" class="panel stack library-card">
          <div class="row spread">
            <h2>{{ item.name }}</h2>
            <span v-if="item.medical || item.deleting" class="badge">{{ item.deleting ? '删除中' : '医疗' }}</span>
          </div>
          <div v-if="!item.deleting" class="row">
            <RouterLink class="button" :to="{ path: '/knowledge-base', query: { spaceId: item.id } }">打开文档</RouterLink>
            <RouterLink class="button primary" :to="{ path: '/knowledge-chat', query: { spaceId: item.id } }">提问</RouterLink>
          </div>
        </article>
      </div>
      <p v-else class="panel empty">{{ spaces.length ? '没有匹配的知识库。' : '创建一个知识库，导入文档后即可检索和提问。' }}</p>
    </section>

    <template v-if="space">
      <header class="panel stack library-header">
        <div class="row spread">
          <div class="stack library-title">
            <RouterLink to="/knowledge-base">← 全部知识库</RouterLink>
            <h2>{{ space.name }}</h2>
          </div>
          <div class="row" v-if="!space.deleting">
            <RouterLink class="button primary" :to="{ path: '/knowledge-chat', query: { spaceId } }">向此知识库提问</RouterLink>
          </div>
        </div>
        <nav v-if="!space.deleting" class="row library-nav" aria-label="当前知识库">
          <RouterLink class="button" :aria-current="!retrieval ? 'page' : undefined" :to="{ path: '/knowledge-base', query: { spaceId } }">文档</RouterLink>
          <RouterLink class="button" :aria-current="retrieval ? 'page' : undefined" :to="{ path: '/knowledge-base', query: { spaceId, view: 'search' } }">检索资料</RouterLink>
          <RouterLink class="button" :to="{ path: '/knowledge-chat', query: { spaceId, view: 'wiki' } }">Wiki 图谱</RouterLink>
        </nav>
        <p v-else role="status" class="muted">此知识库正在删除。</p>
      </header>

      <KnowledgeRetrieval v-if="retrieval && !space.deleting" :key="spaceId" :space-id="spaceId" />
      <template v-else-if="!space.deleting">
        <section class="panel stack" aria-label="知识库文档">
          <div class="row spread">
            <h2>文档 <span class="badge">{{ files.length }}</span></h2>
            <div class="row">
              <button v-if="files.length" type="button" class="danger" :disabled="deletingFiles || !selectedFiles.length"
                @click="requestDeletion(selectedFiles)">批量删除<span v-if="selectedFiles.length">（{{ selectedFiles.length }}）</span></button>
              <button type="button" :disabled="filesLoading || deletingFiles" @click="refreshFiles()">刷新文档</button>
            </div>
          </div>
          <p v-if="pendingCount" class="muted" role="status">{{ readyCount }} 个可检索 · {{ pendingCount }} 个索引中</p>
          <p v-if="filesError" class="error" role="alert">{{ filesError }}</p>
          <p v-if="deletingFiles" class="muted" role="status">正在删除文档（{{ deleteProgress.finished }}/{{ deleteProgress.total }}）</p>
          <div v-if="deleteFailures.length" class="error" role="alert">
            <strong>{{ deleteFailures.length }} 份文档删除失败</strong>
            <ul class="delete-failures">
              <li v-for="failure in deleteFailures" :key="failure.id">{{ failure.name }} · {{ failure.error }}</li>
            </ul>
          </div>
          <KnowledgeImport :space="space" :disabled="deletingFiles" inline @changed="id => id === spaceId && refreshFiles()" />
          <input v-if="files.length" v-model="documentFilter" type="search" :disabled="deletingFiles" aria-label="按文件名筛选文档" placeholder="按文件名筛选文档" />
          <p v-if="documentId && !locatedFile && !filesError && !filesLoading" class="muted">文档可能已移除，当前列表中找不到该来源。</p>
          <div v-if="filteredFiles.length" ref="documentTable" class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th class="document-select"><input type="checkbox" aria-label="全选当前筛选结果"
                    :checked="allSelected" :indeterminate="!allSelected && selectedFiles.length > 0"
                    :disabled="deletingFiles" @change="toggleAll" /></th>
                  <th>文档</th><th>大小</th><th>索引</th><th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="file in filteredFiles" :key="file.id" :class="{ 'located-document': file.id === documentId }">
                  <td class="document-select"><input type="checkbox" :aria-label="'选择文档 ' + file.name"
                    :checked="selectedIds.has(file.id)" :disabled="deletingFiles" @change="toggleFile(file.id, $event)" /></td>
                  <td>{{ file.name }}<small v-if="file.id === documentId" class="source-match">引用来源</small>
                    <small v-if="file.error" class="error">{{ file.error }}</small>
                  </td>
                  <td>{{ file.size == null ? '—' : Math.ceil(file.size / 1024) + ' KB' }}</td>
                  <td><span class="document-state" :data-state="indexState(file)">{{ indexLabel[indexState(file)] }}</span></td>
                  <td><button type="button" class="danger" :disabled="deletingFiles" @click="requestDeletion([file])">删除</button></td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else-if="files.length" class="muted">没有匹配的文件名。</p>
          <p v-else-if="filesLoading" class="muted" role="status">正在加载文档…</p>
          <p v-else-if="!filesError" class="muted">此知识库还没有文档。</p>
        </section>
        <details class="panel library-settings">
          <summary>知识库设置</summary>
          <p class="muted">向量模型：{{ space.embeddingModel || '服务端默认' }}</p>
          <form v-if="space.id !== 'medical'" class="form-stack" @submit.prevent="removeSpace">
            <label class="field">管理员账号名<input v-model.trim="accountName" required /></label>
            <div><button type="submit" class="danger" :disabled="deletingFiles">删除知识库</button></div>
          </form>
        </details>
      </template>
    </template>
    <div v-else-if="spaceId && !loading && !error" class="panel stack">
      <p>此知识库已删除或当前账号无权访问。</p>
      <RouterLink to="/knowledge-base">查看全部知识库</RouterLink>
    </div>

    <dialog ref="deleteDialog" class="panel knowledge-dialog" aria-labelledby="delete-documents-title"
      @close="!deleteDialog?.open && (pendingDeletion = undefined)">
      <form v-if="pendingDeletion" class="form-stack" @submit.prevent="deleteDocuments">
        <h2 id="delete-documents-title">删除 {{ pendingDeletion.files.length }} 份文档？</h2>
        <p class="muted">所选文档将从当前知识库中移除，对应内容将无法检索。</p>
        <ul class="delete-file-list">
          <li v-for="file in pendingDeletion.files" :key="file.id">{{ file.name }}</li>
        </ul>
        <div class="row dialog-actions">
          <button type="button" autofocus @click="deleteDialog?.close()">取消</button>
          <button type="submit" class="danger">确认删除</button>
        </div>
      </form>
    </dialog>
    <dialog ref="createDialog" class="panel knowledge-dialog" aria-labelledby="create-space-title"
      @cancel="creating && $event.preventDefault()">
      <form class="form-stack" @submit.prevent="create">
        <h2 id="create-space-title">创建知识库</h2>
        <label class="field">名称<input v-model.trim="creation.name" required maxlength="80" autofocus /></label>
        <label class="field">知识库类型<select v-model="creation.medical"><option :value="false">通用</option><option :value="true">医疗</option></select></label>
        <label class="field">向量嵌入模型
          <select v-model="creation.embeddingProviderId" required>
            <option value="" disabled>请选择模型</option>
            <option v-for="model in embeddings" :key="model.id" :value="model.id">{{ model.model }}</option>
          </select>
        </label>
        <RouterLink v-if="!loading && !embeddings.length" :to="{ query: { ...route.query, settings: 'model-settings' } }">去配置嵌入模型</RouterLink>
        <p v-if="embeddingError" class="error" role="alert">{{ embeddingError }}</p>
        <p v-if="creationError" class="error" role="alert">{{ creationError }}</p>
        <div class="row dialog-actions">
          <button type="button" :disabled="creating" @click="createDialog?.close()">取消</button>
          <button type="submit" class="primary" :disabled="creating || !embeddings.length">{{ creating ? '创建中…' : '创建' }}</button>
        </div>
      </form>
    </dialog>
  </main>
</template>

<style scoped>
.knowledge-home { max-width: 1100px; }
.library-filter { width: min(100%, 20rem); }
.library-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: .8rem; }
.library-card { align-content: space-between; gap: 1rem; }
.library-card h2, .library-title h2 { overflow-wrap: anywhere; }
.library-title { gap: .35rem; }
.library-title h2 { font-size: 1.45rem; }
.library-nav { padding-top: .65rem; border-top: 1px solid var(--line); }
.library-nav .button[aria-current="page"] { background: var(--brand-soft); color: var(--brand-hover); border-color: transparent; }
.document-state { white-space: nowrap; color: var(--muted); }
.document-state[data-state="ready"], .source-match { color: var(--brand); }
.document-state[data-state="failed"] { color: var(--danger); }
.document-state:is([data-state="pending"], [data-state="degraded"]) { color: #815c16; }
.document-select { width: 2.15rem; text-align: center; vertical-align: middle; }
.document-select input { margin: 0; cursor: pointer; }
.delete-file-list, .delete-failures { margin: 0; padding-left: 1.25rem; overflow-wrap: anywhere; }
.delete-file-list { max-height: 11rem; overflow: auto; }
.located-document { background: var(--brand-soft); }
td small { display: block; margin-top: .15rem; overflow-wrap: anywhere; }
.library-settings form { margin-top: .7rem; }
.knowledge-dialog { width: min(30rem, calc(100% - 2rem)); max-height: calc(100% - 2rem); color: var(--ink); }
.dialog-actions { justify-content: flex-end; }
</style>
