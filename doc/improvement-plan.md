# 项目改进计划

> 定位：个人使用的本地小工具，**不考虑安全加固**，重点关注正确性、可维护性、性能和日常使用体验。
> 用法：按批次逐项推进，每完成一项把状态改为 ✅ 并在“备注”里写上对应 commit。

状态图例：⬜ 未开始 · 🚧 进行中 · ✅ 已完成 · ⏸ 暂缓

## 总览

| ID | 优先级 | 标题 | 批次 | 状态 |
|----|--------|------|------|------|
| P0-1 | 🔴 | 前端 30s 超时与后端长操作不匹配 | 1 | ✅ |
| P0-2 | 🔴 | `ProcessSupervisor` 全局锁导致相互阻塞 | 1 | ✅ |
| P0-3 | 🔴 | 托管项目日志无清理、跨天归档错位 | 1 | ✅ |
| P0-4 | 🔴 | 3 秒全量轮询过重 | 3 | ✅ |
| P0-5 | 🔴 | `statusOf` 读操作带副作用 | 1 | ✅ |
| P0-6 | 🔴 | 退出 PM 时不会结束子进程（预先存在，批次 3 验证时发现） | 4 | ✅ |
| P1-1 | 🟠 | Schema 管理统一到 Flyway | 2 | ✅ |
| P1-2 | 🟠 | 消除重复代码（进程构建 / 日志控制器 / PowerShell 调用） | 2 | ✅ |
| P1-3 | 🟠 | 拆分超大类 | 3 | ✅ |
| P1-4 | 🟠 | 前端状态管理整理 | 3 | ✅ |
| P1-5 | 🟠 | 统一错误模型（错误码） | 2 | ✅ |
| P2-1 | 🟡 | 补关键单元测试 | 2 | ✅ |
| P2-2 | 🟡 | 修复 `npm run lint` | 1 | ✅ |
| P2-3 | 🟡 | 构建产物移出版本库 | 1 | ✅ |
| P2-4 | 🟡 | 依赖升级 | 4 | ✅ |
| P2-5 | 🟡 | 提交信息规范 | 1 | ✅ |
| P2-6 | 🟡 | 数据目录与备份 | 4 | ⏸ |
| P2-7 | 🟡 | 配置拆分 dev / tray profile | 2 | ✅ |
| P2-8 | 🟡 | 日志 I/O 小优化 | 3 | ✅ |
| P2-9 | 🟡 | 强制拉取无法处理未跟踪的冲突文件（预先存在，批次 3 验证时发现） | 4 | ✅ |
| P3-1 | 🟢 | 统一确认弹窗 | 4 | ✅ |
| P3-2 | 🟢 | 日志面板增强 | 4 | ✅ |
| P3-3 | 🟢 | 界面语言统一 | 4 | ✅ |
| P3-4 | 🟢 | 新功能候选 | 4 | ✅ |

推进顺序：

1. **批次 1（快速见效）**：P0-1、P0-2、P0-3、P0-5、P2-2、P2-3、P2-5
2. **批次 2（打地基）**：P1-1、P1-2、P1-5、P2-1、P2-7
3. **批次 3（性能与结构）**：P0-4、P1-3、P1-4、P2-8
4. **批次 4（升级与体验）**：P0-6、P2-9、P2-4、P2-6、P3-*

> 开始前：先把当前工作区未提交的改动（`scaffold` 模块、`ProjectScannerTest` 等）提交，保证每一步都能独立回退。

## 实施记录

### 批次 1（2026-11-27）

