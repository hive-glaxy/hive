# Hive 仓库拆分计划

> 状态：草案，待评审。创建于 2026-12-29。

## 1. 背景与现状

当前所有模块都在一个 git 仓库 `HiveGlaxy` 里（163 个 commit），由一个 sbt 工程 `root` 统一编译。
[build.sbt](build.sbt) 通过 `unmanagedSourceDirectories` 把 7 个模块的源码目录塞进同一个工程：

| 模块 | 路径 | 主代码 | 测试代码 | 说明 |
|---|---|---|---|---|
| utils | `src/utils` | 7.6k | — | 总线库：AMBA4 (AXI/AXI-Lite/APB)、TileLink、Stream、RegIf（SpinalHDL 移植） |
| gingercat | `src/gingercat` | 1.2k | — | RISC-V 处理器核 |
| llc | `src/llc` | 4.9k | 1.5k | 末级缓存 |
| queen | `src/queen` | 5.7k | 8.0k | DSA 指令调度器 |
| workerbee | `src/workerbee` | 16.7k | 14.3k | GEMM/DMA 计算单元 |
| foragerbee | `src/foragerbee` | 6.8k | 5.0k | 数据搬运/格式转换单元 |
| loom | `src/loom` | 9.6k | 10.4k | CHI NoC 框架，独立 package `loom.*`，有独立 CI |
| hive | `src/hive` | — | — | Python 模型评估工具（111 个文件），非 Scala |

两个结构性问题：

1. **除 loom 外，所有 Scala 文件都没有 `package` 声明**，全部位于默认包，模块之间靠"默认包互相可见"隐式耦合，没有任何显式边界。
2. 所有模块一次编译，任何一个改动都要全量构建；无法对单个模块打版本、发布或复用。

## 2. 目标

- 每个模块一个独立仓库、独立开发、独立测试、独立打版本。
- 跨仓库引用通过 sbt 依赖（`libraryDependencies`）完成，**必须指定版本，或显式声明使用最新版**。
- 保留一个集成仓 `hive`，承载跨模块联调、Python 工具、文档。
- 拆分过程保留每个模块的 git 历史。

## 3. 依赖分析

按符号级引用分析（排除注释误匹配）得到的真实依赖：

```
utils (总线库)                          ← 零依赖，所有人的底座
 ├── gingercat  → utils
 ├── llc        → utils
 ├── queen      → utils
 ├── workerbee  → utils + queen 的设备接口类型
 └── foragerbee → utils + queen 的设备接口类型
loom                                    ← 零依赖
```

**重要修正**：代码层面不是 queen 引用了 workerbee / foragerbee，而是相反。
两个 bee 引用了 queen 定义的设备侧接口：

| 类型 | 当前位置 |
|---|---|
| `QueenHwSignal`、`QueenDsaRegIfAddr`、`QueenDsaRegIfConfig`、`QueenDsaRegResp`、`QueenDsaRegIf` | `src/queen/scala/common/QueenDsaRegIf.scala` |
| `QueenDsaCompletion`、`QueenTraceRecord` | `src/queen/scala/common/QueenDsaCompletion.scala` |
| `QueenConfig` | `src/queen/scala/main/QueenConfig.scala` |
| `QueenNativeOp`、`QueenNativeCmd` | `src/queen/scala/main/QueenDsaAdapter.scala` |

queen 自身的主逻辑只依赖 utils。这组接口类型**保留在 queen 仓库里不抽出**，workerbee / foragerbee
直接依赖 `queen` artifact 获取它们。依赖关系仍然是单向的（bees → queen → utils）， bees 拿到的 queen
逻辑只是编译期 classpath 上的类，不例化就不会进入生成的 Verilog。需要守住的规则只有一条：
queen 永远不反向依赖 bee，queen 与 bee 的联调测试一律放在 `hive` 集成仓，否则会形成循环依赖。

## 4. 目标仓库布局

GitHub Organization：`hive-glaxy`（已创建：https://github.com/hive-glaxy）。所有仓库公开。
免费层对组织不限公开仓库数量，公开仓库的 Actions（标准 runner）与 Packages 存储均不计配额。

