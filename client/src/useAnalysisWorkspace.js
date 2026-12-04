import { computed, ref, watch } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { DEMO_EVALUATION, DEMO_ITEM, DEMO_PLAN, DEMO_RESULT, DEMO_TRACE } from './demoData.js'
import { renderMarkdown } from './markdown.js'
import { clientErrorAction } from '../../extension/lib/clientErrors.js'

const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'

// 分析模式选项。GENERAL/LEARNING/REVIEW/CREATION 与后端 AnalysisMode 枚举一一对应,value 直接作为 mode 参数;
// AUTO 是纯前端选项:提交前先调 /analysis/route 让 AI 判定出具体模式,再据此发起分析——
// AUTO 本身绝不会作为 mode 发到任何带 key 的后端接口,从根上避免读写端 key 不对称。
const ANALYSIS_MODES = [
  { value: 'AUTO', title: '自动', description: 'AI 按目标智能选择模式' },
  { value: 'GENERAL', title: '通用', description: '结论 · 时间戳证据 · 建议' },
  { value: 'LEARNING', title: '学习', description: '知识点大纲 · 重点难点 · 自测题' },
  { value: 'REVIEW', title: '审查', description: '逻辑漏洞 · 夸大表述 · 遗漏点' },
  { value: 'CREATION', title: '创作', description: '爆点片段 · 标题 · 口播脚本' }
]
const GOAL_PRESETS = [
  {
    title: '学习笔记',
    description: '章节、知识点与复习建议',
    prompt: '生成结构化学习笔记，按章节提炼知识点，引用关键时间戳，并给出复习建议'
  },
  {
    title: '会议纪要',
    description: '结论、分歧与待办事项',
    prompt: '生成会议纪要，整理核心议题、明确结论、分歧点和待办事项，并引用对应时间戳'
  },
  {
    title: '操作手册',
    description: '步骤、条件与异常处理',
    prompt: '生成可执行操作手册，提取前置条件、操作步骤、注意事项和异常处理，并引用对应时间戳'
  }
]
const STAGE_LABELS = {
  VIDEO_CONTEXT: '解析语音与画面',
  RETRIEVAL: '检索相关证据',
  PLANNER: '拆解分析任务',
  EXECUTOR: '生成结构化结果',
  CRITIC: '核验结论与证据'
}
const DISPATCH_PENDING = 'DISPATCH_PENDING'
const DISPATCH_PENDING_MESSAGE = '派发结果待确认，正在核对同一任务'
const RESTORED_REPORT_MESSAGE = '派发确认期限已过，已显示此前的报告'
const RECOVERY_REPORT_MESSAGE = '恢复期限已过，已显示此前的报告'

const CLIENT_ERROR_MESSAGES = {
  CONTEXT_MISSING: '视频上下文尚未准备好，请重新导入或稍后重试',
  UNVERIFIABLE: '当前结果暂不可核验，请稍后重试',
  REPORT_CHANGED: '报告已更新，请刷新后重试'
}

function responseError(response, fallback, operation = 'read', detail = '') {
  const error = new Error(detail || fallback)
  error.status = response?.status
  error.reason = response?.reason
  error.action = clientErrorAction(response, operation)
  return error
}

function clientErrorMessage(error, fallback) {
  return error?.reason ? (CLIENT_ERROR_MESSAGES[error.action] || error.message || fallback)
    : (error?.message || fallback)
}

function restoredReportNotice(reason) {
  if (reason === 'ANALYSIS_DISPATCH_EXPIRED') return RESTORED_REPORT_MESSAGE
  if (reason === 'ANALYSIS_RECOVERY_EXPIRED' || reason === 'ANALYSIS_ATTEMPTS_EXHAUSTED') {
    return RECOVERY_REPORT_MESSAGE
  }
  return ''
}

function createSidebarState() {
  return {
    visible: false,
    type: 'ai',
    mode: 'compose',
    title: '',
    content: '',
    error: '',
    loading: false,
    statusMessage: '',
    dispatchPending: false,
    dispatchDeadline: null,
    streamOffline: false,
    streamRetry: 0,
    mediaId: null,
    goal: DEFAULT_GOAL,
    analysisMode: 'GENERAL',
    analysisScopes: [],
    scopesPage: 0,
    scopesHasMore: false,
    scopesLoading: false,
    scopesError: '',
    playbackUrl: '',
    playbackLoading: false,
    playbackError: '',
    followUp: '',
    followUpLoading: false,
    followUpMessages: [],
    followUpNotice: '',
    reportCompletionId: null,
    evidenceQuery: '',
    evidenceLoading: false,
    evidenceResults: [],
    evidenceError: '',
    evidenceRetrievalMode: '',
    evidenceWarnings: [],
    plan: null,
    trace: null,
    evaluation: null,
    feedback: null,
    feedbackLoading: false,
    editingPlan: false,
    planDraft: [],
    rerunLoading: false
  }
}

