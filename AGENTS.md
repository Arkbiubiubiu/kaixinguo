# 开心果项目工作规则

## 0. 三处同步铁律（最高优先级 · 每一次更新/动作/修改/优化/发版都要做）

任何一次更新、动作、修改、优化、发版，做完必须让**三个地方**是同一份（内容一致、sha256 一致）：

1. **本机**：`D:\kaixinguo-pc` 实际工作区（真正的源文件）。
2. **GitHub**：`git commit` + `git push origin main`；核对 `git rev-parse HEAD` == `git ls-remote origin refs/heads/main`。
3. **服务器**：`ark1:/srv/hgtv-update`（线上看板 `/api/admin/tree` 读的 `tech-tree.html` 等）——`scp` 上传后回读 sha256 核对。

**流程：本机改完 → commit＋push → 上传服务器 → 回读核对（sha256 / check_tree.py）。三处不一致 = 没做完，不许报「已完成」。**

## 0.5 目录铁律（2026-12-17 用户定 · 最高优先级）

**本机（所有盘）关于「开心果」的东西只允许有一个文件夹：`D:\kaixinguo-pc`。**
（例外 = Windows 必须的：`%LOCALAPPDATA%\开心果` 安装目录、`%APPDATA%\KaixinguoPC` 数据/日志、桌面 `开心果apk` 交付夹、桌面/开始菜单快捷方式。）

