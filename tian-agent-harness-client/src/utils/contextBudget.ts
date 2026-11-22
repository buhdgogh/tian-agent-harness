export interface ContextBudget {
  inputBefore: number
  inputAfter: number
  inputLimit: number
  contextWindow: number
  outputReserve: number
  removedMessages: number
  tokenizer: string
  cacheHits: number
  cacheMisses: number
}

export function parseContextBudget(text?: string): ContextBudget | undefined {
  if (!text) return
  try {
    const value = JSON.parse(text)
    if (!value || typeof value !== 'object' || typeof value.tokenizer !== 'string') return
    const numbers = ['inputBefore', 'inputAfter', 'inputLimit', 'contextWindow', 'outputReserve', 'removedMessages', 'cacheHits', 'cacheMisses']
    if (numbers.some(key => !Number.isSafeInteger(value[key]) || value[key] < 0)) return
    return value as ContextBudget
  } catch { return }
}
