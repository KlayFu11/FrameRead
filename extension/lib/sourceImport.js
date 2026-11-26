import { clientErrorAction } from './clientErrors.js'

const TTL = 86_400_000
const MODES = new Set(['AUTO', 'GENERAL', 'LEARNING', 'REVIEW', 'CREATION'])
const journalQueues = new Map()

function withJournalLock(key, action) {
  const previous = journalQueues.get(key) || Promise.resolve()
  const pending = previous.then(() => globalThis.navigator?.locks?.request
    ? navigator.locks.request(key, action) : action())
  const settled = pending.catch(() => {})
  journalQueues.set(key, settled)
  settled.then(() => { if (journalQueues.get(key) === settled) journalQueues.delete(key) })
  return pending
}

// 原输入只用于本次 HTTP 请求；跨刷新线索不保留路径、签名或凭据。
export function safeSourceHint(input) {
  try {
    const url = new URL(input)
    if (/(^|\.)bilibili\.com$/.test(url.hostname)) {
      const id = /^\/(?:zh-Hans\/)?video\/(BV[\w]{10}|av\d+)\/?$/.exec(url.pathname)?.[1]
      const part = Number(url.searchParams.get('p') || 1)
      if (id && Number.isSafeInteger(part) && part > 0) return `bilibili:${id}:p${part}`
    }
    const youtube = /(^|\.)youtube\.com$/.test(url.hostname)
      ? (url.pathname === '/watch' ? url.searchParams.get('v') : /^\/(?:shorts|live|embed)\/([\w-]{11})\/?$/.exec(url.pathname)?.[1])
      : url.hostname === 'youtu.be' ? /^\/([\w-]{11})\/?$/.exec(url.pathname)?.[1] : null
    if (youtube && /^[\w-]{11}$/.test(youtube)) return `youtube:${youtube}`
    return url.hostname.slice(0, 253)
  } catch { return '未知来源' }
}

export function createImportJournal(storage, backend, userId, now = Date.now) {
  const trusted = (typeof userId === 'number' && Number.isSafeInteger(userId) && userId > 0) ||
    (typeof userId === 'string' && /^[1-9]\d{0,18}$/.test(userId))
  const key = `source-imports:${encodeURIComponent(backend)}:${userId}`
  let memory = []
  let storageLost = false
  let discardedClues = false
  let queue = Promise.resolve()
  const read = async () => {
    if (!trusted || storageLost) return memory
    try { const value = await storage.get(key); return Array.isArray(value) ? value : [] }
    catch { storageLost = true; return memory }
  }
  const write = async rows => {
    memory = rows
    if (trusted && !storageLost) {
      try { await storage.set(key, rows) } catch { storageLost = true }
    }
  }
  const clean = rows => rows.filter(row => row && typeof row.id === 'string' && row.id.length <= 80 &&
    Number.isFinite(row.at) && row.at <= now() && now() - row.at < TTL).slice(0, 10).map(row => ({
    id: row.id, at: row.at, hint: String(row.hint || '').slice(0, 280),
    state: ['PENDING', 'SAVED'].includes(row.state) ? row.state : 'PENDING',
    mediaId: /^[1-9]\d{0,18}$/.test(String(row.mediaId)) ? row.mediaId : null,
    goal: String(row.goal || '').slice(0, 500), mode: MODES.has(row.mode) ? row.mode : 'GENERAL',
    resolvedMode: row.resolvedMode !== 'AUTO' && MODES.has(row.resolvedMode) ? row.resolvedMode : null,
    analysisSubmitted: typeof row.analysisSubmitted === 'boolean' ? row.analysisSubmitted
      : row.resolvedMode !== 'AUTO' && MODES.has(row.resolvedMode)
  }))
  const change = action => {
    const pending = queue.then(() => withJournalLock(key, async () => {
      const original = await read()
      const rows = clean(original)
      if (original.length !== rows.length) discardedClues = true
      const result = action(rows)
      if (rows.length > 10) discardedClues = true
      await write(rows.slice(0, 10))
      return result
    }))
    queue = pending.catch(() => {})
    return pending
  }
  return {
    list() {
      return change(records => ({ records, discarded: discardedClues || storageLost, sessionOnly: !trusted || storageLost }))
    },
    add(input, options = {}) {
      return change(rows => {
        const row = { id: `${now()}-${Math.random().toString(36).slice(2)}`, at: now(), hint: safeSourceHint(input),
          state: 'PENDING', mediaId: null, goal: String(options.goal || '').slice(0, 500), mode: MODES.has(options.mode) ? options.mode : 'GENERAL' }
        rows.unshift(row)
        return row
      })
    },
    patch(id, update) {
      return change(rows => {
        const row = rows.find(value => value.id === id)
        if (!row) throw new Error('本地线索已过期或被移除，请核对已保存视频后继续')
        if (/^[1-9]\d{0,18}$/.test(String(update.mediaId))) {
          if (String(row.mediaId) !== String(update.mediaId)) row.analysisSubmitted = false
          row.mediaId = update.mediaId
        }
        if (['PENDING', 'SAVED'].includes(update.state)) row.state = update.state
        if (typeof update.goal === 'string') row.goal = update.goal.slice(0, 500)
        if (MODES.has(update.mode)) row.mode = update.mode
        if (update.resolvedMode !== 'AUTO' && MODES.has(update.resolvedMode)) row.resolvedMode = update.resolvedMode
        if (typeof update.analysisSubmitted === 'boolean') row.analysisSubmitted = update.analysisSubmitted
        return row
      })
    },
    remove(id) { return change(rows => { const index = rows.findIndex(row => row.id === id); if (index >= 0) rows.splice(index, 1) }) },
    async clear() {
      await queue
      await withJournalLock(key, async () => {
        memory = []
        if (trusted) { try { await storage.remove(key) } catch { storageLost = true } }
      })
    }
  }
}

export function needsImportReconciliation(error) {
  return clientErrorAction(error, 'source') === 'VERIFY_IMPORT'
}

export function sourceErrorText(error) {
  const stage = { INPUT: '输入', RESOLUTION: '来源解析', DOWNLOAD: '下载', PERSISTENCE: '保存' }[error?.stage]
  return `${stage ? `${stage}：` : ''}${error?.message || '请求失败'}`
}

export function sourceSummaryText(source) {
  const kinds = { LOCAL: '本地上传', LEGACY_UNKNOWN: '历史来源未知', GENERIC: '通用公网', BILIBILI: 'Bilibili', YOUTUBE: 'YouTube' }
  const states = { UNFIXED: '文本材料尚未固定', FIXED: '文本材料已固定', LEGACY_UNKNOWN: '历史采用状态未知' }
  return [kinds[source.sourceType] || '来源未知', source.title, source.videoId,
    source.part ? `P${source.part}` : null, source.inputDisplay,
    source.canonicalUrl && source.canonicalUrl !== source.inputDisplay ? source.canonicalUrl : null,
    Number.isFinite(source.durationSeconds) ? `${source.durationSeconds} 秒` : null,
    source.inputRedacted ? '敏感输入已删减' : null, states[source.adoptionState],
    source.textSourceKind, source.language, source.subtitleType, source.timePrecision, source.diagnostic].filter(Boolean).join(' · ')
}
