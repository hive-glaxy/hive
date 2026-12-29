# Deep Research: Tenstorrent Tensix FPU vs WorkerBee — 五维实现级对比与路线建议

> Generated 2026-12-16 | Depth: deep | Sources: 40（39 外部 + 1 本地规格）
> 对比基线：WorkerBee 硬件规格 v6.2.0（2026-11-25）[40] + RTL 交叉核实（FpMul.scala / WbFusionMacFp.scala）
> TT 侧覆盖：Wormhole / Blackhole / Quasar 三代，重点 Quasar

## TL;DR

WorkerBee 的"原生窄乘法器 + 空间打包 + 宽 lazy 累加"路线与 TT 最新一代 Quasar 的演进方向（原生 OCP MX、MXFP4 打包双倍吞吐、乘法器切片加宽到 8b）高度一致，而 WH/BH 式 5×7 多相位拼精度在 FP8/FP4 主负载下是纯吞吐税、不应引入。路线优先级应为：**格式扩展（MXFP6/MXINT8）> decode 利用率（OS-M1 仅 1/16 阵列活跃）> 控制通道小幅演进（第三组配置缓冲/命令队列，视实测主机往返开销而定）> 阵列形状（维持 16×16，扩展靠复制单元）**；Quasar 把 replay buffer 开放为 RV 可 MMIO 直写的描述符式结构，证明 workerbee 的描述符 FSM 控制模型正是两种架构的收敛点，不应反向引入 baby RV 指令流。

## Executive Summary

本报告在五个维度上对 TT Tensix FPU（三代）与 WorkerBee v6.2.0 做实现级对比，全部 TT 论断以官方 ISA 文档（bit-exact C 功能模型）、官方 tech report、Hot Chips 演讲与同行评议预印本为据，WorkerBee 论断以本地规格 v6.2.0 为契约基线并经 RTL 抽查。

**矩阵维度**：两者是不同几何原语。WorkerBee 是 16×16=256 PE 的空间阵列，部分和沿 K 方向传播、权重驻留、双 bank 对角切换，一条命令描述整个 M×K×N GEMM；TT 是 8×16 输出 × K16 深的并行点积引擎（每输出元素独占一对 lane × 8 个乘法器，共 2048 MAC/cycle），以 32×32 tile 为软件粒度，一个 tile 对每相位需 16 条 MVMUL。Quasar 保持该形状但把 MXFP4 打包吞吐翻倍、Dst 容量翻倍并硬件化管理双 bank。

**格式**：WH/BH 用私有 BFP 族 + FP8(E5M2) + TF32/BF16/FP16/INT8，Blackhole 补 E4M3；Quasar 删除 BFP、原生支持 OCP MX 全家（MXFP8/6/4、MXINT8/4/2），E8M0 scale 在 unpacker 折入指数。WorkerBee 已支持 MXFP8 E4M3/E5M2、MXFP4 E2M1、FP8、INT8/4、BF16 输入与 W4A8，scale 同样在乘前折入指数（RTL 证实）——格式路线与 Quasar 同向，缺 MXFP6/MXINT8 与 FP32/TF32 输入。

**控制通道**：TT 无自主执行器，唯一指令注入路径是 baby RV 向 0xFFE4_0000  store；T0-2 三二进制分管 unpack/math/pack，K 循环、CB 同步、NoC 搬运全在软件。WorkerBee 的 Queen 描述符 + shadow/live + RUN 原子提交 + Executor FSM 把这一切硬化，零每-tile 发射开销，代价是算子覆盖固定。Quasar 增到 4 线程并把 replay buffer 开放 MMIO 直写——向描述符模型收敛的直接证据。

**乘法器**：WH/BH 物理乘法器仅 5b×7b，bf16 全精度需 4 相位（4× 吞吐税）；Quasar 加宽到 8b×8b，由切片定义可结构性推出 bf16 单相位即全精度（TT 自己撤销了 bf16 相位税）。WorkerBee 每格式原生窄乘法器（MXFP8 sigW=4、MXFP4 sigW=2 + 整数块前端、BF16 8×8），无相位税，精度损失集中在 W=19 窄化归约窗口（J2 相对界 2⁻¹⁸）。

**精度代价**：TT 的税是显式运行期旋钮（LoFi→HiFi4 吞吐 4:1，实测 Grayskull 49.78→14.72 TFLOPs 为格式+相位复合差距），且有 WH −1→−16 归一化 RTL erratum（HiFi4+fp32 累加下约每 1670 万输出 1 个灾难性离群点，BH/QSR 已修）；lane 和仅保 10 位小数，fp32_dest_acc_en 只加宽合并级到 23 位。WorkerBee 的税是编译期窗口参数，契约三段（J1 窗口内逐位精确 / J2 ≤2⁻¹⁸ / J3 绝对界兜底），但无 FP32 输入 fallback、MX 跨模式不保证逐位一致。

路线结论：主负载 FP8/FP4 下空间打包优于时间多相位（BitFusion 同面积 2.6×/3.9× 证据 + Quasar MXFP4_2x 同向）；BF16 原生窄乘法器选择被 Quasar 8b 切片演进反向验证；控制通道维持描述符 FSM、把 ABI/算子覆盖/fallback 当第一产品风险（Covision 12 模型基准中固定功能 ASIC NPU 失败 4-6/12，可编程 Hexagon 近全通过）；稀疏降优先级（2:4 实测仅 1.1-1.4×，Quasar 也选了 1-of-4 块稀疏而非 2:4）。

---

## 1. 五维实现级对比 [Confidence: High]

基线声明：WorkerBee 侧全部事实引自规格 v6.2.0 [40]（软件可见契约），乘法器位宽与 scale 施加点另经 RTL 抽查（FpMul.scala 头注与 FpMulMx8 注释、WbFusionMacFp.scala 的 cvt 级 scale 连线）；规格未承诺的实测频率/面积/功耗不作断言（[40] §12.3 明确未测）。TT 侧 WH/BH 数字为官方 ISA/tech report 口径，Quasar 芯片级数字部分未公开（见 §5）。

### 1.1 矩阵维度与阵列组织

**两种几何原语。** WorkerBee 是空间脉动式阵列：T×T=16×16=256 个 PE，每 PE 一份乘加单元、16-bit lane；WS 数据流下 x 方向为 K-lane、y 方向为输出 N 列，A/ScaleA 沿 y 传播、部分和沿 x 归约、B 锁存在 PE 内 [40] §4.1。TT FPU 是并行点积引擎：主指令 MVMUL 计算 `Dst[8×16] += SrcB[8×16] @ SrcA[16×16]`，每个输出元素由专属的一对 lane（r0 管 k=0-7、r1 管 k=8-15）× 每 lane 8 个乘法器完成，共 128 输出 × 16 = 2048 MAC/指令，1 指令/cycle、延迟 5 cycle [1][3][5]。ISA 文档没有描述任何 PE 间 systolic 传播——它是"矩阵化的点积阵列"，不是脉动阵列 [5][24]。

**每拍吞吐与粒度：**

| 维度 | WorkerBee（默认 T=16） | TT WH/BH FPU | TT Quasar FPU |
|---|---|---|---|
| 物理形状 | 16×16 PE 空间阵列，psum 沿 x 归约 | 8×16 输出 × K16，每输出 2 lane×8 mul | 同形状；MXFP4_2x 时每输出 32 个半精度积 |
| MAC/cycle | BF16 256；8-bit 512；4-bit 1024（lane-element 贡献）[40] WB-P001/P002 | 2048（1 相位）[1] | 2048 全精度积；MXFP4_2x 等效 4096 [3][5] |
| 软件粒度 | 一条命令 = 整个 M×K×N GEMM（M≤48） | 32×32 tile；每 tile 对每相位 16 条 MVMUL | 同；另 OneRow/Sparse 模式、MVMULDI 立即行偏移 [3] |
| tile 周期 | 每 (N tile,K pass) 稳态下界 2T=32 拍；波前延迟 2T−1=31 拍 [40] §12.2 | LoFi 16 / HiFi2 32 / HiFi3 48 / HiFi4 64 cycle/tile [21] | 未公开（ISA 明确 WH 时序不适用 Quasar）[1] |
| 权重驻留 | 双 bank/PE，写侧广播锁存、读侧随波前对角传播（首末 PE 切换差 2(T−1) 拍），装载与计算重叠 [40] §5.1.2 | SrcA/SrcB 各 2 bank×64 行×16 列×19b，unpacker 写一 bank、FPU 吃另一 bank [2] | Src 20b+零标志；Dst 双 bank 硬件管理（32 tile 16b / 16 tile 32b），每客户独立 bank 指针+4-bit data-valid [2][4] |
| decode（M=1）路径 | OS-M1：仅首行 T 个 PE 本地累加，利用率 1/16；L+T−1 次 advance [40] §5.1.6 | BroadcastSrcBRow：0.560 TFLOP/s（峰值 1/7.3）[1] | OneRow 模式（Mode 1/3），无广播模式 [3] |
| 累加器容量 | C FIFO 64 项，M≤cBufferDepth−T=48；K pass 间部分和回灌 | Dst 16 tile(16b)/8 tile(32b)，双缓冲再减半 [4][20] | Dst 翻倍：32 tile(16b)/16 tile(32b) [4] |

**芯片级（口径注意）：** Wormhole 每 FPU 4.096 TFLOP/s @1GHz（LoFi），产品 64/72/80 tile（n150=72、n300=2×64、Galaxy=32×80）[1]；Blackhole 140 Tensix++ @1.35GHz [15]，每引擎 LoFi 5.4 TFLOPS [21]，芯片 FP8 745（Hot Chips 2024 [7]）/774 TFLOPS（HPC Asia 2025 路线图 [8]）；2026-02 固件 v19.5.0 后 p150 公开核数 140→120、BLOCKFP8 774→664（良率分档，Tier 3 来源，仅作 SKU 注记）[10]。Quasar = 32 Tensix NEO、4nm chiplet、2025 流片/2026 产品，4 核簇共享 4MB L1 与 NoC [8][9][11]；**每核 TFLOPS、频率、物理阵列布线未公开**（2024 GSA 旧路线图曾写 160 核，后被修订 [12]）。

**结构性结论：** TT 单引擎 MAC 数是 workerbee 的 8 倍（2048 vs 256），但粒度是 tile 级指令流；workerbee 用权重驻留 + 整 GEMM 描述符把 M 维摊薄成时间流，省掉每 tile 的发射/同步开销。两者的 decode 路径都承认 M=1 时阵列利用率崩塌（1/16 vs 1/7.3），这是 §4 阵列决策的共同出发点。

### 1.2 支持的格式与转换通路

