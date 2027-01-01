# 开心果 · 架构世界树

> **维护铁律**：每次改动软件（任何模块 / 参数 / 流程）都必须同步更新本树对应节点，并重跑 `docs/build_tech_tree.py` + `tools/check_tree.py` 并 scp `tech-tree.html` 到 `/srv/hgtv-update/`，保证这棵树永远等于最新、最准。**三处同步铁律：每一次更新/动作/修改/优化/发版后，本机工作区 ↔ GitHub（commit+push，HEAD==origin/main）↔ 服务器 /srv/hgtv-update（scp 后回读 sha256）必须是同一份。**

> 基线：2026-12-19
> PC 1.2.182 · Android 2.2.310（Pad/TV 同一套源码）· 服务端 8080(static/admin)/8082(api)/8081(dual)/9110/9118
>
> HTML 由 `docs/build_tech_tree.py` 生成；改完节点/边后运行它重新生成 `tech-tree.html`。
> 修复顺序见 `docs/REMEDIATION_PLAN.md`，线上在运行看板「架构世界树 → 修复顺序」。
>
> 这不是产品介绍，是**改动检查图**。以后改任何功能，先在这棵树里找到节点，
> 沿它的上游、下游、孪生节点各走一遍，再动手。

---

## 0. 使用规则（强制）

每次改动按下面顺序走，不允许“只看当前文件”：

1. **定位节点**：在 §3 节点目录里找到要改的节点 ID（例如 `D-HISTORY`、`C-API`、`R-ORO`）。
2. **看三条边**：
   - **上游消费者**：谁调用它？改输出会破坏谁？
   - **下游依赖**：它调用谁？改输入、超时、字段、缓存会影响谁？
   - **孪生节点**：PC ↔ Android、Pad ↔ TV、Android `core` ↔ PC `com.hongguotv.pad` 副本。
3. **过变更矩阵**：在 §5 找到对应的改动类型，把列出的节点全部检查一遍。
4. **跑验证清单**：按 §7 对应层级的清单验证，不只验证“眼前这一条路径”。
5. **更新这棵树**：新增/删除节点、改契约、改端口、改缓存 TTL、改入口，必须在同一个提交里更新本文档和 `tech-tree.html`。

> 判断标准：如果一个改动只改了 1 个文件，但树上有 3 个上游、2 个孪生节点，
> 那这次改动至少要看 6 个地方，否则不算完成。

---

## 1. 树的形状

```text
根：用户看到的“内容”和“播放”
│
├─ L0 产品入口
│   PC 桌面 / Android Pad / Android TV / 官网下载页 / 管理看板
│
├─ L1 页面与交互
│   PC：首页、找剧、排行、新剧、历史、追更/预约、我的/设置、详情、播放器、刷剧、登录、打赏
│   Android：同一组页面，Pad/TV 共用；TV 只多遥控器键位与横屏布局
│
├─ L2 客户端领域
│   内容目录 / 详情选集 / 播放编排 / 历史进度 / 账号与书架 / 评论弹幕 / 设置缓存 / 更新 / 日志
│
├─ L3 客户端共享核心
│   API 与签名 / 数据模型 / CENC 解密 / 直链代理 / 全局状态 / 主题组件
│
├─ L4 平台适配
│   PC：ffmpeg 引擎、预取、PcStore、MSI 更新、桌面日志
│   Android：ExoPlayer、Go 取流、Feed 缓存/预载、APK 更新、日志上传
│
├─ L5 服务端入口
│   dual_server(8081) / serve.py(8080) / relay 缓存 / playinfo / 热度 / 历史 / 静态包 / 看板
│
├─ L6 解析、转码与上游
│   streamsrv(9110) → oroplay(9118) → v5 sidecar(9119) → 1080p；失败自动回 oracle(9120)；兼容 fallback/VVC 转码兜底
│   番茄内容 API、播放模型、CDN、登录、图片；樱花/CF/cpolar 隧道；状态目录；systemd
│
└─ 横切约束：三端一致、历史语义、私有参数、缓存失效、发版清单、测试设备
```

---

## 2. 节点目录

> 表中的“上游”= 谁使用这个节点；“下游”= 这个节点依赖谁。
> 文件路径相对仓库根 `D:\开心果总代码仓库`；服务端路径是服务器绝对路径。

### 2.1 L0 产品入口

| ID | 节点 | 关键文件/位置 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `S-PC` | PC 桌面端 | `src/main/kotlin/com/kaixinguo/pc` | Windows 客户端，Compose Desktop + ffmpeg | 用户 | `P-SHELL` |
| `S-PAD` | Android Pad | `android/pad`，包名 `com.hongguotv.pad` | 平板触屏客户端 | 用户 | `A-SHELL` |
| `S-TV` | Android TV | 同一份 `android/pad`，flavor `tv`，包名 `com.hongguotv.nativeapp` | 电视遥控器客户端 | 用户 | `A-SHELL` |
| `S-WEB` | 官网/下载页 | 服务器 `/srv/hgtv-update/index.html` | 三端下载入口，读取版本清单 | 浏览器 | `V-STATIC` |
| `S-ADMIN` | 管理看板 | `/api/admin?token=…` | 设备数、版本、端口、请求量、VVC 使用；顶部「架构世界树」页签 | 管理员 | `V-ADMIN` |

### 2.2 L1 PC 页面与交互

| ID | 节点 | 关键文件 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `P-SHELL` | 应用壳/侧栏/路由 | `Main.kt` 的 `AppShell`、`RouteHolder`、`Route` | 窗口、侧栏、页面切换、返回栈、打赏浮层；1.2.173 起启动预检不在根组合订阅画面增强 State，避免切换开关重跑单实例锁而退出 | `S-PC` | `P-HOME`…`P-LOGIN` |
| `P-HOME` | 首页 | `HomeScreens.kt` 的 `HomePage` | 推荐/漫剧/真人剧原生首页，经 Main.kt 原生路由直达 | `P-SHELL` | `D-CATALOG`, `D-DETAIL`, `D-PLAY` |
| `P-FIND` | 找剧/搜索 | `FindScreen.kt` 的 `FindPage` | 原生找剧筛选与关键词搜索，顶栏搜索联动 | `P-SHELL` | `D-CATALOG` |
| `P-RANK` | 排行榜 | `RankScreen.kt` 的 `RankPage` | 原生排行榜列表与筛选 | `P-SHELL` | `D-CATALOG` |
| `P-NEW` | 新剧/日历 | `NewScreen.kt` 的 `NewPage`/`CalendarRow` | 原创新剧列表与上线日历浏览 | `P-SHELL` | `D-CATALOG` |
| `P-HISTORY` | 历史页 | `LibraryScreens.kt` 的 `HistoryPage`/`HistoryRow` | 原生观看历史浏览与管理，详情页复用 `invalidateReserveAll` | `P-SHELL` | `D-HISTORY`, `D-ACCOUNT` |
| `P-LIBRARY` | 收藏/预约/我的 | `LibraryScreens.kt` 的 `FavoritePage`/`ReservePage`/`MinePage` | 原生收藏、预约与我的页面，经 Main.kt 原生路由接入 | `P-SHELL` | `D-ACCOUNT` |
| `P-DETAIL` | 详情页 | `DetailScreen.kt` | 详情、选集、季、剧评、相关推荐、继续看 | `P-HOME` 等 | `D-DETAIL`, `D-PLAY` |
| `P-PLAYER` | PC 播放器 | `Player.kt`, `VideoEngine.kt`, `SeamlessAudioBus.kt`, `PlaybackPrefetch.kt` | 起播、切集、清晰度、画面增强开关、倍速、队列、预取、看门狗、历史、弹幕、评论；1.2.171 起把舞台物理尺寸防抖传给引擎按窗口直出；1.2.176 历史/续播点自然播到片尾允许切一次下一集；1.2.177 下一集后台预热首帧/首段音频，片尾用持久共享声卡接管，失败自动回退；1.2.178 探测只接受完整时长/帧率/画幅/音轨信息，半截结果重试或明确提示，不再误用 25fps/时长0 | `P-DETAIL`, `P-HISTORY` | `D-PLAY`, `D-HISTORY`, `D-SOCIAL`, `X-PC-ENGINE` |
| `P-FEED` | PC 刷剧 | `FeedPlayerScreen.kt` 的 `FeedPlayerPage`，`Player.kt` 的 embedded 模式 | 整屏连播、换剧、预览不记历史 | `P-SHELL` | `D-CATALOG`, `D-PLAY` |
| `P-LOGIN` | PC 登录/配对 | `PcLogin.kt`, `PcLoginScreen.kt` | 短信 MFA、账号 cookies、匹配码同步 | `P-SHELL`, `P-LIBRARY` | `D-ACCOUNT`, `C-API` |
| `P-DONATE` | 打赏浮层 | `Donate.kt` | 展示打赏码，不接支付 SDK | `P-SHELL` | `C-UI`（码资源） |

### 2.3 L1 Android 页面与交互

| ID | 节点 | 关键文件 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `A-SHELL` | App/导航/侧栏 | `MainActivity.kt`, `App.kt`, `Screen.kt` | 初始化、路由栈、侧栏、返回、Pad/TV 适配 | `S-PAD`, `S-TV` | `A-HOME`…`A-LOGIN` |
| `A-HOME` | 首页 | `HomeFeed.kt`, `FreshHomeBootstrap.kt`, `FreshDisplayAudit.kt`, `Ui.kt` | 三 tab、80dp 紧凑焦点信息条、竖向海报速览网格（TV 7 列/Pad 5 列）；不做首页继续看；2.2.298 焦点信息用本次列表快照，首包写 FreshAudit；2.2.299 取消“猜你喜欢”和“继续发现”分组标题统一进网格；2.2.300 TV 改为 7 列放大卡片，一屏完整显示两排 14 部，卡片自适应完整圆角；首屏最多自动补两排（14–15 张），之后仅用户主动下翻接近底部才补下一批 | `A-SHELL` | `D-CATALOG`, `D-DETAIL` |
| `A-FEED` | 刷剧 | `FeedScreen.kt`, `FeedPreload.kt`, `App.kt` | 整屏连播、上下换剧；TV 首次只选三个分类，播放中返回为简洁底部面板；打开面板暂停、退出真正回首页并清空现场/预载；2.2.298 邻剧预载按内存自适应、窗口内任务复用/升级接管，退出取消旧任务；2.2.301 返回菜单精简为退出刷剧/换分类/屏蔽这部剧，返回键继续播放，菜单与分类选择焦点闭环不再漏到侧栏 | `A-SHELL` | `D-CATALOG`, `D-PLAY`, `X-AN-CACHE` |
| `A-DETAIL` | 详情页 | `DetailScreen.kt` | 详情、选集、季、剧评、相关推荐、继续看；fresh 详情先显示，账号状态/历史后台补并局部重试；简介折叠、每 50 集分段、返回实际播放集焦点；2.2.299 删除“快速跳集”整块，上方选分段、下方直接显示该段剧集 | `A-HOME` 等 | `D-DETAIL`, `D-PLAY` |
| `A-PLAYER` | 播放页 | `PlayerScreen.kt` | 起播、队列、预取、无缝切集、看门狗、历史、进度上报；活跃详情短窗/现拉、重试防连按、媒体键；2.2.298 刷剧起播用 takeOrAwait 接管在途预载（6s 总超时），低内存电视后续集预取上限 2；2.2.302 修复 TV 按 ↓ 唤出控制条后因按钮持有焦点导致 5 秒计时失效，隐藏时归还全屏焦点；2.2.303 播放器日志接入 app.log，卡顿/错误/起播失败记录 series、episode、vid、pos、state、buffer、errorCode 并即时上传 | `A-DETAIL`, `A-HOME` | `D-PLAY`, `D-HISTORY`, `D-LOG`, `X-AN-EXO` |
| `A-CHROME` | 播放控制条 | `PlayerChrome.kt` | 进度条、播放/暂停、上下集、倍速、清晰度、选集、弹幕设置；2.2.302 TV 按 ↑/↓ 唤出后焦点停在按钮行也按 5 秒无操作自动收起，暂停/浮层/弹幕输入时保持显示 | `A-PLAYER` | `D-PLAY`, `D-SOCIAL` |
| `A-MISC` | 其余页面 | `FindScreens.kt`、`RankScreens.kt`、`NewScreens.kt`、`RecordsScreens.kt`、`ReserveScreens.kt`、`AccountScreens.kt`、`SettingsScreen.kt`、`CreatorScreens.kt` | 找剧、排行、新剧、历史、独立收藏页、预约、我的、设置、演职员；追更和点赞功能、页面、角标与通知任务已删除；收藏页走 `/api/shelf-cards` 批量直出并支持管理取消收藏 | `A-SHELL` | `D-CATALOG`, `D-HISTORY`, `D-ACCOUNT`, `D-SETTINGS` |
| `A-SOCIAL` | 评论/弹幕/打赏 | `CommentsPanel.kt`, `Danmaku.kt`, `DonateDialog.kt` | 单集评论、剧评、弹幕窗口/发送、打赏码；2.2.298 TV 评论焦点组、48dp 操作、回复展开/失败重试，发送绑定剧集/评论/代次防串台 | `A-PLAYER`, `A-MISC` | `D-SOCIAL` |
| `A-LOGIN` | 登录/配对 | `Login.kt`, `LoginScreen.kt` 账号区 | 短信 MFA、账号 cookies、匹配码；2.2.298 TV 配对码 52dp 输入框，先聚焦确定后再调键盘、返回先收键盘，失败重试落焦 | `A-MISC` | `D-ACCOUNT`, `C-API` |

#### 2.3.1 TV 界面与遥控标准（2027-01-01 新增）

- `A-TVUI` — TV 界面骨架 / 组件与动效标准：TV 苹果浅色风的唯一版式/组件/动效标准。画布 960×540dp（1080p@density2.0，设计稿 px÷2=dp/sp）；颜色与字号令牌、TvTopNav（32dp）/分段/按钮/海报卡(211.5dp)/玻璃卡(仅展台·详情头·我的三处)/榜单行(50dp)/选集格(27dp) 契约；7 条禁止清单（禁省略号裁字、焦点不变灰不缩放、禁描边、禁卡片套框、禁删组件、禁 px 直当 dp、页面代码零字面色值）。权威文档 `手册/TV端/TV界面框架手册.md`；可点击全 App 骨架原型（含组件&动效库页）：桌面 `骨架重新制定版-20270101/骨架版-可点击体验.html`。改任何 TV 页面前必须过本节点。
- `A-TVREMOTE` — TV 遥控器操作逻辑标准：导航层/内容区分层锁定（方向键不跨层）；导航仅确认键进内容区（详情默认焦点=「从第 1 集开始」），内容区返回键回导航当前项；上下寻焦=最近一行优先（垂直 1 / 横向 0.1），左右=同行重叠最近；找剧筛选=覆盖式下拉（打开锁焦点、X 关闭回筛选按钮、重置回面板首选项）；状态变化焦点保持（分段/选集/页签/开关/管理态）；弹窗焦点隔离（打赏关闭回「打赏」导航项）；滚动=焦点整行对齐顶/底，不切半行。权威文档 `手册/TV端/TV遥控器操作逻辑手册.md`（§9 逐页面操作逻辑总表）；自动验证脚本 `backup/tv-beautify-studio/skeleton_v2/test_remote.py / test_remote2.py / test_reach.py`。
- 边：`A-SHELL` → `A-TVUI`（界面标准）、`A-SHELL` → `A-TVREMOTE`（遥控标准）、`A-TVREMOTE` → `A-TVUI`（交互约束）。**改 TV 端任何页面/交互，先读这两个节点再动手。

> **手册统一入口**：所有设计/交互/工程手册统一归口 `D:\开心果总代码仓库\手册\00-手册总目录与规矩.md`（2027-01-01 起，不在本文件维护手册副本）。**

### 2.4 L2 客户端领域

