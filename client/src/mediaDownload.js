import { apiRequest, captureAuthSession } from './api.js'

export function saveMediaBlob(blob, filename) {
  const link = document.createElement('a')
  const url = URL.createObjectURL(blob)
  try {
    link.href = url
    link.download = filename
    document.body.appendChild(link)
    link.click()
  } finally {
    link.remove()
    // 延后一拍再释放，避免浏览器尚未打开下载链接。
    setTimeout(() => URL.revokeObjectURL(url), 0)
  }
}

// 返回 false 表示旧会话、删除或卸载已使请求失效，调用方无需提示。
export async function downloadMediaAudio(item, {
  request = apiRequest,
  isCurrentSession = captureAuthSession(),
  isAvailable = () => true,
  saveBlob = saveMediaBlob,
  signal
} = {}) {
  const { id, filename } = item
  const targetName = `${(filename || 'audio').replace(/\.[^/.]+$/, '')}.mp3`
  const isCurrent = () => !signal?.aborted && isCurrentSession() && isAvailable(id)
  if (!isCurrent()) return false

  try {
    const response = await request(`/analysis/download?id=${encodeURIComponent(id)}`, { signal })
    if (!isCurrent()) {
      response.body?.cancel().catch(() => {})
      return false
    }
    if (!response.ok) throw new Error((await response.text()) || '请稍后重试')

    const blob = await response.blob()
    if (!isCurrent()) return false
    saveBlob(blob, targetName)
    return true
  } catch (error) {
    if (!isCurrent()) return false
    throw error
  }
}