| 格式 | WH | BH | Quasar | WorkerBee |
|---|---|---|---|---|
| FP8 E5M2 | ✓（→FP16） | ✓ | ✓（MXFP8_E5M2 原生） | ✓（MX 与非 MX） |
| FP8 E4M3 | ✗ | ✓（Unp_LF8_4b_exp） | ✓（MXFP8_E4M3 原生） | ✓（MX 与非 MX，可交叉） |
| MXFP8（OCP，E8M0/32） | ✗（BFP8 私有族替代） | ✗ | ✓ unpack 原生 | ✓ block16/32 可选 |
| MXFP6 E3M2/E2M3 | ✗ | ✗ | ✓ | ✗ |
| MXFP4 E2M1 | ✗（BFP4 私有族） | ✗ | ✓ **原生打包数学** MXFP4_2x | ✓ 原生（整数块前端） |
| MXINT8/4/2 | ✗ | ✗ | ✓ | ✗（有非 MX INT8/4） |
| BFP8/4/2(+a) | ✓ | ✓ | **删除**（编码=UB） | ✗ |
| BF16 | ✓ 输入（4 相位全精度） | ✓ | ✓（8b 切片⟹单相位，结构性推论） | ✓ 默认输入，专用窄乘法器 |
| TF32 | ✓（19b 输入上限） | ✓ | ✓ | ✗ |
| FP16 | ✓ 输入（SrcA 丢 1 位尾数） | ✓ | ✓ | 仅输出 |
| FP32 | 仅 Dst/SFPU | 同 | 同 | 仅输出/bias |
| INT8 | ✓ sign-mag+固定 exp16，任意值 4 相位 | ✓ | ✓ 8b 切片⟹相位 0、饱和 int32 | ✓ 二补码原生，2/lane，绕回累加 |
| INT4 | ✗ | ✗ | ✗（MXINT4 有） | ✓ 4/lane + 正向 W4A8 |
| 输出转换 | packer→L1 各格式，可选 L1 累加 | 同 | 同 | WbOutCvt：INT32/16/8/4、FP32/FP16/BF16、MX+ScaleC 生成，5 种舍入 |
| 特殊值 | 无 IEEE inf/NaN，FTZ | 同 | **inf/NaN 编码 + RNE** | FTZ（MXFP4 ±0.5 保留）、上溢饱和、无 IEEE inf/NaN、FP8 保留码触发断言 |

来源：[2][3][6][7][20][40]。

**三个值得注意的实现细节：**

1. **Scale 施加点三代收敛。** Quasar 在 unpacker 把 E8M0 折入每个元素的指数：`Base = Exp − Bias + (Scale − 127)`，scale=255→NaN，转换只截断不舍入 [6]。WH/BH 的 BFP 解压同样在 unpacker 完成（BFP8/4/2→BF16、BFPa/FP8→FP16）[6]。WorkerBee 的 RTL 证实 scale 在 PE 输入转换器折入指数（FpMulMx8 注释："exp 已完成 scale 加法与偏置迁移"；WbFusionMacFp 中 cvt 级接 scaleA/scaleB）——**三者都是"乘前折指数"，乘法器只见纯尾数**。这是块缩放格式的天然实现点，workerbee 无需改动。
2. **INT8 的两种哲学。** TT 把整数伪装成浮点：sign+10-bit 幅值+固定指数 16，复用浮点对阶硬件，WH/BH 上任意 int8 要 4 相位（±127 可 2 相位）[1][2]；Quasar 8b 切片后 int8 单相位且改饱和语义 [3][5]。WorkerBee 用原生二补码乘加、溢出绕回（requant 时才饱和）[40] §5.2.3——整数路径更直接，但两家的"整数输出语义"（绕回 vs 饱和）是软件移植时的真实差异点。
3. **Quasar 的 MXFP4_2x 是真打包数学，不是解压。** 20-bit Src 单元装两个 10-bit 半数据（各 S1+Man1+Exp8，独立零标志）；MVMUL 中每 lane 的 8 个乘法器吃积 0-7 的半数据（下半→r0、上半→r1），辅助 2-bit 有效位通路再求积 8-15 的半数据和——每输出 32 个半精度积 vs 非打包 16 个全精度积，等效 2× MAC [2][3][5]（引用核查修正：不存在"全+半混乘"）。MXFP8/MXFP6 则只在 unpack 解压为普通 TF32/BF16/FP16，**没有打包数学** [6]。WorkerBee 的 4-bit 4/lane 打包（每拍 4T=64 K 元素、1024 贡献）与 MXFP4_2x 是同一思路的不同切法：workerbee 在 16-bit lane 里塞 4 个元素，Quasar 在 20-bit 单元里塞 2 个半数据并用双 lane 消化。

### 1.3 控制通道

**TT：软件指令流 + 硬件 FIFO 反压。** 协处理器从不自主取指——唯一注入路径是 baby RV 执行 32-bit store 到 `INSTRN_BUF_BASE=0xFFE4_0000`，把一条 Tensix 指令压入 per-thread FIFO；FIFO 满时硬件自动停住推入的 RV 核（这就是反压）[14]。5 个 baby RV 分工：B（BRISC）管控制/可推任意线程 FIFO/经 PCBufs 启动 T0-2，NC（NCRISC）管 NoC 数据搬运但不能推 Tensix 指令，T0/T1/T2 分别编译为 UNPACK/MATH/PACK 三个二进制 [15][16]。前端是 MOP Expander→Replay Expander→Wait Gate（STALLWAIT）流水线，3 线程各 ≤1 指令/cycle 出队；Blackhole 可把至多 4 条相邻 `.ttinsn` 融合成一拍入队 [14]。REPLAY 缓冲是 TT 对每-tile 指令开销的回答：录制至多 32（WH）/64（BH）条指令，之后一条 RV store 即以 1 指令/cycle 回放整段，RV 核同时跑去做 CB/同步——功能上就是一小段"直线引擎操作描述符"，但仍由软件录制、per-thread、无控制流 [13]。

同步全在软件：L1 循环缓冲 `cb_reserve_back/cb_wait_front/cb_push_back/cb_pop_front`（信用反压）、NoC 异步读写+显式 barrier、L1 信号量、8 个 Tensix 信号量、TTSync（WH 手动/BH 自动跟踪）[15][16]。计算内部 `tile_regs_acquire`（MATH 独占锁 Dst 并清零）→`commit`（结果就绪）→`tile_regs_wait`（PACK 等待）→`release`（释放），Dst 双缓冲让 tile n+1 的 unpack/math 与 tile n 的 pack 重叠 [16][18]。官方单核 matmul 示例里，tile 遍历序 (mt,nt,kt) 必须由 reader/compute kernel 软件对齐——编排完全不在硬件 [16]。其上还有 TT-Forge（MLIR 编译栈 + kernel DSL）试图把"写高性能算子需要硬件架构知识"的负担自动化 [19]。

**WorkerBee：描述符 + 原子提交 + 自主 FSM。** Queen 4-lane 单 ready native beat（WRITE1/WRITE2/READ/RUN），写恒可收、落 shadow 组；RUN 独占 beat，接受拍把 shadow 整组 dump 进 live 并同拍启动；12 个配置寄存器（M/N_K/5 基址/CONTROL/scale 地址/bias/rqM/RQ_PARAM）描述整个 GEMM；Executor FSM（IDLE→DRAIN→LOAD_B→LOAD_A→NEXT_NK_TILE；OS 路径 OS_SETUP→OS_START→OS_RUN→OS_WAITC）自主序列 DMA、权重装载、K pass 回灌与写回；completion 流携带 swTag/error/code/hwSignal，8 源 DMA 错误走 IntrRaw/irq，deviceIdle+flush 四相恢复，APB3 调试口 [40] §4.2/5.1.4/6。无 PC、无内部指令存储、单执行上下文、不排队（inFlight 时 RUN 停等）。

| 对比项 | TT Tensix | WorkerBee |
|---|---|---|
| 发射粒度 | 每 tile 级引擎指令（RV store 注入） | 每 GEMM 描述符（RUN 一拍提交） |
| K 循环/N 遍历归属 | 软件 kernel（T1 math + B/NC 搬运） | 硬件 Executor FSM |
| 反压 | FIFO 满停 RV；CB 信用；TTSync 29 条在途停推 | DMA credit + ready/valid；C FIFO 回灌门控 |
| 重叠机制 | Dst 双缓冲 + CB + REPLAY | 双权重 bank 对角切换 + shadow/live 配置重叠 |
| 配置/执行解耦 | 软件录制 replay 序列 | shadow 执行期可写、RUN 原子提交（硬件保证） |
| 错误模型 | 大量硬件 bug 需 kernel 按禁忌序列规避（§3.2） | errCode 0-15 运行期检查 + completion + 分源 IRQ |
| 上下文数 | 每核 3-4 线程 × 多核，软件编排 | 1 个执行上下文，不排队 |
| 调试 | debug-bus 推指（Unsupported）、TTSync、trace | APB3、perf 组合事件、首次 tracing、hwSignal |
| 每任务主机开销 | 实测 ~1s 设备初始化、0.9s 首编译、>10× 主机观测放大 [17][35] | RUN 接受=1 beat；配置写 ≤4/cycle；无公开实测端到端数 [40] §12.3 |

**Quasar 的收敛证据（本维最重要发现）：** 4 个 Tensix 线程（T0-T3），replay 深度不对称（T0/T2=32、T1/T3=64），缓冲分两 bank、per-bank mutex 移交，**RV 可用 32-bit load/store 直写 replay 条目**（`INSTRN_BUF_BASE+0x400`，条目 0x000-0x0FC、mutex 0x100-0x1FF；复位默认 banked，T0 除外）[13]。即软件可以像写描述符一样把指令序列写进缓冲、经 mutex 移交触发——这正是 workerbee "写配置再 RUN"模型的部分形态，只是仍无整 GEMM FSM。同时 Dst 双 bank 改为硬件管理（FormatRecord+4-bit DataValid+每客户指针/wait/toggle）[4]，把 WH/BH 需要软件小心的双缓冲同步也硬化了。**TT 在把同步与发射开销往硬件搬，workerbee 不需要反向走。**

### 1.4 乘法器实现

**TT WH/BH：5b×7b 小乘法器 + 多相位 + 定点 lane 和。** 官方 bit-exact 模型 [5]：每输出元素 2 lane × 8 乘法器；SrcA 切片 = 相位奇 ? Man[5:1] : {1,Man[9:6]}（5 位），SrcB = 相位&2 ? Man[3:0]<<3 : {1,Man[9:4]}（7 位）；12-bit 精确积→对齐到 lane 最大指数（ties-away，移位 ≥16 冲零）→**lane 和只保 10 位小数**（int32 定点）→指数 rebias 减 `5·(phase&1)+7·(phase&2)`→lane 对与 Dst 在公共指数合并（默认再对齐到 10 位小数；Fp32/随机舍入模式才 23 位）→归一化（|Acc|<2²⁹）→一次舍入到 Dst 格式。无 denormal、无 IEEE inf/NaN；WH 另有 −1→−16 归一化 erratum（§1.5）。**fp32_dest_acc_en 只加宽合并级，lane 内 10 位截断照样发生**——这是"1+2⁻²⁰=1"的机制根源 [5][39]。corsix 的 PPA 论证：每引擎 2048 乘+2048 加/cycle × 80 引擎，任何简化被放大 163,840 倍；覆盖 bfp2→tf32 需 11b×11b，而 fp8 只要 3b×3b、bf16 要 8b×8b，故选 7b×5b 至多复用 4 次 [24]。官方未公布该选择的 die-area 数字。