```
github.com/hive-glaxy/
├── hive-utils      总线库，单 artifact                               ← 最先拆
├── queen           依赖 hive-utils；同时提供 bees 使用的设备接口类型   ← 第二个拆
├── workerbee       依赖 hive-utils, queen
├── foragerbee      依赖 hive-utils, queen
├── llc             依赖 hive-utils（独立仓库，hive 暂不引用）
├── gingercat       依赖 hive-utils（独立仓库，hive 暂不引用）
├── loom            零依赖（独立仓库，hive 暂不引用）
└── hive            集成仓（由现有 HiveGlaxy 改名而来），只依赖上面四个
```

queen 的设备接口类型（第 3 节表格）保留在 queen 仓库原位，不抽出不移动。接口变更时的发布顺序是
queen 先发新版本、workerbee / foragerbee 按需跟进；queen 内部逻辑改动不影响 bees，bees 不必跟着升级。

llc、gingercat、loom 各自独立成仓，`hive` 集成仓不引用它们；将来需要集成时，和其它模块一样
在 `hive` 的 `build.sbt` 里加一条指定版本的 sbt 依赖即可，不需要额外的 git 机制。

### 4.1 是否使用 git submodule：不使用

sbt 工程用 submodule 弊大于利：

| 问题 | 说明 |
|---|---|
| 两套版本锚点 | submodule 钉的是 commit SHA，sbt 依赖钉的是版本号，两者会漂移，出问题很难定位 |
| 构建耦合 | 要用源码就得 `ProjectRef` 引入子仓库的 `build.sbt`，插件、Scala 版本、编译选项必须两边兼容 |
| 日常摩擦 | `git submodule update --init`、子仓库 detached HEAD、忘了 push 子仓库 commit 导致别人构建失败 |

替代方案覆盖 submodule 能解决的需求：

- 跨仓库联调未发布改动：上游 `sbt publishLocal`，下游临时指向该本地版本（已在 5.2 节）。
- 看上游源码：每个 artifact 发布时附带 `-sources.jar`，IDE 可直接跳转。
- 真要同时改上游和下游：在本机把两个仓库 clone 到同一目录，各开一个 sbt，用 publishLocal 串起来。

每个仓库的 package 命名：

| 仓库 | package |
|---|---|
| hive-utils | `hive.utils` |
| queen | `hive.queen` |
| workerbee | `hive.workerbee` |
| foragerbee | `hive.foragerbee` |
| llc | `hive.llc` |
| gingercat | `hive.gingercat` |
| loom | `loom.*`（不变） |

## 5. 版本与依赖策略

### 5.1 版本号与 tag

- 语义化版本 `MAJOR.MINOR.PATCH`，git tag 形如 `v0.2.0`。
- 1.0 之前（`0.x`）：接口不兼容的改动升 MINOR，兼容改动升 PATCH。
- `hive-utils` 只有一个 artifact。
- **统一版本线**：所有仓库沿用 HiveGlaxy 当前的 `v0.1.0` 作为基线 tag，之后各仓库的版本号保持同步
  （一次发版给有改动的仓库打同一个 tag，`hive` 集成仓按同一版本号引用）。

基线 tag 的落法：`git subtree split` 保留了每个模块的提交历史，HiveGlaxy 的 `v0.1.0` 对应的那次提交
在每个新仓库的历史里都存在。把该提交打上 `v0.1.0`，让所有仓库的基线对齐到同一个时间点：

```bash
# 原 v0.1.0 时该模块子目录的 tree hash
tree=$(git rev-parse v0.1.0:src/<mod>)
# 在剥离出的历史里找到根 tree 相同的提交，即对应 v0.1.0 的那个点
commit=$(git log --format='%H %T' <mod>-split | awk -v t="$tree" '$2==t{print $1}')
git -C ../<mod> tag v0.1.0 "$commit"
```

拆分完成后的第一次发布（包含 package 重构和 `v0.1.0` 之后的全部功能提交）统一打 `v0.2.0`：
相对 `v0.1.0` 既加了功能又改了包名，按 0.x 规则升 MINOR。

### 5.2 引用方式

每个仓库在 `build.sbt` 顶部集中声明上游版本，一行切换模式：