| ID | 实际改动 |
|----|----------|
| P0-1 | `api.ts` 新增 `SERVER_BOUNDED = { timeout: 0 }`，用于 `runCommand`、`launches.stop`、`launches.setReach`、`git.sync`、`git.pull`（这些操作的超时由后端兜底）；其余请求仍为 30s。 |
| P0-2 | `ProcessSupervisor` 去掉实例级 `synchronized`，改为按 launch / command id 加锁（`lockFor(id)`）。同时去掉 `LaunchService.start/stop` 上的 `@Transactional`，长时间停止不再占用数据库连接。 |
| P0-3 | `ManagedProcess` 接收日志目录，写入时按日期滚动（跨天切换到新文件），退出行 `[pm] process exited ...` 也会写入文件。新增 `LogRetentionService`：启动时和每天 03:30 删除超过 `pm.logs.retention-days`（默认 14 天）的顶层 `*.log`，`logs/backend/` 不受影响。**决定**：删除项目 / launch / command 时不立即删除日志，统一交给保留策略回收。 |
| P0-5 | `statusOf` 改为纯读。清理改由进程 `onExit` 回调（只清理仍属于该进程的状态）和 `@Scheduled` 每 10s 执行的 `purgeStaleRuntimeState()`（处理 ATTACHED 后死亡的 PID）负责。`LaunchResponse` 仅在 RUNNING / ATTACHED 时返回 pid。 |
| P2-2 | 安装 ESLint 9、typescript-eslint、react-hooks、react-refresh，新增 `frontend/eslint.config.js`；修复 `ShareModal` 的 2 处 `any`（改用 `extractError`）。当前 0 error / 4 warning。 |
| P2-3 | `.gitignore` 增加 `*.tsbuildinfo`，并对 `frontend/tsconfig.tsbuildinfo` 执行 `git rm --cached`。 |
| P2-5 | README 新增 “Commit messages” 一节。 |
| 附带 | `GlobalExceptionHandler` 对 500 记录完整堆栈（此前 500 在日志中不可见）；`stop` 清理运行时记录时改走容错的 `deleteRuntimeRecordIfPid`，避免与退出回调并发删除时报 500。 |

验证：`mvn test`（新增 `LogRetentionServiceTest`）、`npm run lint`、`npm run build` 均通过。另起一个隔离实例做端到端验证（临时数据库与日志目录，端口 8095）：在 A 停止（耗时约 17s）期间启动 B 仅需约 0.05s；同一 launch 并发启动时一个成功、另一个返回 409；进程自然退出后状态为 STOPPED 且无 pid；启动时成功清理了 30 天前的日志文件。

### 批次 2（2026-11-27）

| ID | 实际改动 |
|----|----------|
| P1-1 | 引入 Flyway。`V1__baseline.sql` 与 Hibernate 生成的结构一致，且写成幂等（`IF NOT EXISTS`）；配合 `baseline-version: 0`，旧库上也会执行 V1，自动补齐历史上新增的列。V2–V5 为 Java 迁移（`db.migration` 包）：V2 删除枚举 CHECK 约束（reach / category / stack / status，此后新增枚举值不再需要迁移），V3–V5 由原来的 3 个 legacy ApplicationRunner 迁移改写而来。删除 `schema.sql`、`schema-create.sql` 和 4 个 Migration 类。**与原计划不同**：`ddl-auto` 设为 `none` 而不是 `validate`（某台机器的库结构略有差异时不至于直接启动失败），改由 `SchemaMatchesEntitiesTest` 在测试中跑 Flyway 并执行 Hibernate `validate`；`LegacyDatabaseUpgradeTest` 覆盖旧模型数据库的升级。 |
| P2-7 | 新增 `application-dev.yml`（DevTools、H2 console、`com.pm: DEBUG`），由 `start-dev.ps1` 设置 `SPRING_PROFILES_ACTIVE=dev` 启用；托盘模式不带 profile（INFO 日志、无 H2 console）。**与原计划不同**：CORS 配置不能删——Vite 代理只改写 Host，浏览器在 POST/PUT 时仍会带上 `Origin: <vite 地址>`。 |
| P1-5 | 错误响应统一为 `{code, error}`（`ErrorCode` 枚举），命令失败 / 取消 / 超时各有专门的 code，HTTP 状态码保持不变。`GitSyncResultDto` 新增 `reason`（CONFLICTS / NO_UPSTREAM / DIVERGED / OVERWRITE_BLOCKED）。前端新增 `extractErrorCode()`，去掉了两处按文案判断的代码（`'was stopped for'`、`'would be overwritten'`）。 |
| P1-2 | `ShellCommandFactory` 统一构建 launch 启停命令和项目命令（UTF-8 包装、传递 cmd 退出码、环境变量、JAVA_HOME/NODE_HOME）；stop 命令改为 stdin=NUL 且丢弃输出，含 `pause` 的停止脚本不再卡满 20s。`LogFileService` 抽出日志文件相关逻辑，两个日志 Controller 变成薄封装，非法文件名改为返回 JSON 400。`PortUtils` 统一使用 `runPowerShell`（返回前会等输出读完），并删除两个未使用的方法。GitService 自己的 git 命令执行逻辑留到 P1-3 再处理。 |
| P2-1 | 将 `LocalProxyServer` 中纯函数性质的请求头处理移到 `HttpHead`（P1-3 的第一步），新增 `HttpHeadTest`、`BuildFreshnessTest`、`GitOutputParsingTest`、`PortUtilsTest`、`SlugsTest`。后端测试共 33 个，全部通过。 |

