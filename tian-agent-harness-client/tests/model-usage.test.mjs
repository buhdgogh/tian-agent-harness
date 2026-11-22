import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import ts from 'typescript'
import { createSSRApp } from 'vue'
import { renderToString } from '@vue/server-renderer'
import { reconcileHistory } from '../src/stores/sessionHistory.ts'

const require = createRequire(import.meta.url)
const source = readFileSync(new URL('../src/components/ModelUsage.vue', import.meta.url), 'utf8')
const { descriptor } = parse(source)
const compiled = compileScript(descriptor, { id: 'model-usage-test', inlineTemplate: true, templateOptions: { ssr: true } })
const code = ts.transpileModule(compiled.content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText
const module = { exports: {} }
new Function('require', 'module', 'exports', code)(require, module, module.exports)
const component = module.exports.default

test('renders provider cache rate and output speed', async () => {
  const html = await renderToString(createSSRApp(component, { usage: {
    outputTokensPerSecond: 42.5, cacheHitRate: .8, cachedInputTokens: 80, cacheEligibleInputTokens: 100, totalTokens: 120,
  } }))
  assert.match(html, /42\.5 token\/s/)
  assert.match(html, /80\.0%/)
  assert.match(html, /80 \/ 100/)
})

test('unknown cache is not rendered as zero and streaming estimates are marked', async () => {
  const html = await renderToString(createSSRApp(component, { busy: true, usage: {
    outputTokensPerSecond: 12, cacheHitRate: null, totalTokens: 30, estimated: true,
  } }))
  assert.match(html, /未提供/)
  assert.doesNotMatch(html, /0\.0%/)
  assert.match(html, /约 12\.0 token\/s/)
})

test('server history reconciliation preserves per-turn usage', () => {
  const usage = { cacheHitRate: .8, outputTokensPerSecond: 42.5 }
  const local = [{ id: 'u', role: 'user', content: 'hello' }, { id: 'a', role: 'assistant', content: 'world', usage }]
  const remote = [{ id: 'remote-u', role: 'user', content: 'hello' }, { id: 'remote-a', role: 'assistant', content: 'world' }]
  assert.deepEqual(reconcileHistory(local, remote).at(-1).usage, usage)
})
