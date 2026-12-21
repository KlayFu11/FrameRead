<template>
  <div class="app-stage">
    <div class="ambient-noise"></div>
    <div class="ambient-glow"></div>
    <canvas ref="motionCanvas" class="frame-dust-canvas" aria-hidden="true"></canvas>

    <header class="navbar">
      <div class="nav-content">
        <div class="brand">
          <span class="brand-do">Frame</span>
          <span class="brand-video">Read</span>
          <span class="beta-badge">PRO</span>
        </div>

        <div class="nav-controls">
          <button v-if="!currentUser" class="auth-btn" @click="openAuthModal">
            <span class="btn-icon">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"></path><circle cx="12" cy="7" r="4"></circle></svg>
            </span>
            登录 / 注册
          </button>

          <div v-else class="user-profile">
            <span class="user-name">:: {{ currentUser.nickname }} ::</span>
            <button class="logout-btn" @click="logout" title="退出登录" aria-label="退出登录">
              <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"></path><polyline points="16 17 21 12 16 7"></polyline><line x1="21" y1="12" x2="9" y2="12"></line></svg>
            </button>
          </div>

          <div class="status-pill" :class="{ 'is-active': uploading }" role="status" aria-live="polite">
            <div class="status-dot"></div>
            <span class="status-text">{{ systemStatusText }}</span>
          </div>
        </div>
      </div>
    </header>

    <main class="main-container">
      <section class="hero-section">
        <h1 class="slogan-main" lang="en">Read Beyond the Frame</h1>
        <p class="slogan-sub" lang="en">Turn videos into structured, traceable knowledge</p>

        <div class="upload-wrapper">
          <MediaIntakePanel v-model:video-url="videoUrl" :uploading="uploading"
              :upload-progress="uploadProgress" :upload-abort="uploadAbort"
              :is-drag-over="isDragOver" :resumable-file="resumableFile" :resume-hint="resumeHint"
              :saved-media="savedMedia" @file-change="handleFileChange" @drag-enter="handleDragEnter"
              @drag-over="isDragOver = true" @drag-leave="handleDragLeave" @drop="handleDrop"
              @import-url="handleUrlUpload" @cancel="cancelUpload" @resume="resumeUpload"
              @discard="discardResumableUpload" @open-saved="intake.openSavedMedia" />
          <section v-if="importClues.length || importClueWarning" class="source-review" data-motion-pure="true" aria-label="导入结果核对">
            <h3>已保存或待核对的链接导入</h3>
            <p>结果不明时先核对已有视频。来源与时间仅供参考，请确认具体视频后继续。</p>
            <p v-if="importClueWarning" role="status">{{ importClueWarning }}</p>
            <div v-for="clue in importClues" :key="clue.id" class="source-clue">
              <span>{{ clue.hint }} · {{ clue.mediaId ? `已保存 #${clue.mediaId}` : '结果待核对' }}</span>
              <button type="button" :disabled="sourceBusy" @click="reviewImport(clue)">核对已有视频</button>
              <button type="button" @click="dismissImport(clue)">移除此线索</button>
            </div>
            <template v-if="reviewingImport">
              <p v-if="!importCandidates.length">尚无可核对视频。重新核对只读取资料库，不会再次导入。</p>
              <label>选择候选视频
                <select v-model="candidateId" :disabled="sourceBusy" @change="candidateSource = null">
                  <option value="">请选择，不会自动判定匹配</option>
                  <option v-for="item in importCandidates" :key="item.id" :value="String(item.id)">{{ item.filename }} (#{{ item.id }})</option>
                </select>
              </label>
              <button type="button" :disabled="!candidateId || sourceBusy" @click="inspectCandidate">查看此视频来源</button>
              <p v-if="candidateSource" role="status">{{ sourceSummaryText(candidateSource) }}</p>
              <button type="button" :disabled="!candidateSource || sourceBusy" @click="confirmImportCandidate">确认是此视频，进入工作区</button>
              <button type="button" :disabled="sourceBusy" @click="reviewImport(reviewingImport)">重新核对</button>
            </template>
          </section>
          <section v-if="sourceOverview" class="source-review" data-motion-pure="true" aria-label="媒体来源">
            <p>{{ sourceSummaryText(sourceOverview) }}</p>
            <button type="button" @click="sourceOverview = null">收起来源</button>
          </section>
        </div>
        <transition name="toast-pop">
          <div
              v-if="message"
              class="notification-bar"
              :class="{ 'error': messageIsError }"
              :role="messageIsError ? 'alert' : 'status'"
              :aria-live="messageIsError ? 'assertive' : 'polite'"
              :title="messageIsError ? '点击关闭这条提示' : null"
              @click="dismissMessage"
          >
            {{ message }}
          </div>
        </transition>
      </section>

      <section v-if="list.length > 0" class="workspace-section">
        <div class="section-header">
          <div class="library-title">
            <h3>视频资料库</h3>
            <div class="count-chip">{{ list.length }} 个视频</div>
          </div>
          <label class="library-search" data-motion-pure="true">
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="8"></circle><line x1="21" y1="21" x2="16.65" y2="16.65"></line></svg>
            <input v-model="searchQuery" type="search" placeholder="搜索视频名称" aria-label="搜索视频名称" />
          </label>
        </div>
        <div class="card-grid">
          <div v-for="item in visibleList" :key="item.id" class="project-card motion-surface">
            <span class="corner-bracket cb-tl" aria-hidden="true"></span>
            <span class="corner-bracket cb-tr" aria-hidden="true"></span>
            <span class="corner-bracket cb-bl" aria-hidden="true"></span>
            <span class="corner-bracket cb-br" aria-hidden="true"></span>

            <button
                class="delete-btn"
                :disabled="deletingId === item.id"
                :title="deletingId === item.id ? '正在删除…' : '删除视频'"
                :aria-label="`删除 ${item.filename}`"
                @click.stop="deleteItem(item)"
            >
              <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <polyline points="3 6 5 6 21 6"></polyline><path d="M19 6l-1 14H6L5 6"></path><path d="M8 6V4h8v2"></path>
              </svg>
            </button>
            <div class="card-meta">
              <div class="meta-icon">
                <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><polygon points="23 7 16 12 23 17 23 7"></polygon><rect x="1" y="5" width="15" height="14" rx="2" ry="2"></rect></svg>
              </div>
              <div class="meta-info">
                <div class="filename-mask" :title="item.filename">{{ item.filename }}</div>
                <button type="button" class="source-link" @click="showMediaSource(item)">查看来源</button>
                <div class="meta-tags">
                  <span class="time-tag">{{ formatTime(item.uploadTime) }}</span>
                  <span
                      class="status-indicator"
                      :class="cardStatusClass(item)"
                      :title="cardStatusTitle(item)"
                  >
                    {{ cardStatusLabel(item) }}
                  </span>
                </div>
              </div>
            </div>

            <div class="action-dock">
              <button
                  class="dock-item"
                  :disabled="item.status !== 'COMPLETED'"
                  :title="actionTitle(item, '下载音频')"
                  @click="downloadAudio(item)"
              >
                <span class="item-icon">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M9 18V5l12-2v13"></path><circle cx="6" cy="18" r="3"></circle><circle cx="18" cy="16" r="3"></circle></svg>
                </span>
                <span class="item-label">下载音频</span>
              </button>

              <button
                  class="dock-item"
                  :disabled="item.status !== 'COMPLETED'"
                  :title="actionTitle(item, '提取文字')"
                  @click="transcribe(item.id)"
              >
                <span class="item-icon">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path><polyline points="14 2 14 8 20 8"></polyline><line x1="16" y1="13" x2="8" y2="13"></line><line x1="16" y1="17" x2="8" y2="17"></line><polyline points="10 9 9 9 8 9"></polyline></svg>
                </span>
                <span class="item-label">提取文字</span>
              </button>

              <button
                  class="dock-item ai-core"
                  :disabled="item.status !== 'COMPLETED'"
                  :title="actionTitle(item, '打开 Video Agent')"
                  @click="openAgent(item)"
              >
                <span class="item-icon">
                  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><rect x="4" y="4" width="16" height="16" rx="2" ry="2"></rect><rect x="9" y="9" width="6" height="6"></rect><line x1="9" y1="1" x2="9" y2="4"></line><line x1="15" y1="1" x2="15" y2="4"></line><line x1="9" y1="20" x2="9" y2="23"></line><line x1="15" y1="20" x2="15" y2="23"></line><line x1="20" y1="9" x2="23" y2="9"></line><line x1="20" y1="14" x2="23" y2="14"></line><line x1="1" y1="9" x2="4" y2="9"></line><line x1="1" y1="14" x2="4" y2="14"></line></svg>
                </span>
                <div class="label-group">
                  <span class="item-label">Video Agent</span>
                </div>
                <div class="shimmer"></div>
              </button>
            </div>
          </div>
        </div>
        <div v-if="visibleList.length === 0" class="library-empty">
          <p>没有找到“{{ searchQuery }}”</p>
          <button type="button" @click="searchQuery = ''">清除搜索</button>
        </div>
      </section>

      <div v-if="currentUser && (listError || !list.length)" class="library-empty" role="status">
        <p>{{ listLoading ? '正在加载视频资料库…' : listError || '还没有视频，上传本地文件或粘贴视频链接即可开始分析。' }}</p>
        <button v-if="listError" type="button" :disabled="listLoading" @click="fetchList({ notify: true })">重新加载</button>
      </div>

      <transition name="overlay-fade">
        <div class="sidebar-backdrop" v-if="sidebar.visible" data-motion-pure="true" @click="closeSidebar"></div>
      </transition>
      <div
          ref="sidebarPanel"
          class="sidebar-panel"
          :class="{ 'is-open': sidebar.visible }"
          :inert="!sidebar.visible"
          data-motion-pure="true"
          role="dialog"
          aria-modal="true"
          tabindex="-1"
          :aria-label="sidebar.title || '任务详情'"
          @keydown="trapPanelFocus($event, sidebarPanel)"
      >
        <div class="sidebar-header">
          <div class="sidebar-title">
            <span class="icon" v-if="sidebar.type === 'ai'">
              <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M2 12h2"></path><path d="M20 12h2"></path><path d="M12 2v2"></path><path d="M12 20v2"></path><path d="M20.2 6.47l-1.4 1.4"></path><path d="M15.9 5.35l-1.4-1.4"></path><path d="M9 11a3 3 0 1 0 6 0a3 3 0 0 0-6 0"></path></svg>
            </span>
            <span class="icon" v-else>
              <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path><polyline points="14 2 14 8 20 8"></polyline><line x1="16" y1="13" x2="8" y2="13"></line><line x1="16" y1="17" x2="8" y2="17"></line><polyline points="10 9 9 9 8 9"></polyline></svg>
            </span>
            {{ sidebar.title }}
          </div>
          <button class="close-btn" @click="closeSidebar" aria-label="关闭分析面板">×</button>
        </div>
        <div ref="sidebarBody" class="sidebar-body">
          <div v-if="sidebar.type === 'ai'" class="video-evidence">
            <video
                v-if="sidebar.visible && sidebar.playbackUrl"
                ref="videoPlayer"
                :src="sidebar.playbackUrl"
                controls
                playsinline
                preload="metadata"
                @error="handlePlaybackError"
            ></video>
            <div v-else-if="sidebar.playbackLoading" class="video-evidence-loading">正在载入原视频...</div>
            <div v-else-if="sidebar.playbackError" class="video-evidence-error" role="alert">
              <span>{{ sidebar.playbackError }}</span>
              <button type="button" @click="retryPlayback">重新加载</button>
            </div>
            <p v-if="sidebar.playbackUrl">点击分析结果中的时间戳，可跳转到对应画面</p>
          </div>
          <div v-if="sidebar.type === 'ai' && (sidebar.analysisScopes.length || sidebar.scopesLoading || sidebar.scopesError)" class="analysis-scopes">
            <select v-if="sidebar.analysisScopes.length" v-model="selectedAnalysisScope" aria-label="分析记录">
              <option value="" disabled>分析记录</option>
              <option
                  v-for="scope in sidebar.analysisScopes"
                  :key="scopeOptionValue(scope)"
                  :value="scopeOptionValue(scope)"
              >
                {{ scopeOptionLabel(scope) }}
              </option>
            </select>
            <button
                v-if="sidebar.scopesHasMore"
                type="button"
                :disabled="sidebar.scopesLoading"
                @click="loadAnalysisScopes()"
            >加载更多</button>
            <button v-if="sidebar.loading && sidebar.analysisScopes.length" type="button" @click="startNewAnalysis">新建分析</button>
            <span v-if="sidebar.scopesLoading" role="status">正在读取分析记录</span>
            <template v-if="sidebar.scopesError">
              <span role="alert">{{ sidebar.scopesError }}</span>
              <button type="button" @click="loadAnalysisScopes({ restart: !sidebar.scopesPage, autoSelect: !sidebar.scopesPage })">重试</button>
            </template>
          </div>
          <div v-if="sidebar.type === 'ai' && sidebar.mode === 'compose'" class="agent-composer">
            <p class="agent-caption">选择分析模式（决定产物形态）</p>
            <div class="goal-presets agent-mode-row">
              <button
                  v-for="m in analysisModes"
                  :key="m.value"
                  :class="{ active: sidebar.analysisMode === m.value }"
                  @click="sidebar.analysisMode = m.value"
              >
                <strong>{{ m.title }}</strong>
                <span>{{ m.description }}</span>
              </button>
            </div>
            <p class="agent-caption">告诉 Agent 你希望从视频中得到什么产物</p>
            <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
            <textarea
                v-model="sidebar.goal"
                aria-label="分析目标"
                maxlength="500"
                placeholder="例如：梳理核心观点，给出带时间戳的证据和可执行建议（Ctrl / ⌘ + Enter 提交）"
                @keydown.ctrl.enter.prevent="submitAgent"
                @keydown.meta.enter.prevent="submitAgent"
            ></textarea>
            <p v-if="sidebar.goal.length > 400" class="field-counter">已输入 {{ sidebar.goal.length }} / 500 字</p>
            <div class="goal-presets">
              <button
                  v-for="preset in goalPresets"
                  :key="preset.title"
                  :class="{ active: sidebar.goal === preset.prompt }"
                  @click="sidebar.goal = preset.prompt"
              >
                <strong>{{ preset.title }}</strong>
                <span>{{ preset.description }}</span>
              </button>
            </div>
            <button class="agent-run-btn" :disabled="!sidebar.goal.trim()" @click="submitAgent">
              {{ sidebar.error ? '重新分析' : '开始分析' }}
            </button>
          </div>

          <div v-else-if="sidebar.loading && !sidebar.content" class="agent-running">
            <div class="loading-state">
              <div class="quantum-loader small"></div>
              <p aria-live="polite">{{ loadingHeadline }}</p>
              <p v-if="sidebar.streamOffline" class="stream-offline" role="status">
                连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）
              </p>
              <p v-if="dispatchDeadlineLabel" class="loading-hint">
                {{ dispatchDeadlineLabel }} 到期回查
              </p>
              <p v-else-if="!sidebar.dispatchPending" class="loading-hint">可以关闭本面板，任务会在后台继续，完成后会通知你</p>
            </div>
            <div v-if="sidebar.plan?.tasks?.length" class="agent-meta-block">
              <span class="meta-label">任务计划</span>
              <ol><li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li></ol>
            </div>
            <div v-if="traceStages.length" class="agent-meta-block">
              <span class="meta-label">已完成阶段</span>
              <div class="stage-list"><span v-for="stage in traceStages" :key="stage[0]">{{ stage[0] }} · {{ stage[1] }}</span></div>
            </div>
          </div>

          <div v-else>
            <div v-if="sidebar.type === 'ai'">
              <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
              <p v-if="sidebar.statusMessage" class="loading-hint" role="status">{{ sidebar.statusMessage }}</p>
              <p v-if="sidebar.loading && sidebar.streamOffline" class="stream-offline" role="status">
                连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）
              </p>
              <p v-if="sidebar.loading && dispatchDeadlineLabel" class="loading-hint">
                {{ dispatchDeadlineLabel }} 到期回查
              </p>
              <div class="result-actions">
                <button type="button" @click="startNewAnalysis">更换产物</button>
                <button type="button" :disabled="!sidebar.content" @click="copyResult">复制结果</button>
                <button type="button" :disabled="!sidebar.content" @click="downloadResult">导出 Markdown</button>
              </div>
              <div class="evidence-search">
                <div class="evidence-search-form">
                  <input
                      v-model="sidebar.evidenceQuery"
                      aria-label="视频证据检索"
                      maxlength="500"
                      placeholder="定位 PPT、字幕、代码或某段讲解"
                      @keyup.enter="searchEvidence"
                  />
                  <button type="button" :disabled="sidebar.evidenceLoading || !sidebar.evidenceQuery.trim()" @click="searchEvidence">
                    {{ sidebar.evidenceLoading ? '检索中' : '定位证据' }}
                  </button>
                </div>
                <p v-if="sidebar.evidenceError" class="evidence-search-error" aria-live="polite">{{ sidebar.evidenceError }}</p>
                <p v-if="sidebar.evidenceRetrievalMode || sidebar.evidenceWarnings.length" class="evidence-search-status" aria-live="polite">
                  {{ evidenceRetrievalModeText(sidebar.evidenceRetrievalMode) }}<span v-if="sidebar.evidenceWarnings.length"> · {{ evidenceWarningText(sidebar.evidenceWarnings) }}</span>
                </p>
                <div v-if="sidebar.evidenceResults.length" class="evidence-search-results" aria-live="polite">
                  <button
                      v-for="hit in sidebar.evidenceResults"
                      :key="`${hit.startMs}-${hit.endMs}`"
                      type="button"
                      :title="hit.snippet || '该时间段暂无可展示文本'"
                      @click="seekToEvidence(hit.startMs)"
                  >
                    <strong>{{ formatEvidenceTime(hit.startMs) }}</strong>
                    <small>{{ evidenceSourceText(hit) }}</small>
                    <span>{{ hit.snippet || '该时间段暂无可展示文本' }}</span>
                  </button>
                </div>
              </div>
              <div class="markdown-content" v-html="renderedMarkdown" @click="seekEvidence"></div>
              <div v-if="sidebar.followUpMessages.length" class="follow-up-thread">
                <div v-for="(message, index) in renderedFollowUps" :key="index" class="follow-up-entry">
                  <p class="follow-up-question">{{ message.question }}</p>
                  <div class="markdown-content" v-html="message.html" @click="seekEvidence"></div>
                </div>
              </div>
              <details v-if="sidebar.plan?.tasks?.length || traceStages.length" class="agent-inspector">
                <summary>分析详情</summary>
                <div class="agent-inspector-content">
                <div v-if="sidebar.plan?.tasks?.length" class="agent-meta-block">
                  <span class="meta-label">Planner 任务</span>
                  <div v-if="sidebar.editingPlan" class="plan-editor">
                    <div v-for="(_, index) in sidebar.planDraft" :key="index" class="plan-editor-row">
                      <input v-model="sidebar.planDraft[index]" maxlength="500" :aria-label="`任务 ${index + 1}`" />
                      <button type="button" title="删除任务" @click="removePlanTask(index)">×</button>
                    </div>
                    <button v-if="sidebar.planDraft.length < 5" type="button" @click="addPlanTask">添加任务</button>
                    <div class="plan-editor-actions">
                      <button type="button" @click="cancelPlanEdit">取消</button>
                      <button type="button" :disabled="sidebar.rerunLoading" @click="rerunWithPlan">
                        {{ sidebar.rerunLoading ? '提交中' : '按新计划重跑' }}
                      </button>
                    </div>
                  </div>
                  <template v-else>
                    <ol><li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li></ol>
                    <button type="button" class="plan-edit-trigger" :disabled="sidebar.loading" @click="startPlanEdit">调整计划</button>
                  </template>
                </div>
                <div v-if="traceStages.length" class="agent-meta-block">
                  <span class="meta-label">执行轨迹</span>
                  <div class="stage-list"><span v-for="stage in traceStages" :key="stage[0]">{{ stage[0] }} · {{ stage[1] }}</span></div>
                </div>
                <div v-if="sidebar.evaluation && Object.keys(sidebar.evaluation).length" class="quality-row">
                  <span>结构完整 {{ sidebar.evaluation.structuredValid ? '通过' : '待完善' }}</span>
                  <span>证据支持 {{ formatPercent(sidebar.evaluation.evidenceSupportRate) }}</span>
                  <span>Critic {{ sidebar.evaluation.criticPassed ? '通过' : '达到轮次上限' }}</span>
                </div>
                </div>
              </details>
              <p v-if="sidebar.followUpNotice" class="follow-up-notice" role="status">{{ sidebar.followUpNotice }}</p>
              <div class="follow-up-box">
                <textarea
                    v-model="sidebar.followUp"
                    aria-label="基于视频继续追问"
                    maxlength="500"
                    placeholder="基于视频继续追问...（Ctrl / ⌘ + Enter 发送）"
                    @keydown.ctrl.enter.prevent="submitFollowUp"
                    @keydown.meta.enter.prevent="submitFollowUp"
                ></textarea>
                <button :disabled="sidebar.loading || sidebar.followUpLoading || !sidebar.followUp.trim()" @click="submitFollowUp">
                  {{ sidebar.followUpLoading ? '分析中' : '追问' }}
                </button>
              </div>
              <div class="feedback-row">
                <span>这个结果有帮助吗？</span>
                <button :disabled="sidebar.loading || sidebar.feedbackLoading" :class="{ active: sidebar.feedback === 1 }" :aria-pressed="sidebar.feedback === 1" @click="sendFeedback(1)" title="有帮助">赞</button>
                <button :disabled="sidebar.loading || sidebar.feedbackLoading" :class="{ active: sidebar.feedback === -1 }" :aria-pressed="sidebar.feedback === -1" @click="sendFeedback(-1)" title="需改进">踩</button>
              </div>
            </div>
            <div v-else class="text-content">
              <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
              <template v-if="sidebar.content">
                <div class="result-actions">
                  <button type="button" @click="copyResult">复制全文</button>
                  <button type="button" @click="downloadResult">导出文本</button>
                </div>
                <p class="text-meta">{{ transcriptMeta }}</p>
                <pre>{{ sidebar.content }}</pre>
              </template>
              <p v-else-if="!sidebar.error" class="text-meta">这个视频还没有可展示的转写文本。</p>
            </div>
          </div>
        </div>
      </div>

      <transition name="auth-modal">
        <div v-if="showAuthModal" class="auth-backdrop" data-motion-pure="true" @click.self="closeAuthModal">
          <div
              ref="authPanel"
              class="auth-panel"
              role="dialog"
              aria-modal="true"
              aria-labelledby="auth-title"
              @keydown="trapAuthFocus"
          >
            <div class="auth-header">
              <h2 id="auth-title" class="auth-title">{{ authMode === 'login' ? '用户登录' : '新用户注册' }}</h2>
              <button class="close-btn" @click="closeAuthModal" aria-label="关闭登录窗口">×</button>
            </div>
            <form class="auth-body" @submit.prevent="handleAuth">
              <div class="input-group">
                <label for="auth-username">用户名</label>
                <input id="auth-username" v-model="authForm.username" type="text" placeholder="输入账号" autocomplete="username" autofocus />
              </div>
              <div class="input-group">
                <label for="auth-password">密码</label>
                <input id="auth-password" v-model="authForm.password" type="password" placeholder="输入密码" :autocomplete="authMode === 'login' ? 'current-password' : 'new-password'" />
              </div>
              <div class="input-group" v-if="authMode === 'register'">
                <label for="auth-nickname">昵称</label>
                <input id="auth-nickname" v-model="authForm.nickname" type="text" placeholder="设置一个好听的名字" autocomplete="nickname" />
              </div>
              <div class="auth-action">
                <button type="submit" class="cyber-btn" :disabled="authLoading">
                  <span v-if="!authLoading">{{ authMode === 'login' ? '立即登录' : '提交注册' }}</span>
                  <span v-else>请求处理中...</span>
                </button>
              </div>
              <div class="auth-toggle">
                <span class="toggle-text">{{ authMode === 'login' ? '没有账号?' : '已有账号?' }}</span>
                <button type="button" class="toggle-link" :disabled="authLoading" @click="switchAuthMode()">{{ authMode === 'login' ? '去注册' : '去登录' }}</button>
              </div>
              <p
                  v-if="authMessage"
                  class="auth-msg"
                  :class="{'error': authError}"
                  :role="authError ? 'alert' : 'status'"
                  aria-live="polite"
              >{{ authMessage }}</p>
            </form>
          </div>
        </div>
      </transition>
    </main>
  </div>
</template>

<script setup>
import { computed, nextTick, ref, watch, onMounted, onBeforeUnmount, onUnmounted } from 'vue'
import { API_BASE, apiRequest, captureAuthSession, clearAuthToken, hasAuthToken, setAuthToken } from './api'
import { createImportJournal, sourceSummaryText } from './sharedContracts.js'
import { DEMO_ITEM } from './demoData'
import { createTaskStreams } from './taskEvents'
import { useAnalysisWorkspace } from './useAnalysisWorkspace'
import { useMediaIntake } from './useMediaIntake'
import { downloadMediaAudio, saveMediaBlob } from './mediaDownload'
import { mountFrameReadMotion } from './motionEffects'
import MediaIntakePanel from './components/MediaIntakePanel.vue'

// --- 变量定义 ---
const DEMO_MODE = new URLSearchParams(window.location.search).has('demo')
const MESSAGE_TIMEOUT_MS = 4000
const importClues = ref([])
const importClueWarning = ref('')
const reviewingImport = ref(null)
const importCandidates = ref([])
const candidateId = ref('')
const candidateSource = ref(null)
const sourceOverview = ref(null)
const sourceBusy = ref(false)
let sourceRequestVersion = 0
let sourceOverviewMediaId = null
const unavailableMedia = new Set()
let downloadLifetime = new AbortController()
let importJournal = null
let importReviewVersion = 0
const clueStorage = {
  get: async key => JSON.parse(localStorage.getItem(key) || '[]'),
  set: async (key, value) => localStorage.setItem(key, JSON.stringify(value)),
  remove: async key => localStorage.removeItem(key)
}
const message = ref('')
const messageIsError = ref(false)
const list = ref([])
const listLoading = ref(false)
const listError = ref('')
let listRequestVersion = 0
let authRequestVersion = 0
const searchQuery = ref('')
const videoPlayer = ref(null)
const sidebarPanel = ref(null)
const sidebarBody = ref(null)
const authPanel = ref(null)
const motionCanvas = ref(null)
let motionController = null
const deletingId = ref(null)
const isOffline = ref(typeof navigator !== 'undefined' && navigator.onLine === false)
const activeTasks = ref([])
const elapsedSeconds = ref(0)
const visibleList = computed(() => {
  const query = searchQuery.value.trim().toLocaleLowerCase()
  if (!query) return list.value
  return list.value.filter(item => item.filename?.toLocaleLowerCase().includes(query))
})
const isDragOver = ref(false)
const currentUser = ref(null)
const showAuthModal = ref(false)
const authMode = ref('login')
const authLoading = ref(false)
const authMessage = ref('')
const authError = ref(false)
const authForm = ref({ username: '', password: '', nickname: '' })
const SESSION_WORKSPACE_KEY = 'frameread:workspace:v1'
const workspaceStorage = {
  userId: () => currentUser.value?.id ?? null,
  load: () => {
    try {
      const value = JSON.parse(sessionStorage.getItem(SESSION_WORKSPACE_KEY) || 'null')
      if (!value || typeof value !== 'object') return null
      if (!value.mediaId || !value.goal || !value.analysisMode) return null
      if (value.backend && value.backend !== API_BASE) {
        sessionStorage.removeItem(SESSION_WORKSPACE_KEY)
        return null
      }
      return value
    } catch {
      return null
    }
  },
  save: value => sessionStorage.setItem(SESSION_WORKSPACE_KEY, JSON.stringify({ ...value, backend: API_BASE })),
  clear: () => sessionStorage.removeItem(SESSION_WORKSPACE_KEY)
}
const taskStreams = createTaskStreams({
  onActiveChange: tasks => { activeTasks.value = tasks }
})
let dragDepth = 0
let messageTimer = null
let elapsedTimer = null
let focusBeforeAuth = null
let focusBeforeSidebar = null

// --- 状态展示 ---
const activeTaskOf = mediaId => activeTasks.value.find(task => String(task.id) === String(mediaId))

const systemStatusText = computed(() => {
  if (isOffline.value) return '网络已断开'
  if (uploading.value) {
    return uploadProgress.value.percent !== null
      ? `上传 ${uploadProgress.value.percent}%`
      : '处理中'
  }
  if (activeTasks.value.length) return `后台任务 ${activeTasks.value.length}`
  return '系统就绪'
})

const cardStatusClass = item => {
  if (activeTaskOf(item.id)) return 'processing'
  return mediaStatusClass(item.status)
}
const cardStatusLabel = item => {
  const task = activeTaskOf(item.id)
  if (task) return task.type === 'ai' ? 'ANALYZING' : 'TRANSCRIBING'
  return mediaStatusLabel(item.status)
}
const cardStatusTitle = item => {
  const task = activeTaskOf(item.id)
  if (!task) return null
  return task.type === 'ai'
    ? 'AI 分析正在后台执行，完成后会提示你'
    : '文字提取正在后台执行，完成后会提示你'
}
const actionTitle = (item, label) => item.status === 'COMPLETED'
  ? null
  : `视频尚未处理完成，暂时无法${label}`

const elapsedLabel = computed(() => {
  const total = elapsedSeconds.value
  if (total < 1) return ''
  const minutes = String(Math.floor(total / 60)).padStart(2, '0')
  return `${minutes}:${String(total % 60).padStart(2, '0')}`
})

const loadingHeadline = computed(() => {
  const fallback = sidebar.value.type === 'ai'
    ? 'Agent 正在分析视频证据'
    : '正在识别视频语音'
  const headline = sidebar.value.statusMessage || fallback
  // 用“已等待”而不是“已运行”：接管历史任务时计时是从打开面板算起的。
  return elapsedLabel.value ? `${headline} · 已等待 ${elapsedLabel.value}` : headline
})
const dispatchDeadlineLabel = computed(() => {
  const deadline = Date.parse(sidebar.value.dispatchDeadline)
  return Number.isFinite(deadline) ? new Date(deadline).toLocaleTimeString() : ''
})

const transcriptMeta = computed(() => {
  const length = sidebar.value.content?.length || 0
  if (!length) return ''
  return `共 ${length.toLocaleString('zh-CN')} 字`
})

const resumeHint = computed(() => {
  const target = resumableFile.value
  if (!target) return ''
  const { done, total } = resumableChunks.value
  const progress = total ? `已完成 ${Math.round((done / total) * 100)}%` : '已保留上传进度'
  return `${target.name} ${progress}，可继续未完成的上传`
})

// --- 核心业务逻辑 ---

const handleDragEnter = () => {
  dragDepth += 1
  isDragOver.value = true
}

// 拖过子元素也会触发 dragleave，用进出计数避免提示文案反复闪烁。
const handleDragLeave = () => {
  dragDepth = Math.max(0, dragDepth - 1)
  if (!dragDepth) isDragOver.value = false
}

const resetDragState = () => {
  dragDepth = 0
  isDragOver.value = false
}

const handleFileChange = async (e) => {
  const selected = e.target.files
  await startUpload(selected?.[0], Math.max(0, (selected?.length || 0) - 1))
  e.target.value = ''
}

const handleDrop = async (e) => {
  resetDragState()
  const dropped = e.dataTransfer?.files
  if (!dropped?.length) return
  await startUpload(dropped[0], dropped.length - 1)
}

const refreshImportClues = async journal => {
  const result = await journal.list()
  if (journal !== importJournal) return
  importClues.value = result.records
  importClueWarning.value = result.discarded ? '部分本地线索已过期、被淘汰或无法保存；这不代表服务端导入失败。' :
    result.sessionOnly ? '当前线索仅保留在本次会话。' : ''
}

const loadImportClues = async () => {
  const journal = createImportJournal(clueStorage, API_BASE || window.location.origin, currentUser.value?.id)
  importJournal = journal
  await refreshImportClues(journal)
  return journal
}

const dismissImport = async clue => {
  const journal = importJournal
  if (!journal) return
  await journal.remove(clue.id)
  if (reviewingImport.value?.id === clue.id) {
    importReviewVersion += 1
    reviewingImport.value = null
    candidateSource.value = null
    sourceBusy.value = false
  }
  await refreshImportClues(journal)
}

const reviewImport = async clue => {
  const current = captureAuthSession()
  const review = ++importReviewVersion
  sourceBusy.value = true
  reviewingImport.value = clue
  candidateId.value = ''
  candidateSource.value = null
  const media = await fetchList({ notify: true })
  if (!current() || review !== importReviewVersion) return
  sourceBusy.value = false
  importCandidates.value = media || []
}

const readMediaSource = async id => {
  const response = await apiRequest(`/media/source?id=${encodeURIComponent(id)}`)
  if (!response.ok) {
    const error = new Error(await response.text())
    error.status = response.status
    throw error
  }
  return response.json()
}

const inspectCandidate = async () => {
  if (!candidateId.value || sourceBusy.value) return
  const id = candidateId.value
  const current = captureAuthSession()
  const review = importReviewVersion
  sourceBusy.value = true
  candidateSource.value = null
  try {
    const source = await readMediaSource(id)
    if (current() && review === importReviewVersion && candidateId.value === id) candidateSource.value = source
  } catch (error) {
    if (!current() || review !== importReviewVersion) return
    candidateId.value = ''
    showMsg(error.message || '候选已删除或无权访问，已停止本次核对', true)
  } finally { if (current() && review === importReviewVersion) sourceBusy.value = false }
}

const confirmImportCandidate = async () => {
  if (!candidateSource.value || sourceBusy.value || !reviewingImport.value) return
  const id = candidateId.value
  const clue = reviewingImport.value
  const journal = importJournal
  const current = captureAuthSession()
  const review = importReviewVersion
  sourceBusy.value = true
  try {
    await readMediaSource(id)
    if (!current() || review !== importReviewVersion) return
    const item = importCandidates.value.find(value => String(value.id) === id)
    if (!item) throw new Error('候选已不可用，请重新核对')
    await journal.patch(clue.id, { state: 'SAVED', mediaId: item.id })
    if (!current() || review !== importReviewVersion) return
    await refreshImportClues(journal)
    if (!current() || review !== importReviewVersion) return
    openAgent(item)
    reviewingImport.value = null
    candidateSource.value = null
  } catch (error) {
    if (!current() || review !== importReviewVersion) return
    candidateSource.value = null
    candidateId.value = ''
    showMsg(error.message || '候选已不可用，已停止本次核对', true)
  } finally { if (current() && review === importReviewVersion) sourceBusy.value = false }
}

const showMediaSource = async item => {
  const session = captureAuthSession()
  const requestVersion = ++sourceRequestVersion
  const current = () => session() && requestVersion === sourceRequestVersion && !unavailableMedia.has(String(item.id))
  sourceOverviewMediaId = item.id
  sourceOverview.value = null
  try {
    const source = await readMediaSource(item.id)
    if (current()) sourceOverview.value = source
  } catch (error) { if (current()) showMsg(error.message || '来源读取失败', true) }
}

/** 成功提示自动消失；错误提示保留到用户点掉，避免关键失败原因 4 秒后就没了。 */
const showMsg = (msg, isError = false) => {
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = msg
  messageIsError.value = isError
  if (isError) return
  messageTimer = setTimeout(() => {
    if (message.value !== msg) return
    message.value = ''
    messageIsError.value = false
  }, MESSAGE_TIMEOUT_MS)
}

const dismissMessage = () => {
  if (!messageIsError.value) return
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = ''
  messageIsError.value = false
}

const fetchList = async ({ notify = false } = {}) => {
  const requestVersion = ++listRequestVersion
  const isCurrentSession = captureAuthSession()
  const isCurrentRequest = () => requestVersion === listRequestVersion && isCurrentSession()
  if (DEMO_MODE) return list.value
  if (!currentUser.value) {
    list.value = []
    return list.value
  }
  listLoading.value = true
  listError.value = ''
  try {
    // 带时间戳绕开浏览器缓存，避免删除/新增之后列表还是旧的。
    const res = await apiRequest(`/media/list?_t=${Date.now()}`)
    if (res.status === 401) return null
    if (!res.ok) throw new Error('加载视频列表失败')
    const media = await res.json()
    if (!isCurrentRequest()) return null
    list.value = media.filter(item => !unavailableMedia.has(String(item.id)))
  } catch (error) {
    if (!isCurrentRequest()) return null
    console.error(error)
    listError.value = '视频资料库加载失败，请稍后重试'
    if (notify) showMsg('视频资料库加载失败，请稍后刷新', true)
    return null
  } finally {
    if (isCurrentRequest()) listLoading.value = false
  }
  return list.value
}

const mediaStatusClass = status => ['COMPLETED', 'PROCESSING', 'FAILED'].includes(status)
  ? status.toLowerCase()
  : 'unknown'
const mediaStatusLabel = status => ({
  COMPLETED: 'READY',
  PROCESSING: 'PROCESSING',
  FAILED: 'FAILED'
})[status] || 'PENDING'

const {
  sidebar,
  goalPresets,
  analysisModes,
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
  captureSelection,
  formatPercent
} = useAnalysisWorkspace({
  demoMode: DEMO_MODE,
  taskStreams,
  showMessage: showMsg,
  refreshMediaList: fetchList,
  findMediaItem: id => list.value.find(item => item.id === id),
  onAnswerAppended: () => scrollToLatestAnswer(),
  workspacePersistence: workspaceStorage,
  onMediaUnavailable: id => clearUnavailableMedia(id)
})

const intake = useMediaIntake({
  demoMode: DEMO_MODE,
  userId: () => currentUser.value?.id,
  showMessage: showMsg,
  requestLogin: () => openAuthModal(),
  refreshMediaList: fetchList,
  getImportJournal: () => importJournal || loadImportClues(),
  refreshImportClues,
  openMedia: openAgent,
  captureNavigation: captureSelection
})
const { videoUrl, uploading, uploadProgress, uploadAbort, resumableFile, resumableChunks, savedMedia,
  startUpload, handleUrlUpload, cancelUpload, resumeUpload, discardResumableUpload } = intake

const restoreWorkspaceSelection = async mediaItems => {
  if (mediaItems === null) return
  const saved = workspaceStorage.load()
  const userId = currentUser.value?.id
  if (!saved || String(saved.userId) !== String(userId)) {
    if (saved) workspaceStorage.clear()
    return
  }
  const item = (mediaItems || list.value).find(value => String(value.id) === String(saved.mediaId))
  if (!item) {
    workspaceStorage.clear()
    return
  }
  await openAgent(item, {
    preferredScope: { goal: saved.goal, mode: saved.analysisMode }
  })
}

const scopeOptionValue = scope => `${scope.mode}:${scope.goal}`
const scopeOptionLabel = scope => {
  const mode = analysisModes.find(option => option.value === scope.mode)?.title || scope.mode
  const state = { QUEUED: '待处理', PROCESSING: '进行中', COMPLETED: '已完成', FAILED: '失败' }[scope.state]
  return [mode, scope.goal, state].filter(Boolean).join(' · ')
}
const selectedAnalysisScope = computed({
  get: () => sidebar.value.mode === 'result'
    ? scopeOptionValue({ mode: sidebar.value.analysisMode, goal: sidebar.value.goal })
    : '',
  set: value => {
    const scope = sidebar.value.analysisScopes.find(item => scopeOptionValue(item) === value)
    if (scope) openAnalysisScope(scope)
  }
})

/** 追问的答案在独立问答区末尾，主动滚过去，否则用户会以为“点了没反应”。 */
const scrollToLatestAnswer = async () => {
  await nextTick()
  const answers = sidebarBody.value?.querySelectorAll('.follow-up-entry')
  const anchor = answers?.[answers.length - 1]
  anchor?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

const seekVideo = seconds => {
  if (!Number.isFinite(seconds)) return
  const player = videoPlayer.value
  if (!player) {
    if (sidebar.value.playbackError) {
      showMsg('原视频加载失败，无法跳转，可先点“重新加载”', true)
    } else if (sidebar.value.playbackLoading) {
      showMsg('原视频还在载入，稍等一下再点这个时间戳')
    } else {
      showMsg('这个视频暂时没有可播放的原片，无法跳转', true)
    }
    return
  }
  if (player.readyState === 0) {
    const isCurrent = captureSelection()
    player.addEventListener('loadedmetadata', () => {
      if (isCurrent() && sidebar.value.visible && videoPlayer.value === player) seekVideo(seconds)
    }, { once: true })
    return
  }
  const duration = player.duration
  const maxTime = Number.isFinite(duration) ? Math.max(0, duration - 0.1) : Number.MAX_SAFE_INTEGER
  player.currentTime = Math.min(Math.max(0, seconds), maxTime)
  player.play().catch(() => {})
  player.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
}

const seekEvidence = event => {
  const link = event.target.closest('a[href^="#video-t="]')
  if (!link) return
  event.preventDefault()
  seekVideo(Number(link.getAttribute('href').split('=')[1]))
}

const seekToEvidence = timestampMs => seekVideo(Number(timestampMs) / 1000)
const evidenceSourceText = hit => {
  const source = ({ ASR: '语音转写', OCR: '画面文字', 'ASR+OCR': '语音转写与画面文字',
    PLATFORM_SUBTITLE: '平台字幕', 'PLATFORM_SUBTITLE+OCR': '平台字幕与画面文字',
    LEGACY_UNKNOWN: '历史来源未确认' })[hit?.source] || '视频证据'
  const precision = ({ CUE: '字幕区间', FRAGMENT: '转写分片区间', SEGMENT: '片段区间',
    FRAME_PTS: '帧时间点', WORD: '词级时间', UNKNOWN: '时间精度未确认' })[hit?.precision]
  return [source, precision].filter(Boolean).join(' · ')
}
const evidenceRetrievalModeText = mode => ({
  HYBRID: '向量与关键词混合检索',
  QDRANT_HYBRID: '向量与关键词混合检索',
  LOCAL_VECTOR: '本地向量检索',
  KEYWORD: '同源关键词/OCR 降级',
  LOCAL_KEYWORD: '同源关键词/OCR 降级',
  EMPTY: '没有匹配证据',
  LEGACY: '兼容检索结果',
  DEMO: '演示检索',
  UNKNOWN: '检索状态未知'
}[mode] || (mode ? '检索状态未知' : ''))
const evidenceWarningText = warnings => warnings.map(warning => ({
  VECTOR_UNAVAILABLE: '向量服务不可用，已使用同源降级',
  EMBEDDING_UNAVAILABLE: 'Embedding 不可用，已使用同源降级',
  LOCAL_FALLBACK: '已使用本地同源材料',
  VECTOR_NOT_READY: '向量索引尚未就绪，已使用本地材料',
  RERANK_UNAVAILABLE: '语义匹配暂不可用，已返回关键词匹配',
  NO_MATCH: '未达到证据匹配条件'
}[warning] || '部分检索能力暂不可用')).join('；')
const formatEvidenceTime = timestampMs => {
  const seconds = Math.max(0, Math.floor(Number(timestampMs) / 1000))
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const time = `${String(minutes).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
  return hours ? `${String(hours).padStart(2, '0')}:${time}` : time
}

/** Clipboard API 在非 HTTPS 环境不可用，这里保留一条降级路径，避免“复制失败”变成死路。 */
const copyToClipboard = async text => {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    // 继续走下面的降级方案。
  }
  try {
    const scratch = document.createElement('textarea')
    scratch.value = text
    scratch.setAttribute('readonly', '')
    scratch.style.position = 'fixed'
    scratch.style.top = '0'
    scratch.style.opacity = '0'
    document.body.appendChild(scratch)
    scratch.select()
    const copied = document.execCommand('copy')
    document.body.removeChild(scratch)
    return copied
  } catch {
    return false
  }
}

const copyResult = async () => {
  const content = sidebar.value.content
  if (!content) {
    showMsg('还没有可复制的内容', true)
    return
  }
  const label = sidebar.value.type === 'ai' ? '分析结果' : '转写全文'
  if (await copyToClipboard(content)) showMsg(`${label}已复制`)
  else showMsg('复制失败，请手动选中内容后复制', true)
}

const resultFileBaseName = () => {
  const title = sidebar.value.title || ''
  const raw = title.split(' · ').slice(1).join(' · ') || title
  const cleaned = raw.replace(/\.[^/.]+$/, '').replace(/[\\/:*?"<>|]/g, '_').trim()
  return cleaned || (sidebar.value.type === 'ai' ? 'analysis' : 'transcript')
}

const downloadResult = () => {
  const content = sidebar.value.content
  if (!content) {
    showMsg('还没有可导出的内容', true)
    return
  }
  const isMarkdown = sidebar.value.type === 'ai'
  const blob = new Blob([content], {
    type: isMarkdown ? 'text/markdown;charset=utf-8' : 'text/plain;charset=utf-8'
  })
  const filename = `${resultFileBaseName()}.${isMarkdown ? 'md' : 'txt'}`
  saveMediaBlob(blob, filename)
  showMsg(`已导出 ${filename}`)
}

const clearUnavailableMedia = async id => {
  const isCurrentSession = captureAuthSession()
  unavailableMedia.add(String(id))
  list.value = list.value.filter(item => String(item.id) !== String(id))
  discardMediaWorkspace(id)
  intake.discardMedia(id)
  if (String(sourceOverviewMediaId) === String(id)) {
    sourceRequestVersion += 1
    sourceOverview.value = null
  }
  importCandidates.value = importCandidates.value.filter(value => String(value.id) !== String(id))
  if (String(candidateId.value) === String(id)) {
    importReviewVersion += 1
    candidateId.value = ''
    candidateSource.value = null
    sourceBusy.value = false
  }
  const journal = importJournal
  if (!journal) return
  const { records } = await journal.list()
  if (!isCurrentSession() || journal !== importJournal) return
  for (const clue of records.filter(value => String(value.mediaId) === String(id))) {
    await journal.remove(clue.id)
    if (!isCurrentSession() || journal !== importJournal) return
  }
  await refreshImportClues(journal)
}

const deleteItem = async (item) => {
  if (DEMO_MODE) {
    list.value = list.value.filter(i => i.id !== item.id)
    discardMediaWorkspace(item.id)
    showMsg('演示任务已移除')
    return
  }
  if (deletingId.value) return
  const runningTask = activeTaskOf(item.id)
  const warning = runningTask
    ? '\n\n注意：该视频还有任务正在后台执行，删除后这次的结果会丢失。'
    : ''
  if (!confirm(`确认要永久删除 "${item.filename}" 吗？${warning}`)) return
  deletingId.value = item.id
  const isCurrentSession = captureAuthSession()
  try {
    const res = await apiRequest(`/media/delete?id=${item.id}`, { method: 'DELETE' })
    const text = await res.text()
    if (!isCurrentSession()) return
    if (res.ok) {
      showMsg(`已删除 ${item.filename}`)
      await clearUnavailableMedia(item.id)
    } else {
      showMsg('❌ ' + text, true)
    }
  } catch (e) {
    if (!isCurrentSession()) return
    showMsg('❌ 删除请求失败', true)
  } finally {
    if (isCurrentSession()) deletingId.value = null
  }
}

const formatTime = (timeStr) => {
  if (!timeStr) return '--'
  const date = new Date(timeStr)
  if (Number.isNaN(date.getTime())) return '--'
  return `${date.getMonth() + 1}/${date.getDate()} ${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
}

const downloadAudio = async (item) => {
  if (DEMO_MODE) {
    showMsg(`演示模式：${item.filename} 音频已准备`)
    return
  }
  const isCurrentSession = captureAuthSession()
  const signal = downloadLifetime.signal
  try {
    showMsg('正在转码并下载...')
    const saved = await downloadMediaAudio(item, {
      isCurrentSession, signal, isAvailable: id => !unavailableMedia.has(String(id))
    })
    if (saved && isCurrentSession() && !signal.aborted) showMsg('✅ 下载完成')
  } catch (e) {
    if (isCurrentSession() && !signal.aborted && !unavailableMedia.has(String(item.id))) {
      showMsg('音频下载失败：' + (e?.message || '请稍后重试'), true)
    }
  }
}

const restoreFocus = element => {
  if (element?.isConnected && typeof element.focus === 'function') element.focus()
}

const openAuthModal = () => {
  if (showAuthModal.value) return
  focusBeforeAuth = document.activeElement
  showAuthModal.value = true
  authMessage.value = ''
  authForm.value = { username: '', password: '', nickname: '' }
}
const closeAuthModal = () => {
  authRequestVersion += 1
  authLoading.value = false
  showAuthModal.value = false
  restoreFocus(focusBeforeAuth)
  focusBeforeAuth = null
}
const closeActiveOverlay = () => {
  if (showAuthModal.value) closeAuthModal()
  else if (sidebar.value.visible) closeSidebar()
}
const handleKeydown = event => {
  if (event.key === 'Escape') closeActiveOverlay()
}

/** 弹窗内循环 Tab，键盘用户不会一路跳到被遮住的背景里。 */
const trapAuthFocus = event => {
  trapPanelFocus(event, authPanel.value)
}
const trapPanelFocus = (event, panel) => {
  if (event.key !== 'Tab' || !panel) return
  const focusable = [...panel.querySelectorAll('button, input, textarea, select, a[href], summary, [tabindex]:not([tabindex="-1"])')]
    .filter(element => !element.disabled && element.offsetParent !== null)
  if (!focusable.length) return
  const first = focusable[0]
  const last = focusable[focusable.length - 1]
  const active = document.activeElement
  if (event.shiftKey && (active === first || active === panel || !panel.contains(active))) {
    event.preventDefault()
    last.focus()
  } else if (!event.shiftKey && active === last) {
    event.preventDefault()
    first.focus()
  }
}

const switchAuthMode = ({ keepMessage = false } = {}) => {
  authMode.value = authMode.value === 'login' ? 'register' : 'login'
  if (!keepMessage) authMessage.value = ''
}
const handleAuth = async () => {
  if (authLoading.value) return
  if (!authForm.value.username || !authForm.value.password) {
    authMessage.value = '请输入完整的账号和密码'
    authError.value = true
    return
  }
  authLoading.value = true
  authMessage.value = ''
  const requestVersion = ++authRequestVersion
  const mode = authMode.value
  const endpoint = mode === 'login' ? '/user/login' : '/user/register'
  try {
    const res = await apiRequest(endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(authForm.value)
    })
    if (requestVersion !== authRequestVersion) return
    if (!res.ok) {
      const message = await res.text()
      if (requestVersion !== authRequestVersion) return
      authMessage.value = message || `请求失败（HTTP ${res.status}）`
      authError.value = true
      return
    }
    const data = await res.json().catch(() => null)
    if (requestVersion !== authRequestVersion) return
    if (!data?.userInfo) {
      authMessage.value = '服务端返回异常，请稍后重试'
      authError.value = true
      return
    }
    if (mode === 'login') {
      setAuthToken(data.token)
      currentUser.value = data.userInfo
      localStorage.setItem('user', JSON.stringify(data.userInfo))
      const isCurrentLogin = captureAuthSession()
      await loadImportClues()
      if (!isCurrentLogin() || requestVersion !== authRequestVersion) return
      closeAuthModal()
      showMsg(`欢迎回来，${data.userInfo.nickname}`)
      const mediaItems = await fetchList({ notify: true })
      if (!isCurrentLogin()) return
      await restoreWorkspaceSelection(mediaItems)
    } else {
      authMessage.value = '注册成功，账号密码已保留，直接点“立即登录”即可'
      authError.value = false
      switchAuthMode({ keepMessage: true })
    }
  } catch (e) {
    if (requestVersion !== authRequestVersion) return
    console.error(e)
    authMessage.value = e?.message || '网络连接错误'
    authError.value = true
  } finally {
    if (requestVersion === authRequestVersion) authLoading.value = false
  }
}
/** 退出与登录失效走同一套清理，避免两处漏掉不同的字段；响应跨标签页 storage 事件时不反向删除共享存储。 */
const resetSessionState = ({ clearSharedStorage = true } = {}) => {
  sourceRequestVersion += 1
  sourceOverviewMediaId = null
  unavailableMedia.clear()
  downloadLifetime.abort()
  downloadLifetime = new AbortController()
  intake.reset()
  importReviewVersion += 1
  const previousJournal = importJournal
  importJournal = null
  if (clearSharedStorage) {
    previousJournal?.clear()
  }
  importClues.value = []
  importClueWarning.value = ''
  reviewingImport.value = null
  importCandidates.value = []
  candidateId.value = ''
  candidateSource.value = null
  sourceOverview.value = null
  sourceBusy.value = false
  listRequestVersion += 1
  authRequestVersion += 1
  authLoading.value = false
  deletingId.value = null
  listLoading.value = false
  listError.value = ''
  taskStreams.stopAll()
  resetWorkspace()
  currentUser.value = null
  list.value = []
  searchQuery.value = ''
  if (clearSharedStorage) {
    localStorage.removeItem('user')
  }
}

const logout = () => {
  if (hasAuthToken()) {
    apiRequest('/user/logout', { method: 'POST' }).catch(() => {})
  }
  clearAuthToken()
  resetSessionState()
  showMsg('已退出系统')
}

const handleAuthExpired = () => {
  resetSessionState()
  showMsg('登录状态已失效，请重新登录', true)
  openAuthModal()
}

const handleSessionStorage = event => {
  if (event.storageArea && event.storageArea !== localStorage) return
  if (event.key !== null && event.key !== 'authToken' && event.key !== 'user') return
  // 仅清理本标签页内存态，绝不反向改写 localStorage，防止多标签页登录触发互踢风暴。
  const hadSession = Boolean(currentUser.value)
  resetSessionState({ clearSharedStorage: false })
  if (hadSession) {
    showMsg('账号会话已变化，请重新登录后继续核对。', true)
    openAuthModal()
  }
}

const handleOnline = () => {
  isOffline.value = false
  showMsg('网络已恢复，正在同步最新状态')
  if (currentUser.value) fetchList()
}

const handleOffline = () => {
  isOffline.value = true
  showMsg('网络已断开：上传会自动重试，后台任务会在恢复后继续', true)
}

// 上传中误关标签页会白丢已传分片，这里让浏览器先问一句。
const handleBeforeUnload = event => {
  if (!uploading.value) return
  event.preventDefault()
  event.returnValue = ''
}

// 打开弹层时挂上标记类，锁背景滚动的规则只在窄屏生效（见样式里的说明）。
const overlayOpen = computed(() => sidebar.value.visible || showAuthModal.value)
watch(overlayOpen, open => {
  document.body.classList.toggle('overlay-open', open)
})

const releaseVideoPlayer = player => {
  if (!player) return
  player.pause()
  player.removeAttribute('src')
  player.load()
}
watch(videoPlayer, (player, previous) => {
  if (previous !== player) releaseVideoPlayer(previous)
})

watch(() => sidebar.value.visible, async visible => {
  if (visible) {
    focusBeforeSidebar = document.activeElement
    await nextTick()
    sidebarPanel.value?.focus()
    return
  }
  restoreFocus(focusBeforeSidebar)
  focusBeforeSidebar = null
})

// 长任务给一个时间锚点，用户才不会怀疑是不是卡死了。
watch(() => sidebar.value.loading, loading => {
  clearInterval(elapsedTimer)
  elapsedTimer = null
  elapsedSeconds.value = 0
  if (!loading) return
  const startedAt = Date.now()
  elapsedTimer = setInterval(() => {
    elapsedSeconds.value = Math.floor((Date.now() - startedAt) / 1000)
  }, 1000)
})

onMounted(() => {
  motionController = mountFrameReadMotion({ canvas: motionCanvas.value })
  window.addEventListener('auth-expired', handleAuthExpired)
  window.addEventListener('storage', handleSessionStorage)
  window.addEventListener('keydown', handleKeydown)
  window.addEventListener('online', handleOnline)
  window.addEventListener('offline', handleOffline)
  window.addEventListener('beforeunload', handleBeforeUnload)
  if (DEMO_MODE) {
    currentUser.value = { id: 1, nickname: 'Agent Demo' }
    list.value = [DEMO_ITEM]
    openAgent(DEMO_ITEM)
    showDemoResult()
    return
  }
  const savedUser = localStorage.getItem('user')
  if (savedUser && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(savedUser)
    } catch(e) {}
  }
  fetchList({ notify: Boolean(currentUser.value) }).then(restoreWorkspaceSelection)
  if (currentUser.value) loadImportClues()
})
onBeforeUnmount(() => releaseVideoPlayer(videoPlayer.value))
onUnmounted(() => {
  motionController?.destroy()
  motionController = null
  sourceRequestVersion += 1
  downloadLifetime.abort()
  intake.reset()
  listRequestVersion += 1
  authRequestVersion += 1
  resetWorkspace()
  window.removeEventListener('auth-expired', handleAuthExpired)
  window.removeEventListener('storage', handleSessionStorage)
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('online', handleOnline)
  window.removeEventListener('offline', handleOffline)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  clearTimeout(messageTimer)
  clearInterval(elapsedTimer)
  document.body.classList.remove('overlay-open')
  taskStreams.stopAll()
})
</script>

<style>
.source-review { margin-top: 18px; padding: 16px; border: 1px solid var(--border-tech); border-radius: 8px; text-align: left; overflow-wrap: anywhere; }
.source-review p { font-size: 13px; color: var(--text-sub); }
.source-review button, .source-link { padding: 6px 10px; margin: 4px; cursor: pointer; color: var(--text-main); background: var(--bg-card); border: 1px solid var(--border-tech); border-radius: 5px; }
.source-review button:disabled { opacity: 0.45; cursor: default; }
.source-review select { max-width: 100%; padding: 8px; color: var(--text-main); background: var(--bg-card); border: 1px solid var(--border-tech); }
.source-clue { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin: 8px 0; }
.source-clue span { flex: 1 1 180px; }
/* 字体已改为 index.html 里的非阻塞 <link> 加载，此处不再用 @import 阻塞首屏 CSSOM */

:root {
  --bg-deep: #0b0c10;
  --bg-card: #12141a;
  --bg-elevated: #191d26;
  --bg-overlay: rgba(11, 12, 16, 0.88);
  --border-tech: #262a34;
  --border-subtle: rgba(255, 255, 255, 0.08);
  --border-accent: #4d93f8;
  --border-glow: rgba(96, 165, 250, 0.36);
  --accent-deep: #1d4ed8;
  --accent-primary: #3b82f6;
  --accent-hover: #60a5fa;
  --accent-highlight: #93c5fd;
  --accent-ice: #dbeafe;
  --accent-tint: rgba(59, 130, 246, 0.12);
  --text-main: #e8ecf2;
  --text-sub: #8b93a2;
  --text-inverse: #ffffff;
  --success: #93c5fd;
  --success-bg: rgba(59, 130, 246, 0.11);
  --processing: #dbeafe;
  --processing-bg: rgba(96, 165, 250, 0.18);
  --error: #ff4757;
  --error-bg: rgba(255, 71, 87, 0.08);
  --gradient-btn: linear-gradient(125deg, #1d4ed8 0%, #3b82f6 58%, #60a5fa 100%);
  --shadow-float: 0 10px 30px -10px rgba(0, 0, 0, 0.85);
  --shadow-glow-blue: 0 0 24px rgba(59, 130, 246, 0.24);
  --font-brand: 'Literata', Georgia, serif;
  --font-display: 'Archivo', 'Manrope', 'Arial Black', 'Noto Sans SC', sans-serif;
  --font-heading: 'Manrope', 'Noto Sans SC', 'Microsoft YaHei', sans-serif;
  --font-body: 'DM Sans', 'Noto Sans SC', 'Microsoft YaHei', sans-serif;
  --font-mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  /* oil-motion-effect spring.mjs --tokens --format css */
  --spring-snap: linear(0, 0.0543, 0.1756, 0.3201, 0.4626, 0.59, 0.697, 0.7828, 0.8491, 0.8987, 0.9346, 0.9598, 0.977, 0.9883, 1);
  --spring-snap-duration: 229ms;
  --spring-glide: linear(0, 0.0246, 0.0841, 0.1626, 0.2493, 0.3371, 0.4216, 0.5002, 0.5716, 0.6352, 0.6912, 0.7399, 0.7819, 0.8178, 0.8483, 0.8741, 0.8958, 0.9139, 0.9291, 0.9417, 0.9521, 0.9608, 0.9679, 0.9738, 0.9786, 0.9826, 0.9858, 0.9885, 0.9906, 0.9924, 0.9939, 1);
  --spring-glide-duration: 497ms;
  --spring-flow: linear(0, 0.0177, 0.0621, 0.123, 0.1927, 0.2662, 0.3397, 0.4107, 0.4778, 0.54, 0.5969, 0.6483, 0.6943, 0.7353, 0.7714, 0.8032, 0.831, 0.8552, 0.8762, 0.8943, 0.91, 0.9234, 0.935, 0.9448, 0.9533, 0.9605, 0.9666, 0.9718, 0.9762, 0.9799, 0.9831, 0.9858, 0.9881, 0.99, 0.9916, 0.9929, 0.9941, 1);
  --spring-flow-duration: 592ms;
  --spring-pop: linear(0, 0.0424, 0.1461, 0.2814, 0.4268, 0.5671, 0.6931, 0.7997, 0.8852, 0.9501, 0.9965, 1.027, 1.0449, 1.0529, 1.054, 1.0504, 1.0441, 1.0365, 1.0286, 1.0212, 1.0147, 1.0092, 1);
  --spring-pop-duration: 351ms;
  --ease-out: cubic-bezier(0.23, 1, 0.32, 1);
  --ease-in-out: cubic-bezier(0.77, 0, 0.175, 1);
  --ease-exit: cubic-bezier(0.55, 0, 1, 0.45);
}

* { box-sizing: border-box; margin: 0; padding: 0; }

html, body, #app {
  margin: 0 !important; padding: 0 !important; width: 100vw !important;
  max-width: 100vw !important; min-height: 100vh !important;
  overflow-x: hidden; background-color: var(--bg-deep);
}

.app-stage { position: relative; z-index: 1; width: 100%; min-height: 100vh; color: var(--text-main); font-family: var(--font-body); }

.ambient-noise { position: fixed; top: 0; left: 0; width: 100%; height: 100%; background-image: url("data:image/svg+xml,%3Csvg viewBox='0 0 200 200' xmlns='http://www.w3.org/2000/svg'%3E%3Cfilter id='noiseFilter'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='0.65' numOctaves='3' stitchTiles='stitch'/%3E%3C/filter%3E%3Crect width='100%25' height='100%25' filter='url(%23noiseFilter)' opacity='0.05'/%3E%3C/svg%3E"); pointer-events: none; z-index: -1; }
.ambient-glow { position: fixed; top: -20%; left: 20%; width: 60vw; height: 60vh; background: radial-gradient(circle at 50% 0%, rgba(96, 165, 250, 0.13) 0%, rgba(29, 78, 216, 0.06) 45%, rgba(11, 12, 16, 0) 70%); pointer-events: none; z-index: -2; }
.frame-dust-canvas { position: fixed; inset: 0; width: 100%; height: 100%; pointer-events: none; z-index: 45; }

/* 导航 */
.navbar { position: sticky; top: 0; z-index: 100; width: 100%; padding: 1.2rem 0; background: rgba(11, 12, 16, 0.85); backdrop-filter: blur(12px); border-bottom: 1px solid var(--border-tech); }
.nav-content { max-width: 1400px; margin: 0 auto; padding: 0 2rem; display: flex; justify-content: space-between; align-items: center; }
.brand { display: flex; align-items: baseline; gap: 2px; }
.brand-do { font-family: var(--font-brand); font-size: 1.8rem; font-weight: 700; letter-spacing: -0.02em; color: var(--accent-highlight); background: linear-gradient(120deg, #dbeafe 0%, #93c5fd 46%, #3b82f6 100%); -webkit-background-clip: text; background-clip: text; -webkit-text-fill-color: transparent; filter: drop-shadow(0 0 12px rgba(59, 130, 246, 0.28)); }
.brand-video { font-family: var(--font-brand); font-size: 1.8rem; font-weight: 500; color: var(--text-main); letter-spacing: -0.02em; }
.beta-badge { font-family: var(--font-heading); font-size: 0.75rem; font-weight: 600; background: linear-gradient(125deg, #1d4ed8 0%, #3b82f6 100%); color: var(--text-inverse); padding: 2px 7px; border-radius: 4px; margin-left: 8px; transform: translateY(-4px); box-shadow: 0 0 8px rgba(59, 130, 246, 0.4); letter-spacing: 0.04em; }

.nav-controls { display: flex; align-items: center; gap: 15px; }
.auth-btn { background: rgba(25, 29, 38, 0.6); border: 1px solid var(--border-tech); color: var(--accent-highlight); padding: 6px 16px; border-radius: 4px; font-family: var(--font-body); font-weight: 500; cursor: pointer; display: flex; align-items: center; gap: 8px; font-size: 0.85rem; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), background-color 180ms var(--ease-out), border-color 180ms var(--ease-out), color 180ms var(--ease-out), box-shadow 180ms var(--ease-out); }
.auth-btn:hover { background: rgba(59, 130, 246, 0.12); border-color: var(--border-accent); color: var(--text-inverse); box-shadow: 0 0 12px rgba(59, 130, 246, 0.28); }
.auth-btn:active { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
.user-profile { display: flex; align-items: center; gap: 10px; font-family: var(--font-mono); font-size: 0.9rem; color: var(--text-main); }
.user-name { color: var(--accent-highlight); }
.logout-btn { background: none; border: none; color: var(--text-sub); cursor: pointer; padding: 4px; display: flex; align-items: center; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), color 180ms var(--ease-out); }
.logout-btn:hover { color: var(--error); }
.logout-btn:active { transform: scale(0.94); transition: transform 100ms var(--ease-out); }

.status-pill { display: flex; align-items: center; gap: 8px; background: var(--bg-card); padding: 6px 12px; border-radius: 4px; border: 1px solid var(--border-tech); font-size: 0.8rem; color: var(--text-sub); font-variant-numeric: tabular-nums; }
.status-dot { width: 6px; height: 6px; background: var(--accent-highlight); border-radius: 50%; }
.status-pill.is-active .status-dot { animation: pulse-blue 1.5s infinite alternate; }

/* Hero */
.main-container { max-width: 1200px; margin: 0 auto; padding: 3.6rem 2rem 4rem; }
.hero-section { text-align: center; margin-bottom: 5.2rem; animation: slideUpFade 420ms var(--ease-out) both; }
.slogan-main {
  font-family: var(--font-display);
  font-size: clamp(2.15rem, 5.1vw, 4.55rem);
  font-weight: 800;
  font-stretch: 120%;
  line-height: 1.06;
  letter-spacing: 0.015em;
  margin-bottom: 0.7rem;
  text-shadow: 0 0 26px rgba(96, 165, 250, 0.24);
  color: var(--text-main);
}
.slogan-sub { font-family: var(--font-body); font-size: 1.1rem; color: var(--text-sub); letter-spacing: 0; line-height: 1.6; margin-bottom: 2.9rem; }

/* === 混合动效：局部冰蓝表面柔光 + 四角取景折角锁定 === */
.motion-surface { position: relative; }
.motion-surface::before {
  content: ""; position: absolute; inset: 0; border-radius: inherit; pointer-events: none; z-index: 4;
  opacity: var(--gl-on, 0);
  background: radial-gradient(240px circle at var(--gx, 50%) var(--gy, 50%), rgba(147, 197, 253, 0.11), rgba(59, 130, 246, 0.035) 45%, transparent 72%);
  transition: opacity 200ms var(--ease-out);
}
.corner-bracket {
  position: absolute; width: 11px; height: 11px; pointer-events: none; z-index: 16;
  opacity: 0; border-color: rgba(147, 197, 253, 0.85); border-style: solid; border-width: 0;
  transition: opacity 180ms var(--ease-out), transform var(--spring-snap-duration) var(--spring-snap);
}
.cb-tl { top: 8px; left: 8px; border-top-width: 1.5px; border-left-width: 1.5px; transform: translate(-3px, -3px); }
.cb-tr { top: 8px; right: 8px; border-top-width: 1.5px; border-right-width: 1.5px; transform: translate(3px, -3px); }
.cb-bl { bottom: 8px; left: 8px; border-bottom-width: 1.5px; border-left-width: 1.5px; transform: translate(-3px, 3px); }
.cb-br { bottom: 8px; right: 8px; border-bottom-width: 1.5px; border-right-width: 1.5px; transform: translate(3px, 3px); }
.motion-surface:hover .corner-bracket { opacity: 1; transform: translate(0, 0); }

/* === [START] 核心重构：Upload Wrapper (Physical Skew) === */
.upload-wrapper { max-width: 800px; margin: 0 auto; perspective: 1000px; animation: slideUpFade 460ms 80ms var(--spring-glide) both; }

.upload-magnet {
  position: relative; height: 300px;
  background: var(--bg-card);
  border-radius: 16px;
  box-shadow: var(--shadow-float);
  border: 2px solid var(--border-tech);
  overflow: hidden; /* 必须隐藏溢出 */
  transform: translateY(0);
  transition: transform var(--spring-snap-duration) var(--spring-snap), border-color 200ms var(--ease-out), box-shadow 220ms var(--ease-out);
}
.upload-magnet:hover { border-color: var(--border-accent); box-shadow: var(--shadow-float), var(--shadow-glow-blue); transform: translateY(-3px); }

/* 容器布局 */
.split-container {
  display: flex; height: 100%; width: 100%;
  position: relative; overflow: hidden;
}

/* 斜切中缝光流（纵坐标随光标 --seam-y 联动） */
.seam-beam {
  position: absolute; top: -16px; bottom: -16px; left: 50%; width: 2px;
  transform: translateX(-50%) skewX(-10deg);
  background: rgba(96, 165, 250, 0.48);
  pointer-events: none; z-index: 15; overflow: hidden;
}
.seam-beam::after {
  content: ""; position: absolute; left: -1px; right: -1px; height: 120px; top: 0;
  transform: translateY(calc(var(--seam-y, 150px) - 60px));
  background: linear-gradient(180deg, transparent 0%, rgba(219, 234, 254, 0.95) 50%, transparent 100%);
  opacity: var(--gl-on, 0);
  transition: opacity 180ms var(--ease-out);
}

/* 左右面板 (物理倾斜) */
.skew-pane {
  flex: 1; height: 100%; position: relative; cursor: pointer;
  background: rgba(11, 12, 16, 0.5); /* 默认深色底 */
  transition: background-color 220ms var(--ease-out), opacity 220ms var(--ease-out), filter 220ms var(--ease-out);
  display: flex; align-items: center; justify-content: center;
  z-index: 1;
  /* 核心：直接对容器进行 skew，而不是 clip-path */
  transform: skewX(-10deg);
}

/* 增加左右面板的宽度，确保覆盖边缘 */
.pane-local { margin-left: -20px; padding-right: 20px; }
.pane-url { margin-right: -20px; padding-left: 20px; }

/* 鼠标悬停逻辑：只改变背景色，不加外发光，防止穿模 */
.skew-pane:hover {
  background: rgba(59, 130, 246, 0.08); /* 极淡的蓝色背景，限制在斜框内 */
  z-index: 10;
}

/* 中间缝隙 */
.split-gap { width: 4px; background: transparent; transform: skewX(-10deg); }

/* 内容回正 */
.pane-content {
  /* 必须反向 skew 回来，否则文字是斜的 */
  transform: skewX(10deg) scale(1);
  display: flex; flex-direction: column; align-items: center;
  z-index: 2; transition: transform var(--spring-snap-duration) var(--spring-snap);
}
.skew-pane:hover .pane-content { transform: skewX(10deg) scale(1.02); }
.pane-local:active .pane-content { transform: skewX(10deg) scale(0.985); transition: transform 100ms var(--ease-out); }

/* 互斥变暗 */
.split-container:has(.skew-pane:hover) .skew-pane:not(:hover) { opacity: 0.42; filter: grayscale(0.6); }

.magnet-icon { color: var(--accent-highlight); margin-bottom: 1rem; filter: drop-shadow(0 0 6px rgba(59, 130, 246, 0.4)); }
.magnet-title { font-size: 1.4rem; font-weight: 700; letter-spacing: 1px; margin-bottom: 5px; font-family: var(--font-heading); color: var(--text-main); }
.magnet-desc { font-size: 0.8rem; color: var(--text-sub); font-family: var(--font-body); }

/* URL 输入框 (需回正) */
.url-input-box {
  display: flex; margin-top: 15px; border-bottom: 2px solid var(--border-tech);
  transition: border-color 180ms var(--ease-out); position: relative; z-index: 30;
}
.skew-pane:hover .url-input-box { border-color: var(--border-accent); }
.url-input-box:focus-within { border-color: var(--border-accent); }
.url-input-box input {
  background: transparent; border: none; outline: none; color: var(--text-main);
  font-family: var(--font-body); padding: 8px 5px; width: 180px; font-size: 0.9rem;
}
.url-go-btn {
  background: transparent; border: none; color: var(--accent-highlight); cursor: pointer;
  padding: 0 8px; opacity: 0.85; transform: translateX(0) scale(1);
  transition: transform var(--spring-snap-duration) var(--spring-snap), opacity 160ms var(--ease-out);
}
.url-go-btn:hover { opacity: 1; transform: translateX(3px); }
.url-go-btn:active { transform: translateX(1px) scale(0.94); transition: transform 90ms var(--ease-out); }

/* 处理中状态 */
.magnet-content.busy {
  height: 100%; width: 100%; display: flex; flex-direction: column; align-items: center; justify-content: center;
  background: var(--bg-card); position: relative; z-index: 50;
}
.busy-text { margin-top: 15px; color: var(--accent-highlight); font-family: var(--font-body); animation: pulse-blue 2s infinite; }
.busy-file { max-width: 80%; margin-top: 8px; color: var(--text-sub); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.upload-progress { width: min(320px, 72%); height: 4px; margin-top: 20px; background: var(--border-tech); overflow: hidden; }
.upload-progress span { display: block; height: 100%; background: var(--gradient-btn); transition: width 220ms var(--ease-out); }
.busy-stat { max-width: 82%; margin-top: 10px; color: var(--text-sub); font-family: var(--font-mono); font-size: 0.78rem; text-align: center; }
.busy-warning { max-width: 82%; margin-top: 8px; color: #ff9aa4; font-family: var(--font-body); font-size: 0.78rem; text-align: center; }
.busy-actions { margin-top: 16px; }
.busy-actions button { border: 1px solid var(--border-tech); border-radius: 4px; background: transparent; color: var(--text-sub); padding: 7px 14px; font-size: 0.8rem; cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), border-color 180ms var(--ease-out), color 180ms var(--ease-out); }
.busy-actions button:hover { border-color: var(--error); color: #ff7c88; }
.busy-actions button:active { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
/* === [END] 重构结束 === */

.upload-resume {
  margin-top: 16px; display: flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 10px;
  padding: 12px 16px; background: var(--bg-card); border: 1px solid var(--border-tech);
  border-left: 2px solid var(--accent-primary); color: var(--text-sub); font-size: 0.85rem; text-align: left;
}
.upload-resume button { border: 1px solid var(--border-tech); border-radius: 4px; background: transparent; color: var(--accent-highlight); padding: 6px 12px; cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), border-color 180ms var(--ease-out), background-color 180ms var(--ease-out); }
.upload-resume button:hover { border-color: var(--border-accent); background: var(--accent-tint); }
.upload-resume button:active { transform: scale(0.97); transition: transform 100ms var(--ease-out); }

.notification-bar { margin-top: 2rem; display: inline-block; background: var(--gradient-btn); color: var(--text-inverse); padding: 10px 24px; font-weight: 700; border-radius: 4px; clip-path: polygon(5% 0%, 100% 0%, 95% 100%, 0% 100%); box-shadow: 0 4px 16px rgba(29, 78, 216, 0.35); }
.notification-bar.error { background: var(--error); color: #fff; cursor: pointer; }
.toast-pop-enter-active { transition: opacity 220ms var(--ease-out), transform var(--spring-glide-duration) var(--spring-glide); }
.toast-pop-leave-active { transition: opacity 160ms var(--ease-exit), transform 160ms var(--ease-exit); }
.toast-pop-enter-from, .toast-pop-leave-to { opacity: 0; transform: translateY(10px) scale(0.96); }

.quantum-loader { width: 50px; height: 50px; border: 4px solid var(--border-tech); border-top-color: var(--accent-primary); border-radius: 50%; animation: spin 0.8s linear infinite; margin-bottom: 1rem; box-shadow: 0 0 12px rgba(59, 130, 246, 0.3); }
.quantum-loader.small { width: 30px; height: 30px; margin: 0 auto; }

/* Workspace */
.workspace-section { animation: slideUpFade 440ms 140ms var(--ease-out) both; }
.section-header { display: flex; align-items: center; justify-content: space-between; gap: 20px; margin-bottom: 2rem; border-bottom: 2px solid var(--border-tech); padding-bottom: 12px; }
.library-title { display: flex; align-items: center; gap: 12px; }
.section-header h3 { font-family: var(--font-heading); font-size: 1.5rem; font-weight: 700; color: var(--text-main); }
.count-chip { background: var(--bg-elevated); border: 1px solid var(--border-tech); padding: 4px 10px; border-radius: 4px; font-size: 0.75rem; font-family: var(--font-mono); color: var(--text-sub); font-variant-numeric: tabular-nums; }
.library-search { width: min(320px, 42vw); display: flex; align-items: center; gap: 9px; padding: 8px 11px; border: 1px solid var(--border-tech); background: #090a0d; color: var(--text-sub); transition: border-color 180ms var(--ease-out), color 180ms var(--ease-out); }
.library-search:focus-within { border-color: var(--border-accent); color: var(--accent-highlight); }
.library-search input { width: 100%; border: 0; outline: 0; background: transparent; color: var(--text-main); font: inherit; }
.library-empty { padding: 52px 20px; text-align: center; color: var(--text-sub); border: 1px dashed var(--border-tech); }
.library-empty button { margin-top: 12px; border: 0; background: transparent; color: var(--accent-highlight); cursor: pointer; }
.card-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 20px; }
.project-card { background: var(--bg-card); border-radius: 12px; box-shadow: 0 2px 10px rgba(0,0,0,0.3); border: 1px solid var(--border-tech); overflow: hidden; transform: translateY(0); transition: transform var(--spring-snap-duration) var(--spring-snap), border-color 180ms var(--ease-out), box-shadow 200ms var(--ease-out); position: relative; }
.project-card:hover { transform: translateY(-2px); border-color: var(--border-accent); box-shadow: 0 4px 20px rgba(0, 0, 0, 0.5), 0 0 16px rgba(59, 130, 246, 0.16); }
.card-meta { display: flex; gap: 1.5rem; padding: 1.5rem; align-items: center; border-bottom: 1px solid var(--border-tech); background: rgba(18, 20, 26, 0.6); }
.meta-icon { width: 56px; height: 56px; background: rgba(59, 130, 246, 0.08); border: 1px solid rgba(96, 165, 250, 0.3); border-radius: 8px; display: flex; align-items: center; justify-content: center; color: var(--accent-highlight); }
.filename-mask { font-family: var(--font-heading); font-size: 1.1rem; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 180px; }
.meta-tags { display: flex; gap: 12px; font-size: 0.85rem; font-family: var(--font-body); margin-top: 5px; }
.time-tag { color: var(--text-sub); }
.status-indicator { font-weight: 600; padding: 2px 8px; border-radius: 4px; }
.status-indicator.completed { color: var(--success); border: 1px solid rgba(147, 197, 253, 0.36); background: var(--success-bg); }
.status-indicator.processing { color: var(--processing); border: 1px solid rgba(219, 234, 254, 0.44); background: var(--processing-bg); animation: blink 1.6s var(--ease-in-out) infinite; }
.status-indicator.failed { color: #ff7c88; border: 1px solid var(--error); background: var(--error-bg); }
.status-indicator.unknown { color: var(--text-sub); border: 1px solid var(--border-tech); }

.action-dock { display: grid; grid-template-columns: 1fr 1fr 1.5fr; gap: 12px; padding: 12px; background: rgba(9, 11, 15, 0.6); }
.dock-item { position: relative; border: 1px solid var(--border-tech); background: var(--bg-card); border-radius: 8px; padding: 16px; display: flex; align-items: center; justify-content: center; gap: 10px; cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), color 180ms var(--ease-out), border-color 180ms var(--ease-out), background-color 180ms var(--ease-out), box-shadow 180ms var(--ease-out); color: var(--text-sub); font-family: var(--font-body); overflow: hidden; }
.dock-item:hover:not(:disabled) { color: var(--text-inverse); border-color: var(--border-accent); background: rgba(59, 130, 246, 0.14); }
.dock-item:active:not(:disabled) { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
.dock-item:disabled { opacity: 0.3; cursor: not-allowed; }
.dock-item.ai-core { border-color: rgba(96, 165, 250, 0.42); color: var(--accent-highlight); background: linear-gradient(135deg, rgba(29, 78, 216, 0.18), rgba(59, 130, 246, 0.07)); }
.dock-item.ai-core .label-group { display: flex; flex-direction: column; align-items: flex-start; z-index: 1; }
.dock-item.ai-core .item-sub { font-size: 0.75rem; color: var(--accent-highlight); opacity: 0.85; }
.dock-item.ai-core:hover:not(:disabled) { border-color: var(--accent-highlight); color: var(--text-inverse); background: var(--gradient-btn); box-shadow: 0 0 18px rgba(59, 130, 246, 0.32); }
.dock-item.ai-core:hover:not(:disabled) .item-sub { color: var(--text-inverse); }

/* Sidebar (GPU transform 滑入，零 layout 重排) */
.sidebar-backdrop { position: fixed; top: 0; left: 0; width: 100%; height: 100%; background: rgba(0,0,0,0.6); backdrop-filter: blur(4px); z-index: 998; }
.overlay-fade-enter-active { transition: opacity 240ms var(--ease-out); }
.overlay-fade-leave-active { transition: opacity 180ms var(--ease-exit); }
.overlay-fade-enter-from, .overlay-fade-leave-to { opacity: 0; }
.sidebar-panel { position: fixed; top: 0; right: 0; width: 880px; max-width: calc(100vw - 24px); height: 100%; background: var(--bg-card); border-left: 2px solid var(--accent-primary); z-index: 999; transform: translateX(100%); visibility: hidden; pointer-events: none; transition: transform 200ms var(--ease-exit), opacity 180ms var(--ease-exit), visibility 0s 200ms; display: flex; flex-direction: column; box-shadow: -10px 0 40px rgba(0,0,0,0.8); }
.sidebar-panel.is-open { transform: translateX(0); visibility: visible; pointer-events: auto; transition: transform var(--spring-glide-duration) var(--spring-glide), opacity 220ms var(--ease-out), visibility 0s; }
.sidebar-header { padding: 20px 30px; border-bottom: 1px solid var(--border-tech); display: flex; justify-content: space-between; align-items: center; background: rgba(11, 12, 16, 0.9); }
.sidebar-title { font-family: var(--font-heading); font-size: 1.4rem; font-weight: 700; color: var(--text-main); display: flex; align-items: center; gap: 10px; }
.icon { color: var(--accent-highlight); display: flex; align-items: center; }
.close-btn { width: 40px; height: 40px; background: none; border: none; color: var(--text-sub); cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), color 180ms var(--ease-out); font-size: 1.35rem; }
.close-btn:hover { color: var(--accent-highlight); }
.close-btn:active { transform: scale(0.94); transition: transform 90ms var(--ease-out); }
.sidebar-body { flex: 1; overflow-y: auto; padding: 30px; }
.loading-state { display: flex; flex-direction: column; align-items: center; justify-content: center; height: 100%; color: var(--text-sub); gap: 20px; }
.markdown-content, .text-content { line-height: 1.8; color: var(--text-main); font-size: 0.95rem; }
.text-content pre { white-space: pre-wrap; font-family: var(--font-mono); background: #000; padding: 15px; border-radius: 8px; border: 1px solid var(--border-tech); color: #ccc; }
.text-meta { margin-bottom: 10px; color: var(--text-sub); font-family: var(--font-mono); font-size: 0.8rem; }
.markdown-content h1, .markdown-content h2, .markdown-content h3 { color: var(--accent-highlight); margin-top: 1.5em; margin-bottom: 0.5em; font-family: var(--font-heading); }
.markdown-content h1 { border-bottom: 1px solid var(--border-tech); padding-bottom: 10px; }
.markdown-content ul { padding-left: 20px; }
.markdown-content li { margin-bottom: 8px; color: #d4d4d8; }
.markdown-content strong { color: var(--accent-highlight); font-weight: 700; }
.markdown-content p { margin-bottom: 1em; }
.markdown-content a[href^="#video-t="] { display: inline-block; padding: 1px 6px; border: 1px solid rgba(147, 197, 253, 0.45); color: var(--accent-highlight); text-decoration: none; font-family: var(--font-mono); transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), background-color 150ms var(--ease-out), color 150ms var(--ease-out); }
.markdown-content a[href^="#video-t="]:hover { background: var(--accent-primary); color: var(--text-inverse); }
.markdown-content a[href^="#video-t="]:active { transform: scale(0.95); transition: transform 90ms var(--ease-out); }
.result-actions { display: flex; justify-content: flex-end; gap: 8px; margin-bottom: 18px; }
.result-actions button { border: 1px solid var(--border-tech); background: transparent; color: var(--text-sub); padding: 8px 10px; cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), border-color 180ms var(--ease-out), color 180ms var(--ease-out); }
.result-actions button:hover:not(:disabled) { border-color: var(--border-accent); color: var(--accent-highlight); }
.result-actions button:active:not(:disabled) { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
.result-actions button:disabled { opacity: 0.4; cursor: not-allowed; }

/* Agent workspace */
.video-evidence { margin: -30px -30px 28px; background: #050607; border-bottom: 1px solid var(--border-tech); }
.video-evidence video { display: block; width: 100%; max-height: 420px; aspect-ratio: 16 / 9; background: #000; object-fit: contain; }
.video-evidence p, .video-evidence-loading { padding: 10px 30px; color: var(--text-sub); font-size: 0.8rem; }
.video-evidence-loading { min-height: 110px; display: grid; place-items: center; }
.video-evidence-error { min-height: 110px; padding: 18px 30px; display: flex; align-items: center; justify-content: center; gap: 12px; color: #ff9aa4; }
.video-evidence-error button { border: 1px solid var(--error); background: transparent; color: #ff9aa4; padding: 6px 10px; border-radius: 4px; cursor: pointer; }
.agent-composer { display: flex; flex-direction: column; gap: 18px; }
.analysis-scopes { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 16px; font-size: 0.85rem; }
.analysis-scopes select, .analysis-scopes button {
  min-height: 38px; max-width: 100%; padding: 6px 10px; color: var(--text-main);
  background: var(--bg-card); border: 1px solid var(--border-tech); border-radius: 5px;
}
.analysis-scopes select { flex: 1; min-width: 0; }
.analysis-scopes button:not(:disabled) { cursor: pointer; }
.agent-caption { color: var(--text-sub); line-height: 1.7; }
.inline-error { padding: 11px 12px; border-left: 2px solid var(--error); background: var(--error-bg); color: #ff9aa4; line-height: 1.5; }
.agent-composer textarea, .follow-up-box textarea {
  width: 100%; min-height: 130px; resize: vertical; background: #090a0d; color: var(--text-main);
  border: 1px solid var(--border-tech); border-radius: 6px; padding: 14px; line-height: 1.6; outline: none; font-family: var(--font-body);
}
.agent-composer textarea:focus, .follow-up-box textarea:focus { border-color: var(--border-accent); }
.field-counter { color: var(--text-sub); font-family: var(--font-mono); font-size: 0.76rem; text-align: right; }
.goal-presets { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; }
.goal-presets button, .feedback-row button {
  border: 1px solid var(--border-tech); border-radius: 4px; background: transparent; color: var(--text-sub);
  padding: 7px 10px; cursor: pointer;
}
.goal-presets button { min-height: 82px; padding: 12px; text-align: left; }
.goal-presets strong, .goal-presets span { display: block; }
.goal-presets strong { margin-bottom: 6px; color: var(--text-main); }
.goal-presets span { font-size: 0.76rem; line-height: 1.45; }
.goal-presets button:hover, .goal-presets button.active, .feedback-row button:hover, .feedback-row button.active {
  color: var(--text-inverse); border-color: var(--border-accent); background: rgba(59, 130, 246, 0.14);
}
.goal-presets button:hover strong, .goal-presets button.active strong { color: var(--accent-highlight); }
.agent-run-btn {
  border: 0; border-radius: 4px; padding: 13px 18px; background: var(--gradient-btn); color: var(--text-inverse);
  font-weight: 700; cursor: pointer; font-family: var(--font-body); transform: scale(1);
  transition: transform var(--spring-snap-duration) var(--spring-snap), filter 180ms var(--ease-out), box-shadow 180ms var(--ease-out);
}
.agent-run-btn:hover:not(:disabled) { filter: brightness(1.08); box-shadow: 0 0 18px rgba(59, 130, 246, 0.35); }
.agent-run-btn:active:not(:disabled) { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
.agent-run-btn:disabled, .follow-up-box button:disabled { opacity: 0.4; cursor: not-allowed; }
.evidence-search { margin: 18px 0 24px; }
.evidence-search-form { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; }
.evidence-search-form input {
  min-width: 0; border: 1px solid var(--border-tech); border-radius: 4px; background: #090a0d;
  color: var(--text-main); padding: 10px 12px; outline: none; font-family: var(--font-body);
}
.evidence-search-form input:focus { border-color: var(--border-accent); }
.evidence-search-form button, .evidence-search-results button {
  border: 1px solid var(--border-tech); border-radius: 4px; background: transparent;
  color: var(--text-sub); padding: 9px 11px; cursor: pointer;
}
.evidence-search-form button:hover, .evidence-search-results button:hover { border-color: var(--border-accent); color: var(--accent-highlight); }
.evidence-search-form button:disabled { opacity: 0.4; cursor: not-allowed; }
.evidence-search-error { margin-top: 8px; color: #ff9aa4; font-size: 0.82rem; }
.evidence-search-status { margin-top: 8px; color: var(--text-sub); font-size: 0.82rem; line-height: 1.5; }
.evidence-search-results { display: grid; gap: 6px; margin-top: 8px; }
.evidence-search-results button { display: grid; grid-template-columns: 58px 70px minmax(0, 1fr); gap: 10px; text-align: left; }
.evidence-search-results strong { color: var(--accent-highlight); }
.evidence-search-results small { color: var(--accent-ice); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.evidence-search-results span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.agent-running { display: flex; flex-direction: column; gap: 20px; }
.agent-running .loading-state { min-height: 210px; height: auto; }
.loading-state p { max-width: 34rem; text-align: center; }
.stream-offline { color: #ff9aa4; font-family: var(--font-mono); font-size: 0.82rem; }
.loading-hint { color: var(--text-sub); font-size: 0.8rem; opacity: 0.85; }
.agent-inspector { margin-top: 28px; border-top: 1px solid var(--border-tech); padding-top: 16px; }
.agent-inspector summary { color: var(--text-sub); cursor: pointer; font-weight: 600; padding: 8px 0; }
.agent-inspector summary:hover { color: var(--accent-highlight); }
.agent-inspector-content { padding-top: 14px; }
.agent-meta-block { margin-bottom: 18px; padding: 14px; background: #0c0e12; border-left: 2px solid var(--accent-primary); }
.meta-label { display: block; color: var(--accent-highlight); font-size: 0.78rem; font-weight: 700; margin-bottom: 10px; }
.agent-meta-block ol { padding-left: 20px; color: #c9cbd0; }
.agent-meta-block li { margin: 7px 0; }
.plan-editor { display: grid; gap: 8px; margin-top: 12px; }
.plan-editor-row { display: grid; grid-template-columns: minmax(0, 1fr) 34px; gap: 8px; }
.plan-editor input { min-width: 0; border: 1px solid var(--border-tech); background: #090b0e; color: var(--text-main); padding: 9px 10px; }
.plan-editor button, .plan-edit-trigger { border: 1px solid var(--border-tech); background: transparent; color: var(--text-sub); padding: 7px 10px; cursor: pointer; }
.plan-editor button:hover, .plan-edit-trigger:hover { color: var(--accent-highlight); border-color: var(--border-accent); }
.plan-editor-actions { display: flex; justify-content: flex-end; gap: 8px; }
.plan-edit-trigger { margin-top: 8px; }
.stage-list { display: flex; flex-wrap: wrap; gap: 8px; }
.stage-list span, .quality-row span {
  border: 1px solid var(--border-tech); border-radius: 4px; padding: 6px 8px; color: var(--text-sub); font-size: 0.78rem;
}
.quality-row { display: flex; flex-wrap: wrap; gap: 8px; }
.follow-up-thread {
  display: grid; gap: 18px; margin-top: 26px; padding-top: 18px;
  border-top: 1px solid var(--border-tech);
}
.follow-up-entry { display: grid; gap: 10px; }
.follow-up-question { color: var(--accent-highlight); font-weight: 700; line-height: 1.6; overflow-wrap: anywhere; }
.follow-up-entry .markdown-content { padding-left: 14px; border-left: 2px solid var(--border-tech); }
.follow-up-notice { margin-top: 18px; color: #ff9aa4; font-size: 0.82rem; line-height: 1.5; }
.follow-up-box { display: grid; grid-template-columns: 1fr auto; gap: 10px; margin-top: 24px; }
.follow-up-box textarea { min-height: 76px; }
.follow-up-box button {
  align-self: stretch; min-width: 76px; border: 1px solid var(--border-accent); border-radius: 4px;
  background: var(--accent-tint); color: var(--accent-highlight); cursor: pointer; transform: scale(1);
  transition: transform var(--spring-snap-duration) var(--spring-snap), background-color 180ms var(--ease-out), color 180ms var(--ease-out);
}
.follow-up-box button:hover:not(:disabled) {
  background: var(--gradient-btn); color: var(--text-inverse);
}
.follow-up-box button:active:not(:disabled) {
  transform: scale(0.97); transition: transform 100ms var(--ease-out);
}
.feedback-row { display: flex; align-items: center; gap: 8px; margin-top: 18px; color: var(--text-sub); font-size: 0.85rem; }

/* 登录框 */
.auth-backdrop { position: fixed; top: 0; left: 0; width: 100%; height: 100%; background: rgba(0,0,0,0.8); backdrop-filter: blur(5px); z-index: 2000; display: flex; justify-content: center; align-items: center; }
.auth-panel { width: 400px; max-width: 90vw; background: var(--bg-card); border: 1px solid var(--border-tech); border-top: 2px solid var(--accent-primary); box-shadow: 0 20px 50px rgba(0,0,0,0.85); display: flex; flex-direction: column; }
.auth-modal-enter-active { transition: opacity 220ms var(--ease-out); }
.auth-modal-leave-active { transition: opacity 160ms var(--ease-exit); }
.auth-modal-enter-from, .auth-modal-leave-to { opacity: 0; }
.auth-modal-enter-active .auth-panel { transition: opacity 220ms var(--ease-out), transform var(--spring-glide-duration) var(--spring-glide); }
.auth-modal-leave-active .auth-panel { transition: opacity 150ms var(--ease-exit), transform 150ms var(--ease-exit); }
.auth-modal-enter-from .auth-panel, .auth-modal-leave-to .auth-panel { opacity: 0; transform: translateY(8px) scale(0.96); }
.auth-header { padding: 20px; border-bottom: 1px solid var(--border-tech); display: flex; justify-content: space-between; align-items: center; background: rgba(11,12,16,0.9); }
.auth-title { font-family: var(--font-heading); font-size: 1.2rem; color: var(--text-main); font-weight: 700; letter-spacing: 1px; }
.auth-body { padding: 30px; }
.input-group { margin-bottom: 20px; }
.input-group label { display: block; font-family: var(--font-body); color: var(--text-sub); font-size: 0.75rem; margin-bottom: 8px; letter-spacing: 1px; }
.input-group input { width: 100%; background: #000; border: 1px solid var(--border-tech); padding: 12px; color: var(--text-main); font-family: var(--font-body); font-size: 1rem; outline: none; transition: border-color 180ms var(--ease-out), box-shadow 180ms var(--ease-out); }
.input-group input:focus { border-color: var(--border-accent); box-shadow: 0 0 10px rgba(59, 130, 246, 0.28); }
.cyber-btn { width: 100%; background: var(--gradient-btn); color: var(--text-inverse); border: none; padding: 12px; font-weight: 700; font-family: var(--font-body); cursor: pointer; transform: scale(1); transition: transform var(--spring-snap-duration) var(--spring-snap), filter 180ms var(--ease-out), box-shadow 180ms var(--ease-out); clip-path: polygon(5% 0%, 100% 0%, 95% 100%, 0% 100%); margin-bottom: 20px; box-shadow: 0 4px 16px rgba(29, 78, 216, 0.35); }
.cyber-btn:hover:not(:disabled) { filter: brightness(1.12); box-shadow: 0 0 20px rgba(59, 130, 246, 0.45); }
.cyber-btn:active:not(:disabled) { transform: scale(0.97); transition: transform 100ms var(--ease-out); }
.cyber-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.auth-toggle { text-align: center; font-size: 0.85rem; font-family: var(--font-body); color: var(--text-sub); }
.toggle-link { background: none; border: none; color: var(--accent-highlight); cursor: pointer; font-weight: 700; margin-left: 5px; text-decoration: underline; }
.toggle-link:hover { color: #fff; }
.auth-msg { margin-top: 15px; text-align: center; font-family: var(--font-mono); font-size: 0.8rem; color: var(--accent-highlight); }
.auth-msg.error { color: var(--error); }

/* 删除按钮 */
.delete-btn {
  position: absolute; top: 10px; right: 10px; background: transparent; border: none;
  width: 36px; height: 36px; color: #71757a; cursor: pointer; opacity: 0; transform: scale(1);
  transition: transform var(--spring-snap-duration) var(--spring-snap), color 180ms var(--ease-out), opacity 180ms var(--ease-out); z-index: 18;
}
.project-card:hover .delete-btn, .delete-btn:focus-visible { opacity: 1; }
.delete-btn:hover:not(:disabled) { color: var(--error); }
.delete-btn:active:not(:disabled) { transform: scale(0.92); transition: transform 90ms var(--ease-out); }
.delete-btn:disabled { cursor: progress; opacity: 0.5; }
.url-input-box input:disabled, .url-go-btn:disabled { opacity: 0.5; cursor: not-allowed; }

@media (hover: none) {
  .motion-surface::before, .corner-bracket, .seam-beam::after { display: none; }
}

@media (max-width: 720px) {
  .navbar { padding: 0.8rem 0; }
  .nav-content { padding: 0 1rem; }
  .brand-do, .brand-video { font-size: 1.25rem; }
  .status-pill { display: none; }
  .auth-btn { padding: 6px 10px; }
  .main-container { padding: 2.5rem 1rem; }
  .hero-section { margin-bottom: 3rem; }
  .slogan-main { font-size: 2.05rem; letter-spacing: 0.01em; line-height: 1.08; }
  .slogan-sub { margin-bottom: 2rem; }
  .upload-magnet { height: auto; min-height: 420px; border-radius: 8px; }
  .split-container { flex-direction: column; }
  .skew-pane, .pane-local, .pane-url { min-height: 210px; margin: 0; padding: 0; transform: none; }
  .pane-local { border-right: 0; border-bottom: 1px solid var(--accent-primary); }
  .pane-content, .skew-pane:hover .pane-content { transform: none; }
  .split-gap, .seam-beam { display: none; }
  .card-grid { grid-template-columns: 1fr; }
  .section-header { align-items: stretch; flex-direction: column; }
  .library-search { width: 100%; }
  .action-dock { grid-template-columns: 1fr; }
  .filename-mask { max-width: 55vw; }
  .sidebar-panel { width: 100%; max-width: 100vw; }
  .sidebar-header { padding: 16px 18px; }
  .sidebar-title { font-size: 1rem; max-width: calc(100vw - 70px); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .sidebar-body { padding: 20px 16px; }
  .video-evidence { margin: -20px -16px 22px; }
  .video-evidence p, .video-evidence-loading { padding-left: 16px; padding-right: 16px; }
  .goal-presets { grid-template-columns: 1fr; }
  .goal-presets button { min-height: 68px; }
  .result-actions { justify-content: stretch; }
  .result-actions button { flex: 1; padding: 9px 4px; font-size: 0.76rem; }
  .evidence-search-form { grid-template-columns: 1fr; }
  .evidence-search-results button { grid-template-columns: 56px minmax(0, 1fr); }
  .evidence-search-results small { display: none; }
  .follow-up-box { grid-template-columns: 1fr; }
  .follow-up-box button { min-height: 44px; }
  .delete-btn { opacity: 1; }
  .upload-resume { flex-direction: column; align-items: stretch; text-align: center; }
  .upload-resume button { min-height: 40px; }
  .busy-stat, .busy-warning { max-width: 92%; }
  body.overlay-open { overflow: hidden; }
}

@media (prefers-reduced-motion: reduce) {
  .frame-dust-canvas, .motion-surface::before, .corner-bracket, .seam-beam::after { display: none !important; }
  .hero-section, .upload-wrapper, .workspace-section { animation: none !important; }
  .upload-magnet, .upload-magnet:hover, .project-card, .project-card:hover,
  .auth-btn, .auth-btn:active, .logout-btn, .logout-btn:active,
  .busy-actions button, .busy-actions button:active,
  .upload-resume button, .upload-resume button:active,
  .dock-item, .dock-item:active,
  .markdown-content a[href^="#video-t="], .markdown-content a[href^="#video-t="]:active,
  .result-actions button, .result-actions button:active,
  .follow-up-box button, .follow-up-box button:active,
  .delete-btn, .delete-btn:active,
  .cyber-btn, .cyber-btn:active, .agent-run-btn, .agent-run-btn:active,
  .close-btn, .close-btn:active, .url-go-btn, .url-go-btn:hover, .url-go-btn:active {
    transform: none !important;
    transition: opacity 140ms var(--ease-out), border-color 140ms var(--ease-out), background-color 140ms var(--ease-out) !important;
  }
  .pane-content, .skew-pane:hover .pane-content, .pane-local:active .pane-content {
    transform: skewX(10deg) !important;
    transition: none !important;
  }
  @media (max-width: 720px) {
    .pane-content, .skew-pane:hover .pane-content, .pane-local:active .pane-content {
      transform: none !important;
    }
  }
  .sidebar-panel { transform: none !important; opacity: 0; transition: opacity 150ms var(--ease-out), visibility 0s 150ms !important; }
  .sidebar-panel.is-open { transform: none !important; opacity: 1; transition: opacity 150ms var(--ease-out), visibility 0s !important; }
  .auth-modal-enter-from .auth-panel, .auth-modal-leave-to .auth-panel,
  .toast-pop-enter-from, .toast-pop-leave-to { transform: none !important; }
  .status-pill.is-active .status-dot, .busy-text, .status-indicator.processing { animation: none !important; }
}

@keyframes spin { to { transform: rotate(360deg); } }
@keyframes slideUpFade { from { opacity: 0; transform: translateY(10px); } to { opacity: 1; transform: translateY(0); } }
@keyframes pulse-blue { 0% { opacity: 0.5; box-shadow: 0 0 5px rgba(59, 130, 246, 0.5); } 100% { opacity: 1; box-shadow: 0 0 15px rgba(96, 165, 250, 0.8); } }
@keyframes blink { 50% { opacity: 0.5; } }
</style>
