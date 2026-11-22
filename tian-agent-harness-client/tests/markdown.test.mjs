import assert from 'node:assert/strict'
import test from 'node:test'
import { renderMarkdown } from '../src/utils/markdown.ts'

test('renders common Agent reply structures and tables', () => {
  const html = renderMarkdown('# 结果\n\n**完成**，使用 `main.py`。\n\n- 创建文件\n- 验证通过\n\n> 说明\n\n| 项目 | 结果 |\n| --- | --- |\n| 测试 | 通过 |')
  for (const tag of ['h1', 'strong', 'code', 'ul', 'li', 'blockquote', 'table', 'th', 'td']) {
    assert.ok(html.includes(`<${tag}>`), tag)
  }
})

test('escapes source code including unfinished streaming code fences', () => {
  const partial = '```html\n<img src=x onerror=alert(1)>'
  for (const source of [partial, partial + '\n```']) {
    const html = renderMarkdown(source)
    assert.ok(html.includes('<pre><code class="language-html">'))
    assert.ok(html.includes('&lt;img'))
    assert.ok(!html.includes('<img'))
  }
})

test('raw HTML cannot introduce scripts, events, or webviews', () => {
  const html = renderMarkdown('<script>alert(1)</script>\n<img src=x onerror=alert(1)>\n<iframe src="https://example.com"></iframe>')
  assert.ok(!/<(?:script|img|iframe)\b/i.test(html))
  assert.ok(html.includes('&lt;script&gt;'))
})

test('blocks script, data, file and IPC links', () => {
  for (const url of ['javascript:alert%281%29', 'JaVaScRiPt:alert%281%29', 'javascript&#58;alert%281%29', 'data:text/html,hello', 'file:///C:/secret', 'ipc://localhost/run']) {
    const html = renderMarkdown(`[link](${url})`)
    assert.ok(!html.includes('<a '), url)
  }
})

test('keeps normal links safe and does not alter the message source', () => {
  const source = '[文档](https://example.com/docs?q=1&lang=zh)\n下一行'
  const html = renderMarkdown(source)
  assert.ok(html.includes('href="https://example.com/docs?q=1&amp;lang=zh"'))
  assert.ok(html.includes('rel="noopener noreferrer"'))
  assert.ok(html.includes('<br>'))
  assert.equal(renderMarkdown(source), html)
})