| ID | 节点 | 关键文件 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `D-CATALOG` | 内容目录 | `Api.landpage/tab/search/rank/new/calendar/heat`；`HomeFeed.kt`；`RankScreens.kt`；`NewScreens.kt` | 首页/找剧/排行/新剧/日历的数据编排；删除业务列表缓存与 FeedCache，只显示本次请求数据；2.2.297 首页解析保留 FeedShelf 分组、更新文案和推荐理由；2.2.298 首页 Hero 用本次列表快照即时摘要，不再为切换拉完整详情，首包写 FreshAudit 对账；PC 找剧现拉并只恢复筛选/搜索词/滚动，核心结果先出、热度后台补 | `P-HOME`…`P-NEW`, `A-HOME`, `A-MISC` | `C-API`, `C-MODEL` |
| `D-DETAIL` | 详情/选集/季 | `DetailScreen.kt` 两端；`Api.fetchSeriesDetailFresh/seasons/reviews/related` | 详情、集数映射、季切换、相关推荐、剧评；Android 展示路径不做小时级缓存 | `P-DETAIL`, `A-DETAIL` | `C-API`, `C-MODEL`, `D-HISTORY` |
| `D-PLAY` | 播放编排 | `PlayerScreen.kt`, `Player.kt`, `PlaybackSession.kt`, `PlaybackSourcePlanner.kt`, `PlaybackGuard.kt`, `PlayerUiState.kt`, `PlaybackPrefetch.kt`, `FeedPreload.kt` | 选档、取流、预取、队列、无缝切集、看门狗、清晰度/倍速；状态/选源/看门狗/UI 状态已分层；2.2.298 FeedPreload 按内存预算复用/接管任务，6s takeOrAwait 超时回退并关闭 RemoteVideo | `P-PLAYER`, `P-FEED`, `A-PLAYER`, `A-FEED` | `C-API`, `C-PROXY`, `C-MEDIA`, `X-PC-ENGINE`, `X-AN-EXO`, `D-HISTORY` |
| `D-HISTORY` | 历史/续播 | `HistoryStore.kt`, `PcHistoryStore.kt`, `HistoryRepository.kt`, `Api.historySync/reportProgress` | 记录真实播放、续播秒数、跨端合并、历史页；合并策略收口在共享 `HistoryRepository`（LIMIT=1500 + 试看保护：低集数短播放<60s 不顶掉高进度，服务端 history_store.py 同规则）；⚠️安卓写历史/报官方必须读 `curIndex/curEpisodes`（remember(startIndex) 换集会重建状态对象，LaunchedEffect(player) 循环攥着旧值——2.2.190 连播历史卡旧集数事故根因） | `P-PLAYER`, `A-PLAYER`, `P-HISTORY`, `A-MISC` | `X-PC-STORE`, `X-AN-STORE`, `C-API`, `V-HIST` |
| `D-ACCOUNT` | 账号/书架 | `Login.kt`, `PcLogin.kt`, `Api.shelf/reserve/pair/refreshPairState` | 登录、配对、收藏、预约（取消点赞/追更）；收藏 ID 按批走 `/api/shelf-cards` 一次补齐标题/封面；`refreshPairState` 让主设备每 2 分钟/进我的页把最新登录凭证推回服务器 canonical 匹配码，副设备自动拉新凭证，修复匹配码旧 Cookie 过期导致 TV 历史只有 4 条、收藏为空的问题 | `P-LIBRARY`, `A-MISC`, `A-LOGIN` | `C-API`, `C-SIGN`, `X-PC-STORE`, `X-AN-STORE` |
| `D-SOCIAL` | 评论/弹幕 | `CommentsPanel.kt`, `Danmaku.kt`, `Player.kt` 弹幕层 | 单集评论、剧评、回复、点赞、弹幕拉取/发送/渲染；2.2.298 评论/回复严格解析区分空列表与接口失败，页面可显示错误态与重试 | `P-PLAYER`, `A-PLAYER`, `A-SOCIAL` | `C-API` |
| `D-SETTINGS` | 设置/缓存 | `SettingsPage` 两端，`Store`/`PcStore` | 播放设置（PC 含画面增强）、服务配置、缓存清理、刷剧屏蔽折叠管理、关于/更新入口；2.2.301 默认收起并显示已屏蔽数量，展开可逐条恢复、全部恢复或收起 | `P-SHELL`, `A-SHELL` | `X-PC-STORE`, `X-AN-STORE`, `C-STATE`, `D-UPDATE` |
| `D-UPDATE` | 更新 | `Updater.kt` 两端，`UpdateProvider.kt`, `ListUpdate.kt` | 检查清单、下载、sha256、安装/重启 | `P-SHELL`, `A-SHELL`, `D-SETTINGS` | `V-STATIC`, `X-PC-UPD`, `X-AN-UPD` |
| `D-LOG` | 客户端日志 | `ClientLog.kt`, `LogUploader.kt`, `FreshDisplayAudit.kt`, `Log.kt`, `MainActivity.kt` | 本地日志、脱敏、上传到 `/api/clientlog`；2.2.298 FreshAudit 用 SHA-256 短哈希记录响应/显示 ID、stale 数量与 age；2.2.303 播放器日志接入 `app.log`，关键事件约 180ms 聚合后即时上传、连续事件合并、失败 1.5/4/10 秒重试，普通日志仍每 10 分钟增量；按上传前快照边界记 offset | 各页面/播放器 | `V-SERVE`, `X-PC-UPD`, `X-AN-UPD` |

### 2.5 L3 客户端共享核心

| ID | 节点 | 关键文件 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `C-API` | API/签名/网络 | `android/core/.../Api.kt` **和** `src/main/kotlin/com/hongguotv/pad/Api.kt` | 所有上游内容接口、服务器代取、取流、历史、书架、评论、弹幕；Android 2.2.296 共享 OkHttp、可中断调用、refresh/cached/age 硬门槛、剥离旧热度 rec_text；2.2.298 cloudShelfIds 去重并保持收藏时间倒序，episodeCommentsStrict/commentRepliesStrict 区分接口失败与空结果；PC 找剧/搜索增加严格失败模式，并可先返回核心结果、在页面后台补热度 | 所有 `D-*` | `C-SIGN`, `V-SERVE`, `V-PLAYINFO`, `U-CONTENT` |
| `C-SIGN` | 本机签名 | `LocalSign.kt`, `sign/Argus.kt`, `Gorgon.kt`, `Helios.kt`, `Medusa.kt`, `AesV3.kt`, `Signer.kt` | 生成上游要求的签名头/设备头 | `C-API` | `U-PASSPORT`/上游接口 |
| `C-MODEL` | 模型/小缓存 | `Models.kt`, `DetailCache.kt`, `RankMetaFallback.kt` | `SeriesCard`/`SeriesDetail`/`Episode`/`PlayTier`/`FeedShelf`；2.2.297 增加本次响应 reasonText/updateText 与首页分组；详情 LRU 仅作活跃短窗/播放中转 | 所有 UI/领域 | `C-API` |
| `C-MEDIA` | CENC 解密 | `MediaCrypto.kt`（两端逐字一致） | 解析 MP4 样本表、派生内容密钥、AES-CTR 解密 | `C-PROXY`, `R-TRANSCODE` 的 Java 副本 | 上游加密 MP4 |
| `C-PROXY` | 直链代理 | `Playback.kt` 的 `RemoteVideo`、`StreamProxy` | 拉 1MB 头部、准备样本表、本地 HTTP 代理、Range/短读处理 | `D-PLAY` | `C-MEDIA`, `U-CDN` |
| `C-STATE` | 全局契约 | `App.kt` 两端 | `loggedIn`、cookies、`maxHeight`、`playBases`、`historyBase`、设备身份、历史接口 | 两端 App | 所有 `D-*`/`C-API` |
| `C-UI` | 主题/组件 | `Ui.kt`, `Theme.kt`, `UiMemo.kt` | 颜色、字体、卡片、按钮、焦点、布局口径 | 所有页面 | — |

### 2.6 L4 平台适配

| ID | 节点 | 关键文件 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `X-PC-STORE` | PC 本地库 | `PcStore.kt`, `PcHistoryStore.kt` | 设置（含画面增强开关）、账号、历史、收藏/预约、缓存统计 | `D-HISTORY`, `D-ACCOUNT`, `D-SETTINGS` | `%APPDATA%/KaixinguoPC` |
| `X-PC-ENGINE` | PC 播放引擎 | `VideoEngine.kt` | 启动/控制 ffmpeg 进程、探测、seek、音量、倍速、暂停；接收舞台尺寸直出（最高长边 2560），非阻塞 GPU 预热/运行期失败或卡死自动回退 CPU，旧播放代不污染新队列；1.2.178 probe 仍限时 5 秒防挂死，但完整拿到时长/帧率/画幅/音轨才接受，半截结果重试且记录诊断日志 | `P-PLAYER` | `X-PC-ENHANCER`, 本机 `ffmpeg` |
| `X-PC-ENHANCER` | PC 画面增强 | `VideoEnhancer.kt`, `anime4k_chain_m.glsl` | GPU `libplacebo` EWA Lanczos sharp/anti-ringing/deband + Anime4K De-Ring/Clamp/Restore CNN M/Upscale CNN x2 M + CAS 0.8 + USM 0.3；有效帧率≤30.5 走 GPU，高倍速回退 CPU，>45fps 长边降到 1920；不改服务端码流与源片画风 | `X-PC-ENGINE` | 本机 `ffmpeg` / GPU |
| `X-PC-PREFETCH` | PC 预取 | `PlaybackPrefetch.kt` | 预热下一集直链/头部/代理，最多按设置 N 集 | `P-PLAYER` | `C-API`, `C-PROXY` |
| `X-PC-UPD` | PC 平台服务 | `Updater.kt`, `ClientLog.kt`, `Resolver.kt` | MSI 更新、日志上传、ffmpeg 路径解析 | `D-UPDATE`, `D-LOG` | `V-STATIC`, `V-SERVE` |
| `X-AN-STORE` | Android 本地库 | `Store.kt`, `ShelfStore.kt`, `HistoryStore.kt` | SharedPreferences：设置、账号、历史、书架、缓存清理 | `D-HISTORY`, `D-ACCOUNT`, `D-SETTINGS` | `hongguo_pad` prefs |
| `X-AN-EXO` | Android 播放引擎 | Media3 ExoPlayer 1.4.1 + `PlayerScreen` 队列 | 硬解/软解、播放列表、事件、首帧、错误恢复 | `A-PLAYER` | `C-PROXY` |
| `X-AN-GO` | Android 本机取流 | `DeviceResolver.kt` + `openhongguo.jar`（gomobile） | 本机 Go 签名/取流兜底，`LocalResolverProvider` | `C-API` | `R-STREAM` 同类逻辑 |
| `X-AN-CACHE` | Android 预载 | `FeedPreload.kt` | Android 2.2.296 删除刷剧磁盘缓存与业务卡片缓存；只做当前刷剧会话邻剧预载，离开释放；2.2.298 普通设备后 4 部/前 2 完整、低内存电视后 2 部/前 1 完整，同剧单任务、轻量升级完整先等旧任务退出，takeOrAwait 6s，clear 取消 inFlight+retiring，runInterruptible，失败/取消/过期关 RemoteVideo | `A-FEED` | 当前会话内存 |
| `X-AN-UPD` | Android 平台服务 | `Updater.kt`, `LogUploader.kt`, `UpdateProvider.kt` | APK 清单/ABI 选择/下载/sha/安装、日志上传 | `D-UPDATE`, `D-LOG` | `V-STATIC`, `V-SERVE` |
| `X-BUILD` | 构建/签名/参数 | `build.gradle.kts` 两端，`tools/release.py` | 版本号、私有 `-P` 参数、flavor、ABI 拆分、MSI、签名 | 发布者 | `S-PC`, `S-PAD`, `S-TV` |

### 2.7 L5 服务端入口

| ID | 节点 | 关键位置 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `V-DUAL` | 双协议网关 | `/opt/hgtv-update/dual_server.py`，8081/TLS | `/api/admin*` 反代 8080（静态/看板），`/sign` 与其余 `/api/*` 反代 8082；静态/官网；`/get/*` 302 到下载节点；**静态 Range 支持 HTTP keep-alive**（播放器连续 Range 不再每条重建 TLS，2026-11-21） | 公网/隧道/浏览器 | `V-SERVE`, `V-API`, `V-STATIC` |
| `V-SERVE` | 静态/看板进程 | `/opt/hgtv-update/serve.py`（ROLE=static），8080，`hgtv-update.service` | 静态文件/Range、`/admin`、`/api/admin*`；其余 `/api/*` 反代 8082 | 客户端、官网 | `V-API`, `V-STATIC`, `V-ADMIN` |
| `V-API` | 内容 API 进程 | `/opt/hgtv-update/serve.py`（ROLE=api），8082，`hgtv-api.service` | `/api/fetch`、`sign`、`playinfo`、`history`、`heat`、`chart`、`rankmeta`、`seasons`、`family`、`clientlog`、`flags`、`transcode/status`；不提供静态/看板 | `V-SERVE`, `V-DUAL` | `V-RELAY`, `V-PLAYINFO`, `V-HEAT`, `V-HIST` |
| `V-RELAY` | 上游代取/缓存 | `/opt/hgtv-update/relay.py` | 代签、代拉、TTL/SWR/磁盘缓存、feed-cache | `V-API` | `R-SIGN`（服务器 9100）、`U-CONTENT` |
| `V-PLAYINFO` | 取流中转 | `/opt/hgtv-update/playinfo.py` | 30min 成功缓存、15s 负缓存、快速重试、解 key/直链；202 pending + job 轮询 | `V-API` | `R-STREAM` |
| `V-HEAT` | 热度/榜单元数据 | `heat.py`，`serve.py` 的 chart/rankmeta | 热度 6h 缓存、榜单元数据 10min、缺热度回填 | `V-API` | `U-CONTENT`, `I-STATE` |
| `V-HIST` | 历史/日志 | `history_store.py` 的 `history_merge`、`serve.py` 的 `/api/history`、`clientlog` | 历史合并（唯一模块）、客户端日志、访问流水；Phase 12 已删 `/sync`/room | `C-API`, 两端日志 | `I-STATE` |
| `V-STATIC` | 静态/发布物 | `/srv/hgtv-update` | APK/MSI、`version-*.json`、官网、`tech-tree.html`、`/transcode/*`、镜像清单 | `V-DUAL`, 更新器, 看板 | `I-STATE`, `I-TUNNEL` |
| `V-ADMIN` | 看板 | `admin.py`、`serve.py`（ROLE=static）`/api/admin`、`/api/admin/stats`、`/api/admin/tree`，`admin.token` | 运行数据 + 架构世界树（读取 `/srv/hgtv-update/tech-tree.html`） | 管理员 | `I-STATE`, 日志, `V-STATIC` |

### 2.8 L6 解析、转码、上游与基础设施

