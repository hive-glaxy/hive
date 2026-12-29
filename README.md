# hive

以 Chisel 描述的 NPU 硬件项目：把一颗 NPU core 里的 DSA 派发前端、脉动阵列、张量 DMA、
末级缓存、RISC-V 标量核与片上互连分别实现为独立模块，各自是一个仓库、独立打版本。
本仓库是集成仓：承载跨模块联调、NPU 权威规格文档与纯 Python 的性能建模框架。

## 仓库一览（github.com/hive-glaxy）

| 仓库 | 内容 | 依赖 |
|---|---|---|
| [hive-utils](https://github.com/hive-glaxy/utils) | 公共库：`Stream`（SpinalHDL 风格 Flow/Stream 原语）、`bus`（AMBA4 / TileLink / RegIf） | — |
| [queen](https://github.com/hive-glaxy/queen) | DSA 命令派发前端 + Scheduler：RISC-V `custom-0` 扩展解码、GEMM/DMA/SCHED 三端点分流、同步资源（event/timeline）、fault、flush 恢复、QRD 异步读回 | hive-utils |
| [workerbee](https://github.com/hive-glaxy/workerbee) | 脉动阵列 GEMM 引擎（Queen 的 GEMM 设备） | hive-utils, queen |
| [foragerbee](https://github.com/hive-glaxy/foragerbee) | 多引擎多维张量 DMA（Queen 的 DMA 设备）：COPY/TRANSPOSE/PERMUTE/IM2COL/SCATTER/GATHER/TILE2LINEAR 及浮点转换与 MX 量化 | hive-utils, queen |
| [llc](https://github.com/hive-glaxy/llc) | 末级缓存：AXI4 CPU slave + AXI4 内存 master + AxiLite4 控制口 | hive-utils |
| [gingercat](https://github.com/hive-glaxy/gingercat) | 由 NaxRiscv（SpinalHDL）移植的 RISC-V 核，**进行中** | hive-utils |
| [loom](https://github.com/hive-glaxy/loom) | CHI 拓扑编译器与验证套件：JSON IR → Chisel RTL，附 GUI 编辑器与 SystemVerilog 形式化抽象 | — |

Queen 是设备无关的派发前端：WorkerBee 与 ForagerBee 作为它的两个设备，须遵守 queen 仓库
`doc/queenHarewareInterface.md` 定义的统一端点协议。Queen 不得反向依赖任何设备。

## 作为依赖引用

所有模块发布到 GitHub Packages（`io.github.hive-glaxy`），沿用统一版本线，当前 `0.2.0`。
消费方需要 GitHub Packages 解析器和一个具有 `read:packages` 权限的 token（公开包也要 token）：

```scala
// project/plugins.sbt
addSbtPlugin("com.codecommit" % "sbt-github-packages" % "0.5.3")

// build.sbt
resolvers += Resolver.githubPackages("hive-glaxy")   // 凭据取自环境变量 GITHUB_TOKEN
libraryDependencies ++= Seq(
  "io.github.hive-glaxy" %% "hive-utils" % "0.2.0",
  "io.github.hive-glaxy" %% "queen"      % "0.2.0"
)
```

版本可改为 `"latest.release"`（跟随最新发布版）或区间 `"[0.2.0,0.3.0)"`；
本地联调上游未发布改动时，上游 `sbt publishLocal` 后写明该版本号即可，不需要 token。
发布流程见各仓库 README：打 `vX.Y.Z` tag 触发 CI 发布。

## 本仓库内容

- `src/hive`：NPU 权威规格文档（`src/hive/doc`）与纯 Python 性能建模框架 `model_eval`
  （frontend → L0 roofline → L1 映射排程，测试在 `src/hive/model_eval/tests`）。
- `src/doc/spec_template.md`：新模块规格的模板。规格文档带版本号与修订记录，
  功能契约变更须注明相关 Feature ID；RTL 与文档不一致时以文档为契约、两者都要修。
- `REPO_SPLIT_PLAN.md`：仓库拆分方案与决策记录。
- `build.sbt`：以固定版本引用上述四个模块的已发布 artifact，供跨模块联调使用
  （本仓库自身不发布）。

## 工具链

- Scala 2.13.18、Chisel 7.13.0（含 `chisel-plugin` 命名插件）、sbt 1.10.1
- CIRCT firtool 发射 SystemVerilog
- ChiselSim + Verilator 跑行为测试，ScalaTest 3.2.19；波形为 FST，各仓库产物落在其 `sim/`
- Verilator 的 FST writer 依赖 lz4 头文件：Linux 安装 `liblz4-dev`，macOS 设置
  `CPATH`/`LIBRARY_PATH` 指向 homebrew 的 lz4

各模块的构建、冒烟测试与 RTL 生成命令见其仓库 README；常用组合见 `cmd.sh`。