验证：
- 每项都先在临时副本中构建并运行测试，避免触发正在运行的 dev 实例的 DevTools 热重启；之后用隔离实例（端口 8095）做端到端验证。
- Flyway：在真实数据库的副本（H2 `SCRIPT` 导出）上做了预演，迁移前后通过 API 读出的项目、启动项、命令、构建记录、设置、规则完全一致，增删改和启停也都正常。迁移前的数据库导出已作为备份保存在会话目录中。
- Profile：不带 profile 时 `/h2-console` 返回 404，`dev` 下返回 200。
- 重构：端口识别、带 `pause` 的停止脚本（1.7s 完成）、按端口兜底结束进程、退出码传递（`exit 3` → `COMMAND_FAILED`）、日志历史 / 读取 / 下载 / 归档流、非法文件名都已验证；代理实际转发一次请求，验证 Host 改写、Origin 删除、`Connection: close`。

**注意**：正在运行的 dev 实例要重启后才会用上这批改动；重启时 Flyway 会在真实数据库上执行 V1–V5（已在副本上预演过）。

### 批次 3（2026-11-27）

| ID | 实际改动 |
|----|----------|
| P2-8 | `ManagedProcess` 改为按 8 KB 块读取 stdout，并改为每段连续输出写完后（没有更多待读输出时）才 flush 一次，不再每行 flush。没有运行中进程时显示的日志末尾，改为从文件末尾倒着读最后 500 行（`LogFileService.tailLines`），不再整个文件读入内存。历史日志文件以 `text/plain;charset=UTF-8` 从磁盘流式返回，不再先读成 String。 |
| P0-4 | 实测 20 个项目（均为 git 仓库并带构建命令，其中 2 个在运行）下 `GET /api/projects` 的服务端耗时：中位数 197ms → **44ms**，p90 1336ms → **63ms**。改动：①`readHead` 按 git 目录缓存，用 HEAD 指纹（HEAD 内容 + 对应 ref 的 sha，refs 打包后改用 packed-refs 的修改时间）判断是否变化，仓库没变时只需读两个小文件；②端口快照改为先返回旧值、后台异步刷新，轮询不再等待约 1s 的 PowerShell（这正是 p90 尖峰的来源）；③`list()` 放在一个只读事务里，并一次性加载所有 launch / command；端口集合改为批量加载；④浏览器标签页隐藏时暂停轮询，切回时立即刷新。 |
| P1-3 | 拆完后每个类都在 350 行以内。git：`GitService`（只负责 sync / pull），另拆出 `GitStatusService`、`GitDiffService`、`GitHeadReader`、`GitPushHook`、`GitCli`。proxy：`LocalProxyServer`（监听与路由），另拆出 `ProxyForwarder`、`HttpStreams`、`ProxyPages`，`HttpHead` 扩充了响应头相关的处理。process：`ProcessSupervisor`（launch），另拆出 `CommandRunner`、`ProcessRegistry`、`ProcessTrees`。方法体原样搬移，行为不变。 |
| P1-4 | 新增 `useProjects`（轮询 + `refresh()`）、`useGitStatus`、`useBusy`（用一组 id 记录忙碌状态，取代原来单个的 `busyId`）。8 个弹窗状态合并为一个 `Modal` 联合类型；日志抽屉和消息对话框仍独立管理，因为它们会叠在弹窗之上。顺带修复：后台轮询请求未返回时，`refresh()` 以前直接返回 undefined，导致分享弹窗拿不到新生成的链接；现在 `refresh()` 总会重新请求。`App.tsx` 从 374 行降到 288 行。 |