```scala
// ── 上游版本：固定版本 或 最新版，二选一 ──
val hiveUtilsVersion = "0.2.0"            // 模式 A：固定版本（默认，可复现）
// val hiveUtilsVersion = "latest.release" // 模式 B：跟随最新发布版（开发期用）
// val hiveUtilsVersion = "[0.2.0,0.3.0)"  // 模式 C：限定区间
val queenVersion = "0.2.0"                // 仅 workerbee / foragerbee 需要

libraryDependencies ++= Seq(
  "io.github.hive-glaxy" %% "hive-utils" % hiveUtilsVersion,
  "io.github.hive-glaxy" %% "queen"      % queenVersion
)
```

| 模式 | 写法 | 适用场景 | 注意事项 |
|---|---|---|---|
| A 固定版本 | `"0.2.0"` | 打 tag、发版、CI 默认 | 构建完全可复现 |
| B 最新版 | `"latest.release"` 或 `"+"` | 日常开发分支想自动跟上游 | 构建不可复现，上游发新版可能悄悄破坏本仓库；sbt 会缓存解析结果（约 24 小时），需要刷新时清缓存或缩短缓存时间 |
| C 区间 | `"[0.2.0,0.3.0)"` | 允许 PATCH 升级但不跨 MINOR | 介于两者之间 |

建议：仓库主干默认用模式 A；需要联调上游未发布改动时，上游先 `sbt publishLocal`，本仓库临时指向本地版本号。
可在组织内启用 Renovate（支持 sbt），自动提 PR 把固定版本升到最新，评审后合并，兼顾可复现与及时更新。

### 5.3 发布流程：先本地验证，再发 GitHub Packages（已定）

**开发期——本地发布**

上游改完先 `sbt publishLocal`，产物落到 `~/.ivy2/local`，下游 `build.sbt` 指向该版本号即可消费，
不需要任何 token。本地验证通过后再走正式发布。

```bash
cd hive-utils && sbt publishLocal          # 发布 hive-utils 到本地
cd ../queen && sbt publishLocal            # 发布 queen 到本地（bees 的上游）
cd ../workerbee && sbt "testOnly WorkerBeeRegIfSpec"   # 下游引用本地版本验证
```

注意：本地仓库没有 Maven 元数据，`latest.release` 这类动态版本在本地不可靠，本地联调一律写明版本号。

**发版期——GitHub Packages**

打 tag 触发 CI（或在本地 `sbt publish`），发布到 `maven.pkg.github.com/hive-glaxy/<repo>`。
发布用仓库自带的 `GITHUB_TOKEN`（需 `packages: write` 权限）；下游仓库读取时需要 token
（公开包也要），在组织级配置一个只读 PAT，各仓库 CI 通过 `${{ secrets.HIVE_PACKAGES_READ }}` 使用。
本地开发则在 `~/.sbt/credentials` 配置同一个 PAT。

每个 artifact 同时发布 `-sources.jar`，便于 IDE 跳转上游源码（替代 submodule 的主要理由之一）。

若以后觉得"读包要 token"太麻烦，再考虑迁到 Maven Central（`io.github.hive-glaxy` 可直接做域名验证）。

### 5.4 测试策略

全量 `sbt test` 太慢，不作为日常 CI 内容。每个仓库分两档：

| 档次 | 内容 | 触发时机 |
|---|---|---|
| 冒烟（CI） | `Test/compile` + 一个短套件（`testOnly`），优先选会走 Verilator/ChiselSim 路径的，保证仿真工具链被覆盖 | 每次 push / PR |
| 全量 | `sbt test` | 打 tag 发版前手动跑一次；或 nightly 定时任务 |

各仓库冒烟套件（阶段 1 已实测，目标单次 ≤ 10 分钟）：

