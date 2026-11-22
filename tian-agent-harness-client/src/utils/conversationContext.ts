import type { ChatMessage } from '../api/workbench'

/** Include local workspace turns too: these may predate server-side history storage. */
export function conversationContext(messages: ChatMessage[]): { role: 'user' | 'assistant'; content: string }[] {
  let explicitLocal = false
  const history = messages.map(message => {
    if (message.role === 'user') {
      explicitLocal = Boolean(message.localOnly) && /^(?:\/(?:exec|ls|read|write)(?:\s|$)|执行命令：|读取文件：|列出目录：|写入文件：)/u.test(message.content.trimStart())
    }
    // Explicit local reads/commands can contain entire files: keep their raw replies local.
    return message.role === 'assistant' && explicitLocal
      ? { ...message, content: `本机显式操作已返回，状态：${message.outcome || '未确认'}；原始输出保留在桌面端。` }
      : message
  })
  return history.filter(message => message.content.trim()).slice(-12).map(message => ({
    role: message.role,
    content: [...(message.role === 'assistant' && message.outcome && message.outcome !== 'completed'
      ? `[本轮状态：${message.outcome}]\n${message.content}` : message.content)].slice(0, 2000).join(''),
  }))
}
