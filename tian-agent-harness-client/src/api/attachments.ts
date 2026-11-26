import { javaCall } from './java'

export interface SessionAttachment {
  id: string; fileName: string; size: number; status: string; textLength: number; error?: string; createdAt: string
}
export const listSessionAttachments = (chatId: string, spaceId?: string): Promise<SessionAttachment[]> =>
  javaCall('sessionAttachments', { id: chatId, spaceId: spaceId || undefined })
export async function uploadSessionAttachment(chatId: string, spaceId: string | undefined, file: File): Promise<SessionAttachment> {
  if (file.size === 0 || file.size > 20 * 1024 * 1024) throw new Error('请选择非空且不超过 20 MiB 的文档。')
  return javaCall('uploadSessionAttachment', { id: chatId, spaceId: spaceId || undefined,
    upload: { filename: file.name, bytes: Array.from(new Uint8Array(await file.arrayBuffer())) } })
}
export const deleteSessionAttachment = (chatId: string, spaceId: string | undefined, attachmentId: string): Promise<void> =>
  javaCall('deleteSessionAttachment', { id: chatId, spaceId: spaceId || undefined, body: { attachmentId } })
