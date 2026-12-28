<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { newId, taskDone, uploadKnowledgeFile, waitForTask, type DocumentMetadata, type Space, type TaskRecord } from '../api/workbench'
import { errorText } from '../api/java'

interface ImportRow {
  id: string
  name: string
  state: 'queued' | 'uploading' | 'indexing' | 'completed' | 'failed' | 'unavailable' | 'submitted'
  task?: TaskRecord
  error?: string
}

const props = defineProps<{ space: Space; disabled?: boolean; inline?: boolean }>()
const emit = defineEmits<{ changed: [spaceId: string] }>()
const rowsBySpace = reactive(new Map<string, ImportRow[]>())
const sending = reactive(new Set<string>())
const selectedRows = computed(() => rowsBySpace.get(props.space.id) ?? [])
const active = computed(() => selectedRows.value.filter(row => ['queued', 'uploading', 'indexing'].includes(row.state)).length)
const labels = {
  queued: '等待上传', uploading: '上传中', indexing: '解析和索引中', completed: '可检索',
  failed: '导入失败', unavailable: '进度暂不可用', submitted: '已提交',
}
const visible = ref(false)
const input = ref<HTMLInputElement>()
const dialog = ref<HTMLDialogElement>()
const medicalForm = ref<HTMLFormElement>()
const metadata = reactive<DocumentMetadata>({ issuer: '', version: '', publishedAt: '', audience: '', documentType: '指南' })
const approved = ref(false)
let pickerSpace = ''
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
watch(() => props.space.id, () => {
  visible.value = false
  approved.value = false
  dialog.value?.close()
})

function start() {
  if (props.disabled || props.space.deleting || sending.has(props.space.id)) return
  pickerSpace = props.space.id
  if (props.space.medical) dialog.value?.showModal()
  else input.value?.click()
}

async function follow(row: ImportRow, spaceId: string) {
  if (!row.task) return
  row.state = 'indexing'
  row.error = undefined
  try {
    const task = await waitForTask(row.task, controller.signal, update => { row.task = update })
    row.task = task
    if (task.status === 'COMPLETED') row.state = 'completed'
    else if (taskDone(task)) {
      row.state = 'failed'
      row.error = task.error || task.stage || '文档处理未完成。'
    } else {
      row.state = 'unavailable'
      row.error = '仍在后台处理，可以继续跟踪。'
    }
    emit('changed', spaceId)
  } catch (failure) {
    if (!controller.signal.aborted) {
      row.state = 'unavailable'
      row.error = errorText(failure)
    }
  }
}

async function upload(event: Event) {
  const element = event.target as HTMLInputElement
  const files = Array.from(element.files ?? [])
  element.value = ''
  const space = props.space
  if (!files.length || pickerSpace !== space.id || sending.has(space.id) || props.disabled || space.deleting) return
  if (space.medical && (!approved.value || !medicalForm.value?.checkValidity())) return
  const documentMetadata = space.medical ? { ...metadata } : undefined
  const batch = files.map(file => reactive<ImportRow>({ id: newId(), name: file.name, state: 'queued' }))
  rowsBySpace.set(space.id, [...batch, ...selectedRows.value])
  sending.add(space.id)
  dialog.value?.close()
  approved.value = false
  visible.value = true

  try {
    for (const [index, file] of files.entries()) {
      if (controller.signal.aborted) return
      const row = batch[index]
      row.state = 'uploading'
      try {
        const receipt = await uploadKnowledgeFile(space.id, file, documentMetadata)
        if (controller.signal.aborted) return
        if (receipt?.taskId) {
          row.task = { id: receipt.taskId, type: 'DOCUMENT_INDEX', status: 'PENDING' }
          void follow(row, space.id)
        } else {
          row.state = 'submitted'
        }
      } catch (failure) {
        row.state = 'failed'
        row.error = errorText(failure)
      }
      if (!controller.signal.aborted) emit('changed', space.id)
    }
  } finally {
    sending.delete(space.id)
  }
}

