<script setup lang="ts">
import { computed, ref } from 'vue'
import type { WorkspaceChanges } from '../api/workbench'

const props = defineProps<{ changes: WorkspaceChanges; undoDisabled: boolean }>()
defineEmits<{ undo: [] }>()

const previewLimit = 3
const showAll = ref(false)
const review = ref<HTMLDialogElement>()
const selectedPath = ref('')
const labels = { added: '新增', modified: '修改', deleted: '删除' }

function parseDiff(patch: string) {
  let inHunk = false
  let added = 0
  let deleted = 0
  const lines = patch.replace(/\r?\n$/u, '').split(/\r?\n/u).map(text => {
    if (text.startsWith('@@')) {
      inHunk = true
      return { text, kind: 'hunk' }
    }
    if (inHunk && text.startsWith('+')) {
      added++
      return { text, kind: 'added' }
    }
    if (inHunk && text.startsWith('-')) {
      deleted++
      return { text, kind: 'deleted' }
    }
    return { text, kind: 'context' }
  })
  return { lines, added, deleted }
}

const files = computed(() => props.changes.files.map(file => ({ ...file, ...parseDiff(file.diff) })))
const totals = computed(() => files.value.reduce((sum, file) => ({
  added: sum.added + file.added,
  deleted: sum.deleted + file.deleted,
}), { added: 0, deleted: 0 }))
const visibleFiles = computed(() => showAll.value ? files.value : files.value.slice(0, previewLimit))
const hiddenCount = computed(() => files.value.length - previewLimit)
const selectedFile = computed(() => files.value.find(file => file.path === selectedPath.value))

function viewChanges(path = files.value[0]?.path) {
  if (!path || !review.value) return
  selectedPath.value = path
  review.value.showModal()
}
</script>

<template>
  <section class="change-card" aria-label="本次文件改动">
    <header class="change-heading">
      <span class="change-icon" aria-hidden="true">±</span>
      <div class="change-title">
        <strong>已改动 {{ files.length }} 个文件</strong>
        <span class="line-count" :aria-label="'新增 ' + totals.added + ' 行，删除 ' + totals.deleted + ' 行'">
          <span class="added">+{{ totals.added }}</span>
          <span class="deleted">−{{ totals.deleted }}</span>
        </span>
      </div>
      <div class="change-actions">
        <span v-if="changes.undone" class="muted" role="status">已撤销</span>
        <button v-else class="undo-action" type="button" :disabled="undoDisabled" @click="$emit('undo')">
          撤销 <span aria-hidden="true">↶</span>
        </button>
        <button class="view-action" type="button" @click="viewChanges()">查看改动</button>
      </div>
    </header>
    <ul class="change-list">
      <li v-for="file in visibleFiles" :key="file.path">
        <button class="file-row" type="button" :title="file.path" @click="viewChanges(file.path)">
          <span class="file-path">{{ file.path }}</span>
          <span class="line-count" :aria-label="'新增 ' + file.added + ' 行，删除 ' + file.deleted + ' 行'">
            <span class="added">+{{ file.added }}</span>
            <span class="deleted">−{{ file.deleted }}</span>
          </span>
        </button>
      </li>
    </ul>
    <button v-if="hiddenCount > 0" class="more-files" type="button" :aria-expanded="showAll" @click="showAll = !showAll">
      {{ showAll ? '收起文件' : '展开其余 ' + hiddenCount + ' 个文件' }}
      <span aria-hidden="true">{{ showAll ? '⌃' : '›' }}</span>
    </button>
    <dialog ref="review" class="change-review" aria-label="本次改动详情" @close="selectedPath = ''">
      <header class="review-heading">
        <strong>本次改动详情</strong>
        <form method="dialog"><button type="submit">关闭</button></form>
      </header>
      <template v-if="selectedFile">
        <label class="review-file">
          <span>文件</span>
          <select v-model="selectedPath">
            <option v-for="file in files" :key="file.path" :value="file.path">{{ file.path }}</option>
          </select>
          <span class="muted">{{ labels[selectedFile.kind] }}</span>
        </label>
        <pre :key="selectedPath" class="diff-patch"><code><span v-for="(line, index) in selectedFile.lines" :key="index"
          class="diff-line" :data-kind="line.kind">{{ line.text || ' ' }}</span></code></pre>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.change-card { min-width: 0; border: 1px solid var(--line); border-radius: .8rem; background: var(--surface, white); }
.change-heading { display: flex; align-items: center; flex-wrap: wrap; gap: .7rem; padding: .75rem; border-bottom: 1px solid var(--line); }
.change-icon { display: grid; place-items: center; width: 2.2rem; height: 2.2rem; border-radius: .6rem; background: #edf1f1; color: #506269; font-size: 1.25rem; }
.change-title { display: grid; gap: .15rem; }
.change-actions { display: flex; align-items: center; gap: .4rem; margin-left: auto; }
.line-count { display: inline-flex; flex: none; gap: .35rem; font-size: .86rem; font-variant-numeric: tabular-nums; }
.added { color: #157746; }
.deleted { color: #ad322b; }
.change-list { list-style: none; padding: .25rem .45rem; margin: 0; }
.file-row, .more-files, .undo-action { border: 0; background: transparent; }
.file-row, .more-files { padding: .4rem .35rem; }
.file-row { display: flex; align-items: center; justify-content: space-between; gap: .75rem; width: 100%; text-align: start; }
.file-path { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.more-files { margin: 0 .45rem .35rem; text-align: start; }
.more-files span { padding-inline-start: .35rem; }
.file-row:hover, .more-files:hover, .undo-action:hover, .view-action:hover { background: #edf2f1; }
.change-review { width: min(55rem, calc(100vw - 2rem)); max-height: min(42rem, 85vh); padding: 1rem; border: 1px solid var(--line); border-radius: .85rem; color: inherit; background: var(--surface, white); }
.change-review::backdrop { background: rgb(23 35 41 / 24%); }
.review-heading, .review-file { display: flex; align-items: center; gap: .65rem; }
.review-heading { justify-content: space-between; margin-bottom: .75rem; }
.review-file { margin-bottom: .7rem; }
.review-file select { flex: 1; min-width: 0; }
.diff-patch { max-height: min(30rem, 57vh); overflow: auto; border: 1px solid var(--line); border-radius: .6rem; background: #f3f7f6; padding: .45rem 0; margin: 0; }
.diff-patch code { display: block; width: max-content; min-width: 100%; white-space: pre; }
.diff-line { display: block; min-height: 1.35em; padding: 0 .55rem; }
.diff-line[data-kind="added"] { background: #e3f5e9; color: #14603b; }
.diff-line[data-kind="deleted"] { background: #fde8e6; color: #8f2a26; }
.diff-line[data-kind="hunk"] { background: #eaf0f8; color: #365881; }
</style>