**TT Quasar：切片加宽到 8b×8b。** 高切片 = `0x80|(Man>>3)`（隐含位+高 7 位尾数），低切片 = `(Man&7)<<5`，rebias 每侧 8（相位 3 为 16）；积 half-up 舍入、lane/Dst/最终舍入全部 RNE，21-bit 二补码 lane 和；int8 固定 EMax=32、饱和 sign-mag int32、强制相位 0（非零相位=NonContractualBehavior）；inf/NaN 编码 0x1FD/1FE/1FF；MXFP4_2x 辅助 2-bit 有效位乘法对（对齐移位上限 15、和在 bit 7 加入）[3][5]。**结构性推论 [Medium]：bf16 在 Src 中低 3 位尾数恒零（TF32 叠放），高切片恰好覆盖其全部 8 位有效位、低切片恒零 ⟹ bf16×bf16 单相位即全精度，相位税被硬件演进撤销。** TF32/FP16（11 位有效位）需 2 相位。官方未发布 Quasar fidelity/TFLOPS 表，此为 ISA 模型的直接推论。

**WorkerBee：每格式原生窄乘法器 + 共享 lazy-40 归约。** RTL/规格证实的谱系 [40] §5.2.4-5.2.5 + FpMul.scala：

| 通路 | 乘法器 | 积处理 |
|---|---|---|
| MXFP8 E4M3/E5M2 | FpMulMx8，sigW=4 窄阵列（最小中间表示 1/8/3） | 有效尾数积 8 位，截断位结构恒零⟹乘法零舍入；窄积零扩展回 48-bit 与满宽逐位相等 |
| MXFP4 E2M1 | FpMulMx4 sigW=2；**块内整数前端**直接从 nibble 精确算 4 元素块和 | 单积 ≤144、块和 ≤576，11-bit 带符号精确，不经 fp32 乘积域；块级 underflow/tiny-scale/溢出语义独立定义 |
| BF16 | 专用窄乘法器（BF16/MX 共享 8×8 有效位阵列），不复用 MX remap | 16 位有效尾数积，低位结构恒零，完整落在 W=19 窗口内 |
| INT8/4 | 原生二补码 | 符号扩展后乘加，累加保留低位、溢出绕回 |

累加统一为 **40-bit lazy {sign1, exp8, mant31}**，默认三槽 `{C,S1,S2}` 窄化加法器，窗口 W=19（取 mantissa 高 19 位对齐，低 12 位结构恒零）；槽位按格式选择（MXFP4 S1=整数块和；MXFP8 S1/S2=两乘积槽；BF16 S1=单积）。五槽串行基线仅在显式关闭窄化时例化作逐位参考。精度契约三段：**J1 窗口内无损⟹逐位精确；J2 有损⟹相对误差 ≤2^-(W−1)=2⁻¹⁸；J3 宽幅相消⟹绝对界 ≤有损操作数个数×窗口 LSB**。W 是编译期参数（[8,28]，BF16 要求 ≥16），非运行期旋钮 [40]。

**对照表：**

| 实现项 | TT WH/BH | TT Quasar | WorkerBee |
|---|---|---|---|
| 物理乘法器 | 5b×7b（SrcA 5 / SrcB 7） | 8b×8b + MXFP4 辅助 2-bit 对 | 按格式：4b×4b(MXFP8)、2b×2b(MXFP4)、8b×8b(BF16)、原生 INT |
| 高精度策略 | 时间多相位（bf16 4 相位） | 加宽切片（bf16 1 相位，推论） | 原生宽有效位（bf16 单拍） |
| 积舍入 | 精确 12b 积，对齐时 ties-away | 积 half-up，全程 RNE | 乘法阶段零舍入（截断位结构恒零） |
| 对齐窗口 | lane 和 10 位小数（Fp32 仅合并级 23 位） | 21-bit lane 和，RNE | mant31 高 W=19 位（低 12 结构恒零） |
| 累加表示 | Dst FP32/BF16（存储可选 16/32b） | 同 + 双 bank | lazy-40 {S,E8,M31}，cEffW≥40 |
| 相位/窗口旋钮 | 运行期 math_fidelity | 运行期（bf16 已无税） | 编译期 W |
| 特殊值 | 无 inf/NaN、FTZ、WH −1 erratum | inf/NaN + RNE + 饱和 int | FTZ（±0.5 保留）、饱和、无 inf/NaN、保留码断言 |
| PPA 论据 | 163,840× 放大论证 [24]（无官方面积数） | 未公开 | 每单元 256 MAC 放大；无实测 PPA [40] §12.3 |

**关键洞察：两家都在对齐窗口处截断，差别在窗口宽度与补偿手段。** TT lane 和保 10 位小数（单次 lane 归约相对精度 ~2⁻¹⁰），靠多相位把尾数位逐段补回、靠 Dst FP32 合并保跨拍精度；WorkerBee 窗口 19 位（J2 相对界 2⁻¹⁸），靠"乘积有效位 ≤8/16 位结构恒零低位"让主格式单拍无损（J1），多拍累加才可能落入 J2。**对 FP8/FP4 主负载，workerbee 的窗口比 TT 的 lane 窗口宽 9 位，且无相位税；对 BF16，workerbee 单拍 256 MAC vs TT HiFi4 等效 512 MAC/engine（2048/4），TT 仍 2×/engine，但 Quasar 8b 切片后 bf16 恢复 2048——TT 用加宽硬件追平了 workerbee 早已选择的原生路线。** BitFusion（ISCA 2018，foundational）给出一般性证据：2-bit BitBrick 空间组合 vs 位串行 Stripes，同面积 2.6× 加速、3.9× 能耗降低 [34]——空间打包（workerbee 的 2×FP8/4×FP4 per lane）捕获了精度缩放的主要收益，时间多相位只在稀有 fallback 场景划算。

### 1.5 精度代价

**TT 的显式吞吐税：**

| 相位数 | MVMUL 吞吐 @1GHz/引擎 | cycle/32×32 tile | 适用 |
|---|---|---|---|
| 1（LoFi） | 4.096 TFLOP/s | 16 | FP8/BFP4/BFP2 全精度；BF16 最低精度 |
| 2（HiFi2） | 2.048 | 32 | BF16"合理"精度；BFP8 全精度 |
| 3（HiFi3） | 1.366 | 48 | — |
| 4（HiFi4） | 1.024 | 64 | BF16 全精度；TF32/FP16 上限（SrcA 最低 1 位永丢） |

来源 [1][20][21]。实测：BFP8+HiFi2 比 BF16+HiFi4 快 1.5-1.8×，BFP4+LoFi 快 2-3.5×；BH 峰值利用率 96%（61% 配置 >80%），WH ~93% [21]。tt-metal **默认 LoFi + fp32_dest_acc_en=false + math_approx_mode=true** [20]；eltwise add/sub 精度与 fidelity 无关（绕过乘法器），>LoFi 纯属浪费，官方正在清理（issue #39003）[23][5]。Grayskull 实测 49.78 TFLOPs（BFP4/LoFi）vs 14.72（FP32/HiFi4）——注意这是**格式+相位复合差距**，非纯相位税；最高 fidelity 下 TFLOPs/W 低于 A100/V100，降精度后反超 [35]；EPCC 的 Nekbone 实测同向：BF16/FPU 在 128 Tensix 上 242.97 GFLOPS，胜 24 核 Xeon FP32/64 1.5-2.2× 且能效 ~7×（11.35 vs 1.15 GFLOPS/W）[26]。

**TT 的精度事故与兜底：** WH RTL erratum——累加值恰为 −1 时归一化成 −16（隐含 1 丢失），仅 Fp32 模式可触发；issue #38306：4096² bf16 matmul 约每 1670 万输出 1 个灾难性离群点，HiFi4+fp32 累加最劣（误差 63.47；最小复现 [1,128]@[128,1] 给 −131 vs 金标 −3.6854），TT 确认 RTL 问题、BH/QSR 已修 [22][5]。lane 和 10 位小数截断导致 Blackhole "1+2⁻²⁰=1"，官方 workaround 是 Dst 内 running sum + `add_init(acc_to_dest=true)` 配零 tile 做全宽累加 [5][39]。FP32 真精度只能走 SFPU（32 lane，SFPMAD 0.064 TFLOP/s = FPU 的 1/64 [1]）：PCG 求解器 SFPU 版比 FPU 慢 ~2×，16-bit 逐元素加慢 ~6×（Dst↔LReg 往返 + 32B/cycle Dst 带宽）[25]。

**WorkerBee 的契约化代价：** 精度损失集中在 W=19 窗口对齐，三段契约 J1/J2/J3 把误差界写成规格（J2 ≤2⁻¹⁸，比 TT lane 级 2⁻¹⁰ 宽 8 个数量级级别的相对界——但注意两者度量的操作不同：TT 是单次 lane 归约，WB 是单次窗口有损累加，不可直接混比）。代价清单 [40]：

- MXFP4 单拍数值与五槽基线相等，但 lazy 切分不同⟹**多拍累加可能分叉**，实现间逐位一致性不保证（仍受 J1-J3 约束）；
- OS-M1 vs WS：INT/BF16 逐位一致，**MX/FP8 不保证逐位一致**（两模式各自满足窄化契约）；
- 无 FP32/TF32 输入、无 SFPU 类精确向量兜底——高精度 fallback 在 workerbee 内**不存在**，只能回主机/VPU；
- 整数非 requant 不饱和（绕回），requant 才 half-up+饱和；
- 集成风险：ScaleC FIFO 深度 2 但 pop ready 未被在途已满门控，集成必须保证无停顿 ready 否则可能丢 scale（[40] §9.6 明文警告）；
- 跨 lane 同址写 last-wins 且**不报冲突**，软件须自行核实生效配置。

**对照总结：** TT 把精度做成运行期旋钮（软件按算子选相位，税显式、可测、有默认值陷阱和 RTL erratum 史）；WorkerBee 把精度做成编译期契约（W 参数 + 三段误差界，主格式单拍无损，但无运行期升精度手段、无精确 fallback）。对 FP8/FP4 主负载两者都"免费"；对 BF16，workerbee 无税、TT WH/BH 4× 税、Quasar 无税（推论）；对 FP32 级精度，TT 有 SFPU 慢速兜底，workerbee 没有。

---

