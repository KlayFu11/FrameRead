# FrameRead 视觉设计规范 (DESIGN.md)

> 本文档是 FrameRead 全项目唯一的官方视觉设计规范与事实来源。D1 所约定的前端视觉设计标准统一收敛于此，不再另外为项目设置其他视觉规范文档；后续所有新增前端功能模块均须统一参照本文档。

---

## 一、设计北极星与核心原则

**北极星：曜石冰蓝（Obsidian Glacier）—— 静若深渊，动有微澜。**

FrameRead 作为长视频深度理解与分析平台，用户需要长时间沉浸式阅读结构化报告、检索证据时间戳与深度追问。界面视觉必须兼顾**专业工具的克制专注**与**现代智能产品的沉浸质感**。

### 核心设计原则
1. **暗底克制，杜绝浮夸**：以沉稳纯黑（`#0b0c10`）与微冷黑（`#12141a`）为基底，避免高饱和色彩大面积漫反射或刺眼发光，保持 85% 暗色骨架 + 10% 冷灰层次 + 5% 精准冰蓝高亮。
2. **结构优先，去边框堆叠**：通过间距与暗面层级建立视觉秩序，静态边框保持极克制的中性深冷灰（`#262a34`），只有在交互焦点与悬停状态下才激活冰蓝边界。
3. **字体角色严格分离**：品牌用温润书卷气衬线体（`Literata`）、首屏主展示标语用宽体粗无衬线展示体（`Archivo` 120% 宽体 800 字重）、区头与卡片标题用现代几何无衬线体（`Manrope`）、正文与界面信息用清晰干练无衬线体（`DM Sans` + `Noto Sans SC`），角色分明。
4. **硬性约束与工程边界**：严格保护既有首屏构图、物理斜切双栏（`skewX(-10deg)` / `skewX(10deg)`）、折角交互形态（`clip-path`）与细腻噪点动效骨架，不做破坏性重构。

---

## 二、色彩系统（Color Tokens）

### 1. 背景与表面阶梯（Surfaces）
| 变量名 | 色值 | 用途说明 |
| --- | --- | --- |
| `--bg-deep` | `#0b0c10` | 全局画布底色（纯黑底，深邃无干扰） |
| `--bg-card` | `#12141a` | 卡片表面底色（视频资料库卡片、上传区底面） |
| `--bg-elevated` | `#191d26` | 提升层表面底色（下拉菜单、浮层面板、输入框底） |
| `--bg-overlay` | `rgba(11, 12, 16, 0.88)` | 导航栏与遮罩毛玻璃半透底（配 `backdrop-filter: blur(12px)`） |

### 2. 边框与轮廓（Borders & Lines）
| 变量名 | 色值 | 用途说明 |
| --- | --- | --- |
| `--border-tech` | `#262a34` | 默认静态边框、分界线、卡片轮廓（克制细线） |
| `--border-subtle` | `rgba(255, 255, 255, 0.08)` | 次级弱分割线（列表内部分割、次级面板） |
| `--border-accent` | `#4d93f8` | 聚焦框、激活态边框、输入框 `:focus-within` 描边 |
| `--border-glow` | `rgba(96, 165, 250, 0.36)` | 悬停发光外描边（微弱光晕边缘） |

### 3. 主题蓝与交互强调阶梯（Blue Palette）
| 变量名 | 色值 | 用途说明 |
| --- | --- | --- |
| `--accent-deep` | `#1d4ed8` | 深蓝主阶（渐变起始端、重操作深色底） |
| `--accent-primary`| `#3b82f6` | 品牌主蓝（主操作按键、进度条、激活指示） |
| `--accent-hover` | `#60a5fa` | 悬停高光蓝（交互提亮状态） |
| `--accent-highlight`| `#93c5fd` | 清澈冰蓝（高亮文字、图标、时间证据戳 `[04:18]`） |
| `--accent-ice` | `#dbeafe` | 冰霜亮蓝（处理中状态呼吸光、极细高亮边缘） |
| `--accent-tint` | `rgba(59, 130, 246, 0.12)` | 主题色浅淡背景衬底（标签底色、微弱激活底） |
| `--gradient-btn` | `linear-gradient(125deg, #1d4ed8 0%, #3b82f6 58%, #60a5fa 100%)` | 主按钮及核心操作渐变填充 |