验证：
- 后端新增测试：`LogFileTailTest`、`ManagedProcessTest`（单行长度超过读取块大小的真实进程输出）、`ReadHeadCacheTest`（新提交、切换分支、detached、gc 打包 refs 后，缓存都能正确更新）。后端测试共 40 个，全部通过；前端 lint 0 error。
- 隔离实例端到端验证（git / 进程 / 代理）：status、diff、sync（推送到 bare 远程）、incoming / incoming-diff、pull（`OVERWRITE_BLOCKED`）、push hook 开关；launch 启停、命令成功 / 失败 / 超时 / 取消、脚本构建记录；代理实际转发一次请求；仓库外部提交后，构建状态在下一次轮询即变为 STALE；中文日志的读取与末尾显示。
- 浏览器（隔离后端 + 端口 5190 上的另一个 Vite）：一个停止中、另一个同时停止，两个按钮的忙碌状态互不影响；各弹窗单独打开和关闭均正常；在构建历史中运行构建，日志抽屉叠在弹窗之上打开。

验证中发现的两个**预先存在**的问题（拆分前的版本表现相同，已新增为 P0-6、P2-9）：
- 通过托盘“退出”或 `stop-dev.ps1` 退出 PM 时，子进程不会被结束。
- 强制拉取时，如果挡住合并的是未跟踪文件，会失败。

### 批次 4（2026-11-27）

用户确认的方向：界面保持英文；P3-4 只做通知和 CPU / 内存；Java 保持 17；暂不做备份；OneDrive junction 只在另一台机器上使用。

| ID | 实际改动 |
|----|----------|
| P0-6 | 新增 `ProcessSupervisor.shutdownChildren()`，由托盘“Quit”和 `/api/_internal/shutdown` 在 `SpringApplication.exit` **之前**调用，此时数据库仍可用，PM 重启后接管的 launch 也能被结束。上下文关闭时 registry 不再清空进程表，Ctrl+C 触发的 JVM hook 仍能找到要结束的进程；结束进程通过各自的进程句柄完成，不会误杀被复用 PID 的其他进程。同步命令现在也会被结束（以前不会）。实测：PM 重启后接管的 launch、运行中的 launch、脚本命令、同步命令在退出时全部被结束。 |
| P2-9 | `parseBlockingFiles` 将阻挡合并的文件分为已跟踪（有本地修改）和未跟踪两类；强制拉取时还原已跟踪文件、删除未跟踪文件（仅限仓库目录内），然后重试 fast-forward（最多 3 次）。路径按仓库根目录解析，因此项目根目录在子目录（如 repo/backend）时也能正常工作。实测：只有未跟踪文件挡住、以及两类同时挡住，都能一次强制拉取成功。 |
| P3-1 | 新增 `useConfirm()` / `ConfirmProvider` 替代 `window.confirm`（停止命令、删除项目、强制拉取）。默认聚焦 Cancel，Esc 取消，危险操作的确认按钮为红色，弹出时始终叠在其他弹窗之上。 |
| P3-2 | 日志抽屉新增过滤框（显示“n of m lines”）；ERROR / FATAL / Exception / FAILED 行标红，WARN 行标黄。历史日志默认只加载最后 2000 行（接口新增可选参数 `?tail=`），点击 “load earlier lines” 每次再多加载 2000 行；下载仍然是完整文件。 |
| P3-3 | 托盘菜单改为 Open / Quit，`start-tray.ps1` 提示与 README 同步修改；旧数据库升级时自动创建的默认 launch 名从“默认”改为 “Default”（真实库中没有该数据；Flyway 不为 Java 迁移计算 checksum，改动不影响已迁移的库）。代码注释和中文文档保持不变。 |
| P3-4 | **通知**：`AlertService` 在以下情况发布 `ProcessAlert`，托盘模式下由 `DesktopTray` 弹出 Windows 通知：launch 不是由用户停止而退出（包括 PM 重启后接管、后来退出的进程，由定时清理发现）；脚本构建失败或超时。以下情况不通知：用户主动停止、用户取消的构建、PM 自身退出、PM 启动前就已结束的进程；正在停止中的 launch 会被定时清理跳过，避免误报。dev 模式没有托盘，只写日志。**CPU / 内存**：在运行时长下方显示进程树的 “CPU n% · m MB”。CPU 按“占全部核心的比例”计算（与任务管理器一致）；内存来自缓存的 `Get-Process` 快照，后台刷新。实测：一个占满单核的进程在 4 核机器上显示约 25%；占用 200MB 的进程显示 369MB（含 PowerShell 本身约 169MB）。 |
| P2-6 | 按用户选择暂不做备份；`.gitignore` 说明改为“OneDrive junction 只在部分机器上使用”。 |
| P2-4 | Spring Boot 3.2.5 → 3.5.16（Spring 6.2、Hibernate 6.6、Flyway 11.7、H2 2.2.224 → 2.3.232），JGit 7.8.1，jmdns 3.6.5；React 19、Vite 8、plugin-react 5.2、axios 1.21。保持不变：Java 17、TypeScript 5.9、ESLint 9 / react-hooks 5。 |
| 附带 | 页面在后台标签页中打开时，首次加载不再被跳过（只有周期轮询会因页面隐藏而暂停）。 |