export function useAnalysisWorkspace({
  demoMode,
  taskStreams,
  showMessage,
  refreshMediaList,
  findMediaItem,
  onMediaUnavailable = () => {},
  onAnswerAppended = () => {},
  workspacePersistence = null
}) {
  const sidebar = ref(createSidebarState())
  const discardedMedia = new Set()
  const dispatchChecks = new Map()
  let evidenceRequestVersion = 0
  let historyRequestVersion = 0
  let metadataRequestVersion = 0
  // Keep a generation for view reuse: the same video/goal can be opened twice
  // while an earlier request is still in flight.
  let workspaceVersion = 0
  let selectionVersion = 0
  // 输入框和模式按钮可直接更新草稿，往返修改也应使旧接入的导航意图失效。
  watch(() => [sidebar.value.mediaId, sidebar.value.type, sidebar.value.goal, sidebar.value.analysisMode], () => {
    selectionVersion += 1
  }, { flush: 'sync' })
  const captureWorkspace = () => {
    const version = workspaceVersion
    const isCurrentSession = captureAuthSession()
    return () => version === workspaceVersion && isCurrentSession()
  }
  const captureSelection = () => {
    const version = selectionVersion
    const current = captureWorkspace()
    return () => current() && version === selectionVersion
  }
  const traceStages = computed(() => Object.entries(sidebar.value.trace?.stageDurationMs || {})
    .map(([stage, duration]) => [STAGE_LABELS[stage] || stage, formatDuration(duration)]))
  const renderedMarkdown = computed(() => renderMarkdown(sidebar.value.content))
  // 问答与正式报告分离：只把追加的答案转成 HTML，报告正文仍由 renderedMarkdown 渲染。
  const renderedFollowUps = computed(() => sidebar.value.followUpMessages.map(message => ({
    question: message.question,
    html: renderMarkdown(message.answer)
  })))
  const isCurrentWorkspace = (id, type, goal = null, analysisMode = null) => sidebar.value.mediaId === id
    && sidebar.value.type === type
    && (goal === null || sidebar.value.goal === goal)
    && (analysisMode === null || sidebar.value.analysisMode === analysisMode)

  const saveWorkspaceSelection = () => {
    const panel = sidebar.value
    if (!workspacePersistence?.save || !panel.mediaId || panel.type !== 'ai'
      || !panel.goal?.trim() || !isConcreteMode(panel.analysisMode)) return
    try {
      workspacePersistence.save({
        userId: workspacePersistence.userId?.() ?? null,
        mediaId: panel.mediaId,
        goal: panel.goal.trim(),
        analysisMode: panel.analysisMode
      })
    } catch (error) {
      console.warn('Workspace selection could not be persisted', error)
    }
  }

  const clearWorkspaceSelection = () => {
    try { workspacePersistence?.clear?.() } catch (error) {
      console.warn('Persisted workspace selection could not be cleared', error)
    }
  }

  const invalidateMedia = id => {
    const isCurrentSession = captureAuthSession()
    discardMediaWorkspace(id)
    Promise.resolve(onMediaUnavailable(id)).catch(() => {
      if (isCurrentSession()) showMessage('媒体已不可用，部分本地线索未能清理', true)
    })
    showMessage('媒体已删除或不可用', true)
    Promise.resolve(refreshMediaList()).catch(error => console.warn('Media list refresh failed', error))
  }

  const clearReportConversation = () => {
    sidebar.value.followUp = ''
    sidebar.value.followUpLoading = false
    sidebar.value.followUpMessages = []
    sidebar.value.followUpNotice = ''
  }

  const mediaRequest = async (id, path, options) => {
    const isCurrentSession = captureAuthSession()
    const response = await apiRequest(path, options)
    if (isCurrentSession() && clientErrorAction(response, 'read') === 'MEDIA_GONE') invalidateMedia(id)
    return response
  }

  const openSidebar = (type, title) => {
    workspaceVersion += 1
    historyRequestVersion += 1
    sidebar.value.visible = true
    sidebar.value.type = type
    sidebar.value.title = title
    sidebar.value.loading = true
    sidebar.value.content = ''
    sidebar.value.error = ''
    sidebar.value.statusMessage = ''
    sidebar.value.dispatchPending = false
    sidebar.value.dispatchDeadline = null
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
    clearReportConversation()
    sidebar.value.reportCompletionId = null
    sidebar.value.evidenceLoading = false
  }

  const closeSidebar = () => {
    workspaceVersion += 1
    if (sidebar.value.type === 'ai' && sidebar.value.mode === 'compose' && sidebar.value.mediaId) {
      saveGoalDraft(sidebar.value.mediaId, sidebar.value.goal)
      saveModeDraft(sidebar.value.mediaId, sidebar.value.analysisMode)
    }
    evidenceRequestVersion += 1
    historyRequestVersion += 1
    sidebar.value.evidenceLoading = false
    sidebar.value.evidenceRetrievalMode = ''
    sidebar.value.evidenceWarnings = []
    sidebar.value.visible = false
    sidebar.value.playbackUrl = ''
    sidebar.value.playbackLoading = false
    clearWorkspaceSelection()
  }

  const loadPlayback = async id => {
    const panel = sidebar.value
    const isCurrentSession = captureAuthSession()
    const isCurrent = () => sidebar.value === panel && panel.visible && isCurrentSession()
    sidebar.value.playbackLoading = true
    sidebar.value.playbackError = ''
    try {
      const response = await mediaRequest(id, `/media/playback?id=${id}`)
      const url = await response.text()
      if (!response.ok) throw responseError(response, '视频加载失败', 'read', url)
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = url
        sidebar.value.playbackError = ''
      }
    } catch (error) {
      console.warn('Video preview unavailable', error)
      if (isCurrent() && sidebar.value.mediaId === id) {
        sidebar.value.playbackUrl = ''
        sidebar.value.playbackError = error.message || '原视频暂时无法加载'
      }
    } finally {
      if (isCurrent() && sidebar.value.mediaId === id) sidebar.value.playbackLoading = false
    }
  }

  const refreshAgentMeta = async (
    id,
    goal,
    includeEvaluation,
    analysisMode = sidebar.value.analysisMode || 'GENERAL'
  ) => {
    const isCurrent = captureWorkspace()
    const version = ++metadataRequestVersion
    const params = new URLSearchParams({ id: String(id), goal, mode: analysisMode })
    const requests = [
      mediaRequest(id, `/analysis/agent-plan?${params}`),
      mediaRequest(id, `/analysis/agent-trace?${params}`)
    ]
    if (includeEvaluation) requests.push(mediaRequest(id, `/analysis/agent-evaluation?${params}`))

    const settled = await Promise.allSettled(requests)
    const [plan, trace, evaluation] = await Promise.all(settled.map(readSettledJson))
    if (!isCurrent() || version !== metadataRequestVersion
      || !isCurrentWorkspace(id, 'ai', goal, analysisMode)) return
    if (plan && !sidebar.value.editingPlan) sidebar.value.plan = plan
    if (trace) sidebar.value.trace = trace
    if (includeEvaluation && evaluation) sidebar.value.evaluation = evaluation
  }

  const startTaskStream = (id, type, goal = '', analysisMode = 'GENERAL', initialStatus = null) => {
    if (discardedMedia.has(String(id))) return
    const isCurrentSession = captureAuthSession()
    const resolvedMode = analysisMode || 'GENERAL'
    const scope = type === 'ai' ? analysisScope(goal, resolvedMode) : ''
    const checkKey = JSON.stringify([id, scope])
    dispatchChecks.get(checkKey)?.cancel()
    let deadlineChecked = null
    let latestVersion = 0
    let lastStatus = null
    let finished = false
    let streamUnavailable = false
    const isCurrentTask = () => isCurrentSession() && isCurrentWorkspace(
      id, type, type === 'ai' ? goal : null, type === 'ai' ? resolvedMode : null)
      && (type !== 'ai' || sidebar.value.mode === 'result')
    const taskLabel = type === 'ai' ? 'AI 分析' : '文字提取'
    const finish = async (result, failed = false, signal, notice = '', completionId = null) => {
      if (!isCurrentSession() || signal?.aborted || discardedMedia.has(String(id))) return
      const watching = sidebar.value.visible && isCurrentTask()
      if (watching) {
        if (type === 'ai' && sidebar.value.reportCompletionId !== completionId) clearReportConversation()
        sidebar.value.reportCompletionId = completionId
        sidebar.value.content = failed ? '' : result
        sidebar.value.loading = false
        sidebar.value.statusMessage = notice
        sidebar.value.dispatchPending = false
        sidebar.value.dispatchDeadline = null
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.error = failed ? result : ''
        if (failed && type === 'ai') sidebar.value.mode = 'compose'
        if (type === 'ai' && !failed) await refreshAgentMeta(id, goal, true, resolvedMode)
      }
      if (!isCurrentSession() || signal?.aborted || discardedMedia.has(String(id))) return
      // 用户可能已经关掉面板去看别的视频，带上文件名才知道是哪个任务结束了。
      const filename = watching ? '' : findMediaItem(id)?.filename || ''
      const suffix = filename ? ` · ${filename}` : ''
      showMessage(
        failed
          ? `${taskLabel}失败${suffix}：${result || '请稍后重试'}`
          : notice || `${taskLabel}完成${suffix}`,
        failed
      )
    }

    const params = new URLSearchParams({ id: String(id) })
    if (type === 'ai') {
      params.set('goal', goal)
      params.set('mode', resolvedMode)
    }
    const path = type === 'ai'
      ? `/analysis/analysis-events?${params}`
      : `/analysis/transcription-events?${params}`
    const readDispatchStatus = async signal => {
      const response = await mediaRequest(id, `/analysis/analysis-status?${params}`, { signal })
      if (!response.ok) throw new Error(await response.text())
      return response.json()
    }

    const cancelDispatchCheck = () => dispatchChecks.get(checkKey)?.cancel()
    const scheduleDispatchCheck = (deadline, signal) => {
      const expires = Date.parse(deadline)
      if (!Number.isFinite(expires) || deadlineChecked === expires
        || dispatchChecks.get(checkKey)?.expires === expires) return
      cancelDispatchCheck()
      const check = {
        id,
        expires,
        isCurrentSession,
        cancel: () => {
          clearTimeout(timer)
          signal?.removeEventListener('abort', check.cancel)
          if (dispatchChecks.get(checkKey) === check) dispatchChecks.delete(checkKey)
        }
      }
      const timer = setTimeout(async () => {
        deadlineChecked = expires
        if (!isCurrentSession() || signal?.aborted || discardedMedia.has(String(id))) {
          check.cancel()
          return
        }
        try {
          const status = await readDispatchStatus(signal)
          if (dispatchChecks.get(checkKey) !== check || signal?.aborted) return
          const stillPending = status.state === 'QUEUED' && status.stage === DISPATCH_PENDING
          if (streamUnavailable && isActiveStatus(status) && !stillPending) {
            startTaskStream(id, type, goal, resolvedMode, status)
          } else {
            await applyStatus(status, undefined, true)
          }
        } catch (error) {
          if (dispatchChecks.get(checkKey) === check && isCurrentTask()) {
            sidebar.value.statusMessage = '暂时无法核对派发结果，正在等待状态同步'
          }
        } finally {
          check.cancel()
        }
      }, Math.max(0, expires - Date.now()))
      dispatchChecks.set(checkKey, check)
      signal?.addEventListener('abort', check.cancel, { once: true })
    }

    const applyStatus = async (status, signal, fromStatusRead = false) => {
      if (!isCurrentSession() || signal?.aborted || finished) return
      if (status.type === 'media_deleted' || status.stage === 'MEDIA_DELETED') {
        invalidateMedia(id)
        return
      }
      if (Number.isFinite(status.version) && status.version < latestVersion) return false
      latestVersion = status.version ?? latestVersion
      const pending = type === 'ai' && status.stage === DISPATCH_PENDING && status.state === 'QUEUED'
      const transitioned = lastStatus?.state !== status.state || lastStatus?.stage !== status.stage
      lastStatus = status
      // 等待恢复的工作没有新的推送时，也要能按恢复期限回查同一作用域。
      const recheckDeadline = type === 'ai'
        ? (status.state === 'QUEUED'
          ? (status.dispatchDeadline || status.recoveryDeadline)
          : status.recoveryDeadline)
        : null
      if (Number.isFinite(Date.parse(recheckDeadline))) scheduleDispatchCheck(recheckDeadline, signal)
      else cancelDispatchCheck()
      if (type === 'ai' && sidebar.value.mediaId === id) {
        const entry = sidebar.value.analysisScopes.find(item => item.goal === goal && item.mode === resolvedMode)
        if (entry) {
          entry.state = status.state
          entry.resultReadable = status.state === 'COMPLETED'
        }
      }
      if (isCurrentTask()) {
        // HTTP 回查可在流连接中断时成功，只有推送事件能确认 SSE 已恢复。
        if (!fromStatusRead) {
          sidebar.value.streamOffline = false
          sidebar.value.streamRetry = 0
        }
        sidebar.value.dispatchPending = pending
        sidebar.value.dispatchDeadline = recheckDeadline
        if (type === 'ai' && status.state === 'PROCESSING') {
          if (sidebar.value.reportCompletionId || sidebar.value.content) clearReportConversation()
          sidebar.value.reportCompletionId = null
          sidebar.value.content = ''
        }
        if (isActiveStatus(status)) {
          const runningMessage = type === 'ai' ? '分析进行中' : '文字提取进行中'
          sidebar.value.loading = true
          sidebar.value.statusMessage = status.message || (pending ? DISPATCH_PENDING_MESSAGE : runningMessage)
        }
      }
      if (type === 'ai' && transitioned && status.stage && !pending
        && status.state === 'PROCESSING' && isCurrentTask()) {
        await refreshAgentMeta(id, goal, false, resolvedMode)
      }
      if (!isCurrentSession() || signal?.aborted) return
      const terminal = status.state === 'COMPLETED' || status.state === 'FAILED'
      if (terminal) {
        finished = true
        if (fromStatusRead) taskStreams.stop(id, type, scope)
      }
      if (status.state === 'COMPLETED') {
        const notice = restoredReportNotice(status.reason)
        const result = finish(status.result || (type === 'ai' ? '分析完成' : ''), false, signal, notice,
          type === 'ai' ? status.completionId || null : null)
        await Promise.all([result, refreshMediaList()])
      } else if (status.state === 'FAILED') {
        await finish(status.message || '任务执行失败', true, signal)
      }
    }

    const streamSignal = taskStreams.start(id, type, scope, path, applyStatus, (error, attempt, terminal = false) => {
      if (terminal && clientErrorAction(error, 'read') === 'MEDIA_GONE' && isCurrentSession()) {
        invalidateMedia(id)
        return
      }
      // isCurrentTask 保证用户已切换视频或关闭面板时，旧任务的错误不会写到新页面上。
      if (terminal) {
        if (dispatchChecks.has(checkKey) && !(error?.status >= 400 && error.status < 500)) {
          streamUnavailable = true
          if (isCurrentTask()) {
            sidebar.value.streamOffline = false
            sidebar.value.streamRetry = 0
            sidebar.value.statusMessage = '连接中断，将在期限届满时回查同一任务'
          }
          return
        }
        cancelDispatchCheck()
        console.warn('task event stream stopped', error)
        if (!isCurrentTask()) return
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
        sidebar.value.loading = false
        sidebar.value.error = error?.message || '任务事件流已断开，请稍后重试'
        sidebar.value.statusMessage = ''
        sidebar.value.dispatchPending = false
        sidebar.value.dispatchDeadline = null
        if (type === 'ai') sidebar.value.mode = 'compose'
        return
      }
      console.warn('task event stream reconnecting', error)
      if (!isCurrentTask()) return
      sidebar.value.streamOffline = true
      sidebar.value.streamRetry = attempt || 1
    })
    if (initialStatus && isActiveStatus(initialStatus)) applyStatus(initialStatus, streamSignal)
    if (initialStatus?.stage === DISPATCH_PENDING && !Number.isFinite(Date.parse(initialStatus.dispatchDeadline))) {
      readDispatchStatus(streamSignal).then(status => {
        if (streamSignal?.aborted || lastStatus !== initialStatus) return
        return applyStatus(status, undefined, true)
      }).catch(() => {})
    }
  }

  const transcribe = async id => {
    const item = findMediaItem(id)
    if (demoMode) {
      openSidebar('text', 'ASR 转写结果')
      sidebar.value.content = item?.transcriptText || DEMO_ITEM.transcriptText
      sidebar.value.loading = false
      return
    }
    const panelTitle = item?.filename ? `全量文字提取 · ${item.filename}` : '全量文字提取'
    if (taskStreams.has(id, 'text')) {
      openSidebar('text', panelTitle)
      sidebar.value.mediaId = id
      sidebar.value.statusMessage = '文字提取正在后台继续，进度会自动同步'
      return
    }

    openSidebar('text', panelTitle)
    sidebar.value.mediaId = id
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.statusMessage = '提取任务已提交，正在识别语音'
    try {
      const current = await mediaRequest(id, `/analysis/transcription-status?id=${id}`)
      if (!current.ok) throw new Error(await current.text())
      const currentStatus = await current.json()
      if (!isCurrentSession()) return
      if (currentStatus.state === 'COMPLETED') {
        if (isCurrent() && isCurrentWorkspace(id, 'text')) {
          sidebar.value.content = currentStatus.result || ''
          sidebar.value.statusMessage = ''
          sidebar.value.loading = false
        }
        return
      }
      if (currentStatus.state === 'QUEUED' || currentStatus.state === 'PROCESSING') {
        if (isCurrent() && isCurrentWorkspace(id, 'text') && currentStatus.message) {
          sidebar.value.statusMessage = currentStatus.message
        }
        startTaskStream(id, 'text')
        return
      }
      const response = await mediaRequest(id, `/analysis/transcribe?id=${id}`, { method: 'POST' })
      if (!response.ok) throw new Error(await response.text())
      if (!isCurrentSession()) return
      startTaskStream(id, 'text')
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'text')) {
        sidebar.value.content = ''
        sidebar.value.statusMessage = ''
        sidebar.value.error = error.message || '文字提取失败，请稍后重试'
        sidebar.value.loading = false
      }
    }
  }

  const analyze = async (id, goal, mode = 'GENERAL') => {
    const isCurrentSession = captureAuthSession()
    const isCurrent = captureWorkspace()
    const resolvedMode = mode || 'GENERAL'
    const scope = analysisScope(goal, resolvedMode)
    if (taskStreams.has(id, 'ai', scope)) {
      if (isCurrent()) await openAnalysisScope({ goal, mode: resolvedMode })
      return
    }

    sidebar.value.loading = true
    sidebar.value.mode = 'result'
    sidebar.value.content = ''
    sidebar.value.statusMessage = '任务已提交，正在排队进入 Agent 流水线'
    sidebar.value.streamOffline = false
    sidebar.value.streamRetry = 0
    try {
      const params = new URLSearchParams({ id: String(id), goal, mode: resolvedMode })
      const response = await mediaRequest(id, `/analysis/ai?${params}`, { method: 'POST' })
      const message = await response.text()
      if (!isCurrentSession()) return
      const action = clientErrorAction(response, 'analysis')
      if (action === 'RECHECK_ANALYSIS') {
        if (response.reason === 'ANALYSIS_DISPATCH_UNKNOWN') {
          const admission = await response.json().catch(() => null)
          if (!isCurrentSession()) return
          startTaskStream(id, 'ai', goal, resolvedMode, {
            state: 'QUEUED', stage: DISPATCH_PENDING, message: message || DISPATCH_PENDING_MESSAGE,
            dispatchDeadline: admission?.dispatchDeadline
          })
        } else {
          if (!isCurrent() || !isCurrentWorkspace(id, 'ai', goal, resolvedMode)) return
          await openAnalysisScope({ goal, mode: resolvedMode })
          if (isCurrentSession() && isCurrentWorkspace(id, 'ai', goal, resolvedMode)
            && sidebar.value.mode === 'compose' && !sidebar.value.error) {
            sidebar.value.error = message || '派发结果待核对，请稍后重试'
          }
        }
        return
      }
      if (action === 'RESUME_ANALYSIS') {
        startTaskStream(id, 'ai', goal, resolvedMode)
        refreshAgentMeta(id, goal, false, resolvedMode)
        return
      }
      if (!response.ok) {
        if (isCurrent() && isCurrentWorkspace(id, 'ai', goal, resolvedMode)) {
          showMessage(message, true)
          sidebar.value.loading = false
          sidebar.value.statusMessage = ''
          sidebar.value.mode = 'compose'
          sidebar.value.error = CLIENT_ERROR_MESSAGES[action] || message
        }
        return
      }
      startTaskStream(id, 'ai', goal, resolvedMode)
      refreshAgentMeta(id, goal, false, resolvedMode)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(id, 'ai', goal, resolvedMode)) {
        if (clientErrorAction(error, 'analysis') === 'RECHECK_ANALYSIS') {
          await openAnalysisScope({ goal, mode: resolvedMode })
          return
        }
        sidebar.value.mode = 'compose'
        sidebar.value.error = error.message || String(error)
        sidebar.value.loading = false
        sidebar.value.statusMessage = ''
      }
    }
  }

  const openAnalysisScope = async ({ goal, mode: analysisMode }) => {
    const id = sidebar.value.mediaId
    if (!id || !goal || !isConcreteMode(analysisMode)) return
    workspaceVersion += 1
    const historyVersion = ++historyRequestVersion
    const isCurrent = captureWorkspace()
    evidenceRequestVersion += 1
    const panel = sidebar.value
    const alive = () => isCurrent() && historyVersion === historyRequestVersion
      && isCurrentWorkspace(id, 'ai', goal, analysisMode)
    Object.assign(panel, {
      goal,
      analysisMode,
      mode: 'result',
      content: '',
      loading: true,
      error: '',
      statusMessage: '正在读取分析状态',
      streamOffline: false,
      streamRetry: 0,
      dispatchPending: false,
      dispatchDeadline: null,
      plan: null,
      trace: null,
      evaluation: null,
      feedback: null,
      editingPlan: false,
      planDraft: [],
      rerunLoading: false,
      feedbackLoading: false,
      followUp: '',
      followUpLoading: false,
      followUpMessages: [],
      followUpNotice: '',
      reportCompletionId: null,
      evidenceQuery: '',
      evidenceLoading: false,
      evidenceResults: [],
      evidenceError: '',
      evidenceRetrievalMode: '',
      evidenceWarnings: []
    })
    saveWorkspaceSelection()

    try {
      const params = new URLSearchParams({ id: String(id), goal, mode: analysisMode })
      const response = await mediaRequest(id, `/analysis/analysis-status?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw responseError(response, '历史分析状态加载失败', 'read', detail)
      }
      const status = await response.json()
      if (!alive()) return

      if (status.state === 'COMPLETED') {
        panel.content = status.result || ''
        panel.reportCompletionId = status.completionId || null
        panel.statusMessage = restoredReportNotice(status.reason)
        panel.loading = false
        await refreshAgentMeta(id, goal, true, analysisMode)
      } else if (isActiveStatus(status)) {
        panel.statusMessage = status.message || '正在恢复上一次未完成的分析任务'
        startTaskStream(id, 'ai', goal, analysisMode, status)
      } else {
        panel.mode = 'compose'
        panel.loading = false
        panel.statusMessage = ''
        if (status.state === 'FAILED') {
          panel.error = status.message || '上次分析未完成，可以重新提交'
        }
      }
    } catch (error) {
      console.warn('Previous analysis unavailable', error)
      if (alive()) {
        panel.mode = 'compose'
        panel.loading = false
        panel.statusMessage = ''
        panel.error = clientErrorMessage(error, '历史分析状态加载失败，可以重新提交')
      }
    }
  }

  const loadAnalysisScopes = async ({ restart = false, autoSelect = false } = {}) => {
    const panel = sidebar.value
    const id = panel.mediaId
    if (demoMode || !id || panel.scopesLoading || (!restart && !panel.scopesHasMore)) return
    const isCurrentSession = captureAuthSession()
    const isCurrent = captureWorkspace()
    const draft = { goal: panel.goal, mode: panel.analysisMode }
    const page = restart ? 1 : panel.scopesPage + 1
    const params = new URLSearchParams({ id: String(id), page: String(page), pageSize: '20' })
    panel.scopesLoading = true
    panel.scopesError = ''
    try {
      const response = await mediaRequest(id, `/analysis/analysis-scopes?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw responseError(response, '分析目录加载失败', 'read', detail)
      }
      const directory = await response.json()
      if (!isCurrentSession() || sidebar.value !== panel) return
      const items = directory?.items?.filter(item => isConcreteMode(item.mode) && item.goal) || []
      const scopes = new Map((restart ? [] : panel.analysisScopes)
        .map(scope => [analysisScope(scope.goal, scope.mode), scope]))
      for (const scope of items) scopes.set(analysisScope(scope.goal, scope.mode), scope)
      panel.analysisScopes = [...scopes.values()]
      panel.scopesPage = page
      panel.scopesHasMore = Boolean(directory?.hasMore)
      if (autoSelect && isCurrent() && panel.visible && panel.mode === 'compose'
        && panel.goal === draft.goal && panel.analysisMode === draft.mode) {
        const preferred = items.find(isActiveStatus) || items.find(item => item.resultReadable)
        if (preferred) await openAnalysisScope(preferred)
      }
    } catch (error) {
      if (isCurrentSession() && sidebar.value === panel) {
        panel.scopesError = clientErrorMessage(error, '分析目录加载失败')
      }
    } finally {
      if (isCurrentSession() && sidebar.value === panel) panel.scopesLoading = false
    }
  }

  const openAgent = async (item, { preferredScope = null } = {}) => {
    workspaceVersion += 1
    historyRequestVersion += 1
    evidenceRequestVersion += 1
    const preferred = preferredScope && isConcreteMode(preferredScope.mode) && preferredScope.goal?.trim()
      ? { goal: preferredScope.goal, mode: preferredScope.mode } : null
    sidebar.value = {
      ...createSidebarState(),
      visible: true,
      title: `Video Agent · ${item.filename}`,
      mediaId: item.id,
      goal: preferred?.goal || loadGoalDraft(item.id),
      analysisMode: preferred?.mode || loadModeDraft(item.id)
    }
    saveWorkspaceSelection()
    if (demoMode) return

    loadPlayback(item.id)
    const isCurrent = captureWorkspace()
    await loadAnalysisScopes({ restart: true, autoSelect: !preferred })
    if (preferred && isCurrent()) await openAnalysisScope(preferred)
  }

  const showDemoResult = () => {
    sidebar.value.mode = 'result'
    sidebar.value.loading = false
    sidebar.value.content = DEMO_RESULT
    if (!sidebar.value.plan) sidebar.value.plan = DEMO_PLAN
    sidebar.value.trace = DEMO_TRACE
    sidebar.value.evaluation = DEMO_EVALUATION
  }

  // AUTO 模式的意图路由:仅凭目标文本让后端 AI 判定出具体模式。apiRequest 已解包信封,
  // response.json() 直接就是 { mode, reason }。失败由调用方兜底,这里只负责发起请求。
  const routeMode = async goal => {
    const response = await apiRequest('/analysis/route', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ goal })
    })
    if (!response.ok) throw new Error(await response.text())
    return response.json()
  }

  const submitAgent = async () => {
    const goal = sidebar.value.goal.trim()
    if (!goal || sidebar.value.loading) return
    historyRequestVersion += 1
    workspaceVersion += 1
    metadataRequestVersion += 1
    const isCurrent = captureWorkspace()
    const mediaId = sidebar.value.mediaId
    // 后端、SSE scope 与异步回调必须使用同一份归一化目标，否则前后空格会让当前任务判定失配。
    sidebar.value.goal = goal
    sidebar.value.error = ''
    saveGoalDraft(mediaId, goal)
    Object.assign(sidebar.value, {
      plan: null, trace: null, evaluation: null, feedback: null,
      followUp: '', followUpLoading: false, feedbackLoading: false,
      followUpMessages: [], followUpNotice: '', reportCompletionId: null,
      editingPlan: false, planDraft: [], rerunLoading: false
    })
    if (demoMode) {
      sidebar.value.mode = 'result'
      sidebar.value.loading = true
      sidebar.value.plan = DEMO_PLAN
      sidebar.value.trace = DEMO_TRACE
      setTimeout(() => { if (isCurrent()) showDemoResult() }, 450)
      return
    }
    let mode = sidebar.value.analysisMode || 'GENERAL'
    if (mode === 'AUTO') {
      // 先把 AUTO 落定成具体模式,再提交。落定结果写回 sidebar.analysisMode,
      // 之后的状态查询 / 重跑 / 元信息刷新都用它,确保与提交端 key 完全一致。
      sidebar.value.mode = 'result'
      sidebar.value.loading = true
      sidebar.value.content = ''
      sidebar.value.statusMessage = '正在识别分析意图…'
      let decision = null
      try {
        decision = await routeMode(goal)
      } catch (error) {
        console.warn('intent routing failed', error)
      }
      // 路由是异步的,用户可能已切到别的视频或改了目标;仅当仍停留在同一任务时才落定并继续。
      if (!isCurrent() || sidebar.value.mediaId !== mediaId || sidebar.value.goal.trim() !== goal) return
      if (isConcreteMode(decision?.mode)) {
        mode = decision.mode
        showMessage(`AI 已识别为「${modeTitle(mode)}」模式：${decision.reason || ''}`.trim())
      } else {
        mode = 'GENERAL'
        showMessage('意图识别暂不可用，已按通用模式分析', true)
      }
      sidebar.value.analysisMode = mode
    }
    // 具体模式可用作下次编辑的默认值，历史工作由服务端目录定位。
    saveModeDraft(mediaId, mode)
    saveWorkspaceSelection()
    await analyze(mediaId, goal, mode)
  }

  const startNewAnalysis = () => {
    historyRequestVersion += 1
    workspaceVersion += 1
    sidebar.value.mode = 'compose'
    sidebar.value.loading = false
    sidebar.value.error = ''
    sidebar.value.dispatchPending = false
    sidebar.value.dispatchDeadline = null
    sidebar.value.evidenceLoading = false
    sidebar.value.reportCompletionId = null
    sidebar.value.followUpMessages = []
    sidebar.value.followUpNotice = ''
  }

  const startPlanEdit = () => {
    sidebar.value.planDraft = [...(sidebar.value.plan?.tasks || [])]
    sidebar.value.editingPlan = true
  }

  const cancelPlanEdit = () => {
    sidebar.value.editingPlan = false
    sidebar.value.planDraft = []
  }

  const addPlanTask = () => {
    if (sidebar.value.planDraft.length < 5) sidebar.value.planDraft.push('')
  }

  const removePlanTask = index => {
    if (sidebar.value.planDraft.length > 1) sidebar.value.planDraft.splice(index, 1)
  }

  const rerunWithPlan = async () => {
    if (sidebar.value.rerunLoading) return
    const tasks = sidebar.value.planDraft.map(task => task.trim()).filter(Boolean)
    if (!tasks.length || tasks.length > 5) {
      showMessage('计划需保留 1 至 5 个有效任务', true)
      return
    }
    // A revised plan is a new generation even when media, goal and mode are unchanged.
    workspaceVersion += 1
    historyRequestVersion += 1
    metadataRequestVersion += 1
    const isCurrent = captureWorkspace()
    const isCurrentSession = captureAuthSession()
    sidebar.value.followUpLoading = false
    sidebar.value.feedbackLoading = false
    sidebar.value.evidenceLoading = false
    if (demoMode) {
      sidebar.value.plan = { ...DEMO_PLAN, tasks }
      cancelPlanEdit()
      sidebar.value.loading = true
      setTimeout(() => { if (isCurrent()) showDemoResult() }, 450)
      return
    }

    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const analysisMode = sidebar.value.analysisMode || 'GENERAL'
    let reportChanged = false
    sidebar.value.rerunLoading = true
    try {
      const reviseParams = new URLSearchParams({ mode: analysisMode })
      // 报告完成身份用于识别修订期间报告是否已被新一轮分析替换。
      if (mediaId && sidebar.value.reportCompletionId) {
        reviseParams.set('completionId', sidebar.value.reportCompletionId)
      }
      const response = await mediaRequest(mediaId, `/analysis/agent-revise?${reviseParams}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          mediaId,
          goal,
          correctedTasks: tasks,
          comment: '用户调整 Planner 任务后重新执行'
        })
      })
      const message = await response.text()
      const action = clientErrorAction(response, 'revision')
      const pending = action === 'RECHECK_ANALYSIS' && response.reason === 'ANALYSIS_DISPATCH_UNKNOWN'
      const existing = action === 'RESUME_ANALYSIS'
      reportChanged = action === 'REPORT_CHANGED'
      if (reportChanged) throw responseError(response, '报告已更新，请刷新后重试', 'revision', message)
      if (!response.ok && !pending && !existing) throw responseError(response, '重新提交失败', 'revision', message)
      const admission = pending ? await response.json() : null
      // 服务端返回有效修订作用域；目标未改变时与本地一致。
      const effective = response.ok || existing ? await response.json().catch(() => null) : admission
      const effectiveGoal = effective?.goal || goal
      const effectiveMode = effective?.mode || analysisMode
      if (!isCurrentSession()) return
      const sameWorkspace = isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)
      if (sameWorkspace) {
        if (effectiveGoal !== goal) {
          sidebar.value.goal = effectiveGoal
          saveGoalDraft(mediaId, effectiveGoal)
        }
        if (effectiveMode !== analysisMode) {
          sidebar.value.analysisMode = effectiveMode
          saveModeDraft(mediaId, effectiveMode)
        }
        sidebar.value.plan = response.ok ? { ...sidebar.value.plan, tasks } : null
        cancelPlanEdit()
        if (effectiveGoal !== goal || effectiveMode !== analysisMode) {
          sidebar.value.content = ''
          sidebar.value.reportCompletionId = null
          clearReportConversation()
          sidebar.value.rerunLoading = false
          saveWorkspaceSelection()
        }
        sidebar.value.followUpNotice = ''
        metadataRequestVersion += 1
        sidebar.value.trace = null
        sidebar.value.evaluation = null
        sidebar.value.feedback = null
        sidebar.value.loading = true
        sidebar.value.statusMessage = existing ? '这个目标已有分析在进行，正在接续进度'
          : '已按新计划重新提交，正在重新执行'
        sidebar.value.streamOffline = false
        sidebar.value.streamRetry = 0
      }
      startTaskStream(mediaId, 'ai', effectiveGoal, effectiveMode, pending ? {
        state: 'QUEUED', stage: DISPATCH_PENDING, message: message || DISPATCH_PENDING_MESSAGE,
        dispatchDeadline: admission?.dispatchDeadline
      } : null)
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        if (reportChanged) {
          // 报告已被新一轮完成替换，本地计划与正文都不能当作仍属于当前修订。
          sidebar.value.loading = false
          sidebar.value.statusMessage = ''
          sidebar.value.rerunLoading = false
        }
        showMessage(clientErrorMessage(error, '重新提交失败'), true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) sidebar.value.rerunLoading = false
    }
  }

  const submitFollowUp = async () => {
    const isCurrent = captureWorkspace()
    const question = sidebar.value.followUp.trim()
    if (!question || sidebar.value.followUpLoading || sidebar.value.loading || sidebar.value.rerunLoading) return
    if (demoMode) {
      sidebar.value.followUpMessages.push({
        question,
        answer: '根据 08:42 的讲解，迭代写法使用显式栈保存待访问节点，时间复杂度仍为 O(n)，额外空间复杂度为 O(h)。'
      })
      sidebar.value.followUp = ''
      sidebar.value.followUpNotice = ''
      onAnswerAppended()
      return
    }

    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const analysisMode = sidebar.value.analysisMode || 'GENERAL'
    const completionId = sidebar.value.reportCompletionId
    const canApplyAnswer = () => isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)
      && sidebar.value.reportCompletionId === completionId
    let response = null
    sidebar.value.followUpLoading = true
    try {
      const params = new URLSearchParams({
        id: String(mediaId),
        question,
        goal,
        mode: analysisMode
      })
      // 追问绑定当前那份已完成报告；没有媒体或完成身份时不携带，交给后端按当前状态处理。
      if (mediaId && completionId) {
        params.set('completionId', completionId)
      }
      response = await mediaRequest(mediaId, `/analysis/follow-up?${params}`, { method: 'POST' })
      const answer = await response.text()
      if (!response.ok) throw new Error(answer || '追问失败')
      if (canApplyAnswer()) {
        sidebar.value.followUpMessages.push({ question, answer })
        sidebar.value.followUp = ''
        const historyUnsaved = response.reason === 'FOLLOW_UP_HISTORY_UNSAVED'
        sidebar.value.followUpNotice = historyUnsaved ? '回答已生成，但对话记录未保存' : ''
        if (historyUnsaved) showMessage('回答已生成，但对话记录未保存')
        // 新答案在问答区末尾，主动带用户滚过去，否则会以为“点了没反应”。
        onAnswerAppended()
      }
    } catch (error) {
      if (canApplyAnswer()) {
        const reportChanged = response?.status === 409 && response?.reason === 'REPORT_CHANGED'
        sidebar.value.followUpNotice = reportChanged ? '报告已更新，请刷新后重试' : ''
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (canApplyAnswer()) sidebar.value.followUpLoading = false
    }
  }

  const searchEvidence = async () => {
    const query = sidebar.value.evidenceQuery.trim()
    if (!query || sidebar.value.evidenceLoading) return
    const requestVersion = ++evidenceRequestVersion
    const mediaId = sidebar.value.mediaId
    const isCurrent = captureWorkspace()
    const canApplyEvidence = () => isCurrent() && requestVersion === evidenceRequestVersion
      && sidebar.value.mediaId === mediaId
    sidebar.value.evidenceLoading = true
    sidebar.value.evidenceError = ''
    sidebar.value.evidenceResults = []
    sidebar.value.evidenceRetrievalMode = ''
    sidebar.value.evidenceWarnings = []
    try {
      if (demoMode) {
        const demoResults = [{
          startMs: 522000,
          endMs: 582000,
          source: 'ASR+OCR',
          precision: 'ESTIMATED',
          snippet: '迭代遍历使用显式栈保存待访问节点，画面展示了前序遍历顺序。',
          transcript: '迭代遍历使用显式栈保存待访问节点。',
          ocrTexts: ['前序遍历：根节点、左子树、右子树']
        }]
        if (canApplyEvidence()) {
          sidebar.value.evidenceResults = demoResults
          sidebar.value.evidenceRetrievalMode = 'DEMO'
          sidebar.value.evidenceWarnings = []
        }
        return
      }
      const params = new URLSearchParams({
        id: String(mediaId),
        query,
        details: 'true'
      })
      const response = await mediaRequest(mediaId, `/analysis/evidence-search?${params}`)
      if (!response.ok) {
        const detail = await response.text()
        throw responseError(response, '视频证据检索失败', 'read', detail)
      }
      const payload = await response.json()
      const details = Array.isArray(payload)
        ? { hits: payload, retrievalMode: 'LEGACY', warnings: [] }
        : (payload || {})
      if (!canApplyEvidence()) return
      sidebar.value.evidenceResults = Array.isArray(details.hits) ? details.hits : []
      sidebar.value.evidenceRetrievalMode = details.retrievalMode || 'UNKNOWN'
      sidebar.value.evidenceWarnings = Array.isArray(details.warnings)
        ? details.warnings.filter(value => typeof value === 'string' && value.trim())
        : []
      if (!sidebar.value.evidenceResults.length) {
        sidebar.value.evidenceError = '没有找到匹配的视频证据'
      }
    } catch (error) {
      if (!canApplyEvidence()) return
      sidebar.value.evidenceResults = []
      sidebar.value.evidenceError = clientErrorMessage(error, '视频证据检索失败')
    } finally {
      if (canApplyEvidence()) {
        sidebar.value.evidenceLoading = false
      }
    }
  }

  const sendFeedback = async rating => {
    const isCurrent = captureWorkspace()
    if (sidebar.value.feedbackLoading || sidebar.value.feedback === rating) return
    if (demoMode) {
      sidebar.value.feedback = rating
      showMessage('演示反馈已记录')
      return
    }
    const mediaId = sidebar.value.mediaId
    const goal = sidebar.value.goal
    const analysisMode = sidebar.value.analysisMode || 'GENERAL'
    sidebar.value.feedbackLoading = true
    try {
      const response = await mediaRequest(mediaId, '/analysis/agent-feedback', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mediaId, goal, mode: analysisMode, rating })
      })
      if (!response.ok) throw new Error(await response.text())
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        sidebar.value.feedback = rating
        showMessage('反馈已记录')
      }
    } catch (error) {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) {
        showMessage(`❌ ${error.message}`, true)
      }
    } finally {
      if (isCurrent() && isCurrentWorkspace(mediaId, 'ai', goal, analysisMode)) sidebar.value.feedbackLoading = false
    }
  }

  const retryPlayback = () => {
    if (sidebar.value.mediaId && !sidebar.value.playbackLoading) {
      loadPlayback(sidebar.value.mediaId)
    }
  }

  const handlePlaybackError = () => {
    if (!sidebar.value.playbackUrl) return
    sidebar.value.playbackUrl = ''
    sidebar.value.playbackError = '视频无法播放：可能是播放地址不可用，或视频编码不受当前浏览器支持。请重新加载；链接导入的视频可重新导入后再试。'
  }

  const resetWorkspace = () => {
    for (const check of dispatchChecks.values()) {
      if (!check.isCurrentSession()) check.cancel()
    }
    workspaceVersion += 1
    historyRequestVersion += 1
    evidenceRequestVersion += 1
    sidebar.value = createSidebarState()
    clearWorkspaceSelection()
  }

  const discardMediaWorkspace = mediaId => {
    discardedMedia.add(String(mediaId))
    taskStreams.stopMedia(mediaId)
    for (const check of dispatchChecks.values()) {
      if (String(check.id) === String(mediaId)) check.cancel()
    }
    try {
      localStorage.removeItem(goalDraftKey(mediaId))
      localStorage.removeItem(modeDraftKey(mediaId))
    } catch {
      // Storage being unavailable should not block media deletion.
    }
    if (sidebar.value.mediaId === mediaId) resetWorkspace()
  }

  return {
    sidebar,
    goalPresets: GOAL_PRESETS,
    analysisModes: ANALYSIS_MODES,
    traceStages,
    renderedMarkdown,
    renderedFollowUps,
    transcribe,
    closeSidebar,
    openAgent,
    openAnalysisScope,
    loadAnalysisScopes,
    submitAgent,
    startNewAnalysis,
    showDemoResult,
    startPlanEdit,
    cancelPlanEdit,
    addPlanTask,
    removePlanTask,
    rerunWithPlan,
    submitFollowUp,
    searchEvidence,
    sendFeedback,
    retryPlayback,
    handlePlaybackError,
    resetWorkspace,
    discardMediaWorkspace,
    // 接入完成只消费捕获时的选择意图，不以相同 mediaId 推断用户仍停在原流程。
    captureSelection,
    clearWorkspaceSelection,
    formatPercent: value => `${Math.round((Number(value) || 0) * 100)}%`
  }
}

async function readSettledJson(result) {
  if (result.status !== 'fulfilled' || !result.value.ok) return null
  try {
    return await result.value.json()
  } catch (error) {
    console.warn('Agent metadata response is invalid', error)
    return null
  }
}

function modeTitle(value) {
  return ANALYSIS_MODES.find(m => m.value === value)?.title || value
}

function isConcreteMode(mode) {
  return mode !== 'AUTO' && ANALYSIS_MODES.some(option => option.value === mode)
}

function isActiveStatus(status) {
  return status.state === 'QUEUED' || status.state === 'PROCESSING'
}

function analysisScope(goal, mode) {
  return `${mode || 'GENERAL'}:${goal}`
}

function formatDuration(value) {
  const milliseconds = Number(value) || 0
  if (milliseconds < 1000) return `${Math.round(milliseconds)} 毫秒`
  return `${(milliseconds / 1000).toFixed(milliseconds < 10_000 ? 1 : 0)} 秒`
}

function goalDraftKey(mediaId) {
  return `frameread:goal:${mediaId}`
}

function loadGoalDraft(mediaId) {
  try {
    return localStorage.getItem(goalDraftKey(mediaId)) || DEFAULT_GOAL
  } catch {
    return DEFAULT_GOAL
  }
}

function saveGoalDraft(mediaId, goal) {
  if (!mediaId || !goal?.trim()) return
  try {
    localStorage.setItem(goalDraftKey(mediaId), goal.trim())
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

function modeDraftKey(mediaId) {
  return `frameread:mode:${mediaId}`
}

function loadModeDraft(mediaId) {
  try {
    return localStorage.getItem(modeDraftKey(mediaId)) || 'GENERAL'
  } catch {
    return 'GENERAL'
  }
}

// 只持久化“具体模式”。AUTO 是临时选择,落定后才是真实模式;绝不把 AUTO 写进草稿,
// 否则重开时会用 AUTO 去查状态(后端按 GENERAL 解析),反而查不回真正的结果。
function saveModeDraft(mediaId, mode) {
  if (!mediaId || !mode || mode === 'AUTO') return
  try {
    localStorage.setItem(modeDraftKey(mediaId), mode)
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}