### 4. 文字与语义对比（Typography & Semantic）
| 变量名 | 色值 | 用途说明 |
| --- | --- | --- |
| `--text-main` | `#e8ecf2` | 主要正文与标题文字（高对比冷白） |
| `--text-sub` | `#8b93a2` | 次要描述、元数据、未激活说明（低调冷灰，对比度 ≥ 4.5:1） |
| `--text-inverse` | `#ffffff` | 反色文字（用于蓝色渐变主按钮上） |
| `--success` | `#93c5fd` | 完成状态文本与边框（收拢至纯澈冰蓝体系） |
| `--success-bg` | `rgba(59, 130, 246, 0.11)`| 完成状态背景 |
| `--processing` | `#dbeafe` | 处理中状态文本（冰霜呼吸态） |
| `--processing-bg`| `rgba(96, 165, 250, 0.18)`| 处理中状态背景 |
| `--error` | `#ff4757` | 危险操作、删除与错误提示 |
| `--error-bg` | `rgba(255, 71, 87, 0.08)` | 错误提示浅底 |

### 5. 氛围光晕（Ambient Lighting）
- `.ambient-glow`：
  ```css
  radial-gradient(circle at 50% 0%, rgba(96, 165, 250, 0.13) 0%, rgba(29, 78, 216, 0.06) 45%, rgba(11, 12, 16, 0) 70%);
  ```
- `.ambient-noise`：保留 5% 透明度的 SVG 细粒度分形噪点，赋予深色空间轻微的胶片物理质感。

---

## 三、字体系统（Typography Hierarchy）

全站中英文采用分离策略，所有字体选用开源、免商用风险字体（Google Fonts / OFL）：

```css
:root {
  --font-brand: 'Literata', Georgia, serif;
  --font-display: 'Archivo', 'Manrope', 'Arial Black', 'Noto Sans SC', sans-serif;
  --font-heading: 'Manrope', 'Noto Sans SC', 'Microsoft YaHei', sans-serif;
  --font-body: 'DM Sans', 'Noto Sans SC', 'Microsoft YaHei', sans-serif;
  --font-mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
```

### 字体角色与规则
1. **品牌标识（Brand Logo）**：
   - 字体：`var(--font-brand)`（`Literata`）
   - 字重与配色：`Frame` 采用 `font-weight: 700` 加粗并渲染冰蓝主题渐变（`linear-gradient(120deg, #dbeafe 0%, #93c5fd 46%, #3b82f6 100%)`）与柔和蓝光；`Read` 采用 `font-weight: 500` 冷白主色，统一 `1.8rem` / `letter-spacing: -0.02em`，紧随渐变蓝底 `PRO` 徽标。
2. **首屏展示标语（Hero Display Slogan）**：
   - 字体：`var(--font-display)`（`Archivo` 120% 光学宽体 `font-weight: 800`，离线降级至 `Manrope` / `Arial Black`）
   - 属性：`font-weight: 800`、`font-stretch: 120%`、`line-height: 1.06`、`letter-spacing: 0.015em`、`font-size: clamp(2.15rem, 5.1vw, 4.55rem)`，兼顾横向宽幅体量感与舒展舒适的纵向字高比例。
3. **标题层级（Headings）**：
   - 字体：`var(--font-heading)`（`Manrope`）
   - 适用范围：上传区磁吸标题、资料库区头 `h3`、视频文件名称、分析报告大标题。
   - 属性：标题字重保持 `700` 或 `600`。
4. **正文与控件（Body & Controls）**：
   - 字体：`var(--font-body)`（`DM Sans` + `Noto Sans SC`）
   - 适用范围：Slogan 副标语、导航按钮、描述说明、表单输入框、卡片操作按钮、报告正文。
   - 属性：正文行高 `1.6 ~ 1.8`，最小可见字号不低于 `12px`（`0.75rem`）。