## 2. 趋势：Quasar 与行业方向 [Confidence: High（MX/IME），Medium（边缘格式渗透）]

**Quasar 的演进清单（已证实 vs 推论）：** 已证实——原生 OCP MX 全家在 unpacker（MXFP8/6/4、MXINT8/4/2，E8M0 折指数）[6]；删除私有 BFP 族 [6]；MXFP4_2x 打包数学 2× [3][5]；1-of-4 块稀疏（2-bit 元数据选 SrcA 16 行块，一条指令 K=64 逻辑量 @ K=16 成本，**非 NVIDIA 2:4**）[3]；Dst 双 bank 硬件同步 [4]；4 线程 + replay MMIO 直写 [13]；8b 切片 + RNE + inf/NaN + 饱和 int8 [5]；4 核簇共享 4MB L1/NoC 的面积效率组织 [9][11]。推论——bf16 单相位（§1.4）。未公开——芯片 TFLOPS/频率/物理阵列布线/稀疏模式持续吞吐。

**MX 标准化与生态收敛。** OCP MX v1.0（2023-09，AMD/Arm/Intel/Meta/Microsoft/NVIDIA/Qualcomm 联署）定义 MXFP8 E4M3/E5M2、MXFP6 E2M3/E3M2、MXFP4 E2M1、MXINT8，block-32 共享 E8M0 [27]。数据中心已原生落地（NVIDIA Blackwell、AMD MI350 MXFP4/6 且宣称 BF16 可比生成质量 [28]）；RISC-V IME 在批准前就主动吸收 OCP 语义——v0.9 于 2026-08-04 进入 Freeze、截至 2026-12 仍是 ARC review candidate 未批准，但周更 release 已含"Apply OCP implicit element scale to MXINT inputs"、块 scale 解码规则、浮点组累加顺序等 [37]。**workerbee 的 MX 格式选择与生态标准化方向一致，且 IME 的 microscaling 语义对齐是廉价保险（§4）。** MXFP4 单独用精度边际（MX+，MICRO'25：以可忽略存储开销显著修复 MXFP4 精度缺口 [29]），6-bit 档位有真实价值。

**边缘 NPU 现状：整数为本、FP8 已到手机、MX 未下沉。** Ethos-U85 可配 128-2048 MAC（Alif 参考 256 MAC@400MHz≈204 GOPS），INT8 权重+INT16 激活（W8A16），明确加 transformer 支持但无 FP8/FP4/MX [30]；高通 8 Elite Gen 5 Hexagon 支持 INT2/4/8/16、FP8、FP16，无 FP4/MX [31]；Hexagon HMX ~16K MAC/cycle（推测 4-bit 权重）+8MB 软件管理 TCM，VLIW 指令流模型、公认难编程 [32]。**256 MAC 级（workerbee 的 16×16）是主流边缘粒度**；边缘的高精度答案是"窄数据通路+块缩放/高位激活"（AMD XDNA2 Block FP16：8-bit 整数吞吐换 16-bit 浮点精度 [33]；Ethos-U85 INT16 激活 [30]），而非宽乘法器——与 workerbee 的共享 scale 设计同族，与 TT 多相位不同族。

**稀疏与 decode 杠杆。** 2:4 结构化稀疏实测仅 1.1-1.4×（Tier 3 测量 [38]，与 hpc-ai 1.27× 工程博客同向），远低于名义 2×；Quasar 选 1-of-4 块稀疏而非 2:4 [3]；未发现有 2:4 的已出货边缘 NPU。边缘 decode 的真实杠杆是带宽而非 MAC 宽度：Hexagon DLBC 权重压缩+权重共享 [31]、Hailo-10H 40 TOPS INT4=20 TOPS INT8+8GB LPDDR4 专供 LLM [33]。

---

## 3. 批判性评估 [Confidence: High（软件账单/精度事故），Medium（路线推断）]

### 3.1 多相位精度何时划算、何时不划算

多相位的本质是**用时间换乘法器面积**：5b×7b 覆盖 fp8 绰绰有余（3b×3b 需求），覆盖 bf16 要 4 趟。当主负载是 FP8/FP4 时，相位机制是死重——Quasar 自己加宽到 8b 并给 MXFP4 开打包数学，等于承认极端窄乘法器在 bf16 fallback 上的税不可接受。BitFusion 的同面积对照（空间组合 vs 位串行 2.6×/3.9× [34]）与 Grayskull 的复合差距测量（49.78→14.72 TFLOPs、最高 fidelity 能效低于 A100/V100 [35]）共同指向：**多相位只配作稀有兼容模式，不配作性能档位**。workerbee 已有原生 BF16 窄乘法器（8×8 有效位、单拍、W≥16 保无损），不存在引入 WH 式相位的动机；若未来要 TF32/FP16 输入，Quasar 式"切片加宽到覆盖 11 位有效位需 2 相位"或直接满宽（RTL 中已有 FpMulFp16Bf16 24×24 组件）都比 5×7 四相位合理。

### 3.2 TT 的软件账单（simple hardware 的真实代价）

ISA 文档本身就是账单：SrcB 时钟门控丢写（burst 跨 16 行组边界即丢）、SrcA bank 双副本不同步（UNPACR 到 Dst 后给 bank 需插一条到 SrcA 的 UNPACR 规避）、Dst/SrcA 背靠背 UNPACR 冲突（NOP 无效、需 STALLWAIT B3/C1）、opcode-0x00 字永久卡死该线程且软复位无效（仅全芯片复位可救，其余线程继续跑）、replay/fusion 跟踪损坏、`.ttinsn` 融合需操纵分支预测器规避 [2][13][14]。这些全靠 kernel 作者记住禁忌序列。栈级开销实测：~1s 近常数设备初始化、1024²×1000 iter kernel 124ms vs 主机观测 1376ms（>10×）、128² 场景 >200×、CPU 侧 tilize/untilize 占 MatMul 变体 ~90% CPU 时间 [17]；首编译 296ms(tiling)+620ms(matmul)、host-resident 运行 62% 时间在数据传输 [35]。生态级：JAX/ML 编译器工程师报告被"一个不支持的 HLO op"反复卡住无法在 Blackhole 跑 VLM 训练；geohot 批评抽象层过多、"5 个 CPU per tile 的复杂性被推进软件栈"；同帖反方指出 TT 硬件可靠、能效有竞争力，失败模式是组织/API 设计而非架构 [36]。**对 workerbee 的警示不是"描述符模型错了"，而是：硬件省下的复杂性必须有人付——TT 付在 kernel 禁忌清单和编译器成熟度，workerbee 将付在描述符 ABI 的算子覆盖与 fallback 路径上（§3.3）。**

### 3.3 WorkerBee 自身的精度与灵活性风险

1. **无精确 fallback。** 无 FP32/TF32 输入、无 SFPU 类单元；J2 有损累加一旦在敏感算子（长 K 归约、softmax 前 QK^T）上越界，只能回主机/VPU。TT 至少有 TF32 输入+SFPU FP32 慢速兜底。这是路线级缺口，不是 bug。
2. **固定算子覆盖的产品风险。** Covision 12 模型基准：Hailo-8 失败 4/12、Axelera Metis 6/12、EdgeCortix 4/12；两个 ViT 在 Metis/EdgeCortix 全失败，但 **Hailo-8 跑通了 ViT-Tiny（94 FPS）**——论文散文"三家 ASIC NPU 全部 transformer 失败"被其自家表格证伪（引用核查修正），可编程 Hexagon 近全通过（仅 QCS8550 的 MobileNetV3 例外）[33]。workerbee 目标负载是 LLM GEMM（OS-M1 已为 decode 设计），但 epilogue 只有 bias/ReLU/requant，SiLU/GELU 明确不在规格内 [40] §14.2——attention/激活必须落在 VPU，**GEMM 单元与 VPU 的算子切分边界就是 workerbee 的"transformer 覆盖"问题**，需要按目标模型逐算子核对而非假设。
3. **单上下文 + M≤48 的主机往返。** 大 M 需软件切块多条 RUN，每条一次 completion 往返；TT 的 >10× 主机放大 [17] 是前车之鉴。shadow/live 已让配置准备与执行重叠，但 RUN 本身不排队（inFlight 停等）——若实测主机往返成为 decode 瓶颈，第三组配置缓冲/小命令队列是 Quasar replay-MMIO 同向的演进（§4）。
4. **契约级隐患清单（规格明文）：** ScaleC pop 未门控可能丢 scale（§9.6）；M/N=0 无专用 errCode 可致越界/挂死（§10.6）；跨 lane 同址 last-wins 无冲突事件（§6.1.2）；MX 跨模式/跨实现不保证逐位一致（§5.2.5/5.2.9）——这些应进验证框架的 formal/UVM 重点清单（与既有验证流程报告衔接）。

---

## 4. Action Plan（四条路线决策）

**精度路线：维持原生窄乘法器，不引入多相位**
- [ ] 确认 BF16 原生 8×8 窄乘法器 + W≥16 窗口为正式 BF16 路线，归档"WH 式 5×7 多相位"为已否决备选（依据：BitFusion [34]、Quasar 8b 演进 [5]、Grayskull 能效 [35]）。
- [ ] 用 formal 对 J1/J2/J3 三段契约做逐格式证明（MXFP8 单拍 J1 逐位、BF16 W=19 无损、MXFP4 块前端 ≤576 精确），把 J2 相对界 2⁻¹⁸ 变成可回归的断言而非文档承诺（衔接验证框架 S9 formal 流）。
- [ ] 修复 ScaleC pop 的在途门控（[40] §9.6），或把"无停顿 ready"写成集成硬约束并加 UVM 检查器。
- [ ] 评估高精度 fallback：给 VPU 定 FP32 归约/softmax 路径的算子契约，明确"workerbee 越界即回 VPU"的边界，而非在 GEMM 内加宽乘法器。
- [ ] 若未来出现 TF32/FP16 输入需求，优先复用 RTL 已有 FpMulFp16Bf16 满宽组件或 Quasar 式 2 相位切片，做面积/吞吐对照后再定。

**阵列形状与扩展：维持 16×16，扩展靠复制，decode 利用率优先**
- [ ] 维持 T=16（MX 编译约束强制 T=16 [40] §8.2；Ethos-U85 256 MAC 级证明该粒度是边缘主流 [30]），芯片级算力扩展走多 workerbee 实例而非增大 T。
- [ ] 量化 OS-M1 的 1/16 利用率代价：对目标模型 decode 形状（M=1、K=2048/8256 等）实测 advance 数与供数停顿，确认瓶颈在阵列还是在 DMA/scale 供数。
- [ ] 评估 Quasar OneRow 式专用 GEMV 路径（首行加宽或独立 GEMV 引擎）vs 现 OS-M1 的面积/收益，仅当 decode 实测利用率成为一阶瓶颈时立项。
- [ ] 复核 2T 稳态下界与 C FIFO 深度（64）对 M≤48 的约束：大 M 切块的主机往返开销实测后再决定是否扩 cBufferDepth。