| 仓库 | 冒烟套件 | 实测 | 备注 |
|---|---|---|---|
| hive-utils | 仅 `Test/compile` | — | 目前没有测试 |
| queen | `QueenDsaRegIfSpec` + `QueenConfigPathSpec` | 2.0 min / 35 用例 | |
| workerbee | `WorkerBeeRegIfSpec` | 2.7 min / 8 用例 | `WorkerBeeQuickSpec` 本地实测太长，不用 |
| foragerbee | `ForagerBeeRegSpec` | 1.0 min / 13 用例 | Verilator 偶发 internal fault，重跑即过，非代码问题 |
| llc | `LlcTest` | 0.3 min / 13 用例 | |
| gingercat | 仅 `Test/compile` | — | 目前没有测试 |
| loom | `loom.IrSpec` + `loom.CheckV2Spec` | <0.1 min / 162 用例 | 纯 JVM，不含仿真 |
| hive（集成仓） | 跨模块联调 spec | 待阶段 3 编写 | |

本地参考：本机一次含 Verilator 构建的 7 用例套件约 4 分钟；波形用 `-DemitFst=1` 落到 `sim/`。

执行记录（2026-12-29，阶段 1 完成）：
- sbt 的 `run` / `test` 默认工作目录是仓库根目录而非工程目录，因此所有工程设置
  `Compile / run / fork := true`，loom 另设 `Test / fork := true`（其测试按相对路径读 `examples/`、`testdata/`）。
- Elaborate 入口的输出目录由 `src/<mod>/verilog` 改为 `verilog`（相对工程目录，拆仓后同样成立）。
- 重构后四个模块生成的 Verilog 与基线相比只有 Chisel 源码定位注释（文件路径、行号）不同，RTL 本身零差异。

## 6. 分阶段实施

所有阶段在分支 `repo-split` 上进行，每个阶段一个合并点，便于回滚。

### 阶段 0：准备（半天）

- 冻结进行中的功能改动，各模块冒烟套件全绿作为基线。
- 记录基线：对 `QueenElaborate`、`WorkerBeeElaborate`、`ForagerBeeElaborate`、`LlcElaborate`
  生成的 Verilog 做快照，后续每个阶段结束后对比，保证拆分不改变硬件行为。
- 把现有仓库转入组织：`gh repo transfer hive-glaxy/HiveGlaxy`，本地 `git remote set-url origin` 指向新地址。

### 阶段 1：包结构整理 + sbt 多工程（1–2 天，在现仓库内完成）

这是工作量最大的一步，也是后面所有步骤的前提。

1. 给每个模块加 `package` 声明（`hive.utils` / `hive.queen` / `hive.workerbee` / ...），loom 不动。
   各模块目录互不重叠，按模块分给多个 agent 并行处理；之后第 4 步补 import 是跨模块的，由主线程串行做。
2. 把 `build.sbt` 的单 `root` 改成多工程，用 `dependsOn` 表达第 3 节的依赖：

   ```scala
   lazy val utils     = project.settings(...)
   lazy val queen     = project.dependsOn(utils).settings(...)
   lazy val workerbee = project.dependsOn(utils, queen).settings(...)
   lazy val foragerbee= project.dependsOn(utils, queen).settings(...)
   lazy val llc       = project.dependsOn(utils).settings(...)
   lazy val gingercat = project.dependsOn(utils).settings(...)
   lazy val loom      = project.settings(...)
   lazy val root = project.in(file(".")).aggregate(utils, queen, workerbee, foragerbee, llc, gingercat, loom)
   ```

3. 每个工程的源码迁到标准布局 `src/main/scala`、`src/test/scala`，去掉 `unmanagedSourceDirectories`。
4. 加跨模块 `import`（脚本预处理 + 编译报错驱动迭代，预计 2–3 轮）。
5. 验收：
   - 各模块冒烟套件全绿（第 5.4 节）；
   - 四个 Elaborate 产出的 Verilog 与阶段 0 基线逐字节一致（或仅模块名前缀差异并逐项确认）。

### 阶段 2：拆仓（每仓约 15 分钟）

按依赖顺序拆，上游先发版本，下游才能引用：

```
hive-utils → queen / llc / gingercat → workerbee / foragerbee → loom
```

queen 排在 bees 之前：bees 的 `build.sbt` 要引用 queen 的本地发布版本。

每个仓库的操作：

