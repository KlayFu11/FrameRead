# FrameRead Chrome 扩展

将浏览器中的视频页提交给 FrameRead 分析，在侧边栏选择分析目标和模式、查看进度、阅读报告并定位原片。扩展通过 HTTP 和 SSE 与 Spring Boot 服务交互。

## 功能范围

- 登录（账号请在网页端 `http://localhost:5173` 注册）
- 一键抓取当前标签页的视频链接（B 站视频页、B 站短链 `b23.tv`、YouTube `watch`/`shorts`/`live`/`embed`、`youtu.be`），识别不了时手动粘贴兜底（任何 http/https 链接，后端 yt-dlp 决定是否支持）
- 分析目标 + 模式（`AUTO` 先调 `/analysis/route` 让 AI 识别意图，失败回退通用模式）
- SSE 实时阶段进度（解析语音与画面 → 检索证据 → 拆解任务 → 生成结果 → 核验），阶段以时间线呈现四态
- 结果结构化渲染：结论/证据/建议等章节按卡片排版，「结果提示」单独做成警示条
- 结果里的 `[00:30]` 时间戳可点击，跳转当前标签页到视频对应位置（支持 B 站完整视频页与 YouTube；`b23.tv` 短链无法在本地还原视频 ID，只用于提交分析）
- 已保存导入线索按后端地址和账号隔离；完整的 `mediaId + goal + 实际模式` 提供“恢复原分析”入口，只有 `mediaId` 时读取该媒体的分析目录供用户选择，不会自动重新导入或提交。
- 重开报告和候选核对都会读取 `/media/source?id=...`；来源不能确认当前标签页时保留报告阅读并禁用时间戳跳转。
- 401 自动回到登录态；SSE 断线指数退避重连最多 3 次

暂不支持：网页端分片上传本地文件、追问、`b23.tv` 短链时间戳跳转、表格与嵌套列表的 Markdown 渲染。

## 加载扩展

1. 使用 Chrome 114 或更高版本，打开 `chrome://extensions`，右上角开启「开发者模式」
2. 点「加载已解压的扩展程序」，选择本 `extension/` 目录
3. 确保后端已启动（`./scripts/dev-up.sh` 后 `server/` 里 `./mvnw spring-boot:run`，健康检查 `curl http://localhost:9090/health`）
4. 在 B 站或 YouTube 视频页点击工具栏的扩展图标，侧边栏自动预填链接

## 配置

| 需求 | 改哪里 |
| :--- | :--- |
| 后端地址 | `lib/config.js` 的 `API_BASE`（默认 `http://127.0.0.1:9090`，改完在 `chrome://extensions` 点「重新加载」） |
| 新增站点识别 | `lib/urlParser.js` |

`host_permissions` 已放行 `http://127.0.0.1:9090/*`。后端仍会校验请求的 Origin；在 `chrome://extensions` 查看本次加载的实际扩展 ID，将 `chrome-extension://<实际扩展ID>` 追加到本地 `.env` 的 `CORS_ALLOWED_ORIGINS`，保留已有 Web 地址，重新加载配置并重启后端。Windows 加载方式见[本地启动](../docs/deployment/windows-local.md#启动)。不要把占位符原样写入配置。后端换端口/域名时同步更新 manifest.json 的 `host_permissions`。

S3 本机验证中，未配置该 origin 的真实扩展登录返回 `403 Invalid CORS request`；只为验证实例加入实际 origin 后，登录、真实来源导入与核对通过。当前分层结果和未通过项见 [S3 执行记录](../.scratch/frameread-v1/s3-execution.md)。

## 目录结构

```
extension/
├── manifest.json       # MV3：tabs/sidePanel/storage 权限，无 content script
├── background.js       # 仅注册「点图标打开侧边栏」
├── sidepanel.html/css  # 侧边栏 UI（登录 / 提交 / 进度三态）
├── sidepanel.js        # API 响应处理、提交链路与 SSE 消费
├── lib/
│   ├── config.js       # API_BASE 常量
│   ├── urlParser.js    # 站点识别（纯函数）
│   ├── sseParser.js    # SSE 增量分帧解析（纯函数）
│   ├── stageProgress.js # 后端 TaskStage 到五阶段时间线的映射
│   ├── markdown.js     # 安全 Markdown 解析（纯函数）
│   └── markdownView.js # 使用 DOM API 渲染结果
├── tests/              # node:test 单测
└── package.json        # {"type":"module"}，仅为让 node --test 跑 ESM
```

## 测试

```bash
cd extension
node --test
```

需要 Node 22+（与仓库前端要求一致）。

## 手动验收清单

- [ ] `node --test` 全绿
- [ ] 未登录打开侧边栏 → 显示登录表单；错误密码 → 提示后端 message
- [ ] 登录成功 → 自动预填当前视频页链接；在非视频页点「抓取」→ 提示手动粘贴
- [ ] 提交后看到五个阶段依次点亮，COMPLETED 后展示结果文本，「返回」可再次提交
- [ ] 同一媒体、目标和实际模式下，普通重发读取相符的已完成报告，活动冲突时接续该次进度
- [ ] 停掉后端再提交 → 提示「无法连接后端服务」；重新启动后恢复
- [ ] 登录态过期（后端清 token）→ 自动回到登录表单