| ID | 节点 | 关键位置 | 职责 | 上游 | 下游 |
|---|---|---|---|---|---|
| `R-STREAM` | 签名取流服务 | `/opt/research/streamsrv`，9110，Go | `/play` 缓存 25min/400 条；只走 oroplay；bvc2-only 返回 202 pending；`/transcode` 代理 job 查询 | `V-PLAYINFO` | `R-ORO`, `R-SIGN`, `U-PLAY` |
| `R-ORO` | 真签名解析 | `/opt/research/oroplay.js`，9118，Node | **v5 优先**：先调 `R-V5`，失败/空/超时回 `R-ORACLE`；`bytevc1`（HEVC）直接透传；VVC/AV1 先取 `fallback_api` 兼容档（1080P HEVC/H.265），最后才转码；**命中已转码文件时直接返回 `/transcode/<vid>_<h>_v4.mp4`（画质版），不再打上游；旧 `_v3` 只在转码失败时兜底**（2026-11-21）；返回前强制过滤 `bytevc2`；旧 video_tab 仅诊断兜底；异步转码 job（30min/200 条，可轮询） | `R-STREAM` | `R-V5`, `R-ORACLE`, `R-SIGN`, `R-TRANSCODE`, `U-PLAY`, `U-CDN` |
| `R-V5` | v5 纯 HTTP 签名 | `/opt/research/v5/v5resolver.js`，127.0.0.1:9119；`playback-v5-sign.js`、`mobile-playback-v5.js` 等 | 匿名设备注册 + Android `v04.10.03` v5 签名 + gzip mobile 模型；VVC/AV1 集调 `fallback_api` 的 `codec_type=3/1` 取 1080P HEVC/H.265；单设备、1.2s 间隔、空响应 90s 冷却 | `R-ORO` | `U-PLAY` |
| `R-ORACLE` | Android 官方 App oracle | `/opt/research/oracle_parent.py` + `resolve_one.py` + `oracle_resolver.js`，9120；redroid Android 13 容器 + 官方红果 App + Frida | oroplay 的**兜底**：v5 失败/空/超时时按 vid 让官方 App 用自己的签名/TTNet 取模型，返回 1080p/720p 等全部档位；容器/systemd 开机自启 | `R-ORO` | `U-PLAY`, `U-CDN` |
| `R-SIGN` | 签名/设备池 | 9100/9101/9099，`playback-sign.js`, `playback-device.js`, `sign-server.jar` | 上游签名、设备身份注册/轮换、Argus/Ladon | `C-API`, `V-RELAY`, `R-ORO` | `U-PASSPORT`/上游 |
| `R-TRANSCODE` | VVC/AV1 转码 | `/opt/research/transcode/do_transcode.py`, `extract_vvc.py`, `DecryptMp4.java` | 下载加密 MP4 → Java 解密 → H.264/HEVC/AV1 直接解 MP4（AV1 裸流会音频-only），VVC 才抽 Annex-B → ffmpeg H.264；**画质对齐同行：不放大、VAAPI CQP23（x264 veryfast CRF23 兜底）、AAC 音频 copy、maxrate 4.5Mbps、接近 16:9 归一到 1920；输出 `_v4.mp4`**；磁盘剩 <8GB 自动删最旧；**容器标 `av01` 但 1 秒解码失败时按 VVC 重新抽取**；输出必须 ffprobe 有视频轨，否则删除报错 | `R-ORO` | `C-MEDIA`（Java 副本）, 本机 ffmpeg, `V-STATIC` |
| `R-LIVE` | 冷启动边转边播 | `/opt/research/transcode/do_live.py`，输出 `/srv/hgtv-update/transcode/live/<vid>/` | 没有 v4 缓存的 VVC 集：下载/解密后直接写 **4 秒 fMP4 分片 + EVENT 播放列表**（`index.m3u8`），客户端几秒起播；后台跑完把分片拼回 `_v4.mp4` 供下次秒开；换集杀掉旧边转进程、warm 转码让路；分片目录 3 小时清理 | `R-ORO` | `C-MEDIA`（Java 副本）, 本机 ffmpeg, `V-STATIC` |
| `U-CONTENT` | 番茄内容接口 | `api5-normal-lq.fqnovel.com` 等 | 首页/详情/搜索/排行/日历/追更/评论/弹幕/历史/演职员 | `C-API`, `V-RELAY` | — |
| `U-PLAY` | 番茄播放模型 | `multi_video_model/v1`、`fallback_api`、`video_meta/codec_type` | 档位、编码、密钥种子、兼容接口 | `R-STREAM`, `R-ORO`, `R-V5` | — |
| `U-CDN` | 视频/图片 CDN | 字节 CDN | 加密 MP4、封面、头像 | `C-PROXY`, 转码下载 | — |
| `U-PASSPORT` | 登录/MFA | 番茄 passport | 短信登录、MFA、cookies | `D-ACCOUNT`, `C-SIGN` | — |
| `I-TUNNEL` | 公网通道 | Cloudflare（`hgtv.fabao.xin` / `tc.fabao.xin`→8081 / `kxg.fabao.xin`）、樱花 frpc（仅 `dl.fabao.xin` 真证书，44468）；cpolar 已删 | 公网分流：**小请求主走樱花(dl，低延迟)**、**转码大文件走 CF(tc→8081，高吞吐+分段206)**、官网/看板走 CF(hgtv/kxg) | 客户端 | `V-DUAL` |
| `I-GITHUB` | GitHub Release 更新镜像 | `github.com/Arkbiubiubiu/kaixinguo/releases`（公开），`axisnow.gh-proxy.org` / `gh-proxy.org`、`dl.fabao.xin:44468`，`/srv/hgtv-update/github-release-tag` | 更新包公开托管 + 国内加速镜像；**固定 tag**（latest/download 会被 CDN 缓存旧内容）；下载线路 axisnow→gh-proxy→dl.fabao.xin（真证书兜底），已去 frp-bar 自签与 cpolar；客户端不再“信任所有证书”；官网 `/get` 302 到这里；PC/安卓/TV 统一 3 段下载 | `X-BUILD`, `D-UPDATE`, `S-WEB` | — |
| `I-STATE` | 服务端状态 | `/var/lib/hgtv-sync` | 历史、房间、feed-cache、heat、clientlogs、access 流水、admin token | `V-*` | 磁盘 |
| `I-SYSTEMD` | 守护/备份 | systemd units、`mirror_watchdog`、`cloudflared_watchdog` | 服务常驻、镜像发现、隧道守护、备份 | 运维 | `V-*` |

> **v5 主路径已切换（2026-11-17）**：`oroplay` 先调 `R-V5`（9119），失败/空/超时回 `R-ORACLE`（9120），旧 video_tab 仅诊断。VVC/AV1 集不硬转：先用模型 `fallback_api` 的 `codec_type=3/1` 取 1080P HEVC/H.265；4 个历史音频-only AV1 缓存已隔离，`R-TRANSCODE` 增加“输出必须有视频轨”校验。实测 7 部常规 + 4 个 AV1 集全部 5 档、0 空响应、无 `bytevc2` 返回。
> **公网分流（2026-11-21 实测定，见 I-TUNNEL）**：小请求（内容/取流/历史/签名）主走**樱花 `dl.fabao.xin`**（延迟 0.13s，比 CF 0.86s 快约 6.8 倍）；**转码大文件输出域名由 `dl.fabao.xin` 改为 `tc.fabao.xin`（Cloudflare→8081，支持 Range 206 + keep-alive，实测 4.4MB/s vs 樱花 1.3MB/s）**——此前"漫剧看几秒后每秒卡一下"即转码片走樱花带宽/断流所致；官网/看板走 CF（hgtv/kxg）。`oroplay.js`/`do_transcode.py`/`do_live.py` 的转码 URL 基址已改为 `https://tc.fabao.xin/transcode/`。

---

## 3. 关键数据流

### 3.1 内容读取（首页/找剧/排行/新剧/详情）

```mermaid
flowchart LR
  UI["P-HOME / A-HOME / P-FIND / A-MISC"] --> DOM["D-CATALOG / D-DETAIL"]
  DOM --> API["C-API<br/>Api.landpage / tab / search / rank / detail"]
  API -->|优先| FETCH["V-SERVE /api/fetch"]
  FETCH --> RELAY["V-RELAY<br/>代签 + TTL/SWR + feed-cache"]
  RELAY --> UP["U-CONTENT 番茄内容接口"]
  API -->|兜底| LOCAL["C-SIGN + 本机直连"]
  LOCAL --> UP
  API --> MODEL["C-MODEL<br/>SeriesCard / SeriesDetail / DetailCache"]
  MODEL --> UI
```

**契约**：`/api/fetch` 返回 `{text,cached,age,tookMs}`；客户端要按 `Content-Encoding` 解 gzip。
缓存 TTL 由 `relay.ttl_for` 决定：搜索 120s、tab 900s、detail 1800s、player 300s、cell/rank 300s。

### 3.2 播放（最关键的一条）

```mermaid
flowchart TB
  UI["P-PLAYER / A-PLAYER"] --> PLAY["D-PLAY<br/>选档 / 预取 / 队列 / 看门狗"]
  PLAY --> API["C-API.play<br/>POST /api/playinfo (X-Token, 70s)"]
  API --> PI["V-PLAYINFO<br/>30min 缓存 / 15s 负缓存 / 3 次重试"]
  PI --> SS["R-STREAM 9110<br/>25min 缓存"]
  SS --> ORO["R-ORO 9118<br/>真签名 + 主接口"]
  ORO --> FALLBACK{"主接口全是 bvc2?"}
  FALLBACK -->|是| FB["兼容接口<br/>codec_type=0&force_codec=h264"]
  FALLBACK -->|否| TIERS["正常 hvc1/avc1 档位"]
  FB --> QUAL{"最高档 < 720?"}
  QUAL -->|是| TX["R-TRANSCODE<br/>VVC → H.264"]
  QUAL -->|否| TIERS
  TX --> STATIC["V-STATIC /transcode/*_v3.mp4"]
  TIERS --> CDN["U-CDN 加密 MP4"]
  STATIC --> PROXY["C-PROXY<br/>RemoteVideo + StreamProxy"]
  CDN --> PROXY
  PROXY --> CRYPTO["C-MEDIA<br/>MediaCrypto 解密"]
  CRYPTO --> EXO["X-AN-EXO ExoPlayer<br/>Pad/TV"]
  CRYPTO --> FFMPEG["X-PC-ENGINE ffmpeg<br/>PC"]
```

**不可破坏的约束**：

- 服务端永远不要把 `bvc2` 直接返回给客户端；`streamsrv` 的 `hasPlayable` 会剔除，`oroplay` 返回前还会强制过滤一次。
- `bytevc1` 是标准 HEVC（`hvc1`），PC 的 FFmpeg 内核和安卓/TV 的 MediaCodec 都能直接解，**不要转码**；`bytevc2`/`bvc2`/AV1 先取模型 `fallback_api` 的 `codec_type=3`（HEVC）或 `1`（H.265），拿到兼容 1080P 就直接用；只有兼容接口也无解才由 `R-TRANSCODE` 转 H.264。
- 转码输出必须 `ffprobe` 能看到视频轨；AV1 源不要把裸流喂 `-f av1`（会只写出 AAC、音频-only），H.264/HEVC/AV1 直接用解密后的 MP4。没有视频轨就删除并报错，绝不返回音频-only。
- 转码输出 URL 必须走有效证书域名（`dl.fabao.xin:44468` / `kxg.fabao.xin`），不要再用自签 `frp-bar.com`。
- 客户端 `/api/playinfo` 读超时 70s，给 1080 转码/排队留时间；5xx 立即换地址/回退，不反复等。
- 预取只备后面 3 集档位/头部；`PREFETCH_AHEAD=3`；播放队列按集号判重，不能按代理地址判重。
- 切集/证书错误先清档位缓存和 ExoPlayer 队列，再重取当前集，禁止让播放器自己连跳。
- 卡顿看门狗 8 秒不动重取；第一次降 720，最多 2 次。

### 3.3 历史与续播

```mermaid
flowchart LR
  PL["P-PLAYER / A-PLAYER<br/>真实播放 > 3 秒"] --> DOM["D-HISTORY<br/>recordPlayback(ep, pos, at)"]
  DOM --> STORE["X-PC-STORE / X-AN-STORE<br/>本地历史"]
  DOM --> SYNC["C-API.historySync<br/>+ reportProgress"]
  SYNC --> SRV["V-HIST /api/history<br/>最近真实播放者胜"]
  SYNC --> OFF["U-CONTENT read_history<br/>官方历史"]
  SRV --> OTHER["另一台设备"]
  OFF --> OTHER
  OTHER --> MERGE["mergeHistory<br/>at 最新者胜，0 秒不覆盖"]
  MERGE --> READ["P-HISTORY / A-MISC / P-DETAIL / A-DETAIL / P-HOME / A-HOME"]
  READ --> PL
```

**当前语义（2.2.170）**：

- 历史 = 最近一次**真实播放**：本次进入这一集后真播超过 3 秒才写，写 `episode + positionMs + at`。
- 换到更低集数正常看，历史也照实回退；不再“只增不减”。
- 只点开、1 秒退出、续播集点开即退，不写历史。
- 合并：`at` 最新者胜；`positionMs=0` 的旧“只点开”记录不能覆盖已有真实播放位置；`at` 相同再比集数/秒数。
- 入口必须带 `episode + positionMs`：`Screen.Play(id, ep, pos)` / `Route.Player(id, ep, pos)`。
- 官方 `reportProgress` 只在播放 5 秒后/20 秒节拍/退出补报，不在进入集数时立刻报。

### 3.4 登录与设备配对

```mermaid
flowchart LR
  LOGIN["A-LOGIN / P-LOGIN"] --> SIGN["C-SIGN / C-API.passport"]
  SIGN --> PASS["U-PASSPORT 短信/MFA"]
  LOGIN --> PAIR["匹配码 pairUpload/pairFetch"]
  PAIR --> ROOM["V-HIST /sync<br/>room-*.json"]
  ROOM --> STATE["cookies / 账号状态"]
  STATE --> API["C-API 个性化接口"]
```

**约束**：账号 cookies 只进本地 prefs/服务端 room，不入库、不进日志；不要复用活体客户端身份去打上游。

### 3.5 更新与发布

```mermaid
flowchart LR
  VER["X-BUILD 版本号<br/>pcVersion / versionCode"] --> BUILD["Gradle / MSI"]
  BUILD --> UP["/srv/hgtv-update<br/>APK + MSI + version-*.json"]
  UP --> MAN["version-tv / version-hgpad / version-pc"]
  MAN --> UPD["D-UPDATE<br/>ABI 选择 / sha256 / 安装"]
  UP --> WEB["S-WEB 官网<br/>读取清单 + /get/<file> 302"]
  UPD --> CLIENT["S-TV / S-PAD / S-PC"]
```

**约束**：

- Android 版本号唯一来源：`android/pad/build.gradle.kts`；PC 唯一来源：根 `build.gradle.kts` 的 `pcVersion`。
- 发版必须带全套私有 `-P` 参数（signUrl/playBases/playToken/updateBases/historyBase），否则装到设备上会变成手动配置。
- 清单必须同时有 `path`、`size`、`sha256`、`abis`；ABI 文件名和实际产物一致。
- PC MSI 与 Android APK 都要校验 sha256 后再安装。
- 桌面 APK 目录只放最新 TV/Pad 两个通用包。

### 3.6 日志与看板

```mermaid
flowchart LR
  CLIENT["D-LOG<br/>ClientLog / LogUploader"] --> SRV["V-SERVE /api/clientlog"]
  SRV --> STATE["I-STATE clientlogs/access"]
  STATE --> ADMIN["V-ADMIN /api/admin"]
  DOC["docs/tech-tree.html"] -->|scp 上传| STATIC["/srv/hgtv-update/tech-tree.html"]
  STATIC --> TREE["V-ADMIN /api/admin/tree"]
  TREE --> ADMIN
```

看板顶部有两个页签：**运行数据** 和 **架构世界树**。世界树页签用同源 iframe 加载
`/api/admin/tree?token=…`，也可以点「新窗口打开」全屏看。
看板地址后加 `&tree=1` 可以直接默认打开世界树。

---

## 4. 变更影响矩阵

> 用法：先在左列找到改动类型，再把右列节点全部过一遍；少一个都算漏改。

| 改动类型 | 必须检查的节点 | 额外验证 |
|---|---|---|
| 页面/卡片/hero/布局 | 对应 `P-*`/`A-*` → `C-UI` → `D-CATALOG`/`D-DETAIL`；Pad/TV 两套尺寸 | Pad + TV 截图/焦点；PC 窗口宽度；空态/加载态 |
| API 字段/解析/筛选 | `C-API`（**两份副本**）→ `C-MODEL` → `D-CATALOG`/`D-DETAIL`/`D-SOCIAL`；`V-RELAY` 缓存 | PC/Android 同字段；旧缓存过期；失败态 |
| 榜单/分类/季/热度 | `D-CATALOG`/`D-DETAIL` → `C-API` → `V-HEAT`/`V-RELAY`；`C-MODEL` | tab_type 16/36/39；热度真值 `hot_score`；跨端一致 |
| 取流/播放器 | `D-PLAY` → `C-API.play` → `V-PLAYINFO` → `R-STREAM` → `R-ORO` → `R-TRANSCODE`；`C-PROXY`/`C-MEDIA`；`X-AN-EXO`/`X-PC-ENGINE` | 正常/VVC/兼容接口/转码；证书；切集；预取；卡顿；声音 |
| 历史/续播 | `D-HISTORY` → `X-*-STORE` → `C-API.historySync/reportProgress` → `V-HIST` → `U-CONTENT`；所有播放入口 | 3 秒门槛；低集数；续播秒数；快速点开；跨端 |
| 账号/收藏/追更/预约 | `D-ACCOUNT` → `C-API`（shelf/follow/reserve/pair）→ `C-SIGN` → `U-PASSPORT`；`X-*-STORE` | 未登录态；登录态；配对码；换设备 |
| 评论/弹幕 | `D-SOCIAL` → `C-API` → `U-CONTENT`；`A-SOCIAL`/`P-PLAYER` 渲染 | 未登录；发送；分页；时间轴；TV 焦点 |
| 缓存/TTL | `V-RELAY`/`V-PLAYINFO`/`R-STREAM`/`V-HEAT`；`C-API.tierCache`；`DetailCache` 仅作活跃短窗/播放中转；`X-*-STORE` 清理 | Android 业务列表只接受本次 `refresh=true` 且 `cached=false, age=0`；改 schema 必须换缓存 key/版本 |
| 更新/发版 | `X-BUILD` → 构建产物 → `V-STATIC` 清单 → `D-UPDATE` → `S-WEB` | 版本号；sha256；ABI；签名；私有参数；下载 302 |
| **跨端行为修复**（页面/播放/历史/更新语义） | 对应 `P-*`/`A-*` + **双端 `X-BUILD` 版本号** + `V-STATIC` 清单 + `D-UPDATE` | **双端都要有新版本产物并发布/装机**；跑 `tools/check_versions.py`；只编译不算完成；单端修复要说明原因 |
| **列表页 → 详情 → 返回** | 对应 `A-*` + `UiMemo`、PC `P-*` + `PageMemo` + `D-CATALOG` | Android 只恢复 tab/筛选/搜索/滚动/焦点锚点，业务列表与详情必须本次重拉；禁止旧卡片/旧详情首显。PC 找剧页现拉并只恢复筛选/滚动；其余 PC 列表仍按旧 PageMemo 口径，跨端同步需另行发布 |
| 服务地址/端口/证书 | `X-BUILD` 私有参数 → `C-STATE.playBases/historyBase` → `V-DUAL`/`V-SERVE` → `I-TUNNEL` → `V-STATIC` | 局域网/公网；证书；`/get` 302；旧客户端 |
| 服务端状态/清理 | `V-HIST`/`V-HEAT`/`V-STATIC`/`V-ADMIN` → `I-STATE` | 备份；锁；墓碑；重启；磁盘 |
| 日志/看板 | `D-LOG` → `V-SERVE /api/clientlog` → `I-STATE` → `V-ADMIN` | 脱敏；上传；设备识别；统计口径 |