验证：
- 后端测试共 43 个，全部通过；前端 lint 0 error，生产构建通过。
- H2 兼容性：先用 H2 2.2 从真实数据的导出生成一个数据库文件，再用新版本打开并执行 Flyway 迁移，通过 API 读出的数据与线上实例完全一致。
- 浏览器回归（升级后的前后端）：启停、用量显示、构建、日志抽屉、各弹窗均正常，控制台 0 个错误。
- 各项的端到端验证见上表。

**升级后需要注意**：本地数据库被 H2 2.3 写入后，旧的托盘 jar（H2 2.2）可能无法再打开它。请重启 dev，并重新运行 `build-tray.cmd` 生成新的托盘 jar。

### 后续可选项（未排期）

- Spring Boot 4.x（Jackson 3、Hibernate 7、starter 和测试包有重命名，需要单独迁移）。
- TypeScript 7（新的原生编译器；需等 typescript-eslint 支持）与 ESLint 10 / react-hooks 7（新增 React Compiler 规则）。
- P2-6 数据备份（本批按用户选择暂缓）。
- P3-4 中未选择的功能：开机自启、按分组一键启停、全局搜索。
## 批次 3 中新发现的问题

### P0-6 退出 PM 时不会结束子进程

**现状**：`kill-children: true` 的级联结束逻辑注册在 JVM shutdown hook 中。但托盘“退出”（`DesktopTray`）和 `/api/_internal/shutdown`（`stop-dev.ps1` 使用）都是先调用 `SpringApplication.exit`，这会先关闭 Spring 上下文：`@PreDestroy` 清空 live 表，数据源也被关闭；之后才 `System.exit` 触发 hook，此时 hook 已拿不到任何 PID。实测拆分前后的版本都是：launch 和脚本命令都会存活下来。

**方案**：在上下文关闭前判断是“真正退出”还是 DevTools 重启（例如由 `ShutdownController` / `DesktopTray` 先显式调用级联结束，再执行 `SpringApplication.exit`），或者让 hook 持有一份在上下文关闭时不会被清空的 PID 快照。注意不能影响 DevTools 重启时子进程保持运行的行为。

**验收**：分别通过托盘退出和 `stop-dev.ps1` 退出后，运行中的 launch 和脚本命令都被结束；DevTools 重启后子进程仍在运行。

### P2-9 强制拉取无法处理未跟踪的冲突文件

**现状**：本地有未跟踪文件、而远程新增了同名文件时，git 报 “untracked working tree files would be overwritten”。强制拉取会执行 `git checkout HEAD -- <file>`，但该文件不在 HEAD 中，所以失败。

**方案**：区分已跟踪与未跟踪的冲突文件，未跟踪的直接删除（或移动到备份目录）后再重试 fast-forward。

**验收**：上述场景下强制拉取成功，远程版本覆盖本地文件。

---

## 🔴 P0：正确性与稳定性

### P0-1 前端 30s 超时与后端长操作不匹配

**现状**
- [api.ts](../frontend/src/api.ts) 中 `axios.create({ timeout: 30000 })` 对所有请求生效。
- 后端同步命令默认超时 120s（`ProcessSupervisor.runCommand`）；`stop` 流程为 stopCommand 最多 20s + `PortUtils.killByPorts` 最多 15s + `killTree` 若干秒，可超过 30s。
- 结果：前端已报错，后端仍在执行，界面状态与实际不一致。