```bash
# 1. 从现仓库剥离该模块的历史（保留 commit 历史）
git subtree split --prefix=src/<mod> -b <mod>-split

# 2. 建新仓库并拉入
gh repo create hive-glaxy/<mod> --public
mkdir ../<mod> && cd ../<mod>
git init && git remote add origin git@github.com:hive-glaxy/<mod>.git
git pull ../HiveGlaxy <mod>-split
```

然后补齐仓库文件（见第 7 节），按第 5.1 节把历史里对应 HiveGlaxy `v0.1.0` 的提交打上 `v0.1.0`
基线 tag，当前提交打 `v0.2.0`；上游先 `sbt publishLocal` 让下游拆仓时就能引用，全部拆完后再统一
`sbt publish` 到 GitHub Packages。

**并行执行**：拆仓按仓库分给多个 agent 同时做——历史剥离、建仓、补齐 `build.sbt` / CI / README、
打基线 tag，这些每个仓库互不依赖。主线程只串行做两件事：`hive-utils` 先 `publishLocal`，
再逐个验证下游仓库的冒烟套件；以及所有 git 提交、推送和远端建仓的最终确认。

### 阶段 3：集成仓 `hive`（半天）

- 现仓库 `HiveGlaxy` 改名为 `hive`（GitHub `gh repo rename hive`，本地目录同步改名）。
- 删除 `src/<mod>` 各模块源码，`build.sbt` 改为引用 `hive-utils`、`queen`、`workerbee`、`foragerbee`
  的固定版本；llc、gingercat、loom 不引用。
- 保留：`src/hive`（Python）、`src/doc`、研究文档、`cmd.sh`、跨模块联调 spec（queen + workerbee + foragerbee 同仿）。
- 不使用 git submodule（第 4.1 节）；需要看上游源码时依赖 `-sources.jar`。

### 阶段 4：流程固化（半天）

- 每个仓库的 CI：Java 17 + sbt 1.10.1 + Verilator + lz4，只跑冒烟套件（第 5.4 节）；tag 触发发布。
- 组织级 Renovate 配置（`.github/renovate.json`），自动升级固定版本。
- README 说明版本策略和发布流程。

## 7. 每个仓库的交付清单

| 文件 | 说明 |
|---|---|
| `build.sbt` | 子工程定义、Chisel 7.13.0 + 编译器插件、上游依赖（集中声明版本）、发布配置 |
| `project/build.properties` | `sbt.version=1.10.1` |
| `project/plugins.sbt` | `sbt-scalafmt`、发布插件 |
| `.scalafmt.conf` | 统一格式 |
| `.gitignore` | `target/`、`build/`、`.bloop/`、`*.fst` |
| `.github/workflows/ci.yml` | 照 `src/loom` 现有 CI 的模式 |
| `README.md` | 模块说明、依赖关系、开发/测试/发布命令 |
| `sim/` | 测试波形输出目录 |

消费方 `build.sbt` 模板：

```scala
ThisBuild / scalaVersion := "2.13.18"
ThisBuild / organization := "io.github.hive-glaxy"
ThisBuild / version      := "0.2.0"

val hiveUtilsVersion = "0.2.0"
val queenVersion     = "0.2.0"

lazy val root = (project in file("."))
  .settings(
    name := "workerbee",
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % "7.13.0",
      "io.github.hive-glaxy" %% "hive-utils" % hiveUtilsVersion,
      "io.github.hive-glaxy" %% "queen"      % queenVersion,
      "org.scalatest" %% "scalatest" % "3.2.19" % Test
    ),
    addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % "7.13.0" cross CrossVersion.full)
  )
```

## 8. 风险与注意事项

| 风险 | 应对 |
|---|---|
| 阶段 1 要修改约 250 个文件（加 package、补 import） | 单独一个 commit，脚本化处理，编译报错驱动；随时可回滚 |
| 引入 package 后出现同名遮蔽（如 utils 与 gingercat 各有 `Misc`） | 这正是分 package 要解决的问题，分属不同 package 后不再冲突 |
| Verilator/ChiselSim 测试需要 lz4 才能输出 FST 波形 | CI 镜像安装 `liblz4-dev`；本地 Ubuntu 同样需要 |
| `cmd.sh` 写死 macOS 路径 | 拆仓时改为相对路径，Ubuntu 环境下验证 |
| 动态版本（模式 B）导致构建不可复现 | 主干和 CI 默认用模式 A；Renovate 负责跟进新版本 |
| queen 设备接口变更需要同时升级多个仓库 | 先发 queen 新版本，workerbee / foragerbee 按需跟进；0.x 阶段允许不兼容升 MINOR |
| queen 反向依赖 bee 形成循环 | queen 的 `build.sbt` 不允许出现 bees 依赖；queen + bee 联调测试只放在 `hive` |
| GitHub 读取公开包也要 PAT | 若不接受此限制，改用 Maven Central |