**控制通道演进：维持描述符 FSM，选择性吸收 Quasar 收敛点**
- [ ] 确认不引入 baby RV/指令流（TT 软件账单 §3.2 为反面证据；Quasar replay MMIO + Dst 硬件双 bank 证明硬化同步是收敛方向 [13][4]）。
- [ ] 实测单 RUN 主机往返延迟（Queen 发射→completion）在 decode 步长中的占比；若 >10% 步长，评估第三组配置缓冲或小命令队列（[40] §14.2 当前明确不做，需规格变更流程）。
- [ ] 把 shadow/live + RUN 原子提交 + completion/hwSignal 模型写成对外 ABI 文档，按"新来者可执行"步骤结构交付（与 Queen 通用 DSA 契约对齐）。
- [ ] 将 §3.3 契约隐患（last-wins 无冲突、M/N=0、ScaleC、MX 跨模式分叉）纳入验证框架 testplan 的 formal/UVM 重点项。

**格式扩展：MXFP6/MXINT8 优先，稀疏降级**
- [ ] 立项评估 MXFP6 E3M2/E2M3：unpack 级解压（Quasar 已验证该实现点 [6]）+ 现有窄乘法器通路，作为 MXFP4 精度缺口的 6-bit 档位（MX+ [29]、MI350 [28] 证据）；对齐 OCP block-32 E8M0 [27]。
- [ ] 评估 MXINT8（IME 正在吸收 OCP implicit scale 语义 [37]），与现有 INT8 二补码通路的复用关系。
- [ ] 把 scale 语义（E8M0 折指数、block16/32、0xFF NaN 保留）与 OCP MX + IME 草案逐条对齐，作为廉价生态保险；跟踪 IME 批准状态（当前 v0.9 Freeze 未批准 [37]），不赌其按期批准。
- [ ] 稀疏降优先级：2:4 实测 1.1-1.4× [38]、Quasar 选 1-of-4 块稀疏 [3]；若未来立项，1-of-4 块选择比 2:4 更贴合 workerbee 的 K 窗口架构，先做模型侧精度/收益评估。
- [ ] FP16 输入仅在明确需求时评估（TT 上 SrcA 也丢 1 位尾数 [3]，非免费）；W4A8 反向（A4×B8）维持不支持。

---

## 5. Open Questions & Caveats

1. **Quasar 芯片级数字未公开**：每核/芯片 TFLOPS、频率、物理阵列布线、稀疏模式持续吞吐均无官方来源（ISA 明确 WH 时序不适用 [1]）；32 核 vs 2024 旧路线图 160 核的修订原因未说明 [8][12]。bf16 单相位为 ISA 模型结构性推论，非官方 fidelity 表。
2. **每 tile 的 RV 指令数/发射开销无公开精确值**：§1.3 的开销证据是栈级实测（init/compile/主机放大 [17][35]），不是 per-tile 指令计数；workerbee 侧同样无实测端到端数（[40] §12.3）。
3. **LoFi→HiFi4 的端到端 LLM 精度差（perplexity）无公开测量**；phase-0 bf16 的定量误差界只有结构性事实（丢 SrcA Man[5:0]、SrcB Man[3:0]）+ lane 10 位对齐误差 [5]。
4. **乘法器选择的官方面积/PPA 数字不存在**：corsix 放大论证 [24] 是第三方推断，TT 未公布 die-area 对照；workerbee 无实测 PPA，两边面积比较只能是结构性的。
5. **Covision 论文散文与表格矛盾**（"全部 transformer 失败" vs Hailo-8 跑通 ViT-Tiny [33]）——本报告按表格修正；XDNA2 Block FP16 为厂商规格描述，该论文 v1.0 未实测 XDNA2。
6. **Grayskull 3.4× 是格式+相位复合差距**，纯相位税名义 4×（HiFi4/LoFi），引用时不可混同 [35]。
7. Apple ANE / MediaTek APU 内部阵列组织无可靠公开数字；边缘 MXFP6 无已出货实现（证据薄）；Arm SME2 的 MX 支持未获任何来源证实。
8. TT 软件批评帖（geohot/HN [36]）为 Tier 3 从业者观点，含同帖反方（硬件可靠、失败在组织/API），本报告两者并陈。
9. WorkerBee 基线中"24 子阵"为此前会话的芯片级印象，**不在规格 v6.2.0 内**；本报告一律以单 16×16 阵列为契约基线，芯片级复制数不作假设。

## Methodology

- 深度 deep；4 个检索子代理（A 阵列/格式、B 控制、C 乘法器/精度、D 路线/反方）并行第一波，质量门通过（各领域 ≥2 源、含反方、39 源 ≥30 目标）故跳过第二波；1 个核查子代理抽查 10 条最高影响论断。
- 来源：45 条原始 → 去重合并（MVMUL/Dst/MatrixUnitArithmetic/Hot Chips PDF 跨代理重复）→ 39 外部 + 1 本地规格 = 40。剔除未抓取且未用于论断的 3 条（corsix part6、SemiAnalysis 付费墙、Hot Chips 重复条目）。
- 引用核查：8 SUPPORTED / 2 PARTIAL。修正：① MXFP4_2x 的 2× 机制改为"32 半精度积 vs 16 全精度积"（无全+半混乘）；② Covision"全部 transformer 失败"按其表格改为"Metis/EdgeCortix 失败两个 ViT，Hailo-8 跑通 ViT-Tiny"。收紧：Grayskull 3.4× 标注复合差距；opcode-0 卡死为 per-thread；Quasar replay banked 为默认（T0 除外）、深度不对称；INT8 非零相位=NonContractualBehavior；10/23 位细节仅归 ISA 文档。
- 大纲适配：§1 按用户指定五维展开为 5 小节（证据驱动，<50% 结构变更）；新增 §1.3 Quasar 收敛证据与 §3.3 workerbee 自身风险小节。
- WorkerBee 基线为本地一级来源（doc/spec.md v6.2.0），乘法器位宽/scale 施加点经 FpMul.scala、WbFusionMacFp.scala 交叉核实；规格未承诺项（实测 PPA、芯片级复制数）不作断言。
- 无降级事件；所有子代理正常返回。本地留档：research/ 目录含 ISA 文档与 Hot Chips/HPC Asia PDF 副本。

## Bibliography

