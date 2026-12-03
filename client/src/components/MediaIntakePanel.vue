<script setup>
defineProps({
  uploading: Boolean,
  uploadProgress: { type: Object, required: true },
  uploadAbort: Object,
  videoUrl: String,
  isDragOver: Boolean,
  resumableFile: Object,
  resumeHint: String,
  savedMedia: Object
})
defineEmits(['file-change', 'drag-enter', 'drag-over', 'drag-leave', 'drop',
  'update:videoUrl', 'import-url', 'cancel', 'resume', 'discard', 'open-saved'])
</script>

<template>
  <div>
    <input type="file" id="file-input" hidden accept=".mp4,.mov,.mkv,.avi,.webm,.m4v"
           @change="$emit('file-change', $event)" />
    <div class="upload-magnet motion-surface" :class="{ processing: uploading, 'is-dragover': isDragOver }"
         @dragenter.prevent="$emit('drag-enter')" @dragover.prevent="$emit('drag-over')"
         @dragleave.prevent="$emit('drag-leave')" @drop.prevent="$emit('drop', $event)">
      <span class="corner-bracket cb-tl" aria-hidden="true"></span>
      <span class="corner-bracket cb-tr" aria-hidden="true"></span>
      <span class="corner-bracket cb-bl" aria-hidden="true"></span>
      <span class="corner-bracket cb-br" aria-hidden="true"></span>
      <div v-if="!uploading" class="split-container">
        <div class="seam-beam" aria-hidden="true"></div>
        <label for="file-input" class="skew-pane pane-local">
          <div class="pane-content unskew">
            <div class="magnet-icon">
              <svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>
            </div>
            <span class="magnet-title">LOCAL FILE</span>
            <span class="magnet-desc">{{ isDragOver ? '松手上传' : '点击 / 拖拽本地文件' }}</span>
          </div>
        </label>
        <div class="split-gap"></div>
        <div class="skew-pane pane-url">
          <div class="pane-content unskew">
            <div class="magnet-icon">
              <svg width="42" height="42" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="2" y1="12" x2="22" y2="12"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg>
            </div>
            <span class="magnet-title">WEB LINK</span>
            <span class="magnet-desc">B站 / YouTube / 公开视频链接</span>
            <div class="url-input-box" data-motion-pure="true" @click.stop>
              <input :value="videoUrl" type="text" inputmode="url" autocomplete="off" spellcheck="false"
                     placeholder="粘贴视频链接..." aria-label="视频链接" :disabled="uploading"
                     @input="$emit('update:videoUrl', $event.target.value)" @keyup.enter="$emit('import-url')" />
              <button class="url-go-btn" :disabled="uploading" aria-label="解析视频链接" @click="$emit('import-url')">
                <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>
              </button>
            </div>
          </div>
        </div>
      </div>
      <div v-else class="magnet-content busy">
        <div class="quantum-loader"></div>
        <span class="busy-text">{{ uploadProgress.label }}</span>
        <span v-if="uploadProgress.filename" class="busy-file">{{ uploadProgress.filename }}</span>
        <div v-if="uploadProgress.percent !== null" class="upload-progress" role="progressbar"
             aria-label="视频上传进度" aria-valuemin="0" aria-valuemax="100" :aria-valuenow="uploadProgress.percent">
          <span :style="{ width: `${uploadProgress.percent}%` }"></span>
        </div>
        <span v-if="uploadProgress.detail" class="busy-stat" aria-live="polite">{{ uploadProgress.detail }}</span>
        <span v-if="uploadProgress.warning" class="busy-warning" role="status">{{ uploadProgress.warning }}</span>
        <div v-if="uploadAbort" class="busy-actions"><button type="button" @click="$emit('cancel')">取消上传</button></div>
      </div>
      <div class="border-glow"></div>
    </div>
    <div v-if="resumableFile && !uploading" class="upload-resume" role="status">
      <span>{{ resumeHint }}</span>
      <button type="button" @click="$emit('resume')">继续上传</button>
      <button type="button" @click="$emit('discard')">重新开始</button>
    </div>
    <div v-if="savedMedia" class="upload-resume" role="status" aria-label="视频保存完成">
      <span>{{ savedMedia.filename || `视频 #${savedMedia.id}` }} 已保存，当前工作区保持不变</span>
      <button type="button" @click="$emit('open-saved')">打开已保存视频</button>
    </div>
  </div>
</template>