5. **代码与度量数据（Monospace）**：
   - 字体：`var(--font-mono)`
   - 适用范围：时间证据戳、数字计数器、JSON/代码块。
   - 属性：启用 `font-variant-numeric: tabular-nums;`，防止数字动态变化时字符抖动。

---

## 四、品牌资产与文案规范

1. **品牌名称**：`FrameRead`
   - 规范拼写：`FrameRead`（大小写固定，不可写为 `Frameread` 或 `DOVideo`）。
   - 品牌徽标：保留右上角 `PRO` 徽标，样式为蓝渐变底色与微弱光晕。
2. **核心标语（Slogan）**：
   - **主标语**：`Read Beyond the Frame`（英文，词尾无句号）
   - **副标语**：`Turn videos into structured, traceable knowledge`（英文，词尾无句号；英文字符间距 `letter-spacing: 0`，不加散开字距）

---

## 五、关键组件视觉表现规范

1. **导航栏（Navbar）**：
   - 高度与边框：微透深色背景 `rgba(11, 12, 16, 0.85)` + 底部 1px 细线 `#262a34`。
   - 登录按钮：背景微透，边框 `#262a34`，文字悬停提亮至 `#93c5fd`，带微蓝光晕。
2. **斜切双栏上传区（Upload Magnet）**：
   - 尺寸与容器：高度固定 `300px`，圆角 `16px`，边框 `2px solid #262a34`。
   - 倾斜与反向纠偏：左栏与右栏物理倾斜 `skewX(-10deg)`，中缝 `.seam-beam` 为 `2px` 冰蓝斜切光带（纵坐标 `--seam-y` 随光标联动）；内部内容反向纠偏 `skewX(10deg)`。
   - 悬停交互：鼠标滑过时面板克制上浮 `3px`、内容缩放 `1.02`、激活局部冰蓝表面柔光与四角 `11px` 冰蓝取景折角线（向内 `3px` 锁定），并触发柔和冰蓝微晕 `0 0 24px rgba(59, 130, 246, 0.24)`。
3. **操作底座与按钮（Action Dock & Buttons）**：
   - 折角主按钮（`.cyber-btn`）：保留标志性 `clip-path: polygon(5% 0%, 100% 0%, 95% 100%, 0% 100%)` 折角外形；默认填充冰蓝渐变并带柔和蓝投影，悬停提亮并增强光晕。
   - `Video Agent` 按钮（`.dock-item.ai-core`）：作为核心 AI 操作入口，静态为深蓝微透底 + `#93c5fd` 冰蓝字；悬停时激活动态蓝渐变底色。
4. **时间戳证据（Timestamp Evidence Pills）**：
   - 样式：`display: inline-block; padding: 1px 6px; border: 1px solid rgba(147, 197, 253, 0.45); color: #93c5fd; font-family: var(--font-mono);`
   - 悬停：背景填充 `#3b82f6`，文字变为 `#ffffff`，提供明确的可点击线索感。
5. **全局焦点（Focus Visible）**：
   - 键盘 `Tab` 焦点指示环统一为：`outline: 2px solid #4d93f8; outline-offset: 2px;`。

---

## 六、动态效果与交互手感规范（Motion System）

FrameRead 主界面动效遵循 `oil-motion-effect` 克制原则，采用**「帧尘微澜（方案 B）为主体 + 冰川表面柔光与斜切中缝纵坐标光流 + 光学取景四角折角锁定」**的轻量混合体系，确保本地运行零常驻空转且不干扰长文阅读。

### 1. 物理弹簧与缓动令牌（`spring.mjs` 生成）
所有状态切换与位移均采用显式属性过渡（禁用 `transition: all` 与默认 `ease`）：
- `--spring-snap`（`229ms`，0% 过冲）：按钮回弹、卡片/上传区微浮、四角取景折角锁定。
- `--spring-glide`（`497ms`，0% 过冲）：右侧分析侧栏抽屉、登录模态框、Toast 进场。
- `--spring-flow`（`592ms`，0% 过冲）：大面积视口级过渡备用。
- `--ease-out`（`cubic-bezier(0.23, 1, 0.32, 1)`）：按钮按下即刻缩至 `0.97`（`100ms`）与悬停边框/背景色提亮（`180–220ms`）。
- `--ease-exit`（`cubic-bezier(0.55, 0, 1, 0.45)`）：抽屉、弹窗、Toast 退场（`150–200ms`，快于进场）。