function percentage(row: ImportRow) {
  if (row.state === 'completed') return 100
  const progress = row.task?.progress
  return typeof progress === 'number' && Number.isFinite(progress) ? Math.max(0, Math.min(100, progress)) : undefined
}
</script>

<template>
  <div class="knowledge-import" :class="{ 'import-inline': inline }" @keydown.esc.stop="visible = false">
    <input ref="input" type="file" multiple hidden @change="upload" />
    <div class="row">
      <button type="button" class="primary" :disabled="disabled || space.deleting || sending.has(space.id)" @click="start">↑ 导入文档</button>
      <button v-if="selectedRows.length" type="button" :aria-expanded="visible" @click="visible = !visible">
        {{ active ? '导入进度 · ' + active : '导入记录' }}
      </button>
    </div>
    <section v-if="visible && selectedRows.length" class="panel import-progress stack" aria-label="文档导入进度">
      <div class="row spread"><strong>文档导入</strong><button type="button" aria-label="收起导入进度" @click="visible = false">×</button></div>
      <ul class="stack" aria-live="polite">
        <li v-for="row in selectedRows" :key="row.id" class="stack">
          <div class="row spread"><strong>{{ row.name }}</strong><span :class="{ error: row.state === 'failed' }">{{ row.state === 'indexing' && row.task?.status === 'PENDING' ? '已提交，等待解析' : labels[row.state] }}</span></div>
          <template v-if="row.state === 'uploading' || row.state === 'indexing' || row.state === 'completed'">
            <progress :value="percentage(row)" max="100" :aria-label="row.name + '导入进度'" />
            <small v-if="row.task?.stage || percentage(row) != null" class="muted">{{ row.task?.stage }}<template v-if="percentage(row) != null"> {{ percentage(row) }}%</template></small>
          </template>
          <small v-if="row.error" :class="{ error: row.state === 'failed', muted: row.state !== 'failed' }">{{ row.error }}</small>
          <button v-if="row.state === 'unavailable'" type="button" @click="follow(row, space.id)">继续跟踪</button>
        </li>
      </ul>
    </section>
    <dialog ref="dialog" class="panel import-dialog" aria-label="导入医疗资料">
      <form ref="medicalForm" class="form-stack" @submit.prevent="input?.click()">
        <h2>导入医疗资料</h2>
        <div class="form-grid">
          <label class="field">发布机构<input v-model="metadata.issuer" required /></label>
          <label class="field">版本<input v-model="metadata.version" required /></label>
          <label class="field">发布日期<input v-model="metadata.publishedAt" type="date" required /></label>
          <label class="field">适用人群<input v-model="metadata.audience" required /></label>
          <label class="field">文档类型<select v-model="metadata.documentType"><option>指南</option><option>研究</option><option>其他</option></select></label>
        </div>
        <label class="field inline"><input v-model="approved" type="checkbox" required />已确认资料生效并通过审核</label>
        <div class="row spread">
          <button type="button" @click="dialog?.close()">关闭</button>
          <button type="submit" class="primary">选择文件并导入</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.knowledge-import { position: relative; min-width: 0; }
.import-progress { position: absolute; top: calc(100% + .5rem); right: 0; z-index: 4; width: min(24rem, 75vw); max-height: min(56vh, 26rem); overflow: auto; box-shadow: var(--shadow-float); }
.import-inline .import-progress { position: static; width: 100%; margin-top: .55rem; }
.import-progress ul { list-style: none; padding: 0; margin: 0; }
.import-progress li { gap: .22rem; border-top: 1px solid var(--line); padding-top: .5rem; overflow-wrap: anywhere; }
.import-progress li button { justify-self: start; }
.import-progress progress { width: 100%; height: .5rem; accent-color: var(--brand); }
.import-dialog { width: min(30rem, calc(100% - 2rem)); max-height: calc(100% - 2rem); color: var(--ink); }
</style>
