<script setup lang="ts">
import { ref } from 'vue'
import { retrieveKnowledge, type RetrievalHit } from '../api/workbench'
import { errorText } from '../api/java'

const props = defineProps<{ spaceId: string }>()

const query = ref('')
const submitted = ref('')
const hits = ref<RetrievalHit[]>([])
const searching = ref(false)
const error = ref('')

async function search() {
  const question = query.value.trim()
  if (!question || searching.value) return
  submitted.value = question
  searching.value = true
  hits.value = []
  error.value = ''
  try { hits.value = await retrieveKnowledge(props.spaceId, question) }
  catch (failure) { error.value = errorText(failure) }
  finally { searching.value = false }
}
</script>

<template>
  <section class="panel stack retrieval" aria-label="检索资料">
    <form class="form-stack" @submit.prevent="search">
      <label class="field">检索资料
        <input v-model="query" type="search" maxlength="1000" placeholder="输入关键词或问题，例如 报销需要哪些材料" required />
      </label>
      <div class="row spread">
        <p class="muted">直接查看当前知识库中匹配的原文片段。</p>
        <button type="submit" class="primary" :disabled="searching || !query.trim()">检索</button>
      </div>
    </form>
    <p v-if="searching" class="muted" role="status">正在检索…</p>
    <p v-else-if="error" class="error" role="alert">{{ error }}</p>
    <template v-else-if="submitted">
      <div class="row spread">
        <p class="result-count" role="status">“{{ submitted }}” · {{ hits.length }} 条匹配片段</p>
        <RouterLink v-if="hits.length" :to="{ path: '/knowledge-chat', query: { spaceId, question: submitted } }">用这个问题开启问答</RouterLink>
      </div>
      <p v-if="!hits.length" class="muted">试试更具体的词，或确认相关文档已完成索引。</p>
      <article v-for="(hit, index) in hits" :key="index" class="retrieval-hit stack">
        <div class="row spread">
          <h3>{{ hit.title }}</h3>
          <RouterLink v-if="hit.documentId" :to="{ path: '/knowledge-base', query: { spaceId, document: hit.documentId } }">在文档中定位</RouterLink>
        </div>
        <p>{{ hit.text }}</p>
      </article>
    </template>
  </section>
</template>

<style scoped>
.result-count, .retrieval-hit { overflow-wrap: anywhere; }
.retrieval-hit { padding: .8rem .95rem; border: 1px solid var(--line); border-radius: var(--radius-control); background: var(--surface-soft); }
.retrieval-hit p { white-space: pre-wrap; }
</style>