## 9. 执行顺序与验收总表

| 阶段 | 产出 | 验收 |
|---|---|---|
| 0 准备 | Verilog 基线快照、把现有仓库转入 org | 冒烟套件基线全绿 |
| 1 包结构 | 多工程 `build.sbt`、全部文件有 package、标准目录布局 | 冒烟套件全绿、Verilog 与基线一致 |
| 2 拆仓 | 7 个新仓库，各自有历史、CI、基线 tag `v0.1.0` 和首个发布 tag `v0.2.0` | 每个仓库独立 `git clone` 后冒烟套件全绿 |
| 3 集成仓 | `hive` 仓库引用固定版本，联调 spec 通过 | 联调 spec 全绿 |
| 4 固化 | CI、Renovate、README | 发一个 `0.2.1` 版本走完整流程 |

## 10. 决策记录

所有规划事项已定，无待确认项：

- **Organization**：`hive-glaxy`（已创建），现有 `HiveGlaxy` 待转入；仓库全部公开。
- **命名**：集成仓由 `HiveGlaxy` 改名为 `hive`。
- **引用方式**：跨仓库引用须指定版本或显式声明最新版（第 5.2 节）。
- **queen 接口类型**：保留在 queen 仓库原位，不抽到 hive-utils；workerbee / foragerbee 直接依赖 `queen`，
  queen 不得反向依赖 bees（第 3、4 节）。
- **版本与 tag**：统一版本线，各仓库历史里对应 HiveGlaxy `v0.1.0` 的提交打基线 tag `v0.1.0`，
  拆分后首个发布 tag 为 `v0.2.0`（第 5.1 节）。
- **发布**：先 `publishLocal` 本地验证，再发 GitHub Packages（第 5.3 节）。
- **测试**：CI 只跑冒烟套件，全量 `sbt test` 仅在打 tag 前手动跑一次（第 5.4 节）。
- **llc / gingercat / loom**：各自独立成仓，`hive` 暂不引用，需要时以指定版本的 sbt 依赖接入（第 4 节）。
- **git submodule**：不使用（第 4.1 节）。

## 11. 执行记录（2026-12-29）

- 阶段 1（`3a3d48f`）：包结构整理 + sbt 多工程，见第 5.4 节末尾的记录。
- 阶段 2：7 个模块仓库在 `github.com/hive-glaxy/` 下创建并推送，各自带完整历史、基线 tag `v0.1.0`
  和首发 tag `v0.2.0`；CI（冒烟套件）全部通过，`v0.2.0` 的 7 个 artifact 已发布到 GitHub Packages。
  执行中的修正：
  - `sbt-github-packages` 插件找不到 token 时会让构建加载失败，各仓库 `build.sbt` 改为仅在设置了
    `GITHUB_TOKEN` 时启用发布与 GitHub Packages 解析，否则使用本地 `~/.ivy2/local` 的 publishLocal 产物。
  - loom 脚本的 `ROOT` 相对层级在独立仓库里为 `..`。
  - CI 自带的 `GITHUB_TOKEN` 可以读取组织内的公开包；本地 `gh` token 需要 `read:packages` 权限
    （`gh auth refresh -h github.com -s read:packages`）。
- 阶段 3：`hualaodalao/HiveGlaxy` 经 REST API 转入组织并改名为 `hive-glaxy/hive`（旧地址自动重定向），
  删除各模块源码目录，`build.sbt` 以统一版本 `0.2.0` 引用 hive-utils / queen / workerbee / foragerbee，
  README 与 `cmd.sh` 按多仓库布局重写。跨模块联调 spec 尚未编写。