**方案**
- 短期：为 `runCommand`、`launchesApi.stop`、`gitApi.sync/pull` 单独设置更长的 `timeout`（或 `0`，由后端超时兜底）。
- 长期：同步命令一律改为异步执行（复用 `runCommandAsync` + 日志 SSE），接口立即返回，前端通过状态/日志感知结束。

**验收**
- 一个耗时 60s 的同步命令能在界面正确显示成功结果。
- 一个 stopCommand 需 25s 的 launch 停止时不弹出超时错误。

### P0-2 `ProcessSupervisor` 全局锁导致相互阻塞

**现状**
- [ProcessSupervisor](../backend/src/main/java/com/pm/process/ProcessSupervisor.java) 的 `start` / `stop` / `runCommandAsync` 均为 `synchronized`（实例锁）。
- `stop` 内部会同步等待 stopCommand（≤20s）和端口清理（≤15s），期间所有其他项目的启动、停止、异步命令都被挡住。

**方案**
- 改为按 `launchId` / `commandId` 粒度加锁：`ConcurrentHashMap<String, Object>` 或 `ReentrantLock` 映射，`computeIfAbsent` 获取。
- 确认 `live` 的读写仍然线程安全（已是 `ConcurrentHashMap`）。

**验收**
- 停止 A（其 stopCommand 带 `timeout 15`）的同时启动 B，B 立即启动成功。
- 同一个 launch 并发两次 start 仍只会启动一次。

### P0-3 托管项目日志无清理、跨天归档错位

**现状**
- 托管进程日志 `logs/<launchId|commandId>-<date>.log` 永不删除；删除项目/launch/command 后文件残留。
- 文件名日期取自进程**启动当天**（`ManagedProcess` 构造时确定），长时间运行的进程跨天后仍写入旧文件。

**方案**
- 新增配置 `pm.logs.retention-days`（默认 14），启动时 + 每天定时清理过期文件（`@Scheduled`）。
- 删除项目 / launch / command 时一并删除其日志文件（或交给保留策略处理，二选一并写明）。
- 跨天：写文件时检测日期变化并切换到新文件（在 `writeToFile` 中按日期滚动）。

**验收**
- 手动将某日志文件修改时间改为 30 天前，重启后被清理。
- 跨天运行的进程，第二天的输出落在新日期的文件中，历史列表能看到两份。

### P0-4 3 秒全量轮询过重

**现状**
- [App.tsx](../frontend/src/App.tsx) 每 3s 调 `GET /api/projects`。
- 后端 `ProjectService.toResponse` 对每个项目：查 launches、commands、build freshness（JGit `readHead` 打开仓库）、`statusOf`、`detectListeningPorts`（PowerShell，带缓存）、隧道状态。项目数增长后线性变慢。

**方案（二选一，建议 A → B 演进）**
- A. 后端缓存：`readHead` 按项目加短 TTL 缓存（或监听 `.git/HEAD` mtime）；状态与端口由后台定时任务刷新到内存快照，接口只读快照。
- B. 推送：新增 `/api/events` SSE，状态变化（启动/退出/构建完成/端口变化）时推送增量，前端去掉定时轮询，仅保留断线重连后全量拉取一次。

**验收**
- 20 个项目时 `GET /api/projects` 耗时 < 100ms（本机）。
- 空闲时后端不再每 3s 打开 Git 仓库（日志 / 断点可验证）。

### P0-5 `statusOf` 读操作带副作用

**现状**
- `ProcessSupervisor.statusOf` 注释为 “Resolve current status without mutation”，实际会 `live.remove` 并删除 `runtime_state` 记录，且在每次轮询中触发。

**方案**
- `statusOf` 改为纯读。
- 清理逻辑移入 `ManagedProcess` 的 `process.onExit()` 回调（进程退出即清理）+ 定时任务清理 ATTACHED 的已死 PID。

**验收**
- `statusOf` 内无任何写操作；进程退出后数秒内 `runtime_state` 记录被清理。

---

## 🟠 P1：架构与可维护性

### P1-1 Schema 管理统一到 Flyway

**现状**：同时存在 4 套机制——`ddl-auto: update`、[schema.sql](../backend/src/main/resources/schema.sql)（一串 `ALTER ... IF NOT EXISTS`）、`schema-create.sql`，以及 `LegacyLaunchMigration`、`LaunchAliasMigration`、`LegacyCleanCommandMigration`、`BuildStatusConstraintMigration` 四个 Java 迁移类。表结构真实来源难以判断。

