<script setup lang="ts">
import { computed } from 'vue'
import { renderMarkdown } from '../utils/markdown'

const props = defineProps<{ content: string }>()
const html = computed(() => renderMarkdown(props.content))
</script>

<template>
  <div class="markdown-message" v-html="html"></div>
</template>

<style scoped>
.markdown-message { min-width: 0; line-height: 1.7; overflow-wrap: anywhere; }
.markdown-message :deep(> :first-child) { margin-top: 0; }
.markdown-message :deep(> :last-child) { margin-bottom: 0; }
.markdown-message :deep(p) { margin: .65em 0; }
.markdown-message :deep(:is(h1, h2, h3, h4, h5, h6)) { margin: 1em 0 .45em; line-height: 1.4; font-weight: 650; }
.markdown-message :deep(h1) { font-size: 1.5em; }
.markdown-message :deep(h2) { font-size: 1.3em; }
.markdown-message :deep(h3) { font-size: 1.1em; }
.markdown-message :deep(:is(h4, h5, h6)) { font-size: 1em; }
.markdown-message :deep(:is(ul, ol)) { margin: .6em 0; padding-left: 1.6em; }
.markdown-message :deep(li + li) { margin-top: .25em; }
.markdown-message :deep(li > p) { margin: .25em 0; }
.markdown-message :deep(blockquote) { margin: .75em 0; padding: .15em .9em; border-left: 3px solid #83ab9f; color: var(--muted); }
.markdown-message :deep(code) { font-family: Consolas, 'Cascadia Code', monospace; font-size: .9em; padding: .12em .3em; border-radius: .25em; background: #edf2f0; }
.markdown-message :deep(pre) { max-width: 100%; margin: .8em 0; padding: .85em 1em; border: 1px solid var(--line); border-radius: .5em; background: #f2f6f5; overflow-x: auto; white-space: pre; overflow-wrap: normal; }
.markdown-message :deep(pre code) { padding: 0; border: 0; background: transparent; white-space: inherit; }
.markdown-message :deep(table) { display: block; width: max-content; max-width: 100%; margin: .8em 0; border-collapse: collapse; overflow-x: auto; }
.markdown-message :deep(:is(th, td)) { padding: .4em .7em; border: 1px solid var(--line); text-align: left; }
.markdown-message :deep(th) { background: #edf2f0; font-weight: 600; }
.markdown-message :deep(a) { color: var(--brand, #176b58); text-decoration: underline; text-underline-offset: .15em; }
.markdown-message :deep(hr) { margin: 1em 0; border: 0; border-top: 1px solid var(--line); }
.markdown-message :deep(img) { max-width: 100%; height: auto; }
</style>