[1] Tenstorrent — tt-isa-documentation: MatrixUnit.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/MatrixUnit.md — Accessed 2026-12-16 — Tier: 1
[2] Tenstorrent — tt-isa-documentation: SrcASrcB.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/SrcASrcB.md — Accessed 2026-12-16 — Tier: 1
[3] Tenstorrent — tt-isa-documentation: MVMUL.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/MVMUL.md — Accessed 2026-12-16 — Tier: 1
[4] Tenstorrent — tt-isa-documentation: Dst.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/Dst.md — Accessed 2026-12-16 — Tier: 1
[5] Tenstorrent — tt-isa-documentation: MatrixUnitArithmetic.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/MatrixUnitArithmetic.md — Accessed 2026-12-16 — Tier: 1
[6] Tenstorrent — tt-isa-documentation: Unpackers/FormatConversion.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/TensixTile/TensixCoprocessor/Unpackers/FormatConversion.md — Accessed 2026-12-16 — Tier: 1
[7] J. Vasiljevic, D. Capalija (Tenstorrent) — Blackhole & TT-Metalium: The Standalone AI Computer and its Programming Model, Hot Chips 2024 — https://hc2024.hotchips.org/assets/program/conference/day1/88_HC2024.Tenstorrent.Jasmina.Davor.v7.pdf — 2024-08 — Accessed 2026-12-16 — Tier: 2
[8] Tenstorrent — Introduction to Tenstorrent (HPC Asia 2025 roadmap slides, EPCC hosted) — https://riscv.epcc.ed.ac.uk/assets/files/hpcasia25/Tenstorrent.pdf — 2025 — Accessed 2026-12-16 — Tier: 2
[9] S. Ward-Foxton — Tenstorrent Productizes RISC-V CPU And AI IP — EE Times — https://www.eetimes.com/tenstorrent-productizes-risc-v-cpu-and-ai-ip/ — 2025-09-25 — Accessed 2026-12-16 — Tier: 2
[10] Yashwanth — Inside the Tenstorrent Chips: Grayskull, Wormhole, Blackhole, and Galaxy — GPU.NET — https://blog.gpu.net/posts/2026/june/new-blog-june11/ — 2026-06-12 — Accessed 2026-12-16 — Tier: 3
[11] Tenstorrent — Tensix NEO: High-Performance AI Architecture IP brief — https://www.scribd.com/document/950892470/07-09-2025-Tensix-Neo-IP-1 — 2025-09-07 — Accessed 2026-12-16 — Tier: 1 [snippet only]
[12] W.-H. Lien (Tenstorrent) — Scalable and Open-source Edge AI Architecture, GSA 2024 — https://www.gsaglobal.org/events/wp-content/uploads/sites/10/2024/03/sp-11v2-wei-han-tenstorrent-gsa-edge-ai-2024-final-submit-2.pdf — 2024-03 — Accessed 2026-12-16 — Tier: 2 [snippet only]
[13] Tenstorrent — tt-isa-documentation: REPLAY.md — https://raw.githubusercontent.com/tenstorrent/tt-isa-documentation/main/TensixTile/TensixCoprocessor/REPLAY.md — Accessed 2026-12-16 — Tier: 1
[14] Tenstorrent — tt-isa-documentation: BabyRISCV/PushTensixInstruction.md — https://raw.githubusercontent.com/tenstorrent/tt-isa-documentation/main/TensixTile/BabyRISCV/PushTensixInstruction.md — Accessed 2026-12-16 — Tier: 1
[15] Tenstorrent — tt-isa-documentation: BabyRISCV/README.md — https://raw.githubusercontent.com/tenstorrent/tt-isa-documentation/main/TensixTile/BabyRISCV/README.md — Accessed 2026-12-16 — Tier: 1
[16] Tenstorrent — tt-metal: Matmul (Single Core) example — https://raw.githubusercontent.com/tenstorrent/tt-metal/main/docs/source/tt-metalium/tt_metal/examples/matmul_single_core.rst — Accessed 2026-12-16 — Tier: 1
[17] L. Piarulli, D. De Sensi (Sapienza) — Stencil Computations on Tenstorrent Wormhole — https://arxiv.org/html/2605.07599v1 — 2026-05-08 — Accessed 2026-12-16 — Tier: 1
[18] Tenstorrent — TT-Metalium reg_api docs (compute kernel API) — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/apis/kernel_apis/compute/reg_api.html — Accessed 2026-12-16 — Tier: 1 [snippet only]
[19] Tenstorrent — TT-Forge repo / software stack docs — https://github.com/tenstorrent/tt-forge — Accessed 2026-12-16 — Tier: 1 [snippet only]
[20] Tenstorrent — tt-metal tech report: Matrix Engine — https://github.com/tenstorrent/tt-metal/blob/main/tech_reports/matrix_engine/matrix_engine.md — Accessed 2026-12-16 — Tier: 1
[21] Tenstorrent — tt-metal tech report: GEMM_FLOPS — https://github.com/tenstorrent/tt-metal/blob/main/tech_reports/GEMM_FLOPS/GEMM_FLOPS.md — Accessed 2026-12-16 — Tier: 1
[22] Tenstorrent (sosborne-TT et al.) — tt-metal issue #38306: HiFi4+fp32 accumulation incorrect outputs on Wormhole — https://github.com/tenstorrent/tt-metal/issues/38306 — 2026-02-23/27 — Accessed 2026-12-16 — Tier: 1
[23] Tenstorrent — tt-metal issue #39003: Eltwise add and sub should use lofi — https://github.com/tenstorrent/tt-metal/issues/39003 — 2026-03-03 — Accessed 2026-12-16 — Tier: 1
[24] P. Cawley (corsix) — Tenstorrent Wormhole Series Part 7: Bits of the MatMul — https://www.corsix.org/content/tt-wh-part7 — 2024-10-15 — Accessed 2026-12-16 — Tier: 2
[25] M. Taylor et al. (UIUC/Sandia/UCSB) — Numerical Kernels on a Spatial Accelerator: A Study of Tenstorrent Wormhole — https://arxiv.org/html/2603.23343v1 — 2026-03-24 — Accessed 2026-12-16 — Tier: 1
[26] D. Arshad, N. Brown (EPCC) — Exploring spectral element methods on the Tenstorrent RISC-V accelerator — https://arxiv.org/html/2608.22964v1 — 2026-08-24 — Accessed 2026-12-16 — Tier: 1
[27] OCP (AMD/Arm/Intel/Meta/Microsoft/NVIDIA/Qualcomm) — Microscaling Formats (MX) Specification v1.0 — https://www.opencompute.org/documents/ocp-microscaling-formats-mx-v1-0-spec-final-pdf/ — 2023-09 — Accessed 2026-12-16 — Tier: 1 [snippet verified]
[28] AMD — Breaking the Accuracy-Speed Barrier: MXFP4/6 Quantization (ROCm blog) — https://rocm.blogs.amd.com/artificial-intelligence/mxfp-t2i-t2v/README.html — Accessed 2026-12-16 — Tier: 2 [snippet only]
[29] H. Yang et al. — An Empirical Study of Microscaling Formats for Low-Precision LLM Inference — https://aisystemcodesign.github.io/papers/FP4.pdf — Accessed 2026-12-16 — Tier: 1 [snippet only; 关联 MX+ MICRO'25: https://jaehooncho24.github.io/assets/pdf/micro25-mx_plus.pdf]
[30] Arm — Ethos-U85 product page + Generative AI Comes to Embedded blog — https://www.arm.com/products/silicon-ip-cpu/ethos/ethos-u85 — Accessed 2026-12-16 — Tier: 1 [snippets]
[31] Qualcomm — Snapdragon 8 Elite Gen 5 Product Brief — https://www.qualcomm.com/content/dam/qcomm-martech/dm-assets/documents/Snapdragon-8-Elite-Gen-5-product-brief.pdf — 2025 — Accessed 2026-12-16 — Tier: 1 [snippet]
[32] C. Lam (Chips and Cheese) — Qualcomm's Hexagon DSP, and now, NPU — https://chipsandcheese.com/p/qualcomms-hexagon-dsp-and-now-npu — 2023-10-04 — Accessed 2026-12-16 — Tier: 2 [foundational for Hexagon]
[33] D. Baltieri, T. Peruzzi (Covision Lab) — NPU Hardware Evaluation v1.0 — https://arxiv.org/html/2609.13166 — 2026-07-22 — Accessed 2026-12-16 — Tier: 1
[34] H. Sharma et al. — Bit Fusion: Bit-Level Dynamically Composable Architecture for Accelerating DNNs (ISCA 2018) — https://arxiv.org/pdf/1712.01507 — 2018 — Accessed 2026-12-16 — Tier: 1 [foundational]
[35] H. Pizzini Cavagna et al. (Bologna/Cineca) — Assessing Tenstorrent's RISC-V MatMul Acceleration Capabilities — https://arxiv.org/html/2505.06085v1 — 2025-05-09 — Accessed 2026-12-16 — Tier: 1
[36] geohot (tt-tiny README) + HN "Advice to Tenstorrent" thread — https://news.ycombinator.com/item?id=44091410 — 2025-05-25/26 — Accessed 2026-12-16 — Tier: 3
[37] RISC-V International — integrated-matrix-extension releases — https://github.com/riscv/integrated-matrix-extension/releases — Accessed 2026-12-16 — Tier: 1
[38] Spheron — Sparse Tensor Core Speedup: The 2:4 Sparsity Myth — https://www.spheron.network/blog/myth-nvidia-s-2-4-sparsity-doubles-your-inference-throughput/ — 2026-10 — Accessed 2026-12-16 — Tier: 3 [snippet only]
[39] Tenstorrent — TT-Metalium: Achieving FP32 Accuracy for Computation — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/advanced_topics/fp32_accuracy.html — Accessed 2026-12-16（本会话早前抓取核实） — Tier: 1
[40] WorkerBee 硬件规格 v6.2.0（本地一级来源） — /Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/workerbee/doc/spec.md — 2026-11-25 — Accessed 2026-12-16 — Tier: 1 [local primary; RTL 交叉核实: scala/main/FpMul.scala, WbFusionMacFp.scala]

## Source Extracts

### [1] MatrixUnit.md
- **Summary:** FPU 总览（三代共享，Quasar  carve-out）。MVMUL/DOTPV/GAPOOL/ELWMUL 1 指令/cycle、延迟 5（WH 数字）；每 FPU 4.096 TFLOP/s @1GHz 1 相位；产品 64/72/80 tile；INT8 任意值 4 相位、±127 可 2 FP 相位+偶尔 flush。
- **Key quotes:** "Quasar's Matrix Unit has no DOTPV, SHIFTXA, TRNSPSRCB… The latency and throughput figures below… are not Quasar's." / "The figures in this section are Wormhole-specific."
- **Source type:** official docs — **Tier:** 1

### [2] SrcASrcB.md
- **Summary:** SrcA/B=2 bank×64 行×16 列；WH/BH 19b、Quasar 20b+ZeroFlag/UpperZeroFlag+Packed+256B 元数据（SrcB）。Blackhole implied format（4b，Quasar 8b）、SrcB 时钟门控 bug、SrcA bank 双副本 bug、背靠背 UNPACR bug；fidelity 尾数切分（SrcA ≤5b、SrcB ≤7b）。
- **Key quotes:** "A packed cell holds two half datums… each a sign bit, one mantissa bit and an 8-bit exponent." / "This mechanism does not exist on Wormhole."
- **Source type:** official docs — **Tier:** 1

### [3] MVMUL.md
- **Summary:** MVMUL 全功能模型。Dst(8×16)+=SrcB(8×16)@SrcA(16×16)；SrcA FP16/TF32 最低尾数位忽略、int8 高 2 幅值位忽略（−255..255）；广播 1×16→7×16 半行置零。Quasar：Mode 0/1/3 OneRow/2 Sparse、MVMULDI（含 SwapSrcBHalves erratum）、合法格式 FP16/BF16/TF32/INT8/UINT8/MXFP4_2x、INT8 强制相位 0（非零=NonContractualBehavior）、MXFP4 下半→r0 上半→r1+每 lane 额外 8 半对。
- **Key quotes:** "The hardware multipliers consume at most 5 bits of SrcA… and at most 7 bits of SrcB." / "ARow = ((x >> (2 * (k & 3))) & 3) * 16 + k;"
- **Source type:** official docs — **Tier:** 1

### [4] Dst.md
- **Summary:** Dst=1024×16(16b)≡512×16(32b)；Quasar 双 bank 各 512 行+FormatRecord+4 DataValid+每客户指针 wait/toggle（硬件双缓冲）；5 拍写读 hazard⟹≥6 块循环；fidelity 必须外层循环；BH remap/swizzle；16/32b 混用需极大小心。
- **Key quotes:** "the fidelity loop should be the _outer_ loop to avoid being stalled."
- **Source type:** official docs — **Tier:** 1

### [5] MatrixUnitArithmetic.md
- **Summary:** bit-exact lane 算术。WH/BH：每输出 2 lane×8 mul；积精确 uint12→lane 最大指数对齐 ties-away→10 位小数 lane 和（int32）→rebias 5·(phase&1)+7·(phase&2)→公共指数合并（Fp32/随机舍入才 23 位）→归一化 |Acc|<2²⁹→一次舍入。WH erratum：−1 归一化为 −16。Quasar：8b 切片 0x80|(Man>>3)/(Man&7)<<5、rebias 8/16、积 half-up、全程 RNE、21b lane 和、MXFP4 辅助对（移位上限 15、和加 bit 7）、inf/NaN 0x1FD/1FE/1FF、int8 EMax=32 饱和。DstLow：32b 指令后回 16b 模式 bit12 UnpredictableValue。
- **Key quotes:** "a lane keeps only 10 fractional bits relative to that exponent." / "Wormhole erratum: -1 normalizes as if it were -16, with the implicit 1 lost."
- **Source type:** official docs — **Tier:** 1

### [6] Unpackers/FormatConversion.md
- **Summary:** WH/BH 转换表（BFP→BF16 族、BFPa/FP8→FP16、INT8→固定 exp16；BH FP8 可选 E4M3）。Quasar：MXFP8_E5M2/E4M3、MXFP6_E3M2/E2M3、MXFP4、MXINT8/4/2 原生，E8M0 在 unpack 折指数 Base=Exp−Bias+(Scale−127)，scale255→NaN，转换只截断；MXINT 前导零归一化；BFP 编码 6/7/12/13=UB。
- **Key quotes:** "Base = Exp - Bias + (MX ? Scale - 127 : 0);"
- **Source type:** official docs — **Tier:** 1

### [7] Hot Chips 2024 Blackhole PDF
- **Summary:** p.3：140 Tensix++、6nm；p.16 格式表：BlockFP2/4/8+FP8 全 745 TFLOPS（FP32 acc）、BF16 373、TF32 186、INT8 186（INT32 acc）——1:½:¼ 恰对应 1/2/4 相位。WH 80 核 328 TOPS FP8。p.5 另有 372 TFLOPs(16-bit) 小不一致。
- **Key quotes:** "Matrix Block FP8 FP32 745 / Matrix BFLOAT16 FP32 373 / Matrix TF32 FP32 186 / Matrix INT8 INT32 186."
- **Source type:** conference talk (official) — **Tier:** 2

