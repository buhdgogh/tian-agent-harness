<script setup lang="ts">
import { onMounted } from 'vue'
import type { HealthStatus } from '../api/java'
import PageHeading from '../components/PageHeading.vue'
import { useSessionStore } from '../stores/sessions'
import ServiceStatus from '../components/ServiceStatus.vue'
import { useHealthStore } from '../stores/health'

const store = useHealthStore()
const sessions = useSessionStore()
const labels: Record<HealthStatus, string> = {
  available: '可用',
  unavailable: '不可用',
  timeout: '超时',
}

onMounted(() => { void store.refresh() })
</script>

<template>
  <main class="page stack settings-page">
    <PageHeading title="服务状态">
      <button type="button" :disabled="store.pending" @click="store.refresh()">重新检测</button>
    </PageHeading>
    <section class="panel stack" aria-labelledby="java-heading">
      <div class="row spread">
        <h2 id="java-heading">后端服务</h2>
        <div role="status">
          <span v-if="store.pending" class="muted">正在检测…</span>
          <ServiceStatus v-else-if="store.health" :state="store.health.status">{{ labels[store.health.status] }}</ServiceStatus>
        </div>
      </div>
      <p v-if="!store.pending && store.health?.status !== 'available' && store.health?.detail" class="muted">{{ store.health.detail }}</p>
      <details v-if="store.health?.endpoint || store.health?.httpStatus != null" class="settings-disclosure settings-inline">
        <summary class="settings-summary">连接详情</summary>
        <dl class="diagnostic-list">
          <template v-if="store.health?.endpoint"><dt>探测地址</dt><dd><code>{{ store.health.endpoint }}</code></dd></template>
          <template v-if="store.health?.httpStatus != null"><dt>HTTP 状态</dt><dd>{{ store.health.httpStatus }}</dd></template>
        </dl>
      </details>
    </section>
    <section class="panel stack" aria-labelledby="storage-heading">
      <div class="row spread">
        <h2 id="storage-heading">桌面会话存储</h2>
        <span v-if="sessions.backend" class="badge">{{ sessions.backend === 'mysql' ? 'MySQL' : '本机 SQLite' }}</span>
        <span v-else class="muted">未连接</span>
      </div>
      <p v-if="sessions.storageError" class="error" role="alert">{{ sessions.storageError }}</p>
      <div v-if="sessions.storageError"><button type="button" :disabled="sessions.loading" @click="sessions.load">重试存储</button></div>
    </section>
  </main>
</template>

<style scoped>
.diagnostic-list { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: .45rem .85rem; margin: .55rem 0 0; }
.diagnostic-list dt { color: var(--muted); }
.diagnostic-list dd { margin: 0; overflow-wrap: anywhere; }
</style>