### 2. 分层交互与视觉反馈规则
1. **帧尘微澜光标互动（按需休眠 2D Canvas）**：
   - 主界面移动距离 `≥ 18px` 时唤醒极细冰蓝/霜白微尘（上限 `26` 颗，轻阻尼漂散，寿命 `460–660ms`）与极淡近旁冷光（半径 `82px`，最高透明度 `0.065`）。
   - 主界面左键点击时在落点迸发 `7` 颗冰蓝星芒粒子与 `1` 圈细光环（`420–460ms` 收净）。
   - 帧间隔钳位在 `[1, 32]ms`；所有粒子与光环收净后立即 `cancelAnimationFrame` 休眠（空闲 `0fps` / 零占用）；切出标签页自动清空并休眠。
2. **容器局部表面与几何联动（`.motion-surface`）**：
   - 上传磁吸区与视频资料库卡片通过事件委托更新 `--gx` / `--gy` / `--seam-y` / `--gl-on`，悬停时激活局部冰蓝径向柔光（`240px`）与四角 `11px` 冰蓝取景折角线（`.corner-bracket` 向内 `3px` 锁定）；上传区斜切中缝 `.seam-beam` 随纵坐标呈现纵向高光聚焦。
3. **纯净区边界（`data-motion-pure="true"`）**：
   - 分析侧栏（播放器、Markdown 报告、证据检索、追问输入框）、登录/注册模态框、链接输入框、搜索栏及来源核对区全部标记为纯净区，自动屏蔽光标微尘、点击星芒与表面光斑，仅保留干脆的控件按压与聚焦反馈。
4. **基础手感与无障碍红线**：
   - 右侧分析抽屉采用 `transform: translateX(100% → 0)` 进出，避免 `right` 引发的布局重排；首屏出场错峰位移 `10px`，总时长 `≤ 580ms`。
   - 所有动效层严格 `pointer-events: none`，不隐藏系统光标，不阻塞业务点击。
   - 触屏设备（`@media (hover: none)`）自动隐藏悬停光斑、取景折角与中缝光流；`@media (prefers-reduced-motion: reduce)` 下彻底关闭粒子、位移与缩放，仅保留 `140–150ms` 淡入淡出。

---

## 七、落地与交付映射

- **Web 端代码实现**：
  - `client/index.html`：加载 `Literata`、`Archivo`（120% 宽体首屏展示体）、`Manrope`、`DM Sans`、`Noto Sans SC`；设置 `theme-color: #0b0c10` 与 `color-scheme: dark`。
  - `client/src/style.css`：定义全局 `:focus-visible` 冰蓝焦点环。
  - `client/src/motionEffects.js` & `client/src/motionEffects.test.js`：帧尘微澜按需休眠 Canvas 引擎、事件委托局部柔光与斜切中缝纵坐标联动及单元测试。
  - `client/src/components/MediaIntakePanel.vue`：接入上传区 `.motion-surface`、四角取景折角 `.corner-bracket`、斜切中缝光流 `.seam-beam` 与输入框纯净区边界。
  - `client/src/App.vue`：落地宽粗首屏 Slogan、全套 `DESIGN.md` 色彩与字体变量、`spring.mjs` 弹簧令牌、按压反馈、`transform` 侧栏抽屉、纯净区标注与动效控制器生命周期挂接。
- **离线对比演示资产**：
  - `docs/frontend/style-explorer.html`：视觉配色与字体方案选型历史归档。
  - `docs/frontend/motion-a-glacier-edge.html`、`motion-b-frame-dust.html`、`motion-c-optical-reticle.html`、`motion-d-obsidian-ripple.html`：主界面交互动效 4 套方案离线对比归档。
- **项目任务状态**：
  - S11 / D1 任务文档（`02-d1-frontend-optimization-input.md` 与 `delivery-plan.md`）权威链接统一指向本 `DESIGN.md`。