### [8] HPC Asia 2025 roadmap slides
- **Summary:** WH 80 核 292 TFLOPS FP8/164 BFP8；BH 140 Tensix++ 6nm 774 FP8/387 BFP8；Quasar 32 Tensix NEO 4nm chiplet、2025 流片/2026 产品、非阻塞 D2D、可组合 chiplet。无 Quasar TFLOPS/频率。
- **Key quotes:** "Quasar • 32 Tensix NEO Cores • 4nm Chiplet."
- **Source type:** conference slides (official) — **Tier:** 2

### [9] EE Times Tensix-Neo
- **Summary:** Tensix-Neo IP 2025Q4 发布；4 核簇共享内存/NoC（vs BH per-core）提面积效率；L1 大小与数据类型客户可配；敏感数字发表后被移除。
- **Key quotes:** "Neo has adopted a cluster architecture that shares memory and NoC across four cores… to enhance area efficiency and utilization."
- **Source type:** industry press — **Tier:** 2

### [10] GPU.NET blog
- **Summary:** 产品级规格与 SKU 注记：固件 v19.5.0（2026-02）p150 公开核数 140→120、BLOCKFP8 774→664；n150 262 FP8 TFLOPS 等营销分档数与 ISA 数学不完全对账。
- **Key quotes:** "the published Tensix core count on the p150 cards from 140 to 120."
- **Source type:** blog — **Tier:** 3

### [11] Tensix NEO IP brief (snippet)
- **Summary:** 片段证实 ISA 更新支持 MX/FP4、每簇共享 4MB L1+NoC；全文 403 不可达，每核 TFLOPS 未获取。
- **Key quotes:** "updating the ISA to support more… like the MX formats and FP4. • Shared 4MB L1 SRAM."
- **Source type:** official IP brief [snippet only] — **Tier:** 1

### [12] GSA 2024 slides (snippet)
- **Summary:** 旧路线图"Quasar 160 Tensix Neo Cores on 4nm Chiplet"，与后期 32 核矛盾——仅作历史修订证据。
- **Source type:** conference slides [snippet only] — **Tier:** 2

### [13] REPLAY.md
- **Summary:** Replay Expander（MOP 后、Wait Gate 前，每线程一个）。WH/BH 32 条目/线程（BH Count0→64 非契约）；Load 录制 Count 条、Load=0 回放 1 条/cycle 不摄入。Quasar 4 线程、深度 T0/T2=32 T1/T3=64、双 bank+per-bank mutex、RV 32-bit load/store 直写 INSTRN_BUF_BASE+0x400（条目 0x000-0x0FC、mutex 0x100-0x1FF）；复位默认 banked（T0 除外）；含 replay/fusion bug 与 UB 竞争。
- **Key quotes:** "RISCV Ti can access the replay buffer and mutexes of Tensix thread Ti with 32-bit loads and stores at INSTRN_BUF_BASE + 0x400 + Offset."
- **Source type:** official docs — **Tier:** 1

### [14] PushTensixInstruction.md
- **Summary:** 唯一注入路径=RV store 到 0xFFE4_0000；per-thread FIFO 满自动停 RV；T0→thread0 等，B 可推任意线程、NC 不能；.ttinsn 自定义编码（占 C 空间）；BH 融合 ≤4 条/拍入队、出队 1/线程/cycle；TTSync ≥29 在途停推；opcode-0x00 永久卡死该线程（其余继续）、软复位无效仅全芯片复位；debug-bus 推指为 UnsupportedFunctionality。文档范围 WH/BH。
- **Key quotes:** "this is the only way of getting instructions to the coprocessor; the coprocessor does not fetch instructions by itself." / "not even a soft reset recovers the tile; only a reset of the whole chip does."
- **Source type:** official docs — **Tier:** 1

### [15] BabyRISCV/README.md
- **Summary:** WH/BH 5 个 RV32 顺序单发射核（B/T0/T1/T2/NC），WH 1GHz RV32IM（fence=nop）、BH 1.35GHz +Zicsr/Zaamo/Zba/Zbb/部分 F/Zfh、T2 部分 V（128b）；B 最善控制他核（PCBufs）、NC 仅 debug-bus+16KiB IRAM（WH）；Metalium 映射明文；WH L1 load ≥8cyc、store ≤1/5cyc、分支误预测 2/4cyc；8 Tensix 信号量、4 mailbox、TTSync（WH 手动/BH 自动）；BH L0 64B 非一致 cache；TEN-4534 NoC 挂死 bug；baby 核不可 fault。
- **Key quotes:** "data movement kernels run on RISCV B and RISCV NC, whereas compute kernels run on RISCV T0 (UNPACK…) T1 (MATH…) T2 (PACK…)."
- **Source type:** official docs — **Tier:** 1

### [16] matmul_single_core.rst
- **Summary:** 标准编排流：host Program+3 个 L1 CB（各 2 tile 双缓冲）+reader(RISCV_1)/writer(RISCV_0)/compute(MathFidelity)；reader cb_reserve_back→get_write_ptr→noc_async_read_page→barrier→cb_push_back；compute tile_regs_acquire→Kt 循环(cb_wait_front×2+matmul_tiles+cb_pop_front×2)→commit→wait→cb_reserve_back(out)→pack_tile→cb_push_back→release；tile 序 (mt,nt,kt) 软件对齐；host tilize/untilize 32×32。
- **Key quotes:** "This implements double buffering, allowing data movement… to overlap with computation."
- **Source type:** official docs — **Tier:** 1

### [17] Sapienza stencil study (arXiv 2605.07599)
- **Summary:** Tracy 剖析：~1s 近常数设备初始化；128²×1000 Axpy kernel 4.96ms vs 总 1140ms；1024²×1000 124ms vs 1376ms（>10×）；瓶颈=init/PCIe Gen4 ~31.5GB/s/CPU tilize（~90% CPU 时间）；baby 核标量弱⟹主机往返（引 Brown&Barton SC24-W）；BH 16 SiFive x280 大核为修复方向。
- **Key quotes:** "the pure kernel time is only 124 ms, while the host-observed time is 1376 ms—an overhead factor exceeding 10×."
- **Source type:** academic preprint — **Tier:** 1

### [18] reg_api docs (snippet)
- **Summary:** tile_regs_acquire="Acquire an exclusive lock on the DST register for the MATH thread… array of 16 tiles"；原 compute_engines URL 已 404（文档重组）。
- **Source type:** official docs [snippet only] — **Tier:** 1

### [19] TT-Forge (snippet)
- **Summary:** 开源 MLIR 编译栈建于 Metalium 上：frontends→MLIR dialects→Metalium kernels+kernel DSL；低层 Metalium 需硬件架构知识才能写高性能算子（MLIR 层动机）。
- **Source type:** official repo [snippet only] — **Tier:** 1

### [20] matrix_engine tech report
- **Summary:** "Wormhole multipliers are 5b x 7b multipliers"；相位位分配（LoFi A 隐含+4MSB/B 隐含+6MSB…）；吞吐÷相位数（matmul 4/2/1.33/1 TFLOPS@1GHz）；eltwise add/sub 与 reduce-max 不用 fidelity；默认 LoFi+approx_mode=true+fp32_dest_acc_en=false+packer_l1_acc=false；fp32_dest_acc 使 Dst 容量减半（half-sync 8→4 tile）；packer L1 累加可选。
- **Key quotes:** "Math Fidelity specifies the number of times an operation is run to consume the full precision of the inputs."
- **Source type:** official tech report — **Tier:** 1

### [21] GEMM_FLOPS tech report
- **Summary:** 实测 512³-16384³(WH)/至 20480×26624²(BH)：WH n150 ~190 TFLOPs、BH ~580；BH@1.35GHz 5.4 TFLOPS/engine LoFi、2.7 HiFi2、1.35 HiFi4；cycle/tile LoFi16/HiFi2 32/HiFi3 48/HiFi4 64；BFP8(HiFi2) 比 BF16(HiFi4) 快 1.5-1.8×、BFP4(LoFi) 2-3.5×；BH 峰值利用率 96%（61% 配置>80%）、WH ~93%（32%>80%）。
- **Key quotes:** "Cycle_per_tile… depends on math fidelity (LoFi: 16, HiFi2: 32, HiFi3: 48, HiFi4: 64)."
- **Source type:** official tech report — **Tier:** 1

### [22] tt-metal issue #38306
- **Summary:** WH-only 确定性离群：4096² bf16 约 1 坏点/1670 万输出；HiFi4+fp32acc 最劣（ref −11.0259→−74.5000，err 63.47）；HiFi3+fp32 全<1.7、HiFi4 无 fp32<30；最小复现 [1,128]@[128,1] golden −3.6854→−131；误差恒≈负 2 的幂⟹对应 ISA −1 erratum；HW 确认 RTL 问题、BH/QSR 已修；随机舍入缓解被标记 buggy。
- **Key quotes:** "HW Folks have confirmed there is an RTL issue, and that it is fixed for QSR." / "Confirmed known HW issue, fixed on BH and QSR."
- **Source type:** official issue tracker — **Tier:** 1

### [23] tt-metal issue #39003
- **Summary:** eltwise add/sub 精度与 fidelity 无关（绕过乘法器），>LoFi 浪费吞吐；LLK 加断言"Math fidelity larger than LoFi only works with Eltwise multiply"；附 bcast.h 待修调用点清单——fidelity 默认/管线在栈内造成真实精度-性能混淆。
- **Key quotes:** "Eltwise add and sub have the same accuracy regardless of fidelity. Therefore LoFi should be used."
- **Source type:** official issue tracker — **Tier:** 1

### [24] corsix part7
- **Summary:** 最清晰公开 PPA 论证：2048 乘+2048 加/cycle×80 单元⟹简化放大 163,840×；bfp2-tf32 全覆盖需 11b×11b，fp8(e5m2) 3b×3b、bf16 8b×8b⟹选 7b×5b 至多 4 次；bfp2/4/fp8 仅 LoFi、bfp8 LoFi+HiFi2、bf16/fp16 全 4（fp16 仍丢 SrcA 1 位）；HiFi4 消耗位少、HiFi3 更少⟹常可跳过；相位间额外 Dst 精度舍入；fp8 实测 16/18 期望⟹数据搬运受限（16 计算 vs 18 进出 cycle/tile）；FTZ+廉价舍入为面积简化。
- **Key quotes:** "any cost savings in either multiplication or addition get amplified 163,840 times."
- **Source type:** practitioner deep dive — **Tier:** 2

