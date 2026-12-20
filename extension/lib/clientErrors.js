// 两端共享错误的业务含义；页面状态、SSE 和提示由各自客户端管理。
export function clientErrorAction(error, operation = 'analysis') {
  const status = error?.status
  const reason = error?.reason
  if (status === 401) return 'SESSION_EXPIRED'
  if (reason === 'SOURCE_CONTEXT_UNAVAILABLE' || reason === 'SOURCE_MATERIALS_UNAVAILABLE') {
    return 'CONTEXT_MISSING'
  }
  if (status === 404) return 'MEDIA_GONE'
  if (reason === 'MATERIAL_CHECK_UNAVAILABLE') return 'UNVERIFIABLE'
  if (status === 409 && reason === 'REPORT_CHANGED') return 'REPORT_CHANGED'

  if (operation === 'source') {
    if (reason === 'SOURCE_PERSISTENCE_FAILED') return 'VERIFY_IMPORT'
    if (reason) return 'FAIL'
    return !status || status === 408 || status >= 500 ? 'VERIFY_IMPORT' : 'FAIL'
  }
  if (operation === 'analysis' || operation === 'revision') {
    // 无 reason 的旧 409 仅兼容普通提交，不用于修订或其他 409。
    if (status === 409 && (reason === 'ANALYSIS_ACTIVE' || (!reason && operation === 'analysis'))) {
      return 'RESUME_ANALYSIS'
    }
    if (status === 500 && reason === 'ANALYSIS_DISPATCH_UNKNOWN') return 'RECHECK_ANALYSIS'
    if (!reason && (!status || status === 408 || status >= 500)) return 'RECHECK_ANALYSIS'
  }
  if (operation === 'read' && (!status || status === 408 || status >= 500)) return 'UNVERIFIABLE'
  return 'FAIL'
}

export function restoredReportNotice(reason) {
  if (reason === 'ANALYSIS_DISPATCH_EXPIRED') return '派发确认期限已过，已显示此前的报告'
  if (reason === 'ANALYSIS_RECOVERY_EXPIRED' || reason === 'ANALYSIS_ATTEMPTS_EXHAUSTED') {
    return '恢复期限已过，已显示此前的报告'
  }
  return ''
}
