const { createRequire } = require('node:module')
const { readFileSync } = require('node:fs')
const { resolve } = require('node:path')
const assert = require('node:assert/strict')
const project = resolve(__dirname, '../../..')
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done }); return { promise, resolve } }

async function run(client, desktop) {
  const req = createRequire(resolve(project, client, 'package.json'))
  const vue = req('vue')
  const compiler = req('@vue/compiler-sfc')
  const esbuild = req('esbuild')
  const path = resolve(project, client, 'src/components/SessionAttachments.vue')
  const descriptor = compiler.parse(readFileSync(path, 'utf8')).descriptor
  const compiled = compiler.compileScript(descriptor, { id: 'attachment-state-test' }).content
    .replace(/import \* as api from '[^']+'/, 'const api = globalThis.__attachmentTestApi')
    .replace("import { errorText } from '../api/java'", "const errorText = error => String(error?.message || error)")
  const code = esbuild.transformSync(compiled, { loader: 'ts', format: 'cjs' }).code
  const flush = async () => { for (let index = 0; index < 8; index++) await vue.nextTick() }
  const renderer = vue.createRenderer({
    insert(child, parent) { (parent.children ||= []).push(child) }, remove() {}, patchProp() {},
    createElement: tag => ({ tag }), createText: text => ({ text }), createComment: text => ({ text }),
    setText() {}, setElementText() {}, parentNode: () => null, nextSibling: () => null,
  })
  const response = data => desktop ? data : { data }
  function mount(api, supplied = {}) {
    globalThis.__attachmentTestApi = api
    const module = { exports: {} }
    new Function('module', 'exports', 'require', code)(module, module.exports, req)
    const component = module.exports.default
    component.render = () => null
    const props = vue.reactive({ chatId: 'one', ensureChatId: () => 'one', ...supplied })
    let uploaded = 0
    const app = renderer.createApp({ setup: () => () => vue.h(component, { ...props, onUploaded: () => uploaded++ }) })
    app.mount({ children: [] })
    return { props, state: app._instance.subTree.component.setupState, app, uploaded: () => uploaded }
  }
  const file = () => ({ target: { files: [new File(['document'], 'report.txt')], value: '' } })
  const ready = id => ({ id, fileName: `${id}.txt`, size: 8, status: 'READY' })

  {
    const old = deferred(), current = deferred()
    const item = mount({ listSessionAttachments: id => id === 'one' ? old.promise : current.promise })
    item.props.chatId = 'two'
    await vue.nextTick()
    current.resolve(response([ready('new')]))
    await flush()
    old.resolve(response([ready('old')]))
    await flush()
    assert.deepEqual(item.state.files.map(file => file.id), ['new'], 'stale list must not cross conversations')
    item.app.unmount()
  }
  {
    const ensure = deferred()
    let uploads = 0
    const item = mount({ listSessionAttachments: async () => response([]), uploadSessionAttachment: () => uploads++ },
      { ensureChatId: () => ensure.promise })
    await flush()
    item.state.pick()
    const uploading = item.state.upload(file())
    assert.equal(item.state.pending, true, 'saving session before upload must block sending')
    item.props.chatId = 'two'
    await vue.nextTick()
    ensure.resolve('one')
    await uploading
    await flush()
    assert.equal(uploads, 0, 'selection must be cancelled if conversation changed before upload')
    assert.equal(item.state.pending, false)
    item.app.unmount()
  }
  {
    const result = deferred()
    let sentTo
    const item = mount({ listSessionAttachments: async () => response([]),
      uploadSessionAttachment: id => { sentTo = id; return result.promise } })
    await flush()
    item.state.pick()
    const uploading = item.state.upload(file())
    await flush()
    assert.equal(sentTo, 'one')
    item.props.chatId = 'two'
    await flush()
    result.resolve(response(ready('old-upload')))
    await uploading
    await flush()
    assert.deepEqual(item.state.files, [], 'late upload must not appear in a new conversation')
    assert.equal(item.uploaded(), 0, 'late upload must not mark a different desktop session as shared')
    item.app.unmount()
  }
  {
    let stored = []
    let item
    item = mount({ listSessionAttachments: async () => response(stored),
      uploadSessionAttachment: async () => { stored = [ready('created-file')]; return response(stored[0]) } },
      { chatId: undefined, ensureChatId: () => { item.props.chatId = 'created'; return 'created' } })
    await flush()
    item.state.pick()
    await item.state.upload(file())
    await flush()
    assert.deepEqual(item.state.files.map(file => file.id), ['created-file'])
    assert.equal(item.uploaded(), 1)
    assert.equal(item.state.pending, false)
    item.app.unmount()
  }
  {
    let status = 'PARSING'
    const item = mount({ listSessionAttachments: async () => response([{ ...ready('pending'), status }]) })
    await flush()
    assert.equal(item.state.pending, true, 'parsing must block sending')
    status = 'READY'
    await item.state.refresh()
    assert.equal(item.state.pending, false, 'ready documents must release the composer')
    item.app.unmount()
  }
  console.log(`${client}: 5 attachment state and isolation checks passed`)
}
(async () => { await run('tian-agent-harness-frontend', false); await run('tian-agent-harness-client', true) })()
  .catch(error => { console.error(error); process.exitCode = 1 })