### 4.1 示例：改“历史写入”

假设要改 `D-HISTORY` 的 3 秒门槛：

- **上游**：`P-PLAYER`、`A-PLAYER`、`P-HISTORY`、`A-MISC`、`P-DETAIL`、`A-DETAIL`、`P-HOME`、`A-HOME` 都会读到历史；
- **下游**：`X-PC-STORE`、`X-AN-STORE`、`C-API`、`V-HIST` 决定保存/合并/上报；
- **孪生**：PC `PcStore` ↔ Android `Store`；Android 详情/首页/排行/新剧/追更入口；
- **服务端**：`V-HIST` 的 `history_merge` 和官方 `read_history`；
- **验证**：真播 3 秒、1 秒退出、低集数、续播秒数、跨端、旧数据。

只改 `Store.kt` 的一个数字，至少要同时看这 12 个节点；否则就会出现“电视修好了，PC 或详情页还是旧的”。

---

## 5. 当前已知不一致 / 风险（这棵树先把它们标出来）

这些不是“新 bug”，是当前代码的真实状态；以后改到相关节点必须一起收口。

1. **Android 排行榜/新剧的播放入口仍写死第 1 集**
   - `android/pad/.../App.kt`：Rank `Screen.Play(it.seriesId, 1)`、NewDrama `Screen.Play(id, 1)`。
   - 与首页/详情/历史/追更的“按历史行续播”不一致。
   - 影响：从排行榜/新剧点播放会丢上次集数和秒数。

2. **PC 详情页“继续看”不带秒数**
   - `DetailScreen.kt` 的 `onPlay(continueIndex)` 只传集数；`Main.kt` 的 `Route.Detail` 映射也不接 `startMs`。
   - PC 播放器优先用本机 `PcStore.posOf`，换设备后可能从 0 秒开始。
   - 历史页入口 `Route.Player(id, ep, pos)` 是带秒数的，两个入口不一致。

3. **PC “首页/找剧/排行/新剧/追更/我的”统一走 `playSeries(id)`**
   - 只读了集数，没有把 `positionMs` 传给 `Route.Player`。
   - 本机有 `posOf` 时能续上；换设备/清缓存后不能。

4. **PC 历史页登录态直接读官方 `officialHistory`**
   - 不经过 `PcStore.mergeHistory`；本地历史和云端历史可能短暂不同。
   - Android 历史页是本地 `Store.history()` + `historySync` 合并，两端读法不同。

5. **`Api.kt` 是两份物理副本**
   - Android `android/core/.../Api.kt` 与 PC `src/main/kotlin/com/hongguotv/pad/Api.kt`。
   - 只允许三处平台差异（取流兜底、ReviewItem.score 解析、设备身份默认值），其余必须逐字一致。
   - 改任何接口字段，两份都要改；否则会出现“一端修好另一端还在”。

6. **`mirror_watchdog` 会改 `version-tv/hgpad.json` 的 `url` 字段**
   - 每 5 分钟把 `url` 写成 cpolar 动态地址；手工写 manifest 时不要只改 `url`，否则会被覆盖。
   - `path`/`sha256`/`abis` 是权威，`url` 只是旧客户端救急通道。

7. **服务端缓存是进程内内存**
   - `V-PLAYINFO`、`V-RELAY`、`R-STREAM`、`V-HEAT` 都有内存缓存；改解析/字段/转码逻辑后必须重启对应服务，否则旧结果会继续命中 TTL。
   - `playinfo` 30min、`streamsrv` 25min、`heat` 6h、`relay` 120s~1800s。

8. **转码是重资源路径**
   - `R-ORO` 转码队列：当前播放优先（最多 2 个），预取最多占 1 个，预取不会堵住当前集；`bytevc1`（HEVC）不转码；VVC/AV1 先走 `R-V5` 的 `fallback_api codec_type=3/1`，只有兼容档也没有才转码。
   - `do_transcode.py` 优先 `h264_vaapi`（RYZEN 5400U 核显，182 秒 1080 实测约 21 秒；原 x264 veryfast 约 72 秒），失败自动回退 x264；H.264/HEVC/AV1 直接解 `dec.mp4`，AV1 裸流会音频-only；输出必须有视频轨，否则删除报错。
   - **画质口径对齐同行（2026-11-21）**：同行 `hongguo-drama` 用 `veryfast / CRF 23 / 原始分辨率 / 音频 copy`；我们原来固定 1800k + 放大 1080 + 重编 AAC，导致 VVC 集发虚。现在改为 VAAPI `CQP 23`（x264 `veryfast CRF23` 兜底）、不放大、AAC 直接 copy、maxrate 4.5Mbps、接近 16:9 时归一到 1920x1080，输出 `_v4.mp4`。
   - **`bv2C` 不等于 AV1**：`MediaCrypto` 为兼容 ExoPlayer 把私有 `bvc2` 一律改写成 `av01`，但部分集的真实码流是 VVC，结果 ffmpeg 报 `No sequence header`、整集转码失败（2026-11-20 用户报「今生向阳而行 S3 第 2 集放不出」）。现在标签为 av1 时先做 1 秒解码试探，失败按 VVC 走 `extract_vvc.py`。
   - `R-ORO.resolve()` 先查 `/srv/hgtv-update/transcode`：已有该 vid 的 `*_v4.mp4`（>100KB）就直接返回，不再请求 v5/oracle；旧 `_v3` 只在转码失败时兜底。上游限流（`200+0` / `video_tab empty`，冷却 90s 全局）时，这一步保证已看过的集照常播。
   - 播放传输：`V-DUAL` 静态 Range 支持 keep-alive（2026-11-21 实测公网同连接 5×1MB≈0.8s/块）；此前每条 Range 重建 TLS，长片容易断粮「放到一半卡住」。
   - **冷启动 HLS：已整体回档删除**（服务端脚本与客户端代码均回到 2.2.203 状态，`do_live.py` 不再被调用）。
   - 转码输出 `/transcode/<vid>_<h>_v4.mp4`，7 天/200 文件清理 + 磁盘剩 <8GB 自动删最旧；改输出命名/主机/证书会同时影响客户端缓存和旧 URL。

9. **旧的 VVC 本地播放器已删除**
   - 客户端统一普通播放器；服务端负责兼容接口/转码。不要再引入第二套播放器/控制条。

10. **测试设备限制**
    - 真机验证只允许 LDPlayer `emulator-5554`；绝不装到用户的电视/平板。
    - 模拟器无法还原 TV/平板的解码器、GPU、SoC 性能；“模拟器正常”不等于真机正常。

11. **客户端 `RemoteVideo` 没有连接重试，单次卡住会长时间停在“正在取流”**
    - 2026-11-17 19:00:59 MiTV，`vid=7703448864409275417`、`rid=a98c6e83`：服务端 `/api/playinfo` 200、v5 403ms 返回 5 档 HEVC；用户 19:01:28 返回、19:01:37 重进后立即恢复。
    - 服务端地址实测 Range 206、12.6MB、HEVC Main 8bit 正常；oracle 未触发（v5 resolve 成功），说明卡在客户端拿到 URL 后的连接/准备阶段，不是签名/上游/兜底。
    - 客户端 OkHttp `readTimeout=30s`，`RemoteVideo.fetch/prepare` 无重试；29 秒间隔与 30 秒超时吻合。返回重进会新建 `RemoteVideo/StreamProxy` 连接，所以恢复。
    - 若复现：改两份 `Playback.kt`，失败/超时换新连接重试一次，优先 `backupUrl`，头部探测超时降到 8–10 秒；需要 PC + 安卓/TV 发版。

12. **刷剧 feed 的 tab 与缓存**
    - 上游真实 tab：`36`=漫剧、`39`=真人剧、`16`=推荐；旧 `3/4/2` 全部回推荐（2026-11-17 实测）。三端默认 `36` 漫剧；PC/安卓 UI 顺序漫剧/真人剧/推荐，TV 按极简设计不显示 tab。
    - 用户要求“每次进入刷剧必须现拉”：从菜单/切 tab 进入一律 loading、清空旧列表并 `Api.firstPage(..., refresh=true)`；服务端 `refresh=true` 会让 relay 丢掉该 URL 的缓存、绕开 `tab/v` 15min / `cell/change` 5min。只有从详情/评论返回同一次刷剧会话才保留当前剧/位置（`feedReturnKeep`）。
    - Android 2.2.296 已删除 `FeedCache` 与启动预热；从侧栏/菜单/切分类重新进刷剧一律清空现拉，只有从详情/播放直接返回同一活跃会话才恢复现场。`UiMemo` 不再保存任何页面的业务卡片或详情。
    - 首页当前固定为 `HomeTab`（推荐/漫剧/真人剧），不再有“继续看 / 下一部 / 自动续播”入口；首页只显示静态骨架或本次 fresh 响应。
    - 首页 2.2.299/2.2.300：上游 `cell_name=猜你喜欢` 只有 3 部，不再单独成模块，“继续发现”分组标题也取消；所有本次卡片统一进竖向速览网格（TV 7 列/Pad 5 列），顶部仅保留 80dp 紧凑焦点信息条，TV 一屏完整显示两排 14 部；7 列利用空出空间放大卡片，卡片不定高、完整圆角，首屏最多自动补两排（14–15 张），之后仅用户主动下翻接近底部才加载下一批，启动不再自动连环补页。
    - 出品方/演职员页 2.2.299：用户明确授权可缓存，资料+全部作品内存缓存 15 分钟（最多 32 个）；同一出品方返回立即显示并保留 `UiMemo.creatorGrid` 滚动，过期/手动重试才重拉。其它业务列表不适用。
    - 首页/榜单/找剧/新剧/收藏等 Android 列表强制 `refresh=true`，并只接受 `cached=false, age=0`；否则直连现取或报错重试。首页骨架先出，首包 3 张先落位，剩余槽位继续骨架补新卡；换一批用本轮已见 ID 去重。
    - 刷剧预载（2.2.298）：普通设备预载当前项+后 4 部、前 2 部完整预载；低内存电视压到后 2 部、仅当前项完整预载。同一部剧只跑一个任务，轻量预载升级完整会先等旧任务退出；刷剧起播用 `takeOrAwait` 最多等 6 秒，未开始任务直接回退正常取流；离开/切分类取消 `inFlight` 与 `retiring` 并关闭所有 `RemoteVideo`。
    - TV 刷剧键位：↑/↓ 换剧、← 当前剧详情、→ 当前剧完整播放页（`Screen.Play(seriesId,1)`，普通播放器/完整选集）、确定暂停、返回退出；从完整播放页返回保留刷剧现场。
    - TV 普通播放：控制条显示时按一次返回直接收起控制条并把焦点还给全屏层；暂停状态也如此，不再出现“焦点消失、条还在、按键失灵、二次返回退出”（安卓 2.2.198）。
    - TV 普通播放：按下键弹出控制条时自动把焦点落到播放/暂停键；每次按 ↓ 用 `chromeFocusTick` 强制重试；按钮行/浮层容器初次 `onFocusChanged(false)` 不再清掉 `focusOnShow`（安卓 2.2.200）。
    - 播放连接：两份 `Playback.kt` 的 `RemoteVideo` 网络 IOException（connection reset/EOF/超时）自动换新连接重试一次；PC 把“播放器正常断开”日志降级为 D（PC 1.2.86 / 安卓 2.2.201）。
    - VVC/AV1 首播等待：PC/安卓详情页加载完成后后台预热前 2 集（`PlaybackApi.tiers(vid, priority=false)`），让服务端提前排队转码；取流超过 3 秒仍未就绪，播放页在加载圈下显示“片源正在准备，首次播放可能需要几十秒…”，代替只转圈（PC 1.2.87 / 安卓 2.2.202）。
    - VVC 集转码等待：主播放路径（PC `normalSource()` / 安卓起播 effect）拿到空档位且存在 `pendingJob` 时，等 job 最多 60s 再取一次档位，不再把 202「转码中」当取流失败（PC 1.2.88 / 安卓 2.2.203）。
    - 预取顺序约束：预取 N+1 失败时必须停止，不得继续把 N+2 挂进播放器队列；否则当前集播完 ExoPlayer 会直接播 N+2（用户看到“卡一下然后跳过一集”，2026-11-20 修，PC 1.2.88 / 安卓 2.2.203）。
    - **冷启动 HLS（安卓 2.2.204）**：没有 v4 缓存的 VVC 集第一次点开时，服务端先出 4 秒分片播放列表，几秒起播；后台转完整集写 v4，第二次起走整集 MP4。只有「冷启动的那一集」用 HLS，预取/下一集永远拿 MP4。

    - 断流续拉（1.2.97 / 2.2.213）：`RemoteVideo` 的 `retryIo` 重试 2→4 次（250/600/1200ms 退避）；`StreamProxy` 推流遇到空块时同一位置再拉 3 次（0.4/0.8/1.2s），拉到了继续推，不再直接断连接导致几秒黑屏。
    - 版本：PC 1.2.97 / 安卓 2.2.213（2026-11-21）。

13. **更新包统一走 GitHub Release 镜像**
    - 公开 Release：`Arkbiubiubiu/kaixinguo`，当前 tag `v1.2.97-2.2.213`，含 PC 1.2.97 / 安卓 & TV 2.2.213 的全部 ABI/通用包和清单。
    - `update-mirrors.json` 由 `mirror_watchdog` 每 5 分钟写（Windows 线上为 `mirror_watchdog_win.py`）：`dl.fabao.xin:44468/49830` → `gh-proxy` 四线固定 tag → `https://hgtv.fabao.xin`（CF 真证书，清单兜底）；tag 读 `/srv/hgtv-update/github-release-tag`，必须按 `utf-8-sig` 读并去 BOM（Windows `Set-Content -Encoding utf8` 会写 BOM，曾让 gh-proxy 地址全带隐藏字符）。**不要用 `latest/download`：axisnow/CDN 会缓存旧内容**。
    - PC `PcUpdater`、安卓/TV `Updater` 都按 ABI/文件大小走 3 段 Range；实测 GitHub axisnow 最快（峰值可达 ~10MB/s），dl.fabao 约 1.3MB/s 稳定兜底。官网 `/get/<file>` 302 到同一固定 tag 镜像，不由服务器中转。客户端已移除对 frp-bar/fabao.xin 的“信任所有证书”，全部走标准证书校验。
    - 以后发版必须同时上传 GitHub Release 资产，并更新 `/srv/hgtv-update/github-release-tag`；不要依赖 latest。

### 5.1 播放入口一致性（当前状态）

