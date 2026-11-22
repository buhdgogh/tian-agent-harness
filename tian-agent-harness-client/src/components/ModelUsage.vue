<script setup lang="ts">
import type { ModelUsage } from '../api/workbench'
defineProps<{ usage?: ModelUsage; busy?: boolean }>()
const rate = (value?: number | null) => value == null ? '未提供' : (value * 100).toFixed(1) + '%'
</script>

<template>
  <div class="model-usage" aria-label="本轮模型用量">
    <span title="输出 Token / 模型请求累计耗时（含首 Token 等待，不含工具执行）；流式中间值为分词估算，最终以服务端为准">
      {{ usage?.estimated ? '约 ' : '' }}{{ usage?.outputTokensPerSecond == null ? (busy ? '统计中' : '—') : usage.outputTokensPerSecond.toFixed(1) + ' token/s' }}
    </span>
    <span :title="'服务端缓存命中输入 Token / 已返回缓存用量的输入 Token；未提供不等于未命中。' + (usage?.cacheEligibleInputTokens != null ? ' ' + usage.cachedInputTokens + ' / ' + usage.cacheEligibleInputTokens : '')">
      缓存命中 {{ rate(usage?.cacheHitRate) }}
    </span>
    <span v-if="usage?.totalTokens != null">{{ usage.estimated ? '约 ' : '' }}{{ usage.totalTokens.toLocaleString() }} Token</span>
  </div>
</template>

<style scoped>
.model-usage { display: flex; flex-wrap: wrap; gap: .3rem .85rem; color: var(--muted); font-size: .76rem; padding: .25rem .3rem; font-variant-numeric: tabular-nums; }
</style>
