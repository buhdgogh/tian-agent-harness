import assert from 'node:assert/strict'
import test from 'node:test'
import { parseContextBudget } from '../src/utils/contextBudget.ts'

test('reads preflight metrics independently of provider billing usage', () => {
  const counts = { inputBefore: 900, inputAfter: 600, inputLimit: 800, contextWindow: 1000,
    outputReserve: 100, removedMessages: 2, tokenizer: 'cl100k_base', cacheHits: 12, cacheMisses: 3 }
  assert.deepEqual(parseContextBudget(JSON.stringify(counts)), counts)
})

test('old or malformed trace payloads cannot break the run viewer', () => {
  for (const text of [undefined, '', 'not-json', 'null', '{}', '{"inputBefore":-1}', '[]']) {
    assert.equal(parseContextBudget(text), undefined)
  }
})
