<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useWorkspaceStore } from './stores/workspace'
import { useSessionStore } from './stores/sessions'
import { primaryNavigation, settingsNavigation } from './router'
const route = useRoute()
const router = useRouter()
const sidebarOpen = ref(true)
const configItems = settingsNavigation.map(item => ({ ...item, view: defineAsyncComponent(item.component) }))
const settingsGroups = [...new Set(configItems.map(item => item.group))].map(label => ({
  label, items: configItems.filter(item => item.group === label),
}))
const modal = ref<HTMLDialogElement>()
const settingsButton = ref<HTMLButtonElement>()
const activeSetting = computed(() => configItems.find(item => item.path.slice(1) === route.query.settings))
watch([modal, activeSetting], ([dialog, item]) => {
  if (!dialog) return
  if (item && !dialog.open) dialog.showModal()
  else if (!item && dialog.open) dialog.close()
}, { flush: 'post' })

function selectSetting(path: string) {
  void router.replace({ query: { ...route.query, settings: path.slice(1) } })
}
function closeSettings() {
  if (activeSetting.value) {
    const query = { ...route.query }
    delete query.settings
    void router.replace({ query })
  }
}
const settingsPage = computed(() => configItems.some(item => item.path === route.path))
const chatPage = computed(() => route.name === 'agent' || route.name === 'knowledge-chat')
const knowledgePage = computed(() => ['/knowledge-base', '/knowledge-chat', '/wiki'].includes(route.path))
const pageLabel = computed(() => {
  if (settingsPage.value) return '设置'
  if (knowledgePage.value) return '知识库'
  if (route.path === '/workspace') return '执行诊断'
  if (route.path === '/agent-runs') return '运行日志'
  return '会话'
})
function startConversation() {
  void router.push({ path: '/agent', query: { new: '1' } })
}
const workspace = useWorkspaceStore()
const sessions = useSessionStore()
onMounted(() => { void workspace.check(); void sessions.load() })
</script>

<template>
  <div class="desktop-shell" :class="{ 'sidebar-closed': !sidebarOpen }">
    <header class="app-bar">
      <button type="button" class="sidebar-toggle" aria-controls="desktop-sidebar" :aria-expanded="sidebarOpen"
        :aria-label="sidebarOpen ? '收起侧栏' : '展开侧栏'" @click="sidebarOpen = !sidebarOpen">
        <span aria-hidden="true"></span>
      </button>
      <span class="app-bar-title">{{ pageLabel }}</span>
    </header>
    <aside id="desktop-sidebar" class="app-sidebar" v-show="sidebarOpen">
      <RouterLink class="wordmark" to="/agent">
        <span class="wordmark-icon" aria-hidden="true">T</span>
        <span>Tian <small>Agent 工作台</small></span>
      </RouterLink>
      <button class="new-conversation" type="button" :disabled="!sessions.hydrated" @click="startConversation">
        <span aria-hidden="true">＋</span> 新建会话
      </button>
      <nav aria-label="功能导航" class="primary-nav">
        <RouterLink v-for="item in primaryNavigation" :key="item.path" :to="item.path"
          :class="{ 'is-selected': knowledgePage }">{{ item.label }}</RouterLink>
      </nav>
      <div id="desktop-session-list"></div>
      <section v-if="$route.name !== 'agent'" class="recent-sessions" aria-label="最近会话">
        <div class="row spread"><h2>最近会话</h2><RouterLink to="/agent">全部</RouterLink></div>
        <RouterLink v-for="session in sessions.sessions.filter(item => !item.knowledgeOnly).slice(0, 8)"
          :key="session.id" :to="{ path: '/agent', query: { sessionId: session.id } }" :title="session.title">
          {{ session.title }}
        </RouterLink>
      </section>
      <button ref="settingsButton" type="button" class="settings-link" aria-haspopup="dialog"
        @click="selectSetting('/tool-settings')"><span aria-hidden="true">⚙</span> 设置</button>
    </aside>
    <div class="app-main" :class="{ 'chat-main': chatPage }">
      <nav v-if="settingsPage" class="settings-tabs" aria-label="设置分类">
        <RouterLink v-for="item in configItems" :key="item.path" :to="item.path">{{ item.label }}</RouterLink>
      </nav>
      <div v-if="sessions.storageError" class="notice row" role="alert">
        <span>{{ sessions.storageError }}</span>
        <button type="button" :disabled="sessions.loading" @click="sessions.load">重试存储</button>
      </div>
      <p v-if="!sessions.hydrated" class="notice" role="status">正在读取桌面数据…</p>
      <RouterView v-else :key="$route.name || $route.path" />
    </div>
    <dialog ref="modal" class="settings-dialog" aria-labelledby="settings-title" @cancel.prevent="closeSettings" @close="settingsButton?.focus()">
      <header class="settings-dialog-heading">
        <h2 id="settings-title">设置</h2>
        <button type="button" autofocus aria-label="关闭设置" @click="closeSettings">×</button>
      </header>
      <div class="settings-dialog-body">
        <nav class="settings-menu" aria-label="设置分类">
          <div v-for="group in settingsGroups" :key="group.label" class="settings-menu-group">
            <span class="settings-menu-label">{{ group.label }}</span>
            <button v-for="item in group.items" :key="item.path" type="button"
              :aria-pressed="activeSetting?.path === item.path" @click="selectSetting(item.path)">{{ item.label }}</button>
          </div>
        </nav>
        <div class="settings-content" :key="activeSetting?.path" tabindex="0">
          <component v-if="activeSetting" :is="activeSetting.view" :key="activeSetting.path"
            v-bind="activeSetting.path === '/tool-settings' ? { embedded: true } : {}" />
        </div>
      </div>
    </dialog>
  </div>
</template>

<style src="./styles.css"></style>
