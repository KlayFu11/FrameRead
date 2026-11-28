import { ref, shallowRef } from 'vue'
import { apiRequest, captureAuthSession } from './api.js'
import { forgetUploadProgress, formatBytes, formatDurationText, hasUploadProgress, uploadVideoInChunks, validateVideoFile } from './chunkUpload.js'
import { needsImportReconciliation, sourceErrorText } from '../../extension/lib/sourceImport.js'

const initialProgress = () => ({ label: '准备上传', filename: '', percent: null, detail: '', warning: '' })
const emptyChunks = () => ({ done: 0, total: 0 })

function describeProgress(progress, filename) {
  const merging = progress.phase === 'merging'
  const detail = [
    `${formatBytes(progress.uploadedBytes)} / ${formatBytes(progress.totalBytes)}`,
    `分片 ${progress.completedChunks}/${progress.totalChunks}`
  ]
  if (!merging && progress.bytesPerSecond) {
    detail.push(`${formatBytes(progress.bytesPerSecond)}/s`)
    const eta = formatDurationText(progress.etaSeconds)
    if (eta) detail.push(`剩余约 ${eta}`)
  }
  const warning = progress.retryingCount
    ? `网络不稳定，正在重试 ${progress.retryingCount} 个分片（第 ${progress.retryAttempt}/${progress.retryMaxAttempts} 次）`
    : progress.resumedChunks ? `已续传：跳过 ${progress.resumedChunks} 个此前完成的分片` : ''
  return {
    label: merging ? '分片已全部送达，正在服务端合并' : '正在安全上传',
    filename, percent: progress.percent, detail: detail.join(' · '), warning
  }
}

