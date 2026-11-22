import assert from 'node:assert/strict'
import test from 'node:test'
import { conversationContext } from '../src/utils/conversationContext.ts'
import { reconcileHistory } from '../src/stores/sessionHistory.ts'

test('passes local workspace turns as context without sending tool output', () => {
  const messages = [
    { id: 'u', role: 'user', content: '创建 Maven 工程', localOnly: true },
    { id: 'a', role: 'assistant', content: '已创建 pom.xml。', localOnly: true, workspace: true,
      receipts: [{ stdout: 'PRIVATE_RAW_LOG' }], outcome: 'completed' },
  ]
  assert.deepEqual(conversationContext(messages), [
    { role: 'user', content: '创建 Maven 工程' }, { role: 'assistant', content: '已创建 pom.xml。' },
  ])
  assert.equal(messages[1].receipts[0].stdout, 'PRIVATE_RAW_LOG')
})

test('bounds recent context and marks interrupted replies', () => {
  const messages = Array.from({ length: 20 }, (_, index) => ({ id: String(index), role: 'user', content: String(index) }))
  const context = conversationContext(messages)
  assert.equal(context.length, 12)
  assert.equal(context[0].content, '8')
  assert.equal(conversationContext([{ id: 'a', role: 'assistant', content: '部分完成', outcome: 'stopped' }])[0].content,
    '[本轮状态：stopped]\n部分完成')
  const long = conversationContext([{ id: 'u', role: 'user', content: '🙂'.repeat(4000) }])[0].content
  assert.equal([...long].length, 2000)
})

test('reconciles saved workspace summaries without duplicating the turn or losing receipts', () => {
  const receipts = [{ operation: 'workspace_write', path: 'pom.xml', ok: true }]
  const cached = [
    { id: 'local-u', role: 'user', content: '创建 Maven 工程', localOnly: true },
    { id: 'local-a', role: 'assistant', content: '已创建 pom.xml。', localOnly: true, workspace: true, receipts, outcome: 'completed' },
  ]
  const remote = [
    { id: 'remote-u', role: 'user', content: '创建 Maven 工程', serverHistory: true },
    { id: 'remote-a', role: 'assistant', content: '已创建 pom.xml。', serverHistory: true },
  ]
  const result = reconcileHistory(cached, remote)
  assert.equal(result.length, 2)
  assert.equal(result[1].id, 'local-a')
  assert.equal(result[1].workspace, true)
  assert.deepEqual(result[1].receipts, receipts)
})

test('keeps explicit local commands separate from unrelated server history', () => {
  const cached = [{ id: 'local', role: 'user', content: '/exec echo hello', localOnly: true }]
  const remote = [{ id: 'remote', role: 'user', content: '/exec echo hello', serverHistory: true }]
  assert.equal(reconcileHistory(cached, remote).length, 2)
  assert.deepEqual(conversationContext([]), [])
})

test('does not upload raw replies from explicit local file reads', () => {
  const messages = [
    { id: 'u', role: 'user', content: '/read private.txt', localOnly: true },
    { id: 'a', role: 'assistant', content: 'LOCAL_FILE_CONTENT', localOnly: true, outcome: 'completed' },
  ]
  assert.ok(!JSON.stringify(conversationContext(messages)).includes('LOCAL_FILE_CONTENT'))
  assert.equal(messages[1].content, 'LOCAL_FILE_CONTENT')
})
