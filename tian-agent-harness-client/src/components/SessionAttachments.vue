<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import * as api from '../api/attachments'
import { errorText } from '../api/java'

interface Attachment { id: string; fileName: string; size: number; status: string; error?: string }
const props = defineProps<{
  chatId?: string; spaceId?: string; disabled?: boolean; memoryType?: string
  ensureChatId: () => string | Promise<string>
}>()
const emit = defineEmits<{ (event: 'uploaded'): void }>()
const files = ref<Attachment[]>([])
const input = ref<HTMLInputElement>()
const uploading = ref(false)
const loading = ref(false)
const error = ref('')
const pending = computed(() => uploading.value || loading.value || files.value.some(file => file.status === 'PARSING'))
let generation = 0
let revision = 0
let pickerScope = ''
let timer: ReturnType<typeof setTimeout> | undefined
let controller = new AbortController()
const key = () => `${props.chatId || ''}:${props.spaceId || ''}`
const label = (file: Attachment) => ({ READY: '可分析', PARSING: '解析中', FAILED: '解析失败' } as Record<string, string>)[file.status] || file.status
const failureText = (failure: unknown) => errorText(failure)

async function refresh() {
  const id = props.chatId
  if (!id) return
  const current = generation
  const request = ++revision
  clearTimeout(timer)
  loading.value = true
  try {
    const items = await api.listSessionAttachments(id, props.spaceId)
    if (current !== generation || request !== revision) return
    files.value = items
    error.value = ''
    if (items.some(file => file.status === 'PARSING')) timer = setTimeout(() => void refresh(), 1500)
  } catch (failure) {
    if (current === generation && !controller.signal.aborted) error.value = failureText(failure)
  } finally {
    if (current === generation && request === revision) loading.value = false
  }
}

function pick() {
  pickerScope = key()
  input.value?.click()
}

async function upload(event: Event) {
  const element = event.target as HTMLInputElement
  const selected = Array.from(element.files || [])
  element.value = ''
  if (!selected.length || props.disabled || uploading.value || pickerScope !== key()) return
  if (selected.some(file => file.size === 0 || file.size > 20 * 1024 * 1024)) {
    error.value = '请选择非空且不超过 20 MiB 的文档。'
    return
  }
  if (files.value.length + selected.length > 8) {
    error.value = '每个会话最多上传 8 份附件。'
    return
  }
  const initial = generation
  error.value = ''
  uploading.value = true
  let id: string
  try { id = await props.ensureChatId() }
  catch (failure) {
    if (generation === initial) { error.value = failureText(failure); uploading.value = false }
    return
  }
  await nextTick()
  // Creating a new conversation changes its ID once; a user-driven switch cancels this selection.
  if (props.chatId !== id || (generation !== initial && pickerScope.split(':')[0])) {
    if (generation === initial) uploading.value = false
    return
  }
  const current = generation
  const space = props.spaceId
  const signal = controller.signal
  uploading.value = true
  try {
    for (const file of selected) {
      if (current !== generation) return
      const item = await api.uploadSessionAttachment(id, space, file)
      if (current !== generation) return
      files.value = [...files.value.filter(existing => existing.id !== item.id), item]
      emit('uploaded')
    }
    if (current === generation) await refresh()
  } catch (failure) {
    if (current === generation && !signal.aborted) error.value = failureText(failure)
  } finally {
    if (current === generation) uploading.value = false
  }
}

async function remove(file: Attachment) {
  if (props.disabled || uploading.value || !props.chatId) return
  const current = generation
  const id = props.chatId
  const space = props.spaceId
  uploading.value = true
  try {
    await api.deleteSessionAttachment(id, space, file.id)
    if (current === generation) { files.value = files.value.filter(item => item.id !== file.id); await refresh() }
  } catch (failure) {
    if (current === generation && !controller.signal.aborted) error.value = failureText(failure)
  } finally {
    if (current === generation) uploading.value = false
  }
}

watch([() => props.chatId, () => props.spaceId], () => {
  generation++
  revision++
  controller.abort()
  controller = new AbortController()
  clearTimeout(timer)
  files.value = []
  uploading.value = false
  loading.value = false
  error.value = ''
  void refresh()
}, { immediate: true })
onBeforeUnmount(() => { generation++; controller.abort(); clearTimeout(timer) })
defineExpose({ pending })
</script>

<template>
  <section class="session-attachments" aria-label="本会话附件">
    <input ref="input" type="file" multiple hidden
      accept=".pdf,.doc,.docx,.txt,.md,.csv,.tsv,.xls,.xlsx,.ppt,.pptx,.rtf,.html,.htm" @change="upload" />
    <button type="button" class="attach-button" :disabled="disabled || uploading || files.length >= 8" @click="pick"
      title="每份最多 20 MiB，仅当前会话可用，不加入知识库">
      <span class="attach-icon" aria-hidden="true">{{ uploading ? '↥' : '+' }}</span>
      <span>{{ uploading ? '上传中…' : '上传附件' }}</span>
    </button>
    <ul v-if="files.length" aria-label="当前会话已上传的文件">
      <li v-for="file in files" :key="file.id" :class="{ failed: file.status === 'FAILED' }" :title="file.error || file.fileName">
        <span class="filename">{{ file.fileName }}</span>
        <small class="file-status" :data-status="file.status">{{ label(file) }}</small>
        <button type="button" :aria-label="'移除附件 ' + file.fileName" :disabled="disabled || uploading" @click="remove(file)">×</button>
      </li>
    </ul>
    <span v-if="loading && !files.length" role="status">正在加载附件…</span>
    <span v-if="error" class="attachment-error" role="alert">{{ error }} <button type="button" :disabled="uploading" @click="refresh">刷新</button></span>
    <span v-for="file in files.filter(item => item.status === 'FAILED')" :key="'error-' + file.id" class="attachment-error" role="status">{{ file.fileName }}：{{ file.error }}</span>
  </section>
</template>

<style scoped>
.session-attachments { display: flex; align-items: center; flex-wrap: wrap; gap: .35rem; min-width: 0; font-size: .86rem; }
button.attach-button { display: inline-flex; align-items: center; gap: .35rem; padding: .36rem .62rem .36rem .4rem; border-color: transparent; background: var(--surface-soft); }
button.attach-button:not(:disabled):hover { background: var(--brand-soft); color: var(--brand-hover); }
.attach-icon { display: grid; place-items: center; flex: none; width: 1.24rem; height: 1.24rem; border-radius: 50%; background: var(--surface); color: var(--brand); font-size: 1rem; line-height: 1; }
ul { display: contents; list-style: none; margin: 0; padding: 0; }
li { display: inline-flex; align-items: center; gap: .35rem; min-width: 0; max-width: min(100%, 16rem); padding: .2rem .28rem .2rem .52rem; border: 1px solid var(--line); border-radius: .65rem; background: var(--surface-soft); }
.filename { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.file-status { flex: none; white-space: nowrap; color: var(--muted); }
.file-status[data-status="READY"] { color: var(--brand); }
.file-status[data-status="FAILED"], .attachment-error { color: var(--danger); }
li button { flex: none; width: 1.5rem; padding: 0; border-color: transparent; background: transparent; color: var(--muted); }
.attachment-error { flex-basis: 100%; overflow-wrap: anywhere; }
</style>