| 入口 | 集数 | 秒数 | 状态 |
|---|---|---|---|
| Android 历史页 | 历史行 | 历史行 | ✅ |
| Android 详情页“继续看” | `resumeIndex` | 历史行 `positionMs` | ✅ 2.2.170 |
| Android 首页 hero“继续看” | — | — | 🗑️ 2.2.296 已删除，不做首页继续看 |
| Android 追更/预约 | 历史行 | 历史行 | ✅ 2.2.170 |
| Android 排行榜 | 写死 1 | 0 | ❌ 待收口 |
| Android 新剧 | 写死 1 | 0 | ❌ 待收口 |
| PC 历史页 | 历史行 | 历史行 | ✅ |
| PC 详情页“继续看” | `continueIndex` | 0（靠本机 `posOf`） | ❌ 待收口 |
| PC 首页/找剧/排行/新剧/追更/预约/我的 | `playSeries` 取集数 | 0（靠本机 `posOf`） | ⚠️ 本机可续，跨端可能从 0 |

> 这张表是“历史世界树”的入口侧；以后新增任何播放按钮，必须在这张表里加一行并确认集数/秒数。

### 5.2 结构性不合理（2026-11-15 评审）

> 这一节不是“待修 bug 清单”，是架构层面的坏味道。优先级按“对可靠性和改动成本的伤害”排。

| 级别 | 问题 | 证据节点 | 为什么不合理 | 建议方向 |
|---|---|---|---|---|
| P0 | **历史是三写两读** | `D-HISTORY`、`X-PC-STORE`、`X-AN-STORE`、`C-API`、`V-HIST`、`U-CONTENT` | 本地一份、自建桶一份、官方一份；三处写、两套合并；PC 历史页读官方、Android 读本地+合并。同一事实没有唯一 owner，故障时无法判断哪份是真相 | 定义唯一的 HistoryRepository/Service：本地只做缓存，服务端只做一份合并，官方只做同步适配器；PC/Android 走同一套读路径 |
| P0 | **取流链路过长，超时预算不一致** | `C-API`、`V-PLAYINFO`、`R-STREAM`、`R-ORO`、`R-TRANSCODE` | 客户端 70s、streamsrv 120s、转码 300s；转码可能比客户端超时更久，客户端走了服务器还在跑；预取和当前播放共用 FIFO 转码队列，预取可能堵住当前集 | 统一“解析契约 + 超时预算”；转码改异步 job + 轮询/回调；当前播放优先于预取；把 fallback 分支收敛成显式状态机 |
| P0 | **共享核心是两份物理副本** | `C-API`、`C-MEDIA`、`C-PROXY`、`C-STATE` | PC 与 Android 各一份 `Api.kt`/`Playback.kt`，靠人工保持逐字一致；接口字段一改就要两边同步，漏一边就是“一端修好另一端还在” | 抽成真正的共享模块（KMP/独立 jar），或至少加 CI diff 检查 + 共享契约测试；禁止长期复制粘贴 |
| P1 | **`serve.py` 单体把控制面和数据面绑一起** | `V-SERVE`、`V-HIST`、`V-ADMIN`、`V-STATIC` | 首页/历史/取流/日志/看板/世界树在同一个进程；改看板或重启服务会碰到历史/取流；admin token 还放在 query 里 | 把 admin/世界树/静态控制面拆成独立只读服务；数据面只暴露稳定 API；admin 改 cookie/短时票据，不把 token 放 URL |
| P1 | **播放器和 UI 是 god file，领域逻辑长在界面里** | `P-PLAYER`、`A-PLAYER`、`A-CHROME`、`P-HOME`、`A-MISC` | `PlayerScreen.kt` 1800+ 行、`Player.kt` 2300+ 行、`Main.kt` 3300+ 行、`MiscScreens.kt` 3700+ 行；播放、预取、队列、历史、弹幕、评论、错误恢复全在一个节点里，改历史会碰播放器，改播放器会碰 UI | 抽出 PlaybackSession / PrefetchController / HistoryReporter / PlayerUiState 四层；UI 只订阅状态，不直接写历史/网络 |
| P1 | **服务端缓存层多且缺少统一新鲜度语义** | `V-RELAY`、`V-PLAYINFO`、`R-STREAM`、`C-API`、`DetailCache`、`X-AN-CACHE`、`V-HEAT` | Android 业务列表缓存已删除；服务端 relay/playinfo/streamsrv/heat/rankmeta 仍有不同 TTL，改字段或语义后旧响应仍可能被返回 | 服务端每层明确 TTL/失效 owner 与 refresh 语义；客户端只接受本次响应，污染字段剥离或直连重试 |
| P1 | **更新/发布链碎片化** | `X-BUILD`、`V-STATIC`、`D-UPDATE`、`S-WEB`、`I-SYSTEMD` | 服务器 `release.sh` 和本机构建两套；PC/Android 两个版本源；manifest 手工生成；`mirror_watchdog` 还会改 `url` 字段；官网默认值容易过期 | 一条发布流水线：版本号 → 构建 → sha/ABI → manifest → 官网 → 看板；禁止后置改 manifest；发布脚本纳入版本库 |
| P2 | **认证/签名栈归属不清** | `C-SIGN`、`R-SIGN`、`X-AN-GO`、`U-PASSPORT` | 客户端签名、服务器签名、播放签名、设备池、gomobile 本机解析混在一起；出问题很难判断是哪一层签错/身份错 | 画清“谁签什么”的契约表；设备身份只保留一个池；把播放签名和登录签名彻底分开 |
| P2 | **公网路由多入口** | `V-DUAL`、`V-SERVE`、`I-TUNNEL` | `/admin` 不在 dual_server 的反代范围，才需要把世界树挂到 `/api/admin/tree`；8080/8081/CF/cpolar/frpc 多套入口 | 统一一个 router：所有后台/静态/API 都走同一前缀；减少“这个地址只在某个端口可用”的特例 |
| P2 | **树本身混合了边类型，且靠人工维护** | 全树 | 现在一条边可能是运行时调用、构建产物、部署关系、代码副本、数据流；混在一起会让“上下游”遍历产生噪声；节点/边是手工数据，代码变了不会自动报警 | 给边加 `runtime/build/deploy/copy/data` 类型；关键节点加 CI 校验（文件存在、入口存在）；树只保留稳定边界，不追每个函数 |

### 5.3 冗余 / 死代码（有调用证据）

> 这一节只收“能证明没被当前代码走到的路径”。不是凭感觉说“看着像重复”。

| 项 | 证据 | 结论 / 处理 |
|---|---|---|
| `playinfo.py` 旧直连取流整段 | `_attempt`、`_pick`、`_pick_all`、`_sign`、`_decrypt_url` 在仓库/服务端没有任何调用；`playinfo()` 实际只走 `_via_streamsrv` | **已清理（2026-11-15）**。文件从 355 行降到 84 行，外部签名配置一并删除 |
| `streamsrv` 的 SDK 兜底链路 | 代码注释明确写“SDK 六头签名已失效”；只在 oroplay 失败后执行 6 次 + 400ms sleep，每次还可能注册匿名设备 | **实际不可用**。删除或改成显式 env 开关；oroplay 失败应快速返回，不要白等 |
| `android/src/main/java/.../HomeFeed.kt` | 395 行旧版首页，位于 `android/src`，不在 `settings.gradle.kts` 的 `:core`/`:pad` 模块内，**从未参与编译** | **已删除（2026-11-15）**。以后不会再改错副本 |
| PC `Api.localPlay` 直连兜底 | 注释和 Android 副本都写“本机直连已失效”；PC `LOCAL_DIRECT_PLAY=false` 定义了却没被 `play()` 使用，服务器失败后仍会进这条死路 | **实际不可用且拖慢失败**。删掉或像 Android 一样 fast-fail；不要保留会白等的路径 |
| `RemoteVideo.saveDecrypted` + `prepare(allowVvc)` | VVC 本地播放器已删除；`saveDecrypted` 没有任何调用；`allowVvc` 没有任何调用方传 true | **已删除（2026-11-15）**，两份 Playback.kt 同步清理 |
| 看板「VVC 使用设备」卡片 | 客户端 VVC 播放器已删除，当前 2.2.170 不再产生 `VvcStat`；只剩历史日志能扫到旧采样 | **正在变成空指标**。改成转码/播放失败统计，或直接移除 |
| 服务端 `/sync` + `progress.json` + `room-*.json` | 当前客户端历史走 `/api/history`，配对走签名服务 `/pair`；访问流水里近两天 `/sync` 请求为 0 | **旧同步后端**。先确认老版本装机量；没有就删，避免第三套历史/收藏状态 |
| `oroplay` 的 `force_fallback` 调试分支 | 生产解析器接受客户端传入的 `force_fallback`，当前客户端没有发送；它会绕过缓存/主接口 | **已删除（2026-11-15）**，parseTiers/fetchTiers/resolve 不再接受该参数 |
| PC `FileDownload` 图标 import | 下载功能已移除，import 仍保留 | **已删除（2026-11-15）** |

> 处理顺序建议：先删 100% 无调用的（`playinfo` 旧路径、stale HomeFeed、`saveDecrypted/allowVvc`），
> 再处理“还在执行但确认无效”的（streamsrv SDK、PC localPlay），最后再动 `/sync` 和看板指标（要先确认老客户端/历史数据）。

### 5.4 合并 / 拆分候选（2026-11-15）

> 详细说明在树的「合并/拆分」页签；这里保留权威清单。

**可以合并（同一概念多套实现）**

| 对象 | 合并方向 | 优先级 |
|---|---|---|
| 历史三份存储/两套合并（`D-HISTORY`、两端 Store、`V-HIST`、官方历史） | 一个 HistoryRepository；本地只做缓存，官方只做适配器 | P0 |
| PC/Android `Api.kt`、`Playback.kt`、`MediaCrypto.kt` | 真共享模块（KMP/独立 jar），平台只保留适配 | P0 |
| 本机直连 / SDK / oroplay / 兼容接口 / 转码 | 一个 Resolver 契约 + 统一错误码/超时；删死路径 | P0 |
| 收藏/点赞/追更/预约 | 一个 ShelfRepository + ShelfKind；上游差异放 adapter | P1 |
| `seasons` / `nextSeason` / `fillMissingSeasons` | 一个 SeasonService，共享缓存/主创校验 | P1 |
| PC `PlaybackPrefetch` / Android `buildReady` | 共享选档/头部/失效 SourcePlanner；平台只管队列 | P1 |
| 更新检查/下载/sha/镜像 | 共享 UpdaterCore；PC MSI/Android ABI 只保留安装 adapter；一份 manifest schema | P2 |
| PC/Android 登录协议 | 共享 PassportClient；两端只保留登录 UI | P2 |
| 8080/8081 静态、`/admin` 与 `/api/admin` | 一个 canonical router；静态 handler 共享 | P2 |

**需要拆分（一个节点装多件事）**

| 对象 | 拆分方向 | 优先级 |
|---|---|---|
| `C-API` 3741 行 | HttpCore + Catalog/Detail/Playback/History/Account/Social API | P0 |
| `Player.kt` 2390 行 / `PlayerScreen.kt` 1814 行 | PlaybackSession / PrefetchController / HistoryReporter / PlayerUiState / Chrome | P0 |
| PC `Main.kt` 3349 行 | AppShell + 每页一个文件 | P1 |
| Android `MiscScreens.kt` 3765 行 | Find/Rank/New/History/Library/Account/Settings/Creator 分文件 | P1 |
| `serve.py` 837 行 | static_update / content_api / library_api / telemetry_admin；admin 独立进程 | P1 |
| `oroplay.js` 462 行 | identity / tiers / transcode-queue / server | P2 |
| `streamsrv` 320 行 | resolver / cache / http；删 SDK 兜底 | P2 |
| `Store.kt` 538 行 / `PcStore.kt` 448 行 | 设置/账号/历史/书架/缓存存储接口 | P2 |
| `PlayerChrome.kt` 1088 行 | BaseChrome + Quality/Speed/Episode/Danmaku 浮层 | P2 |

> 原则：**合并“同一概念的不同实现”，拆分“一个节点里的不同概念”**。
> PC/Android 的 UI、ffmpeg/ExoPlayer、服务端代取/本机兜底属于有意差异，不要为了“统一”硬合。

### 5.5 看起来不合理、但其实是合理取舍

- **PC 用 ffmpeg、Android 用 ExoPlayer**：平台解码能力不同，强行统一反而更差。
- **服务端代取**：番茄取流网关按 TLS 指纹放行，客户端直连拿不到地址，这一步必须放服务器。
- **VVC 兼容接口 + 转码兜底**：上游格式不可控，转码是最后兜底；不合理的是同步等待和队列优先级，不是“转码”本身。
- **PC/Android 各有一套 UI**：两端的输入方式（鼠标/遥控器/触屏）差异太大，共用一套界面会互相牺牲；应该共用领域层，不是共用像素。

---

## 6. 高频改动清单（按链路）

### 6.1 改播放/取流

按顺序看：

1. `D-PLAY`：选档、预取、队列、看门狗、切集。
2. `C-API.play`：`/api/playinfo` 请求、70s 超时、重试/回退。
3. `V-PLAYINFO`：缓存/负缓存/重试。
4. `R-STREAM`：oroplay→SDK 回退、bvc2 剔除、缓存。
5. `R-ORO`：主接口、兼容接口、档位补齐、转码队列。
6. `R-TRANSCODE`：解密、抽轨、帧率、ffmpeg 参数、输出 URL。
7. `C-PROXY`/`C-MEDIA`：代理、Range、短读、CENC。
8. `X-AN-EXO`/`X-PC-ENGINE`：解码器、事件、错误。
9. `D-HISTORY`：切集/续播/进度。
10. 验证：正常集 + VVC 集 + 兼容接口 + 转码 + 证书/404 + 预取 + 无缝 + 历史 + 画面增强开/关、暂停切换、切集/缩放保持、660kbps 风格的 GPU/CPU/高倍速和失败回退性能。

### 6.2 改首页/详情/榜单

1. `C-API` 对应解析（两份）。
2. `C-MODEL` 字段。
3. `V-RELAY` 缓存 TTL / `V-HEAT` 热度。
4. `D-CATALOG`/`D-DETAIL` 编排。
5. `P-*`/`A-*` 布局与空/错/加载态。
6. 验证：PC + Pad + TV；tab 16/36/39；热度真值；筛选不串类；hero 不跳回。

### 6.3 改历史/续播

1. `D-HISTORY`：写入门槛、字段、合并规则。
2. `X-PC-STORE`/`X-AN-STORE`：存储、迁移、清理。
3. `C-API.historySync/reportProgress`：官方+自建桶、节拍。
4. `V-HIST`：`history_merge`、锁、0 秒保护。
5. 所有入口：详情/首页/排行/新剧/追更/预约/历史。
6. 验证：3 秒、低集数、续播秒数、快速点开、跨端、旧数据。

### 6.4 改发版/更新

1. `X-BUILD`：版本号、私有参数、flavor、ABI、签名。
2. 构建产物：TV/Pad universal + 两个 ABI（arm64-v8a/armeabi-v7a）；PC MSI。
3. `V-STATIC`：文件、`version-*.json`、sha256、ABI 节点。
4. `S-WEB`：首页下载卡/清单。
5. `D-UPDATE`：ABI 选择、下载、校验、安装。
6. 验证：软件内检查更新、下载、sha、安装、重启；旧客户端救急 URL。
7. 如果更新了架构树：把 `docs/tech-tree.html` 上传到 `/srv/hgtv-update/tech-tree.html`，否则看板里还是旧树。

---

## 7. 改动验证清单

### 7.1 通用

- [ ] 两端 `Api.kt` 都改了吗？逐字差异是否仍只有允许的三处？
- [ ] Pad/TV 是同一份源码，TV 的焦点/返回键/横屏有没有一起看？
- [ ] 新增字段/接口是否处理了空值、失败、旧缓存？
- [ ] 有没有改端口/域名/私有参数？构建参数和清单同步了吗？
- [ ] 文档/树是否更新？

### 7.2 播放

- [ ] 普通 H.264/HEVC 集能播、有声音。
- [ ] VVC 集走兼容接口/转码能播、有声音、可 seek、可倍速。
- [ ] 切集/自动连播/低集数/高集数都不跳集、不黑屏、不死锁。
- [ ] 从历史/续播点进入且片尾不足 3 秒时，自然播完会接下一集；无故断流仍停在当前集。
- [ ] 正常连播两集以上：下一集提前预热，片尾接管无长静音/黑屏；预热失败会回退原流程。
- [ ] 证书错误/404/5xx 会重取当前集，不会连跳。
- [ ] 预取命中/未命中都不抢首帧带宽。
- [ ] 8 秒卡顿看门狗只重试当前集，最多 2 次。