**方案**
1. 引入 `flyway-core`。
2. 以当前生产库结构导出为 `V1__baseline.sql`，配置 `baseline-on-migrate: true`。
3. 删除 `schema.sql` / `schema-create.sql` 的初始化、4 个 Migration 类；`ddl-auto` 改为 `validate`。（实际：改为 `none`，由测试执行 validate，见实施记录。）
4. 之后所有结构变更新增 `V{n}__xxx.sql`。

**验收**：全新空库与现有库都能启动；`ddl-auto: validate` 通过。
**注意**：动手前先备份 `backend/data/pm.mv.db`。

### P1-2 消除重复代码

| 重复点 | 位置 | 方案 |
|--------|------|------|
| PowerShell + `cmd /c` + UTF-8 + JAVA_HOME/NODE_HOME 注入 | `ProcessSupervisor` 中 `start` / `stop` / `commandProcessBuilder` 三处 | 抽 `ShellCommandFactory.build(command, workDir, stdinNull)` |
| Launch 与 Command 日志接口 | [LogsController](../backend/src/main/java/com/pm/logs/LogsController.java) / `CommandLogsController` | 抽 `LogFileService`（列表、最新文件、读取、尾部、下载），两个 Controller 只做路由 |
| “跑 PowerShell 脚本并读输出（带超时）” | `PortUtils` 内 3 处、`GitService` 内若干 | 抽 `ProcessRunner.run(args, timeout, charset)` 返回 `exitCode + lines` |

**验收**：行为不变；上述三类逻辑各只有一处实现。

### P1-3 拆分超大类

- `GitService`（~850 行）：拆为 `GitStatusService`（JGit 只读）、`GitSyncService`（commit/push/pull，CLI）、`GitHookService`（push 钩子）、`GitCli`（命令执行封装）。
- `LocalProxyServer`（~790 行，手写 HTTP/1.1）：至少拆出 `HttpHead`（解析 / 改写请求头）、`BodyCopier`（定长 / chunked）、`ProxyPages`（index / 404 / unavailable 页面）。评估是否替换为 JDK `HttpClient` 或 Jetty `ProxyServlet`，若保留手写实现则必须配套 P2-1 中的测试。
- `ProcessSupervisor`（~550 行）：命令执行（sync/async）与 launch 生命周期拆开。

**验收**：单类不超过 ~350 行；行为不变。

### P1-4 前端状态管理整理

**现状**
- `App.tsx` 约 20 个 `useState`，管理十余个弹窗开关。
- `busyId` 为单值，同时操作两个项目时按钮状态互相覆盖。
- 通过字符串匹配 `'was stopped for'` 判断用户主动停止。

**方案**
- 弹窗统一为 `const [modal, setModal] = useState<ModalState | null>()`（判别联合类型）。
- `busyId` 改为 `Set<string>`。
- 抽自定义 hooks：`useProjects()`（轮询 / 推送）、`useGitStatus()`。
- 停止判断改用 P1-5 的错误码。

**验收**：同时启动两个项目，两个按钮各自显示 busy；`App.tsx` 行数明显下降。

### P1-5 统一错误模型

**现状**
- [GlobalExceptionHandler](../backend/src/main/java/com/pm/config/GlobalExceptionHandler.java) 将所有 `IllegalStateException` 映射为 409、`RuntimeException` 映射为 500，响应只有 `{ error }`。
- 前端 `ShareModal` 等处使用 `catch (e: any)` 自行取 `response.data.error ?? message`，与 `extractError` 重复。

**方案**
- 响应体改为 `{ code, error }`，`code` 取值如 `NOT_FOUND`、`ALREADY_RUNNING`、`COMMAND_CANCELLED`、`COMMAND_TIMEOUT`、`COMMAND_FAILED`。
- 为 `CommandCancelledException` 等定义专门的 handler。
- 前端新增 `extractErrorCode()`，所有 catch 统一走 `extractError` / `extractErrorCode`。

**验收**：前端代码中不再出现基于错误文案的判断，也不再出现 `e: any`。

---

## 🟡 P2：测试与工程化

### P2-1 补关键单元测试

目前仅 `ProjectScannerTest`。优先覆盖纯逻辑、易回归的部分：