### [25] Sandia/UIUC numerical kernels (arXiv 2603.23343)
- **Summary:** PCG：BF16/FPU(fused) vs FP32/SFPU(split)，SFPU 归一化慢 ~2×；SFPU 16-bit eltwise add 慢 ~6×（Dst↔LReg 往返+32B/cycle Dst 带宽）；FPU ≤19b、SFPU 32 lane×32b、64 元素 op 2 cycle；FTZ 致"意外精度损失"，建议输入缩放+绝对残差；"强烈动机用 FPU+最低精度"。无 per-fidelity 误差表。
- **Key quotes:** "the SFPU implementation is approximately 2 times slower than the FPU implementation, when normalized against the problem size."
- **Source type:** academic preprint (national lab) — **Tier:** 1

### [26] EPCC spectral element (arXiv 2608.22964)
- **Summary:** Nekbone AX on WH n300 BF16 FPU：100k 元素 242.97 GFLOPS@128 Tensix，胜 24 核 Xeon FP32/64 1.5-2.2×、~7× 能效（11.35 vs 1.15 GFLOPS/W）；三次 matmul_tiles 同 Dst 累加得相位 3 和；FPU 仅 BF16/TF32、FP32 需 SFPU（future work）；无精度-fidelity 测量。
- **Key quotes:** "three successive matmul_tiles calls targeting the same register produce the required sum without explicit addition operations."
- **Source type:** academic preprint — **Tier:** 1

### [27] OCP MX v1.0
- **Summary:** 2023-09 定稿，七家联署；MXFP8(E4M3/E5M2)、MXFP6(E2M3/E3M2)、MXFP4(E2M1)、MXINT8；block k=32 共享 E8M0。
- **Key quotes:** "The initial MX specification introduces four concrete floating point and integer-based data formats."
- **Source type:** industry standard — **Tier:** 1 [snippet verified]

### [28] AMD ROCm MXFP4/6 blog
- **Summary:** MI350 硬件 MXFP4+MXFP6；宣称 BF16 可比图像/视频生成质量；MXFP6 定位 MXFP8 与 MXFP4 间的精度/速度中点。无边缘 MXFP6 实现。
- **Key quotes:** "MXFP4/6, supported by AMD Instinct MI350 series GPUs, achieves BF16-comparable image and video generation quality."
- **Source type:** vendor engineering blog — **Tier:** 2 [snippet only]

### [29] MX empirical study + MX+
- **Summary:** MX 格式 LLM 推理实证研究；确认 MXFP8 双编码。关联 MX+（MICRO'25）：MXFP4 精度缺口以可忽略存储开销显著修复⟹纯 MXFP4 精度边际、6-bit 档位有价值。
- **Key quotes:** "significantly higher model performance compared to the 4-bit MX format (MXFP4) with negligible storage overhead."
- **Source type:** academic — **Tier:** 1 [snippet only]

### [30] Arm Ethos-U85
- **Summary:** 第三代边缘 NPU IP，128-2048 MAC 可配（256 GOPS-4 TOPS@1GHz），明确加 transformer 支持；INT8 权重+INT16 激活（W8A16），无 FP8/FP4/MX；Alif 256 MAC@400MHz≈204 GOPS。
- **Key quotes:** "scales from 128 to 2048 MAC units."
- **Source type:** vendor official — **Tier:** 1 [snippets]

### [31] Qualcomm 8 Elite Gen 5 brief
- **Summary:** Hexagon NPU 支持 INT2/4/8/16、FP8、FP16——FP8 已到手机边缘（2025），无 FP4/MX；QAIRT/HTP 文档另有 weight-sharing+DLBC 带宽压缩⟹边缘 decode 杠杆是带宽。
- **Key quotes:** "Support for INT2, INT4, INT8, INT16, FP8, FP16 precisions."
- **Source type:** vendor official — **Tier:** 1 [snippet]

### [32] Chips and Cheese Hexagon
- **Summary:** 4-wide VLIW、6-way SMT、scalar+HVX(1024b 向量 32 寄存器)+HMX 张量协处理器 ~16K MAC/cycle（推测 4-bit 权重）、~18.8 TOPS@576MHz 推断；8MB TCM，张量/scatter-gather 仅操作 TCM⟹软件管全部 DRAM↔TCM；公认难编程。指令流+协处理器的已出货对照模型。
- **Key quotes:** "the Hexagon DSPs are notoriously hard to program… requires architecture specific knowledge."
- **Source type:** established analysis — **Tier:** 2 [foundational for Hexagon]

### [33] Covision NPU evaluation (arXiv 2609.13166)
- **Summary:** 12 模型×多平台：Hailo-8 失败 4/12、Metis 6/12（+ResNeXt-101+ViT-Tiny）、EdgeCortix 4/12；ViT：Metis/EdgeCortix 双失败，Hailo-8 跑通 ViT-Tiny 9.66ms/94FPS（Table 9）仅失败 Tiny-ViT——散文"全部 transformer 失败"与表格矛盾；Hexagon 近全覆盖（仅 QCS8550 MobileNetV3）；Hailo-8 26 TOPS INT8@2.5W DRAM-less 固定流水线；Hailo-10H 40 TOPS INT4=20 INT8+8GB LPDDR4；Metis 214 TOPS 数字存内计算；XDNA2 32 tile 50 TOPS INT8+Block FP16（8-bit 整数吞吐 16-bit 浮点精度，厂商规格、v1.0 未实测）。
- **Key quotes:** "Block FP16 support, which performs computations at 8-bit integer throughput with 16-bit floating-point numerical accuracy."
- **Source type:** academic preprint (industry lab) — **Tier:** 1

### [34] BitFusion (ISCA 2018)
- **Summary:** 2-bit BitBrick 空间组合成 2/4/8/16-bit 操作数：512 FU/8192 BitBricks 同 5.87mm²（Eyeriss 168 PE）；vs Eyeriss 3.9× 加速 5.1× 节能；vs 位串行 Stripes 同面积 2.6× 加速 3.9× 节能（45nm）⟹空间打包优于时间位串行。局限：纯整数、前 FP8 时代、未建模 FP 对齐/累加成本。
- **Key quotes:** "Compared to Stripes… 2.6X speedup and 3.9X energy reduction."
- **Source type:** peer-reviewed (ISCA) — **Tier:** 1 [foundational]

### [35] Bologna Grayskull matmul (arXiv 2505.06085)
- **Summary:** e75（96 Tensix、5 baby RV/核、1MB L1、32×32 tile、BFP block16、55 TFLOPs BF16 峰值）；实测 14.72 TFLOPs(FP32/HiFi4)→49.78(BFP4/LoFi)（复合差距，纯相位名义 4×）；最佳效率 79.36% 仅当矩阵 fit L1+sharding+优化 kernel；首编译 296ms(tiling)+620ms(matmul)；host-resident 62% 数据传输；峰值 1.55-1.56 TFLOPs/W(BF16 HiFi2) 胜 GPU，但最高 fidelity 能效低于 A100/V100/Sapphire Rapids。
- **Key quotes:** "Grayskull's TFLOPs/Watt ratio remains lower than that of other architectures when using the highest Mathematical Fidelity but surpasses them when operating at reduced precision."
- **Source type:** academic preprint — **Tier:** 1

### [36] geohot/HN thread
- **Summary:** geohot：抽象层过多（"不是 6 层是 3 层…要数据流图编译器就建数据流图编译器"）；JAX 工程师被"一个不支持的 HLO op"反复卡住无法 Blackhole 跑 VLM 训练；PhD 系统开发者："各种抽象理不清…API 设计无产品领导力"；1024bees：简单硬件块"组合成复杂系统（每 tile 5 个 CPU 要编程）…复杂性被推进软件栈"；Meta torch.compile 工程师：厂商专属 API 杀死采用率。反方：TT 硬件可靠、能效有竞争力，失败在组织/软件非架构。
- **Source type:** community (named practitioners) — **Tier:** 3

### [37] RISC-V IME releases
- **Summary:** IME(Zvvm) v0.9 Freeze 2026-08-04、ARC Review Candidate；周更 release 至 2026-12-06 仍改语义（"Apply OCP implicit element scale to MXINT inputs"、"Remove requirement to decode each block scale"、浮点组累加顺序、KLEN/MLEN/NLEN tile 维度）；截至 2026-12 未批准；VME/AME 平行轨道。
- **Key quotes:** "Milestone: Freeze… Zvvm Family of Integrated Matrix Extensions (IME) entering the Freeze stage."
- **Source type:** official repo — **Tier:** 1

### [38] Spheron 2:4 sparsity
- **Summary:** 实测 2:4 稀疏加速仅 1.1-1.4×（随 batch）且有精度代价，vs 名义 2×；与 hpc-ai 1.27×（Tier 2）同向；未发现已出货边缘 NPU 带 2:4。营销邻近博客，谨慎使用。
- **Key quotes:** "real sparse tensor core speedup lands at 1.1x-1.4x by batch size."
- **Source type:** blog — **Tier:** 3 [snippet only]

### [39] TT-Metalium fp32_accuracy doc
- **Summary:** FPU 最高精度 TF32（19 有效位）、bf16/TF32 计算、不正确处理 inf/NaN；fp32_dest_acc_en 只分配存储；Blackhole 加法对齐 10 位小数（1+2⁻²⁰=1）；全宽累加 workaround=Dst running sum+add_init(acc_to_dest=true) 配零 tile；SFPU 全 FP32（非 100% IEEE）；math_fidelity 仅作用 FPU。
- **Source type:** official docs — **Tier:** 1

### [40] WorkerBee 硬件规格 v6.2.0（本地）
- **Summary:** T×T=16×16=256 PE、16-bit lane（8b×2/4b×4 打包）；WS（x=K/y=N、A 沿 y、psum 沿 x、B 驻留双 bank 对角切换）+OS-M1（M=1/loadWMode=1、首行本地累加、L+T−1 advance）；格式 INT8/4、MXFP8 E4M3/E5M2、MXFP4 E2M1、FP8、BF16 输入，W4A8 正向；输出 INT32/16/8/4、FP32/FP16/BF16、MX+ScaleC、5 舍入；窄乘法器（MXFP8 有效尾数 4b 零舍入、MXFP4 整数块前端 ≤576/11b、BF16 专用）+lazy-40{S1,E8,M31}+W=19 三槽归约+J1/J2/J3 契约（J2≤2⁻¹⁸）；Queen 4-lane 单 ready beat+shadow/live+RUN 原子提交+completion+8 源 DMA IRQ+deviceIdle/flush+APB3；Executor FSM 自主 DMA；M≤48、2T 稳态下界、波前 2T−1；ScaleC 深度 2 pop 未门控警告；last-wins 无冲突；MX 跨模式不保证逐位；无 FP32 输入、无 SiLU/GELU；实测 PPA 未承诺。RTL 交叉核实：FpMulMx8 sigW=4（1/8/3，exp 已完成 scale 加法）、FpMulMx4 sigW=2、BF16/MX 共享 8×8、FpMulFp16Bf16 满宽 24×24；WbFusionMacFp cvt 级接 scaleA/scaleB。
- **Source type:** local primary spec + RTL — **Tier:** 1