- 所有代码、文档、构建产物、备份、临时文件，一律放它里面（备份在 `backup/`，已 gitignore）。
- 禁止在任何盘（`D:\` 根、`C:\` 根、`C:\Temp`、用户目录…）新建任何「开心果」「kaixinguo-xxx」「kxg-xxx」之类的文件夹 / 文件。
- 任何脚本要写盘，必须写到 `D:\kaixinguo-pc` 里面（不许另开新文件夹）。
- 每次收尾跑 `python tools/check_dir_hygiene.py` 自检（退出码 0 = 干净）。

## 1. 改任何功能前，先查架构世界树

权威文件：`docs/TECH_TREE.md`
可视化：`docs/tech-tree.html`（由 `docs/build_tech_tree.py` 生成；改节点/边后运行它重新生成）
线上：运行看板 `/api/admin?token=…` 顶部「架构世界树」页签，或直接 `/api/admin/tree?token=…`；它读取服务器 `/srv/hgtv-update/tech-tree.html`。更新可视化后必须 `scp docs/tech-tree.html root@192.168.1.54:/srv/hgtv-update/tech-tree.html`，否则线上还是旧树。

任何代码改动（功能、修复、UI、服务端、发版参数）都必须先：

1. 在 `docs/TECH_TREE.md` 里定位到对应节点 ID。
2. 沿 **上游消费者 / 下游依赖 / 孪生节点** 三条边各走一遍。
3. 查 §4 变更影响矩阵，把同类改动需要检查的节点列出来。
4. 再开始改代码；不要只看当前文件。

典型孪生关系（必须一起看）：

- PC `src/main/kotlin/com/hongguotv/pad/Api.kt` ↔ Android `android/core/.../Api.kt`
- PC 页面/播放器 ↔ Android Pad/TV 对应页面
- Pad 与 TV 是同一份 `android/pad` 源码，只是 flavor/包名/遥控器交互不同
- 客户端历史 ↔ 服务端 `history_merge` ↔ 官方 `read_history`
- 版本号/私有参数 ↔ 构建产物 ↔ `version-*.json` ↔ 更新器 ↔ 官网

## 2. 改完必须同步这棵树

如果改动涉及以下任一项，**同一个提交**里更新 `docs/TECH_TREE.md` 和 `docs/tech-tree.html`：

- 新增/删除/合并模块或页面
- 改模块之间的调用关系
- 改接口契约、字段、超时、重试、缓存 TTL
- 改历史/播放/更新/登录语义
- 改端口、域名、证书、发布路径
- 改版本基线（最后一节）

只改实现、不动拓扑的修复，可以不改图，但要在 `TECH_TREE.md` 的“已知不一致/风险”里确认是否新增/消除了一条。

## 3. 当前不可破坏的硬约束

### 播放

- 服务端不把 `bvc2` 直接返回客户端；先兼容接口 H.265，再转码 H.264。
- 转码/直链 URL 必须走有效证书域名；客户端遇到证书/404/5xx 只重取当前集，不连跳。
- 预取 3 集、按集号判重；8 秒卡顿看门狗最多 2 次，第一次降 720。
- 客户端只有一套普通播放器，不再引入第二套 VVC 播放器/控制条。

### 历史

- 历史 = 最近一次**真实播放**：本次进入后真播超过 3 秒才写，写当前 `episode + positionMs + at`。
- 换到低集数正常看会照实更新；只点开/1 秒退出/续播集点开即退不写。
- 合并按 `at` 最新者胜；`positionMs=0` 的旧记录不能覆盖真实播放位置。
- 所有播放入口必须传 `episode + positionMs`；新增入口先查 `TECH_TREE.md` 的入口一致性风险。

### 三端/发布

- Android 版本唯一来源：`android/pad/build.gradle.kts`；PC 版本唯一来源：根 `build.gradle.kts` 的 `pcVersion`。
- 发版必须带全套私有 `-P` 参数；私有参数、cookie、token 绝不入库/入日志。
- Android 通用包 + 三个 ABI 包 + manifest 的 `size/sha256/abis` 必须一致。
- 桌面 APK 目录只放最新 TV/Pad 两个通用包。
- 更新/发布后同步官网清单和镜像；不要手工只改 `url`（会被 mirror_watchdog 覆盖）。
- 🔴 **改完用户可见行为 ≠ 完成**：必须同一轮把「版本号 + 构建产物 + 服务器清单 + 本机安装（如适用）」一起落地。只改源码、只编译通过，**不算完成**（2026-11-16 事故：PC 修了没发版，用户在旧版点更新显示已是最新）。
- 跨端节点（页面/播放/历史/更新语义）的修复，PC 与 Android 都要发布对应新版本；确实只改单端时，回复里必须写明原因，并用 `python tools/check_versions.py --platform pc|android` 留证。
- 任何发版/装机结束后必须跑 `python tools/check_versions.py`，看到 `OK：源码版本、服务器清单、本机安装版本一致` 才能结束。

### 页面状态（列表 → 详情/播放 → 返回）

- **业务内容只认本次最新请求**：首页、榜单、新剧、找剧、追更、预约、收藏/点赞、演职员、详情等页面，进入或返回时必须清掉旧卡片/旧详情，先显示静态骨架或加载态；接口返回后才显示本次数据。失败给明确重试，禁止用旧内容兜底。
- `UiMemo` / `PageMemo` 只保存 **tab / 筛选 / 搜索词 / 日期 / 滚动位置 / 焦点锚点 / 当前活跃刷剧会话**，不保存业务卡片、分页旧结果或详情内容。返回后按新响应重新渲染，只有同一 `seriesId` 仍存在时才恢复焦点锚点。
- 可以复用的仅限：静态图片/字体、网络连接、播放档位/历史/账号集合等状态，以及**正在进行中的同一请求**或刚由本轮 fresh fetch 得到的活跃详情短窗；请求一旦结束不得沉淀成几分钟/几小时业务缓存。
- **唯一例外（用户 2026-12-20 明确授权）**：出品方/演职员作品页允许 15 分钟内存缓存（资料+全部作品，最多 32 个），同一出品方返回直接复用并保留滚动位置；缓存过期或手动重试才重新请求。其它业务列表仍禁止业务缓存。
- 服务端列表请求必须强制 `refresh=true`，响应必须同时满足 `cached=false` 且 `age=0`；否则改直连现取或让页面报错重试。relay 的 `rec_text` 可能被旧热度覆盖，不能直接上屏。
- 安卓刷剧只有“从详情/播放直接返回同一次活跃刷剧会话”可恢复现场；从菜单/侧栏重新进入、切分类、重试、换一批都必须清空旧列表并本次重拉。
- 滚动复位只在「真的切 tab/筛选/日期」时做，并且用 `requestScrollToItem`/`scrollTo` 的非阻塞形式；在列表未进组合时用挂起版 `scrollToItem` 会卡死加载。

### 验证

- Android 验证优先用官方 Android TV AVD `kxg_tv33`（`emulator-5554`）；绝不装到用户的电视/平板。
- 模拟器不能还原 TV/平板的解码器/GPU/SoC；“模拟器正常”不等于真机正常。
- 改播放/历史/更新，至少跑 `docs/TECH_TREE.md` §7 对应清单。

## 4. 文档边界

- `TECH_TREE.md` 是权威清单；`tech-tree.html` 是同一份数据的可点击视图，两者节点/边必须一致。
- 文档里不写 token、cookie、私钥、真实账号密码。
- 服务端路径以 `TECH_TREE.md` 为准；改端口/服务名时同步更新 §2.7/§2.8 和 §9。