### 7.3 历史

- [ ] 真播 >3 秒写当前集+秒数；1 秒退出不写。
- [ ] 低集数正常看会回退；0 秒旧记录不覆盖真实位置。
- [ ] 详情/首页/历史/追更/排行/新剧入口都带对集数和秒数。
- [ ] 另一台设备拉取后显示最近一次真实播放。
- [ ] 已写坏的历史不会被自动“猜”回去（只能重新看一次）。

### 7.4 服务端/发布

- [ ] `/api/playinfo`、`/api/history`、`/api/fetch`、`/transcode` 可访问。
- [ ] `systemctl` 服务 active；改代码后已重启对应服务。
- [ ] manifest 的 `size`/`sha256`/`abis` 与实际文件一致。
- [ ] 桌面 APK 目录只有最新 TV/Pad 两个通用包。
- [ ] 备份/日志/访问流水没有泄露 token/cookie。

---

## 8. 文件速查

| 你改什么 | 先看这里 |
|---|---|
| PC 页面/路由/侧栏 | `src/main/kotlin/com/kaixinguo/pc/Main.kt` |
| PC 播放器 | `src/main/kotlin/com/kaixinguo/pc/Player.kt`、`VideoEngine.kt`、`PlaybackPrefetch.kt` |
| PC 本地数据 | `src/main/kotlin/com/kaixinguo/pc/PcStore.kt` |
| PC 登录/配对 | `PcLogin.kt`、`PcLoginScreen.kt` |
| Android 导航/入口 | `android/pad/.../App.kt`、`Screen.kt`、`MainActivity.kt` |
| Android 播放器 | `android/pad/.../PlayerScreen.kt`、`PlayerChrome.kt` |
| Android 本地数据 | `android/pad/.../Store.kt` |
| Android 其它页面 | `android/pad/.../MiscScreens.kt`、`HomeFeed.kt`、`DetailScreen.kt` |
| 共享 API/签名 | `android/core/.../Api.kt` ↔ `src/main/kotlin/com/hongguotv/pad/Api.kt` |
| 共享播放/解密 | `android/core/.../Playback.kt`、`MediaCrypto.kt`（PC 副本同名） |
| 服务端 API/历史/静态 | `/opt/hgtv-update/serve.py`、`relay.py`、`playinfo.py` |
| 取流解析 | `/opt/research/openhongguo/cmd/streamsrv/main.go`、`/opt/research/oroplay.js` |
| 转码 | `/opt/research/transcode/*` |
| 发布清单/官网 | `/srv/hgtv-update/*` |
| 服务状态/日志 | `/var/lib/hgtv-sync/*`、`journalctl -u <service>` |

---

## 9. 版本基线

- PC：`1.2.182`（`build.gradle.kts` 的 `pcVersion`）
- Android：`2.2.310`（`android/pad/build.gradle.kts` 的 `versionCode=430`）
- 服务端：`hgtv-update`（8080）、`dual-server`（8081）、`streamsrv`（9110）、`oroplay`（9118）
- 公网：小请求走樱花 `dl.fabao.xin:44468`；转码大文件走 CF `tc.fabao.xin`；官网/看板 `hgtv.fabao.xin` / `kxg.fabao.xin`（frp-bar 自签已关、cpolar 已删）

> 每次发版只改最后一节的版本和对应节点；不要在这棵树里写 token、cookie、私钥。

<!-- NODEINDEX:START -->
## 全量节点索引（自动生成·以此为准）