export function useMediaIntake({
  demoMode, userId, showMessage, requestLogin, refreshMediaList, getImportJournal, refreshImportClues,
  openMedia, captureNavigation, request = apiRequest, uploadChunks = uploadVideoInChunks
}) {
  const videoUrl = ref('')
  const uploading = ref(false)
  const uploadProgress = ref(initialProgress())
  const uploadAbort = shallowRef(null)
  const resumableFile = shallowRef(null)
  const resumableChunks = ref(emptyChunks())
  const savedMedia = shallowRef(null)
  let active = null
  let savedSession = null

  const canStart = () => {
    if (uploading.value) {
      showMessage('已有上传任务在进行，请等当前任务结束', true)
      return false
    }
    if (demoMode || userId() != null) return true
    showMessage('权限受限：请先登录系统', true)
    requestLogin()
    return false
  }

  const begin = local => {
    const session = captureAuthSession()
    const navigation = captureNavigation()
    const controller = new AbortController()
    const operation = {
      controller, session, deleted: new Set(),
      current: () => active === operation && session(),
      canNavigate: () => navigation() && !controller.signal.aborted
    }
    active = operation
    uploading.value = true
    uploadAbort.value = local ? controller : null
    return operation
  }

  const finish = operation => {
    if (!operation.current()) return
    active = null
    uploading.value = false
    uploadAbort.value = null
  }

  const complete = async (operation, item, message) => {
    if (!operation.current()) return
    uploadAbort.value = null
    await refreshMediaList({ notify: true })
    if (!operation.current() || operation.deleted.has(String(item.id))) return
    showMessage(message)
    if (operation.canNavigate()) {
      openMedia(item)
      return
    }
    savedSession = operation.session
    savedMedia.value = item
  }

  const uploadFile = async target => {
    const operation = begin(true)
    const uploadUserId = userId()
    let lastProgress = {}
    resumableFile.value = null
    resumableChunks.value = emptyChunks()
    uploadProgress.value = {
      label: hasUploadProgress(target, uploadUserId) ? '正在核对已上传分片' : '准备分片上传',
      filename: target.name, percent: 0, detail: `0 B / ${formatBytes(target.size)}`, warning: ''
    }
    try {
      const item = await uploadChunks(target, progress => {
        if (!operation.current() || operation.controller.signal.aborted) return
        lastProgress = progress
        uploadProgress.value = describeProgress(progress, target.name)
      }, operation.controller.signal, uploadUserId)
      await complete(operation, item, `${target.name} 上传完成`)
    } catch (error) {
      if (!operation.current()) return
      if (hasUploadProgress(target, uploadUserId)) {
        resumableFile.value = target
        resumableChunks.value = { done: lastProgress.completedChunks || 0, total: lastProgress.totalChunks || 0 }
      }
      if (error?.aborted || operation.controller.signal.aborted) {
        showMessage(resumableFile.value ? '上传已取消，进度已保留，可点“继续上传”接着传' : '上传已取消')
        return
      }
      showMessage(resumableFile.value
        ? `上传中断：${error.message}（进度已保留，可继续上传）`
        : `上传失败：${error.message}`, true)
    } finally {
      finish(operation)
    }
  }

  const startUpload = async (target, extraFileCount = 0) => {
    if (!canStart() || !target) return
    const invalid = validateVideoFile(target)
    if (invalid) {
      showMessage(invalid, true)
      return
    }
    if (extraFileCount > 0) {
      showMessage(`一次只处理一个视频，已选择 ${target.name}，其余 ${extraFileCount} 个已忽略`)
    }
    videoUrl.value = ''
    if (demoMode) {
      showMessage('演示模式：已模拟完成分片上传')
      return
    }
    await uploadFile(target)
  }

  const cancelUpload = () => {
    if (!uploadAbort.value) return
    uploadProgress.value = { ...uploadProgress.value, label: '正在取消上传', warning: '' }
    uploadAbort.value.abort()
  }

  const resumeUpload = async () => {
    const target = resumableFile.value
    if (target && canStart()) await uploadFile(target)
  }

  const discardResumableUpload = () => {
    forgetUploadProgress(resumableFile.value, userId())
    resumableFile.value = null
    resumableChunks.value = emptyChunks()
    showMessage('已清除保留的上传进度，下次将从头开始')
  }

  const handleUrlUpload = async () => {
    const normalizedUrl = videoUrl.value.trim()
    if (!normalizedUrl || !canStart()) return
    if (demoMode) {
      videoUrl.value = ''
      showMessage('演示模式：已模拟完成链接解析')
      return
    }
    let parsedUrl
    try { parsedUrl = new URL(normalizedUrl) } catch { /* 无效地址由下方统一提示。 */ }
    if (!parsedUrl || !['http:', 'https:'].includes(parsedUrl.protocol)) {
      showMessage('请输入合法的 http/https 链接', true)
      return
    }

    const operation = begin(false)
    uploadProgress.value = {
      label: '正在解析视频链接', filename: parsedUrl.hostname, percent: null,
      detail: '服务端正在拉取源视频，时长取决于源站速度', warning: ''
    }
    showMessage('正在解析链接并下载…')
    let journal
    let clue
    try {
      journal = await getImportJournal()
      if (!operation.current()) return
      clue = await journal.add(normalizedUrl)
      if (!operation.current()) return
      await refreshImportClues(journal)
      if (!operation.current()) return

      const body = new FormData()
      body.append('url', normalizedUrl)
      const res = await request('/media/upload-url', { method: 'POST', body, signal: operation.controller.signal })
      if (!operation.current()) return
      if (!res.ok) {
        const error = new Error(await res.text())
        if (!operation.current()) return
        Object.assign(error, { status: res.status, reason: res.reason, ...(await res.json().catch(() => null)) })
        throw error
      }
      const item = await res.json()
      if (!operation.current()) return
      if (!item?.id) throw new Error('导入响应未包含媒体 ID，结果待核对')
      videoUrl.value = ''
      const removeDeletedClue = async () => {
        if (!operation.deleted.has(String(item.id))) return false
        await journal.remove(clue.id)
        if (operation.current()) await refreshImportClues(journal)
        return true
      }
      if (await removeDeletedClue()) return
      if (!operation.current()) return
      // 已保存响应是媒体事实，即使用户在请求期间移除了本地线索。
      await journal.patch(clue.id, { state: 'SAVED', mediaId: item.id }).catch(() => {})
      if (!operation.current()) return
      if (await removeDeletedClue()) return
      if (!operation.current()) return
      await refreshImportClues(journal)
      if (!operation.current()) return
      await complete(operation, item, '链接资源已入库')
    } catch (error) {
      if (!operation.current()) return
      if (clue && needsImportReconciliation(error)) {
        showMessage('导入结果待核对，请核对已有视频后再决定下一步；系统不会自动再次导入。', true)
        return
      }
      if (clue) {
        await journal.remove(clue.id)
        if (!operation.current()) return
        await refreshImportClues(journal)
        if (!operation.current()) return
      }
      showMessage(sourceErrorText(error), true)
    } finally {
      finish(operation)
    }
  }

  const clearSavedMedia = () => {
    savedMedia.value = null
    savedSession = null
  }

  const openSavedMedia = () => {
    const item = savedMedia.value
    const current = savedSession?.()
    clearSavedMedia()
    if (item && current) return openMedia(item)
  }

  const discardMedia = mediaId => {
    const id = String(mediaId)
    active?.deleted.add(id)
    if (savedMedia.value && String(savedMedia.value.id) === id) clearSavedMedia()
  }

  const reset = () => {
    const previous = active
    active = null
    previous?.controller.abort()
    uploading.value = false
    uploadAbort.value = null
    uploadProgress.value = initialProgress()
    videoUrl.value = ''
    resumableFile.value = null
    resumableChunks.value = emptyChunks()
    clearSavedMedia()
  }

  return {
    videoUrl, uploading, uploadProgress, uploadAbort, resumableFile, resumableChunks, savedMedia,
    startUpload, handleUrlUpload, cancelUpload, resumeUpload, discardResumableUpload, openSavedMedia, discardMedia, reset
  }
}
