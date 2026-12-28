import { createRouter, createWebHashHistory } from 'vue-router'

export const primaryNavigation = [
  { path: '/knowledge-chat', label: '知识库' },
]
export const settingsNavigation = [
  { path: '/tool-settings', label: '服务连接', group: '常用', component: () => import('../views/ToolSettingsView.vue') },
  { path: '/model-settings', label: '模型', group: '常用', component: () => import('../views/ModelsView.vue') },
  { path: '/mcp-settings', label: 'MCP 服务', group: '扩展', component: () => import('../views/McpView.vue') },
  { path: '/agent-presets', label: 'Skills 与 Prompt', group: '扩展', component: () => import('../views/PresetsView.vue') },
  { path: '/health', label: '服务状态', group: '诊断', component: () => import('../views/HealthView.vue') },
]

export const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/agent' },
    { path: '/agent', name: 'agent', alias: ['/chat', '/medical', '/medical-agent'], component: () => import('../views/AgentView.vue') },
    { path: '/workspace', component: () => import('../views/WorkspaceView.vue') },
    { path: '/knowledge-base', component: () => import('../views/KnowledgeView.vue') },
    { path: '/knowledge-chat', name: 'knowledge-chat', component: () => import('../views/AgentView.vue'), props: { knowledgeOnly: true } },
    { path: '/wiki', component: () => import('../views/WikiView.vue') },
    { path: '/agent-runs', component: () => import('../views/RunsView.vue') },
    { path: '/tasks', redirect: to => ({ path: '/agent-runs', query: to.query }) },
    ...settingsNavigation,
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})