- `LocalProxyServer`：Host 解析、请求头改写、chunked 透传、WebSocket 升级识别（拆分后对小类测试）。
- `BuildRecordService.freshness/judge`：FRESH / STALE / RUNNING / 无记录等分支。
- `PortUtils` 输出解析、`GitService.parseNameStatus` / `parseOverwrittenFiles`。
- `Slugs`、`RingBuffer`。

前端可选：引入 Vitest，测试 `ProjectFormModal` 中端口解析等纯函数。

**验收**：`mvn test` 通过，上述类均有测试。

### P2-2 修复 `npm run lint`

`package.json` 中有 `"lint": "eslint ."`，但未安装 eslint 且无配置。
方案：安装 `eslint` + `typescript-eslint` + `eslint-plugin-react-hooks`，添加 `eslint.config.js`（flat config）。或者直接删掉这个脚本，二选一。
**验收**：`npm run lint` 可运行且无报错（或已移除脚本）。

### P2-3 构建产物移出版本库

`frontend/tsconfig.tsbuildinfo` 已被提交。加入 `.gitignore` 并 `git rm --cached`。

### P2-4 依赖升级

| 依赖 | 当前 | 建议 |
|------|------|------|
| Spring Boot | 3.2.5（已停止 OSS 支持） | 3.4.x / 3.5.x |
| Java | 17 | 21（可用虚拟线程替代代理 / 日志的大量平台线程） |
| JGit | 6.9 | 7.x（需 Java 17+，确认兼容性） |
| Vite / React | 5 / 18 | 6+ / 19（按需） |

**验收**：`start-dev.cmd` 与 `build-tray.cmd` 均正常工作，核心功能手动回归通过。

### P2-5 提交信息规范

47 次提交中有 11 次是 “commit the latest changes”。约定使用 `feat:` / `fix:` / `refactor:` / `docs:` / `chore:` 前缀，并简述改动内容。

### P2-6 数据目录与备份

- `.gitignore` 注释称 `backend/data` 是指向 OneDrive 的 junction，但当前机器上是普通目录。需要澄清，并更新注释或 SETUP 文档。
- H2 文件放在同步盘上，并发同步时有损坏风险。
- 方案：启动时自动执行 `SCRIPT TO 'backup/pm-<date>.sql'`（保留最近 N 份），或在设置页提供“导出 / 导入”。

### P2-7 配置拆分 dev / tray profile

`application.yml` 中 devtools、`h2.console.enabled`、`com.pm: DEBUG` 在 tray 模式下同样生效。
方案：拆为 `application.yml`（公共）+ `application-dev.yml` + `application-tray.yml`，在 `start-dev.ps1` / `start-tray.ps1` 中指定 `--spring.profiles.active`。（实际：托盘模式直接使用默认配置，不需要单独的 tray profile；CORS 仍需保留，见实施记录。）

### P2-8 日志 I/O 小优化

- `ManagedProcess.pumpStdout` 逐字节 `read()` → 改为批量读入 `byte[]` 再切行。
- `writeToFile` 每行 `flush()` → 改为定时 flush（如每 500ms 或按行数）。
- 历史日志接口使用 `readAllLines` / `readString` 读取整个文件 → 支持 `tail` 参数，只读取末尾部分（`RandomAccessFile` 反向读取），大文件下载使用流式响应。

---

## 🟢 P3：体验与功能

### P3-1 统一确认弹窗
`App.tsx`、`GitSyncModal.tsx` 中使用原生 `confirm()`，改为基于 `MessageDialog` 的 `ConfirmDialog`。

### P3-2 日志面板增强
- 关键字搜索 / 过滤，ERROR / WARN 高亮。
- 历史日志默认只加载末尾 N 行，可“加载更多”。

### P3-3 界面语言统一
UI 文案为英文，代码注释与默认值中英混杂（如迁移中默认 launch 名为“默认”）。确定一种主语言；如需中文，可做一个最简单的文案字典。

### P3-4 新功能候选（按兴趣挑选）
- 托盘：开机自启、状态变化（崩溃退出 / 构建失败）时发送系统通知。
- 一键启动 / 停止一组项目（按分类或自定义分组）。
- 全局搜索项目（`Ctrl+K`）。
- 项目卡片显示运行时长、CPU / 内存占用。