| 层 | id | 名称 | 摘要 |
|---|---|---|---|
| L0 | `S-PC` | PC 桌面端 | Windows 客户端，Compose Desktop + 本机 ffmpeg。三端功能基准之一。 |
| L0 | `S-PAD` | Android Pad | 平板触屏客户端，包名 com.hongguotv.pad。与 TV 共用同一套源码。 |
| L0 | `S-TV` | Android TV | 电视遥控器客户端，flavor tv，包名 com.hongguotv.nativeapp。 |
| L0 | `S-WEB` | 官网 / 下载页 | 三端下载入口，读取版本清单并跳转下载节点。 |
| L0 | `S-ADMIN` | 管理看板 | 设备数、版本、接入端口、请求量、VVC 使用；顶部「架构世界树」页签。 |
| L1 | `P-SHELL` | PC 应用壳 / 路由 | 窗口、侧栏、页面切换、返回栈、打赏浮层。所有 PC 页面从这里进入。**侧栏仅在页面态(route==null)显示；进入播放页(Route.Player)隐藏侧栏=独立全屏**。PC 1.2.173：根组合里的启动预检只读持久化配置，不订阅 Compose State，避免切换画面增强时根组合重跑并再次执行单实例锁检查导致退出。 |
| L1 | `P-HOME` | PC 首页 | 推荐/漫剧/真人剧原生首页由 HomeScreens.kt（HomePage）承载，经 Main.kt 原生路由与侧栏直达。 |
| L1 | `P-FIND` | PC 找剧 / 搜索 | 找剧/搜索由原生 FindScreen.kt（FindPage）承载，Main.kt 顶栏搜索与侧栏直达。 |
| L1 | `P-RANK` | PC 排行榜 | 排行榜由原生 RankScreen.kt（RankPage）承载，Main.kt 原生路由接入。 |
| L1 | `P-NEW` | PC 新剧 / 日历 | 新剧列表与上线日历由原生 NewScreen.kt（NewPage/CalendarRow/parseCalendarDay）承载。 |
| L1 | `P-HISTORY` | PC 历史页 | 观看历史浏览与管理由原生 LibraryScreens.kt（HistoryPage/HistoryRow）承载，DetailScreen 复用 invalidateReserveAll。 |
| L1 | `P-LIBRARY` | PC 收藏/预约/我的 | 收藏/预约/我的原生浏览页在 LibraryScreens.kt（FavoritePage/ReservePage/MinePage），经 Main.kt 原生路由接入。 |
| L1 | `P-DETAIL` | PC 详情页 | 详情、选集、季、剧评、相关推荐、继续看。 |
| L1 | `P-PLAYER` | PC 播放器 | 起播、切集、清晰度、倍速、队列、预取、看门狗、历史、弹幕、评论。**独立全屏播放页(进入播放隐藏「刷剧」侧栏)**；顶栏=返回/剧名·集数/详情·选集；底部控制条 播放/倍速/清晰度/选集/音量/全屏；Esc 退出播放。2026-12-19（1.2.171）：清晰度菜单可实时开关 GPU 画面增强，舞台尺寸防抖后传给引擎按最终显示尺寸直出；暂停时只记状态，恢复/起播生效。2026-12-22（1.2.176）：历史/续播点自然播到片尾时允许自动切一次下一集，后续集仍从 0 秒开始并保留 3 秒防连续跳集保护。2026-12-23（1.2.177）：下一集后台预热 probe/视频首帧/音频首段，片尾通过持久共享声卡直接接管，旧集尾部排空后无静音空洞接新集；预热失败/格式变化自动回退单集流程。2026-12-25（1.2.178）：片源探测拒绝半截输出；完整拿到时长、帧率、音轨才起播，不完整自动重试一次，仍失败则明确提示重试，不再用 25fps/时长0 缺省值造成音画不同步和 00:00。 |
| L1 | `P-FEED` | PC 刷剧 | 整屏连播、换剧、预览不记历史；**后 5 部第一集真实流预取（warmFeed），进页即预拉下一页**。 |
| L1 | `P-LOGIN` | PC 登录/配对 | 短信 MFA、账号 cookies、匹配码同步。 |
| L1 | `P-DONATE` | PC 打赏浮层 | 展示打赏码，不接支付 SDK。 |
| L1 | `A-SHELL` | Android App / 导航 | 初始化、路由栈、侧栏、返回、Pad/TV 适配。 |
| L1 | `A-TVUI` | TV 界面骨架 / 组件与动效标准 | TV 苹果浅色风唯一版式与组件标准：960×540dp 画布（1080p@density2.0，模板px÷2=dp/sp）、颜色/字号令牌、TvTopNav/分段/按钮/海报卡/玻璃卡/榜单行/选集格契约、7 条禁止清单（禁省略号裁字/焦点不变灰/禁描边/禁卡片套框等）。可点击全 App 骨架原型（含组件&动效库页）：桌面 骨架重新制定版-20270101/骨架版-可点击体验.html；改动任何 TV 页面前先过本节点。 |
| L1 | `A-TVREMOTE` | TV 遥控器操作逻辑标准 | 遥控交互唯一标准：导航层/内容区分层锁定（方向键不跨层）；导航仅确认键进内容区、内容区返回键回导航；上下寻焦=最近一行优先（垂直1/横向0.1）；找剧筛选=覆盖式下拉、打开锁焦点、X关闭回筛选按钮；状态变化焦点保持、弹窗焦点隔离、滚动=焦点整行对齐不切半行；文档含逐页面操作逻辑总表与自动验证脚本（test_remote/test_remote2/test_reach）。 |
| L1 | `A-HOME` | Android 首页 | 三 tab、80dp 紧凑焦点信息条、竖向海报速览网格（TV 7 列/Pad 5 列）；不做首页继续看。Android 2.2.298：焦点信息用本次列表卡片快照，首包写 FreshAudit 对账。Android 2.2.299/2.2.300：取消上游仅 3 部的“猜你喜欢”和“继续发现”分组标题，所有本次卡片统一进网格；TV 一屏完整显示两排 14 部，7 列放大卡片，自适应高度完整圆角，首屏最多自动补到两排（14–15 张），之后仅在用户主动下翻接近底部时才补下一批，启动不再自动连环补页。Android 2.2.307–2.2.309 首次加载提速：列表数据改本机直连上游优先（服务器中转兜底）、首页 4 路并发一次铺满两排、封面统一转上游原生 webp 小图（ImageUrl.fast）并用 Coil 200MB 磁盘缓存与预热；2.2.308 进一步把 Go 取流 .so 初始化与清缓存推迟到首屏返回后，避免开机与主线程抢 CPU。2.2.310 全板块首屏提速：局域网自动直连本机服务器（收藏/历史桶/榜单菜单/图片转码不再绕公网）、排行榜菜单与榜单并发拉且预约图标不阻塞榜单、历史首屏不等自建桶（最多宽限 2.5s）且封面走 webp、找剧/新剧/收藏/预约封面统一拦截转 webp 并预热磁盘缓存。Android 2.2.304（用户明确要求 10 分钟缓存）：从推荐进详情/播放按返回时复用内存快照（保留卡片顺序、翻页游标和滚动位置），超过 10 分钟自动重拉；从侧栏菜单进推荐、切 tab、点换一批仍现拉最新。Android 2.2.311 二次提速（测试版电视实测后发布）：离开首页立即取消未完成补两排请求、列表解析前剥离冗余 cell_selector；找剧筛选面板与维度并发+本地签名直发；收藏跳过上架已下架 ID 干等、批量并发+增量上屏；历史首屏只拉官方第1页且后台历史同步只拉最近1页、合并只写变化项且保留内存索引；Go 取流初始化与后台任务加防重并延后、播放页懒触发兜底；首页首批不足7张补骨架占位。Android 2.2.312 闪退修复：TV 找剧页非输入态改用普通可聚焦文字框（不挂 BasicTextField、不注册系统输入法会话，根除小米电视 InputMethodManager must not return null 触发系统 Log.wtf 杀进程的闪退），仅按确定打字时才挂载输入框，键盘收起（WindowInsets.ime）自动退回普通框并恢复焦点；修复点最近搜索/联想词时光标 offset 越界导致 MultiParagraph 越界崩溃（safeSetQuery 光标夹紧），同关键词重复点不再闪空；新增全局未捕获异常即时写入 app.log 并同步上传服务器（requestUploadNowSync）。Android 2.2.305：首屏最多自动补两排（14–15 张）后停止，只有用户主动按下方向键并翻近底部才补下一批，修复启动后后台连环补页卡顿。 |
| L1 | `A-FEED` | Android 刷剧 | 整屏连播、上下换剧；Android 2.2.297 TV 首次进入只选三个分类，播放中返回改为底部面板，打开面板暂停、退出真正回首页并清空现场/预载；首次分类按返回直接退出。Android 2.2.298：邻剧预载按设备内存自适应，窗口内任务复用/升级接管，退出清空并取消旧任务。Android 2.2.301：TV 返回菜单精简为退出刷剧/换分类/屏蔽这部剧，返回键继续播放；菜单与分类选择焦点闭环锁在面板内，方向键不再漏到侧栏“打赏”。 |
| L1 | `A-DETAIL` | Android 详情页 | 详情、选集、季、剧评、相关推荐、继续看；fresh 详情先显示，账号状态/历史后台补并局部重试；简介默认两行折叠；选集每 50 集分段；Android 2.2.299 删除“快速跳集”（−10/输入框/+10/跳转）整块，上方选择分段、下方直接显示该段剧集；从播放返回恢复实际播放集与焦点。 |
| L1 | `A-PLAYER` | Android 播放页 | 起播、队列、预取、无缝切集、看门狗、历史、进度上报；详情走当前活跃新取窗/现拉，失败可重试，失败重试防连按，TV 媒体键/快进提示补齐。Android 2.2.298：刷剧起播用 takeOrAwait 接管在途预载（6s 总超时，未开始任务直接回退正常取流），低内存电视后续集预取上限 2。Android 2.2.302：修复 TV 按 ↓ 唤出控制条后因按钮行持有焦点导致 5 秒计时失效、控制条常驻；无操作 5 秒后照常收起并把焦点还给全屏层。Android 2.2.303：播放器日志统一写入 app.log；卡顿重试、重试耗尽、播放器错误、详情/起播失败、空季与不支持编码时记录 series/episode/vid/pos/state/buffer/errorCode 并触发即时上传。Android 2.2.313（修复第61集 0:00 永久卡「正在准备播放…」）：① MediaCrypto/HevcLevelFix 解封装头部时把上游虚标的 HEVC level_idc（实测 hvc1 L186）超过 5.1 的一律降到 4.1（123），小米 Amlogic 硬解不再静默拒解不出画；② 无缝队列接手集（seamlessHandled）网络超时/解码报错后允许重新取流（原先被 seamlessHandled==index 直接 return 卡死）；③ 新增首播首帧看门狗（仅 0~0.5 秒窗口内，READY 14s / BUFFERING 25s 未出画自动重拉，进度走起来立即交还 StallWatchdog 不误伤连播）；④ 出错/卡顿重试保留当前进度续播不退回 0 秒；⑤ RemoteVideo 收紧超时与弹性代理线程池避免长连接耗尽。 |
| L1 | `A-CHROME` | Android 播放控制条 | 进度条、播放/暂停、上下集、倍速、清晰度、选集、弹幕设置；更多菜单首焦进入评论项。Android 2.2.302：TV 播放中无论按 ↑ 或 ↓ 唤出，焦点停在按钮行也参与 5 秒自动隐藏；暂停、打开浮层或输入弹幕时仍不收起。 |
| L1 | `A-MISC` | Android 其余页面 | 找剧、排行、新剧、历史、收藏、预约、我的、设置、演职员；追更和点赞功能及对应页面/通知任务已移除（左侧导航保留「历史」与独立「收藏」）；收藏页改为批量卡片接口直出并支持管理取消收藏。Android 2.2.299 出品方/演职员页 15 分钟内存缓存；2.2.301 设置刷剧屏蔽默认折叠。 |
| L1 | `A-SOCIAL` | Android 评论/弹幕/打赏 | 单集评论、剧评、弹幕窗口/发送、打赏码。Android 2.2.298：TV 评论改焦点组，关闭/重试/回复/收起明确落焦，正文 16sp；回复可遥控展开、失败重试，发送绑定剧集/评论/代次防止旧响应串台。 |
| L1 | `A-LOGIN` | Android 登录/配对 | 短信 MFA、账号 cookies、匹配码。Android 2.2.298：TV 配对码输入框 52dp，先聚焦确定后再调键盘、返回先收键盘；失败可重试并落焦，退出后旧配对响应丢弃。 |
| L2 | `D-CATALOG` | 内容目录 | 首页/找剧/排行/新剧/日历的数据编排；Android 2.2.296 起删除业务列表缓存与 FeedCache，展示项必须由本次请求取得；Android 2.2.297 首页解析保留 FeedShelf 分组、更新文案和推荐理由；Android 2.2.298 首页 Hero 用本次列表快照即时摘要，不再为切换拉完整详情，首包写 FreshAudit 对账；新剧翻页必须带 session_id。PC 找剧只恢复筛选/搜索词/滚动，结果现拉；搜索核心结果先出、热度后台回填并校验请求代次。 |
| L2 | `D-DETAIL` | 详情/选集/季 | 详情、集数映射、季切换、相关推荐、剧评；Android 展示每次都通过 fetchSeriesDetailFresh/活跃短窗现拉，相关推荐、季清单、剧评不做小时级缓存。 |
| L2 | `D-PLAY` | 播放编排 | 选档、取流、预取、队列、无缝切集、看门狗、清晰度/倍速；**全 VVC 集先等转码 job 再选档**；**下一集未就绪不得预排后一集，防止播完跳过 N+1**。Android 2.2.298：FeedPreload 按内存预算复用/接管任务，6s takeOrAwait 超时回退并关闭 RemoteVideo。 |
| L2 | `D-HISTORY` | 历史 / 续播 | 记录真实播放、续播秒数、跨端合并、历史页。合并策略已收口到 HistoryRepository（PC/Android 共用）。2026-12-18：换账号清本机旧历史（clearAccount + uid 变时 clearHistory + 清 histVerCache），防两账号历史混在一起。2026-12-19：clearHistory 还要清 progress_<seriesId>/pos_<vid>/lastPos（否则详情页 Store.progress 回落旧值显示「继续看第N集」）；Store.init 自愈清孤儿 progress_。Android 2.2.296：换账号总清 UiMemo/DetailCache/FreshHomeBootstrap 待接管任务，并删除旧书架卡片缓存与 feed-cache 文件。 |
| L2 | `D-ACCOUNT` | 账号 / 书架 | 登录、配对、收藏、预约、云端状态（取消点赞/追更）。收藏云接口取 ID 后按批走 /api/shelf-cards 直出标题封面；refreshPairState 实现主设备定时把最新登录凭证推回 canonical 匹配码、副设备自动拉新凭证（2.2.306 起对旧版未存匹配码的老用户按 accountUid 自动 pairByUid 找回匹配码，并在刷新到最新凭证后立即强制重同步历史）。 |
| L2 | `D-SOCIAL` | 评论 / 弹幕 | 单集评论、剧评、回复、点赞、弹幕拉取/发送/渲染。Android 2.2.298：评论/回复严格解析区分空列表与接口失败，页面可显示错误态与重试。 |
| L2 | `D-SETTINGS` | 设置 / 缓存 | 播放设置、服务配置、缓存清理、刷剧屏蔽折叠管理、关于/更新入口。Android 2.2.301：刷剧屏蔽默认收起并显示已屏蔽数量，展开可逐条恢复、全部恢复或收起，不再让 14 条记录占满设置页。 |
| L2 | `D-UPDATE` | 更新 | 检查清单、下载、sha256、安装/重启。 |
| L2 | `D-LOG` | 客户端日志 | 本地日志、脱敏、上传到 /api/clientlog。Android 2.2.298：FreshAudit 用 SHA-256 短哈希记录本次响应 ID/显示 ID、stale 数量与 age。Android 2.2.303：播放器改用共享 Log 写入 app.log；关键事件约 180ms 聚合后即时回传，连续事件单线程合并、失败 1.5/4/10 秒重试，普通日志仍每 10 分钟增量上传；上传按开始前快照边界记 offset，避免漏掉上传期间新增日志。 |
| L3 | `C-API` | API / 签名 / 网络 | 所有上游内容接口、服务器代取、取流、历史、书架、评论、弹幕。Android 2.2.296：共享 OkHttp 连接池与可中断调用；列表强制 refresh，只接受 cached=false 且 age=0；age 不满足改直连；剥离 relay 可能被旧热度污染的 rec_text，保留 rec_text_item；删除业务列表/相关/季/菜单/找剧筛选缓存。Android 2.2.298：cloudShelfIds 去重并保持收藏时间倒序；episodeCommentsStrict/commentRepliesStrict 区分接口失败与空结果。PC 找剧/搜索增加严格失败模式，并可先返回核心结果、在页面后台补热度。 |
| L3 | `C-SIGN` | 本机签名 | 生成上游要求的签名头/设备头（Argus/Gorgon/Helios/AesV3）。 |
| L3 | `C-MODEL` | 模型 / 小缓存 | SeriesCard/SeriesDetail/Episode/PlayTier/FeedShelf；Android 2.2.297 增加本次响应 reasonText/updateText 与首页分组；详情 LRU 仅作活跃短窗/播放中转，不再作为旧详情首屏。 |
| L3 | `C-MEDIA` | CENC 解密 | 解析 MP4 样本表、派生内容密钥、AES-CTR 解密；restoreCodec 时同步修正虚高 HEVC level_idc（>153 降为 123，见 HevcLevelFix.kt）。 |
| L3 | `C-PROXY` | 直链代理 | 拉 1MB 头部、准备样本表、本地 HTTP 代理、Range/短读处理。 |
| L3 | `C-STATE` | 全局契约 | loggedIn、cookies、maxHeight、playBases、historyBase、设备身份、历史接口。 |
| L3 | `C-UI` | 主题 / 组件 | 颜色、字体、卡片、按钮、焦点、布局口径。 |
| L4 | `X-PC-STORE` | PC 本地库 | 设置（含画面增强开关）、账号、历史、收藏/点赞/追更/预约、缓存统计。 |
| L4 | `X-PC-ENGINE` | PC 播放引擎 | 启动/控制 ffmpeg 进程、探测、seek、音量、倍速、暂停。2026-12-18：原 rawvideo 管道 1080 只 11 帧/秒→卡（1.2.165 事故）→ 改 MJPEG 压缩帧管道 + 输出上限 720→1080（1.2.167）。2026-12-19（1.2.171）：接收播放器舞台尺寸，按最终显示尺寸直出（最高长边 2560）；GPU 计划由 X-PC-ENHANCER 生成，探测不阻塞起播，运行期失败/首帧超时/2 秒不吐帧自动回退 CPU，旧播放代不污染新队列。2026-12-25（1.2.178）：probe 仍严格限时 5 秒防止挂死，但只在时长/帧率/画幅/音轨均完整时接受；半截结果丢弃并重试，日志记录每次探测耗时与结果，彻底移除 25fps、时长 0、无音轨默认值。 |
| L4 | `X-PC-ENHANCER` | PC 画面增强 | 按窗口物理尺寸生成增强帧，优先 GPU：libplacebo EWA Lanczos sharp + anti-ringing + deband，叠加 Anime4K v4 De-Ring/Clamp/Restore CNN M / v3.2 Upscale CNN x2 M，再做亮度 CAS 0.8 与轻量 USM 0.3；GPU 仅用于有效帧率≤30.5，高倍速回退 CPU 直出，>45fps 将长边预算降到 1920。后台预热、失败作废缓存并回退；不修改服务端码流，也不承诺恢复原片不存在的细节或改变画风。 |
| L4 | `X-PC-PREFETCH` | PC 预取 | 预热下一集直链/头部/代理，最多按设置 N 集；**刷剧 warmFeed 预载其他剧第一集**。 |
| L4 | `X-PC-UPD` | PC 平台服务 | MSI 更新、日志上传、ffmpeg 路径解析。 |
| L4 | `X-AN-STORE` | Android 本地库 | SharedPreferences：设置、账号、历史、书架、缓存清理。 |
| L4 | `X-AN-EXO` | Android 播放引擎 | Media3 ExoPlayer 1.4.1 + 播放列表、硬解/软解、首帧、错误恢复。 |
| L4 | `X-AN-GO` | Android 本机取流 | gomobile Go 绑定，本机签名/取流兜底；LocalResolverProvider。 |
| L4 | `X-AN-CACHE` | Android 预载 | Android 2.2.296 删除刷剧磁盘缓存与所有业务卡片缓存；FeedPreload 只做当前刷剧会话的最近邻预载并现场取 fresh 详情，离开会话释放。Android 2.2.298：普通设备后 4 部/前 2 完整，低内存电视后 2 部/前 1 完整；同剧单任务、轻量升级完整先等旧任务退出；takeOrAwait 6s；clear 取消 inFlight+retiring，runInterruptible，所有失败/取消/过期路径关 RemoteVideo。 |
| L4 | `X-AN-UPD` | Android 平台服务 | APK 清单/ABI 选择/下载/sha/安装、日志上传。 |
| L4 | `X-BUILD` | 构建 / 签名 / 参数 | 版本号、私有 -P 参数、flavor、ABI 拆分、MSI、签名。PC 的 BuildDefaults 生成任务每次强制重跑，避免 Gradle 将空配置误判 UP-TO-DATE；release.py 对私有 -P 参数日志脱敏。 |
| L5 | `V-DUAL` | 双协议网关 | /api/admin* 反代 8080（静态/看板），其余 /api/* 与 /sign 反代 8082（内容 API）；静态/官网；/get/* 302 到下载节点；**静态 Range 支持 keep-alive**（播放器连续 Range 不再每条重建 TLS）。 |
| L5 | `V-SERVE` | 静态 / 看板进程 | ROLE=static（8080）：静态 Range、/admin、/api/admin*；其余 /api/* 反代 V-API。看板重启不影响取流。 |
| L5 | `V-API` | 内容 API 进程 | ROLE=api（8082）：fetch/sign/playinfo/history/heat/rankmeta/seasons/flags/transcode；不提供静态和看板。 |
| L5 | `V-RELAY` | 上游代取/缓存 | 代签、代拉、TTL/SWR/磁盘缓存、feed-cache。 |
| L5 | `V-PLAYINFO` | 取流中转 | 30min 成功缓存、15s 负缓存、快速重试；202 pending + job 轮询（异步转码）。 |
| L5 | `V-HEAT` | 热度/榜单元数据 | 热度 6h 缓存、榜单元数据 10min、缺热度回填。 |
| L5 | `V-HIST` | 历史/房间/日志 | 历史合并、客户端日志、访问流水；Phase 12 已删除 /sync 与 room-*.json。 |
| L5 | `V-STATIC` | 静态/发布物 | APK/MSI、version-*.json、官网、/transcode/*、镜像清单。 |
| L5 | `V-ADMIN` | 看板 | **三个 tab：运行数据 / 运行健康 / 架构世界树**；运行数据=设备/端口/请求量；运行健康=见 V-HEALTH；架构世界树=/api/admin/tree 读 /srv/hgtv-update/tech-tree.html。 |
| L6 | `R-STREAM` | 签名取流服务 | /play 缓存 25min/400 条；只走 oroplay；bvc2-only 返回 202 pending；/transcode 代理 job 查询。 |
| L6 | `R-ORO` | 真签名解析 | **v5 优先**：优先调 R-V5（纯 HTTP v5 签名）取全部清晰度，失败/空/超时回 R-ORACLE；**已转码的 vid 直接发 `/transcode/*_v4.mp4`（画质版），不再打上游；旧 `_v3` 只作转码失败兜底**；bytevc1（HEVC）直接透传，VVC/AV1 先要兼容 fallback（codec_type=3/1），最后才转码；返回前强制过滤 bytevc2；旧 video_tab 仅诊断兜底；转码 job 可查询（30min/200 条）。2026-12-18：pickTopTier 改按 实际像素数(vwidth×vheight)→size(码率) 排序（不再只看 height 字段）。2026-12-18晚：V6/V5 全被上游限流(200空包)→临时启用 oracle 红果容器兜底；同晚照同行 0.7.6 把播放协议升级 7.4.9.32（设备信封36字段+deviceToken+field15 新值+版本74932）后 V5 恢复 → 已撤 oracle、停容器。 |
| L6 | `R-V5` | v5 纯 HTTP 签名 | N3urda/aston314 GPL 实现：匿名设备注册 + Android v04.10.03 Medusa/Helios/Khronos v5 签名 + gzip mobile 模型；VVC/AV1 集用模型 fallback_api 的 codec_type=3/1 取 1080P HEVC/H.265；HTTP 9119，单设备、1.2s 间隔、空响应 8s 冷却。2026-12-18晚：播放协议升 7.4.9.32（74932）：设备信封补到 36 字段+deviceToken、field15=305/4/694367/1621072674、版本码 74932；旧 7.4.5.32 信封被回 200 空包。 |
| L6 | `R-ORACLE` | Android 官方 App oracle | redroid Android 13 容器 + 官方红果 App + Frida 同步 Java 调用；作为 R-ORO 的**兜底**，v5 失败时按 vid 取 1080p/720p 等全部档位，HTTP 9120，容器/systemd 开机自启。 |
| L6 | `R-SIGN` | 签名/设备池 | 上游签名、设备身份注册/轮换、Argus/Ladon。 |
| L6 | `R-TRANSCODE` | VVC/AV1 转码 | 【解码=软解(CPU，VVC 无硬解、HEVC 解码也软解)；编码=核显 VAAPI h264_vaapi 硬编(/dev/dri/renderD128, CQP23, maxrate4.5M, profile high)，失败回退 libx264 veryfast CRF23】下载加密 MP4 → Java 解密 → H.264/HEVC/AV1 直接解 MP4（AV1 裸流会音频-only），VVC 才抽 Annex-B → ffmpeg H.264；**画质对齐同行：不放大、VAAPI CQP23（x264 veryfast CRF23 兜底）、AAC 音频 copy、maxrate 4.5Mbps、接近 16:9 归一到 1920，输出 _v4.mp4；磁盘剩 <8GB 自动删最旧**；容器标 av01 但 1 秒解码失败时按 VVC 重抽；输出必须 ffprobe 有视频轨，否则删除报错。 |
| L6 | `R-LIVE` | 冷启动边转边播（已停用） | **2026-11-21 已回滚，KXG_HLS=1 才启用**；没有 v4 缓存的 VVC 集：**do_live.py** 下载/解密后直接写 4 秒 fMP4 分片 + EVENT 播放列表（index.m3u8），客户端几秒起播；后台跑完把分片拼回 _v4.mp4 供下次秒开；用户换集会杀掉旧的边转进程，warm 转码会让路；分片目录 3 小时清理。 |
| L6 | `U-CONTENT` | 番茄内容接口 | 首页/详情/搜索/排行/日历/追更/评论/弹幕/历史/演职员。 |
| L6 | `U-PLAY` | 番茄播放模型 | multi_video_model、fallback_api、video_meta/codec_type。 |
| L6 | `U-CDN` | 视频/图片 CDN | 加密 MP4、封面、头像。 |
| L6 | `U-PASSPORT` | 登录/MFA | 短信登录、MFA、cookies。 |
| L6 | `I-TUNNEL` | 公网通道 | Cloudflare（hgtv/kxg.fabao.xin→8080、tc.fabao.xin→8081）、樱花 frpc（仅 dl.fabao.xin:44468 真证书）；cpolar 已删、frp-bar 自签关。小请求走樱花(dl)；**转码视频交付按 R-TRANSROUTE 的健康路由在 dl/tc 间自动切换（迟滞防抖、默认 dl）**。 |
| L6 | `I-GITHUB` | GitHub Release 更新镜像 | 公开 kaixinguo Release 资产；axisnow/gh-proxy 加速；固定 tag 地址（/srv/hgtv-update/github-release-tag，禁用会被 CDN 缓存的 latest/download）；下载线路 axisnow→gh-proxy→dl.fabao.xin(真证书兜底)，已去 frp-bar 自签/cpolar；客户端不再信任所有证书；PC/安卓/TV 3 段。 |
| L6 | `I-STATE` | 服务端状态 | 历史、房间、feed-cache、heat、clientlogs、access 流水、admin token。 |
| L6 | `I-SYSTEMD` | 守护/备份 | systemd units、镜像 watchdog、隧道 watchdog、备份。 |
| L1 | `P-SETTINGS` | PC 设置页 | 外观/播放(自动下一集/看完删除/最小化暂停/画面增强/连播预取集数/默认倍速)/磁盘清缓存/服务配置(取流/签名/token/历史基址/更新源/设备身份)/关于+检查更新。设置走 PcStore 可观察镜像，改完立即生效。 |
| L1 | `P-CREATOR` | PC 演职员页 | 演职员资料+作品列表；user_id 取真名，按 tab_type=11/29 双通道搜索兜底并过滤 0 集条目。 |
| L1 | `A-INIT` | Android 启动/初始化/权限/生命周期 | Store.init 清旧卡片/feed-cache；注入 App 全局态后在 setContent 前预发首页 fresh 请求；LogUploader.start；Go取流初始化推迟到首屏 fresh 返回后 3 秒；公告/flags/更新/历史合并/找剧预热等让路到首页首新鲜包之后；onStart/onStop→AppLifecycle(退后台暂停)；启动清理已下线的追更通知任务与渠道；onResume 后台 refreshPairState 同步匹配码登录态。 |
| L1 | `A-TV-FOCUS` | TV 焦点体系 / 遥控器键位 | TvRoot 整屏单点焦点框(TvFocusFrame)；侧栏 NavRail 锁+1dp 焦点跳板+返回语义(压栈出栈/进板块回导航层/顶层再退出)；播放器 tvKeys/feedKeys/媒体键 KEYCODE_MEDIA_*/数字键快进；Pad 不锁、无焦点框、触屏优先。Android 2.2.298：全站 TV 控件统一 48dp/主字号 16sp，列表卡与操作加焦点框；管理/重试等节点替换时做焦点交接，错误态自动聚焦重试。Android 2.2.301：刷剧返回菜单和分类面板采用显式焦点环，上下左右只在当前面板循环，不再漏到导航栏；设置屏蔽列表展开、恢复与收起时保持焦点落点。Android 2.2.302：播放控制条 5 秒自动收起时同步清掉按钮焦点并交还全屏层，再次按 ↓ 可重新进入播放键。 |
| L2 | `A-MEMO` | 浏览状态记忆 UiMemo | 面板只保留用户所在位置：刷剧活跃会话(feedTab/cursor/cards/page/feedReturnKeep)、各列表滚动、页签/筛选/搜索词/日期/焦点锚点；不保存首页/榜单/新剧/日历/收藏/点赞/追更/预约/演职员的业务卡片或详情，返回必现拉。Android 2.2.299 唯一业务缓存例外：CreatorCache 15 分钟保存出品方资料+作品并由 UiMemo.creatorGrid 恢复滚动；其它列表不适用。 |
| L2 | `A-PLAY-SESSION` | 播放页状态分层 | UI 状态(PlayerUiState：控制条/浮层/提示/评论/输入) 与 单集会话(PlaybackSession：preparedIndex/tiers/curDef/duration/preparing/failed/attempt/switching) 分层；UI 只订阅状态。 |
| L2 | `A-PLAY-SOURCE` | 选档 / 预取编排 | ReadyEpisode/buildReady/nextup：选档上限、拉头部+样本表+本地代理、按集号判重、N+1 未就绪即停(禁预排 N+2 防跳集)、dropReady 关代理；详情页预热前 2 集档位让服务端提前转码。 |
| L3 | `C-HIST` | 历史合并(单源) | shared HistoryRepository：at 最新者胜、positionMs=0 不覆盖真实进度、试看保护(低集数+<60s 不顶高进度)、空 cover/title 不覆盖、同 seriesId 一条、LIMIT1500/SCHEMA3；只合并不存储，服务端 history_store.py 同规则；HistoryShadow PC 侧影子 diff。 |
| L3 | `C-GUARD` | 播放保护/看门狗(单源) | shared PlaybackGuard：PlaybackErrorPolicy 错误可恢复分类 + StallWatchdog 8s 卡顿最多2次；错误恢复与卡顿共用重试预算；平台只重建自己引擎。 |
| L3 | `C-DOMAIN` | 领域门面 | shared ApiDomains facade(Phase5 strangler)：PlaybackApi/HistoryApi/AccountApi/SocialApi/CatalogApi 转调 Api；领域只依赖各 facade。 |
| L3 | `C-SHELF` | 书架(单源) | shared ShelfRepository：收藏/点赞/追更/预约统一(PC 19 / Android 10 引用)；云端权威+本地离线镜像+订阅基线。 |
| L3 | `C-SEASON` | 季服务(单源) | shared SeasonService：季清单/补季/下一季/主创校验。 |
| L3 | `C-PASSPORT` | Passport 登录协议(单源) | shared PassportClient：短信/MFA/passport 协议/错误码(如 1003 设备不符)。 |
| L3 | `C-UPDCORE` | 更新清单核心(单源) | shared UpdateManifest：一份 manifest schema(packages+abis) 供两端解析。 |
| L3 | `C-PARITY` | 双副本一致性守门 | tools/check_api_parity.py：两份 Api.kt(阈值340)/Playback.kt(阈值20)/sign 忽略空白 diff，超阈值报红；建议收紧+白名单(LocalResolverProvider/MULTI_URL/日志级别)。 |
| L4 | `X-PC-WINDOW` | PC 窗口/DPI/单实例/生命周期 | 原生标题栏 DWM 染色；单实例 app.lock(抢不到退出)；Density 固定 1f；竖屏/小窗/真全屏由 UiMode 改窗口几何；最小化→AppLifecycle 暂停、回前台不续播。PC 1.2.179/1.2.180：点 ✕ 不退出，隐藏窗口并驻留右下角系统托盘（任务栏不显示）；单击托盘图标还原窗口，右键用 Swing 中文菜单（微软雅黑）打开或退出，避免 AWT 菜单乱码。 |
| L4 | `X-PC-CACHE` | PC 封面缓存/清理 | 封面内存 LRU + 磁盘 %APPDATA%/KaixinguoPC/covers；启动后台 autoClean(30天/3000张)，设置页可清；RemoteImage 占位/回退，HEIC 经 ffmpeg 转 PNG。 |
| L4 | `X-PC-LOG` | PC 日志落盘/回传 | Log.sink→println+DiagLog 落 app.log(>5MB 滚动)；ClientLog 每 10 分钟增量(≤256KB/次、失败静默)到 /api/clientlog，标准证书校验。 |
| L4 | `X-PC-RESOLVER` | PC 本机取流服务 | 随包 streamsrv.exe 只监听 127.0.0.1:38120；注册匿名设备取直链后作废；启动最多等 4s health；用户自填取流地址时不启动。 |
| L4 | `X-AN-NET` | 网络安全配置(明文收窄) | res/xml/network_security_config.xml：默认只 HTTPS；仅 localhost/127.0.0.1(本机代理) 与 192.168.1.54(局域网签名/取流/更新) 允许明文；Manifest networkSecurityConfig 取代全局 usesCleartextTraffic。 |
| L4 | `X-RELEASE` | 发布流水线 | tools/release.py 一条命令：bump→gradle 构建(tv/pad universal+2ABI、pc MSI)→verify_dex→stage→release_manifest 清单→scp+远端 sha 校验→prune_remote(留2版)→publish_github(gh release+写 github-release-tag)→copy_to_desktop。五参校验缺失即失败；私参不打印不入库。 |
| L4 | `X-MANIFEST` | 发布清单生成 | tools/release_manifest.py 由 APK 目录生成 version-tv/hgpad.json：path/size/sha256 + abis(arm64-v8a/armeabi-v7a 各带 path/size/sha256)。 |
| L4 | `X-PRIVATE-ENV` | 私参文件 release.env | 本地 KEY=VALUE(D:/开心果总代码仓库/backup/private/release.env，不入库)：SIGN_URL/PLAY_BASES/PLAY_TOKEN/UPDATE_BASES/HISTORY_BASE/DEVICE_*；release.py 读取注入构建，不打印不入库。 |
| L4 | `X-SIGN-KEYSTORE` | 签名 keystore | android/debug.keystore(store/key=android, alias=androiddebugkey)；release 也用此签名保证老设备覆盖升级不被拒；PC 走 Compose MSI。 |
| L4 | `X-DESKTOP-OUT` | 桌面留包目录「开心果apk」 | ~/Desktop/开心果apk：copy_to_desktop 只放最新 TV/Pad 两个通用包、旧 APK 自动清理。 |
| L5 | `V-FLAGS` | 特性开关 | GET /api/flags 返回 flags.json(history_v2/resolver_v2/player_session_v2 等)。 |
| L5 | `V-TRANSCODEAPI` | 转码 job 查询代理 | GET /api/transcode/status?id= → playinfo.job_status → streamsrv/oroplay transcode；只回 job 不回直链；完成后客户端重取 playinfo 命中缓存。 |
| L5 | `V-HEALTH` | 运行健康聚合 / 主动告警 | GET /api/admin/health 聚合健康信号：各 systemd 服务(8080/8082/8081/9118/9110/9119/9120/cloudflared/frpc@) is-active、监听端口、隧道 dl/tc(读 transcode-route.json 吞吐+新鲜度)、更新镜像 tag 一致性+新鲜、转码近1h新增/卡住 .part。返回 ok/warn/down items + alerts。/admin 看板「运行健康」独立 tab(与「运行数据」「架构世界树」并列):红/黄/绿灯+总览+告警清单，仅该 tab 激活时 30s 轮询。含「日志巡检」(V-LOGSCAN)。只读采集。 |
| L5 | `V-LOGSCAN` | 日志巡检 / 定时找问题 | logscan.py 每30min(开机1次)扫描最近2h(LOGSCAN_HOURS 可配)：客户端 clientlogs 按日志级别——忽略 D/I 调试/正常关连接(proxy closed reset/broken pipe/中止)，仅 E/F/FATAL/崩溃/取流起播播放失败计(每文件tail2k行,按设备计数,样例≤3)；服务端 journal(oroplay/streamsrv/hgtv-api/v5resolver/oracle 的 ERROR/Traceback/timeout/502/503/转码失败/vaapi-fail，50x 需独立词元防误配)；访问流水 access-*.jsonl(5xx)。规则分级 ok/warn/down 写 /srv/hgtv-update/logscan.json；/admin 运行健康 tab「日志巡检」区块随健康 30s 刷新。只读、免费。 |
| L6 | `R-DEVICEPOOL` | 签名设备池 | 匿名设备身份注册/轮换/持久化：playback-device.js + streamsrv PROFILE_DIR=/var/lib/hgtv-sync/ohg-pool(每 vid 取址用新身份、失败换新)。 |
| L6 | `R-DECRYPT` | CENC 解密(服务端) | Java DecryptMp4：加密 MP4 + spade_a → 派生内容密钥 → AES-CTR 出 dec.mp4；与客户端 C-MEDIA 同算法。 |
| L6 | `R-EXTRACT` | VVC 抽 Annex-B | extract_vvc.py：解密 MP4 抽 video.266+audio.aac+meta(fps)；仅 VVC 需要；H.264/HEVC/AV1 直接喂 MP4。 |
| L6 | `I-CF` | Cloudflare 隧道 | cloudflared(cf-start.sh)+config.yml ingress：hgtv/kxg.fabao.xin→8080、tc.fabao.xin→8081；cf-watchdog 守护。 |
| L6 | `I-FRP` | 樱花 frpc 隧道 | frpc@<instance>：只暴露 dl.fabao.xin:44468(真证书)，承接小请求/更新包/转码交付；frp-bar 自签已关、cpolar 已删。 |
| L6 | `I-MIRROR` | 更新镜像发现 | mirror_watchdog 每~5min 写 update-mirrors.json(dl→gh-proxy→hgtv)，读 github-release-tag 固定 tag（utf-8-sig 去 BOM）；只发现镜像、不改 manifest 的 path/sha/abis。 |
| L6 | `R-TRANSROUTE` | 转码交付双隧道健康路由 | transcode-route.py 每 2 分钟实测 dl(樱花) 与 tc(CF) 两条隧道吞吐(各 Range 2MB)，写 /srv/hgtv-update/transcode-route.json；迟滞防抖：默认 dl，当前 base 失败或 challenger>1.8x 才切，单次抖动不切、都坏回退 dl。oroplay/do_transcode/do_live 拼转码 url 时读 json.base(读不到回退 dl)。零客户端改动(两条都到同一 8081 origin)。 |
| L7 | `I-SECRETS` | 密钥/私参/Token | 不入库不进日志：CF DNS token、8081 自签私钥、看板 admin token(600,query)、服务器 X-Token(playinfo TOKEN+TOKEN_OLD 轮换)、客户端构建 -P 私参。 |
| L7 | `I-TLS` | 证书管理 | dual_server 按 SNI 选证书：dl/kxg.fabao.xin 用 Let's Encrypt（Windows 线上 certbot DNS-01，Timer-certbot-renew 每日续期并重启 dual_server），其余用自签 kxg-selfsigned；公网 CF 边缘另配。 |
| L7 | `I-MONITOR` | 监控/守护 | streamwatch(timer~30min)+stream-status.log 巡检流；cf-watchdog(timer~5min) 守护 cloudflared；看板 /api/admin/stats 汇总设备/端口/请求量。 |
| L7 | `I-CLEANUP` | 定时清理 | ark-cleanup(timer 每日04:33) 清 apt/docker/journal/tmp；转码侧 7天/200文件 + 磁盘<8GB 删最旧。 |
| L7 | `I-BACKUP` | 备份/回滚 | 改前快照 /root/kxg-unify-backup-YYYYMMDD(源文件+二进制)；/var/lib/hgtv-sync 与 /srv/hgtv-update 可整体快照。 |
| L7 | `I-ARCHIVE` | 归档/数据盘 | srv-hgtv-archive.mount 归档盘；data-redroid.mount 为 oracle redroid 容器数据盘；主盘 nvme 承载 /srv 与 /var/lib/hgtv-sync。 |
| L7 | `X-GATE-VERSIONS` | 版本一致性门禁 | tools/check_versions.py：源码↔服务器清单↔本机安装；verify_artifacts 校验必需 ABI(arm64-v8a+armeabi-v7a)齐全、manifest sha256 与本地 dist 一致。 |
| L7 | `X-TREE` | 架构树生成/校验 | docs/build_tech_tree.py 由节点/边生成 tech-tree.html；tools/check_tree.py 校验 TECH_TREE.md 节点 id↔html tree-data↔引用文件存在；改完须重跑并 scp 到 /srv/hgtv-update/tech-tree.html。 |
| L7 | `X-DOC-DISCIPLINE` | 文档与发版纪律 | 【维护铁律】每次改动软件（任何模块/参数/流程）必须同步更新本树对应节点(改 build_tech_tree.py 的 NODES/EDGES 摘要)，随后重跑 docs/build_tech_tree.py + tools/check_tree.py，并 scp tech-tree.html 到 /srv/hgtv-update/，保证树永远等于最新真相。三处同步铁律：每次更新/修改/优化/发版，本机↔GitHub(commit+push)↔服务器必须同一份。另：AGENTS.md(发版纪律)、docs/TECH_TREE.md(权威清单·§9 版本基线·全量节点索引)、README、REMEDIATION_PLAN；改发版参数/版本须同步 §9。 |
| L1 | `P-NOTICE` | PC 公告 / 强更 | PC 端公告横幅 + 强制更新弹窗：Main.kt 启动后台 NoticeCenter.load()→pick(BuildInfo.CODE, 平台 pc)，普通公告顶部横幅可关(✕)、强更全屏遮罩吞键盘/点击/滚轮不可关(url 非法给「知道了/打开官网」兜底)；侧栏显示未读公告数(PcStore.unreadNoticeCount)。NoticeUi.kt 提供 NoticeBanner/ForceUpdateDialog。 |
| L1 | `A-NOTICE` | Android 公告 / 强更 | TV/Pad 端公告横幅 + 强制更新：首页首新鲜包提交后后台 NoticeCenter.load()，TvRoot 里层挂 NoticeLayer()；普通公告顶部可关、播放/沉浸隐藏，强更不可关，platform 按包名过滤。 |
| L2 | `D-NOTICE` | 公告 / 强更 | 三端公告/强更领域编排：加载 C-NOTICE 公告清单，按 平台+客户端版本号+生效时间窗 挑选强更与普通横幅；强更不可关且不把按键漏给下层播放器，横幅可关(仅进程内 dismissed 不持久化)；无公告/拉取失败静默降级、不影响主流程。 |
| L3 | `C-NOTICE` | 公告中心 NoticeCenter(单源) | shared NoticeCenter：load() 多 base(playBases+historyBase) 依次 GET {base}/notice.json(带 X-Token、短超时、局域网更短)，解析 notices 按 id 去重；pick(curCode,platform) 按 mustUpdate/minCode/maxCode/startAt/endAt/platform 选强更与横幅，mustUpdate 一律不可关；拉取失败静默(lastError)，loaded 标志供 UI 等待。 |
| L5 | `V-BACKLOG` | 看板·待解决问题面板 | 运行看板 admin.py 读 /var/lib/hgtv-sync/backlog.json，渲染「待解决问题」待办面板(未完成项清单，供内部跟踪)；只读，仅看板展示。 |
<!-- NODEINDEX:END -->
