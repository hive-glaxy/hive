# Hive 核控制面演进：标量核、VPU 与 Queen 的分工 — 2026-12-03

## 1. 结论摘要

1. 标量核不做 SMT。先把单核内的阻塞等待做成非阻塞（出队放宽、VPU 进事件图、内存指令队列），单线程就能"提交 k+1 → 算 k → WFI"；N 核用同构 Hive 核（Score+RVV+Queen+WorkerBee+ForagerBee）扩展，跨核同步硬件才是多核真正缺的。SMT 留到用计数器量出派发槽争用后再议。
2. VPU 进事件图不加硬件（已裁定）：Score 在向量指令之后发 `SIGNAL_EVENT`，排在后面的 GEMM 命令用 `WAIT_EVENT` 等它；反方向用设备完成的中断加 `WFI`。`SIGNAL_*` 和 `RUN` 一样等 ROB 最老才交给 Queen。
3. 命令提交：Queen 的指令队列从片上 FIFO 改为内存队列（已裁定）。Score 到 Queen 的通路不变，Queen 的写侧把收到的指令写进内存队列；内存写可能乱序返回，所以每遇到一条 `RUN` 或 `QRD`，等截至该条（含该条）的写响应全部返回后才更新写指针，读侧看到新指针后去内存取指令并执行。`RUN` 就是触发，不需要 doorbell；ISA 不变，WorkerBee 和 ForagerBee 不变。内存队列去掉的是队列深度和退休顺序对提前发指令的限制；每 tile 的指令条数不变，要降下来得靠循环机制（4.4，已裁定放 Queen，控制寄存器待定）。
4. 本文的周期数均为按现有 RTL 结构的估算，不是实测。
5. 对外类比与路线参照选 Tenstorrent：借它的同构 tile 集群、组播、邻居同步，不借"每个 tile 塞几个小核"（Hive 有 Queen 和 ForagerBee 做同样的事）。
6. 已裁定的分工：组播是总线功能，由 ForagerBee 配置携带参数，总线侧机制 TBD；跨核硬件 barrier 在 SoC 层建，同时支持纯软件消息队列（生产者/消费者）；数据搬运可加一个小核专门驱动 ForagerBee。展开见第 6 节。
7. 判断标准：编译期能定下来的事交给软件，运行期引擎之间的先后顺序留给小硬件。按这个标准，组号加成员表、网络内复制、带字节数的 barrier、每个指令来源一套设备寄存器映像四项的状态都是有限的计数器和表（合计几 kbit 量级，估算），保留；它们的真实代价在验证和软件，不在面积。

## 2. 当前集成的事实

来源：`coralnpu_google` 提交 `5eb21678` 与其[集成计划](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/.agent/plan-hive-dsa-integration.md)。

| 项 | 现状 |
| :--- | :--- |
| 指令通道 | custom-0，任意 lane，同拍最多 4 条，进 `HiveCmdQueue`（深 8） |
| 出队条件 | ROB 条目成为最老才交给 Queen；QWR 的 ROB 项等 Queen 接手才退休（[HiveCmdQueue.scala:115](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/hdl/chisel/src/coralnpu/hive/HiveCmdQueue.scala#L115)） |
| RUN | 只从 slot 0 单发，在 ROB/队列期间停住所有 lane |
| QRD | 异步写 GPR；下一条 Queen 指令要等 QRD 写回并退休；出错 QRD 等 Queen 空闲 |
| VPU | RVV 黑盒不改，不接 Queen；`vpuCompletion` 恒 invalid |
| 数据面 | 11 个独立 128 位 TL-UL/AXI host 口直通外部存储；无本地 SRAM |
| 遗留 | QRD 读 SCHED IDLE 恒为 0；`io.fault` 未消费；`flushReq` 恒 0；ATOMIC 不支持 |

## 3. 问题状态

| # | 问题 | 状态 |
| :--- | :--- | :--- |
| 1 | 数据面无本地 SRAM、GEMM 与 VPU 无共享暂存区 | 已计划，本文不展开 |
| 2 | 命令流被退休序串行化 | 记录为优化项，见 4.1 |
| 3 | 单线程 + RUN 串行，等待期间核空转 | 见 4.2、4.3 |
| 4 | VPU 不在 Queen 事件图 | 见 4.3 |
| 5 | 每 tile 指令数多，decode 场景调度即上限 | 见 4.4 |

## 4. 设计方案

### 4.1 出队条件放宽（记录项）

现状的原因：Queen 的 `inst.fire` 不可撤销，而静态非法编码已在 Decode 截住，剩下只有状态相关的 emptyRun 会在 Queen 处 trap。

| 指令 | trap 后能否撤销 | 建议出队条件 |
| :--- | :--- | :--- |
| QWR | 能，重写设备寄存器即可 | 不必等最老，ROB 有项即可发给 Queen |
| QCTRL（`FENCE`、`WAIT_*`、`POLL_EQ`、`ATOMIC_RMW`） | 无相对于 Score 的副作用 | 同 QWR |
| `SIGNAL_EVENT`、`SIGNAL_TIMELINE` | 能重发，但提前置位会让等待方读到错的结果 | 等最老，同 RUN |
| RUN | 不能，GEMM/DMA 一旦启动无法回退 | 保持"最老才出"+ slot 0 单发 |
| QRD | 无副作用 | 不必等最老；但 ROB 项仍等写回 |

这样命令流能与标量流重叠，RUN 仍保证精确 trap。再往前一步才是计划 O2 提的 epoch/kill 口。

QRD 之后 Queen 指令继续等写回的阻塞语义保持不变（已裁定）：轮询 Queen 事件的循环里只有 QRD 和依赖它的分支，没有可以提前发的 Queen 指令，取消阻塞没有收益，还要在 rd 上加记分板防异步写回覆盖年轻指令的写。

QRD 出错（已裁定）：出错的读照样应答，数据回 `0xdeadbeef`，错误走中断。flush 期间的 QRD 本来就回 `0xdeadbeef`（[queenISA.md:240](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/queen/doc/queenISA.md#L240)），软件已经按哨兵值处理。Score 侧不再靠 Queen 空闲推断被丢弃的读，收到应答就完成。两个配套要求：哨兵值可能和合法读值撞（hwTag、swTag 是软件任选的 32 位），所以 fault 状态寄存器才是判错的依据；fault 挂起期间 Decode 挡住后续 Queen 指令，不让拿哨兵值算出的地址进 `RUN`。

### 4.2 标量核：多线程还是多核

要隐藏的延迟有两类：(a) 等待类——RUN 后等设备、QRD 往返、出队等最老；(b) 并行工作类——VPU 后处理、跨核通信、地址计算。RVV 是 Score 的协处理器，第二线程要做的事本来就在同一个 Score 里，和 Queen 命令争的只是 4 个派发槽。所以先消掉 (a)，单线程的流水才看得见 (b) 是否存在。

| 方案 | 对 Score 的改动 | 评价 |
| :--- | :--- | :--- |
| A. Score 做 SMT | 寄存器堆×2、ROB 分区、记分板、Dispatch 仲裁、FaultManager、每线程一套 CSR（RISC-V 每个硬件线程是一个 hart） | 与 google 上游永久分叉；只隐藏等待，不增加引擎 |
| B1. 角色分核（一个 Score 挂 VPU，另一个挂 GEMM） | 无 | GEMM 侧每 tile 只有几条指令，专门配核浪费；两核之间仍要走跨核事件，不比同核事件图省事 |
| B2. 多个 Score 接入同一个 Queen | 每个核一条到 Queen 的指令通路 | 已裁定：调度成为瓶颈时，加一个只编程单个设备的核；同一端点只由一个核编程，属软件编程限制，见 4.4 |
| C. 同构 Hive 核 × N | 无 | 与 G0 → N 核路线一致；VPU 随核数扩展 |
| D. 控制核 + 无 Score 的引擎 tile | 新引擎 tile | 面积最省，但 VPU 要随 tile 走，且必须先有跨核提交（6.2 的 L2） |

建议：C 为主线。SMT 的判断依据用 Decode 已有的命名 interlock 调试口（`dbg.*Interlock`）加计数器：若"阻塞等待"计数降下来后"派发槽争用"仍占主导，再考虑 A。

### 4.3 VPU 进事件图：Score 用软件发 signal/wait

已裁定：不加硬件。VPU 是 Score 的协处理器，向量指令由 Score 发，Score 在向量指令之后自己发 `SIGNAL_EVENT`，Queen 不需要感知 VPU 的完成。原先设想的 `vpuCompletion` 脉冲和 SCHED 的 hwSignal 配置寄存器作废。

依据：向量指令在 ROB 里的表项要等 RVV 带着对应的标签写回之后才算完成（[RetirementBuffer.scala:536](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/hdl/chisel/src/coralnpu/RetirementBuffer.scala#L536)），store 在完成握手之后才退休。所以在向量指令之后发出的 `SIGNAL_EVENT`，Queen 执行到它时向量计算已经做完，写出的数据已经可见。

| 方向 | 软件序列 | 硬件 |
| :--- | :--- | :--- |
| VPU → GEMM（GEMM 等 VPU 做完） | 向量指令；`SIGNAL_EVENT`；GEMM 的配置写入；`WAIT_EVENT`；`RUN` | 无 |
| GEMM → VPU（VPU 等 GEMM 做完） | `RUN`；等设备完成的中断，`WFI`；向量指令 | 无 |

三个条件：

1. 出队放宽（4.1）时，`SIGNAL_EVENT`、`SIGNAL_TIMELINE` 和 `RUN` 一样等 ROB 最老才交给 Queen。否则 signal 可能先于向量指令完成被执行。
2. 可见性：Coral NPU 的 CoreAxi 没有 D-cache，不存在陈旧行。GEMM 写 → VPU 读，Score 看到完成中断时 C 写必须已提交，所以设备的完成要在写响应收齐之后才报告（设备完成信号的既有要求）。
3. GEMM → VPU 方向用中断加 `WFI`，不用 `QRD` 轮询事件，原因见 4.4 的 `QRD` 延迟。

代价：每次交接多一条指令，队列头要等向量指令做完。收益：Queen 和 Score 都不改，向量指令出错走 Score 正常的 trap。

不做的事：让 Queen 派发向量指令。RVV 指令流本来由 Score 发，Queen 变成向量派发器要复制操作数读取和 rd 写回。

不加 gate，按实测决定（P5）。

### 4.4 命令提交：Queen 的指令队列放进内存

现状（估算）：每 tile 约 10–15 条 QWR（WorkerBee 配置 v2 排布 8 槽位 + 地址/步长）+ RUN，每条至少占 ROB 约 3 拍，再加 RUN 的全 lane 停。DMA 更重：ForagerBee 一条命令是 35 个配置寄存器（[ForagerBee.scala:28](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/foragerbee/scala/main/ForagerBee.scala#L28) 的 `numCfg = 0x23`），只重写变化字段也是十几到三十几条 QWR。对 128³ int8 tile（约 4096 拍）占比 1–2%；对 decode M=1 tile（约 64 拍）调度时间远超计算时间。

方案（已裁定）：Score 到 Queen 的通路不变，照旧发 `QWR`、`QCTRL`、`QRD`。Queen 的指令队列从片上 FIFO 换成内存里的环形队列：写侧按 endpoint 把收到的指令依次写进对应的内存队列，各队列的读侧从内存取指令，之后的解码、端点控制、执行不变。改动集中在队列的控制逻辑，外加各队列基址等配置。

| 角色 | 职责 |
| :--- | :--- |
| Score | 不变：照旧发指令，`RUN` 就是触发，不需要 doorbell |
| Queen 写侧 | 按 endpoint 把收到的指令写进对应的内存队列；某条队列遇到 `RUN` 或 `QRD` 时，写响应收齐后更新本队列的写指针 |
| Queen 读侧 | 各队列的读侧看到本队列写指针更新后从内存取指令，解码后写设备寄存器、执行 |
| WorkerBee / ForagerBee | 不变：仍由 Queen 写寄存器、发 `RUN` |

顺序规则：每条队列各有一对读写指针。内存写可能乱序返回，写指针不能在指令发出时更新。`RUN` 和 `QRD` 是两条边界：Score 要等 `RUN` 被执行，也要等 `QRD` 的读值。每遇到其中一条，等截至该条（含该条）的写响应全部返回之后才更新写指针，读侧只在看到新指针之后取这段指令，不会取到还没写完的内容。`QRD` 同样进队列，由读侧执行后应答给 Score。flush 时清读写指针，未执行的指令只在内存里，片上没有要丢弃的副本。

`QRD` 的使用范围（已裁定）：指令放进内存之后，一次 `QRD` 要经过写内存、等写响应、更新指针、读侧取指、执行、应答，延迟比现在的片上 FIFO 长得多，期间 Score 停在等它的写回。读设备寄存器的 `QRD` 通路保留，但只用于调试，正常运行时不靠它读设备寄存器；CPU 需要感知状态时用中断加 `WFI`。调试时读设备寄存器改走设备的 APB3.0 从口，不经过 Queen。APB 从口和 Queen 写的是同一组寄存器，设备运行期间经 APB 写入的结果不作保证。

出队随之放宽（4.1）：`QWR` 的 ROB 项在 Queen 写侧接手时退休，不必等 ROB 最老；`SIGNAL_*` 和 `RUN` 保持最老，`RUN` 仍是 slot 0 单发，trap 仍精确。

指令进哪条队列（已裁定）：指令按 endpoint 进入对应的队列，不按指令来源分队列。

| endpoint | 进入哪里 | 适用指令 |
| :--- | :--- | :--- |
| GEMM、DMA | 该端点的内存队列，由该队列的读侧按序执行 | 读写设备寄存器的 `QWR`/`QRD`、`RUN`、`FENCE`、`WAIT_*`、`TRACE_TAG`、`POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_EVENT`、`SIGNAL_TIMELINE` |
| SCHED | SCHED 自己的队列，和现在一样在片上执行，不写进内存 | `SIGNAL_*`、读写 SCHED 寄存器的 `QWR`/`QRD`、`FLUSH`、`TRACE_TAG` |

`POLL_EQ`、`ATOMIC_RMW` 的 endpoint 只写 GEMM 或 DMA。`SIGNAL_EVENT`、`SIGNAL_TIMELINE` 写 GEMM 或 DMA 时进入该端点的内存队列，和该设备的命令按序执行；写 SCHED 时进 SCHED 队列。程序顺序只在同一条队列内保持，队列之间的先后靠 `WAIT_*`、`FENCE` 和事件表达，与现有 ISA 的规定一致。event 和 timeline 状态只有一套，所有队列看到的一样。三个结果：

1. `POLL_EQ` 只阻塞它所在的队列，排在它后面的指令（包括 `RUN`）都要等它，其他队列不受影响。
2. 不再有单独的"SCHED 派发点"。`POLL_EQ`、`ATOMIC_RMW` 是所在队列里的普通指令，前者让队列等待，后者发出即放行；SCHED 队列里没有这两条。
3. 清 fault 的 `QWR1 endpoint=SCHED` 进 SCHED 队列，不会被内存队列里未完成的 `POLL_EQ` 挡住。

Queen 另有一个外部寄存器口，供其他核直接写本核的事件，见 6.2 的 L0。

多 Score（已裁定）：调度成为瓶颈时，加一个只编程单个设备的核，例如一个核编程 WorkerBee、另一个核编程 ForagerBee。队列按 endpoint 划分，不按指令来源划分，约束是三条：

1. 同一个端点同一时间只由一个指令来源编程。这是软件编程限制，硬件不按来源隔离队列。
2. 硬件侧可以用配置寄存器检测越权（例如按来源配置允许访问的端点，越权报 fault），寄存器怎么定义由 Queen 的 agent 定。
3. 各指令来源的增量配置互不影响；设备寄存器映像是否按来源分开存、放在 Queen 还是设备，由各模块的 agent 定。

内存队列解决和没解决的：

| | 结果 |
| :--- | :--- |
| 解决 | Score 提前发指令不再受队列深度 8 的限制；`QWR` 不必等 ROB 最老，命令流与标量流重叠 |
| 没解决 | 每 tile 的指令条数不变（每条 `QWR` 仍是一条指令），Score 发指令的带宽和 ROB 占用不变，decode tile 上调度时间的占比不变 |

循环机制（已裁定放 Queen，控制寄存器的定义待定）：配置一次，每轮给参与循环的寄存器加一个步长再 `RUN`，直到轮数用完。尺寸不均匀的边界 tile 不进循环，由 Score 单独发。Queen 不写死寄存器含义；下面三种做法的比较留作定义寄存器时的参照。

| 放在哪 | 做法 | 代价 |
| :--- | :--- | :--- |
| Queen，写死寄存器含义 | Queen 记住每个端点哪些寄存器是地址 | Queen 要随设备寄存器表变化，设备一改寄存器 Queen 就得改；ISA 不需要新指令，但 Queen 的微架构和设备寄存器表绑死 |
| Queen，软件声明 | 软件通过配置告诉 Queen 哪些寄存器偏移参与循环、各占几个字、每一层的步长；Queen 只做"读出、加步长、写回、`RUN`"，不知道寄存器含义 | Queen 加一张循环配置表；ISA 和设备都不变 |
| 设备 | 设备带步长和轮数寄存器，自己每轮加步长 | WorkerBee 和 ForagerBee 都要改；循环体内不能插入等待和事件同步 |

与业界：NVDLA、Ethos-U 把命令流放在内存里由硬件自取。Hive 把指令队列放在内存，取指令和执行仍在 Queen，设备不变。

## 5. 业界对照

| 方案 | 提交方式 | 同步方式 | 对 Hive 的启示 |
| :--- | :--- | :--- | :--- |
| NVDLA | 操作/表面描述符放在内存，硬件自取配置 | 状态寄存器 + 中断 | 4.4 只把指令队列放进内存，取指和执行仍在 Queen |
| Arm Ethos-U | NPU 自己执行内存里的命令流，CPU 只写流 + 敲门 | 命令流内完成 | CPU 不参与逐层编程 |
| Google TPU | 核内 VLIW 标量核直接驱动矩阵/向量单元 | 静态排好 | Hive 的 Queen 寄存器编程模型接近，但缺序列器 |
| Qualcomm Hexagon | 4 个硬件线程 + 硬件循环 + 用户 DMA | 线程切换 | 方案 A 的参照；先确认确有并行工作再做 |
| Tenstorrent Tensix | 每个 tile 多个小 RISC-V（NoC 搬运 / 计算 / 以太网各一） | tile 间信号量、multicast | 同构多核 + 跨核硬件同步 |
| ETH Snitch | 每簇一个小 RV32 核 + 共享 FP 子系统，硬件循环 Frep、流式寄存器 SSR、簇内 DMA | TCDM + 硬件 barrier | 不加线程，用 DMA 双缓冲和硬件循环把指令数降下来 |
| NVIDIA Hopper | SIMT warp | thread block cluster：DSMEM、cluster barrier、TMA multicast | Hive N 核缺的三样对应物 |

共性趋势：描述符/命令流由硬件自取；同步走硬件事件而非 CPU 轮询；交换点在本地 SRAM；小核靠 DMA 与硬件循环而非线程数；多核靠硬件 barrier/multicast。

### 5.1 定位：以 Tenstorrent 为集群模板

Hive 的单元本来就是 Tensix 的形状：一个标量核 + 本地 SRAM + 矩阵单元 + 一条送数据的路。其他方案各缺一块：

| 方案 | 端侧不适合的原因 |
| :--- | :--- |
| NVDLA / Ethos | 描述符流对静态图省，算子一变（attention、变长序列、元素级融合）就得回 CPU，所以 Ethos 必须挂在带向量扩展的 Cortex 旁边 |
| TPU VLIW | 要求编译器静态排好一切，端侧的动态性不适合 |
| SIMT | 端侧功耗不划算 |
| Tenstorrent | 形态最接近；代价是软件模型要手写每个 tile 的 kernel |

Tensix 模型里端侧最需要、而 Hive 的 N 核恰好都缺的三样：NoC 组播写、任意核写任意 tile 本地 SRAM 加邻居硬件信号、数据流核。两边都是 RISC-V 标量核，编译器/runtime 形态可互通。

不照搬的三点：不用多个小核代替硬件控制器（Hive 有 ForagerBee 和 Queen，硬件做同样的事面积和功耗更友好）；Tensix 的 L1 是 MB 级靠流式喂，Hive 的 512 KiB 要靠驻留，端侧 DRAM 带宽只有十几 GB/s，权重广播比服务器卡上更关键；不让同步退回软件信号量。

定位：Tensix 的同构 tile 集群 + 组播 + 邻居同步做 N 核形态；Snitch 的思路把控制做薄；Ethos/NVDLA 的方式让编译器预生成命令表。

## 6. N 核 cluster：组播 DMA 与跨核同步

### 6.1 组播 DMA

分工：总线功能，ForagerBee 配置携带参数。

用途按收益排序：

| 用途 | 现状的代价 |
| :--- | :--- |
| 权重广播（N 核做 N 列切分或数据并行，同一份权重 tile 进每个核的 SRAM） | DRAM 读 N 次、NoC 写 N 次；decode 本就是带宽 bound，核数增加后线性放大 |
| 激活广播（N 列切分时同一行输入进 N 个核） | 同上，量比权重小 |
| KV cache 复制（数据并行 prefill） | 同上 |

Hive 侧只定命令侧。总线侧（事务侧）暂定 TBD，等进入总线研究阶段再定；下面列出届时要回答的问题，不是方案。

1. 命令侧（Hive 定）：`FbCmd` 增加 `mcGroup`，0 为单播。命令里放组号而不是目标掩码：命令宽度只多几位，不随核数变化。ForagerBee 的 `numCfg` 加 1。组号到目标的映射放在总线上。
2. 事务侧（总线，TBD）：FB 的写 beat 带着组号送出，Hive 的桥/口把它带到 Loom 事务上。Loom IR 已有 `features.multicast.enabled`（[architecture.md:637](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/loom/doc/architecture.md#L637)，当前 false，文档无实现描述）。需要定义四件事：
   - 组成员表：互连每组一个目标位掩码（16 核 16 位），8 组就是一张 128 位的表加一个选择器；在哪个阶段可改与复制点一起定。
   - 复制点：源侧复制还是网络内复制。源侧复制简单，但源侧 NoC 口的带宽是 N 倍。网络内复制可行的依据是 Loom 的路由表由工具从拓扑确定性推导（[architecture.md:245](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/loom/doc/architecture.md#L245)），每个 router 到各目的地的下一跳是常量，"组 G 在本 router 的出端口集合"可以提前算好，router 收到带组号的 flit 查表得到出端口集合，向每个出端口入队一份。代价是 SwitchCore 从一对一 crossbar 变成一对多；入 VC 等所有出端口都有信用才放行时不能占住部分出信用，否则要重新过通道依赖图检查。成员表改变时这些掩码要重算，所以成员表只能在配置阶段写。
   - 完成：N 个目标都接受后源侧才收一笔完成。FB 的 `writeOutstandingDepth=1` 语义不变，FB 不需要知道 N。
   - 错误：任一目标失败源侧收 err 并报 fault；哪些目标已写入不保证，软件整块重做或 flush。
   - 保序：多播完成只说明源侧收到全部应答，不说明数据已落到各目标 SRAM。生产者随即发跨核信号时，消费者可能先看到信号。若走网络内复制，各副本走不同路径，到达先后的差距更大。解法是目标侧计数，见 6.2 的 barrier 字节数。
3. 不属于组播的两件事：N→1 的 partial sum 归约（accumulate-on-write）另议；Loom IR 的 `atomics.nearHome.ops`（fadd/swap/cas）是 32 位原子操作，不是块级累加。

当前状态：11 个口直通外部 AXI，`TLUL2Axi` 只处理 Get/Put，没有组播承载，要等口接到 Loom。

### 6.2 跨核同步

分工：硬件 barrier 在 SoC 层建，同时支持纯软件消息队列。三层自底向上：

| 层 | 机制 | Hive 现状与改动 |
| :--- | :--- | :--- |
| L0 远程事件写 | 一个核让另一个核的 Queen 事件置位 | 已选直接写对方 Queen SCHED 的事件寄存器：SCHED 加一个总线从口，只开放 `0x40..0x5F EVENT` 区的置位，寄存器按写 1 置位，远端置位和本地清零互不覆盖。生产方是一条普通 store，不需要新指令；一跳、延迟可预期。共享内存原子加 `POLL_EQ` 现在就可用（Queen mem 口的三种原子；当前集成里 `TLUL2Axi` 不转原子，见第 2 节），留作软件兜底 |
| L1 硬件 barrier | barrier 对象 = {期望到达数, 期望字节数}；到达一次原子加；写落到目标 SRAM 时按地址归入某 barrier 的字节计数；满足后向各参与方的事件寄存器写一次（L0 的组播形式） | SoC 层新建。代价：每 barrier 四个计数器，32 个 barrier 约 2 kbit；字节计数要求每个目标的写通路挂一个"地址区间 → barrier 号"的小表并递增，这是本项里最分散的一处改动。字节数这一项同时解决 6.1 的保序问题 |
| L2 软件消息队列 | 环形缓冲区在共享 SRAM；生产者写一段命令表，L0 发信号；消费者核的 Score 被唤醒后读命令表，把指令发给自己的 Queen 内存队列（4.4） | 纯软件，不加硬件。Queen 的指令格式和端点检查不变；上游核不能绕过消费者核直接写它的内存队列 |

有了 L0，本地 `WAIT_EVENT/FENCE` 不变，跨核只是信号源多了一个远端。

分工建议：L0 必做；L2 用现有机制加软件；L1 的到达数部分与 L0 一起做，字节数部分随总线组播一起定。

业界对照：Tensix 是 L0（NoC 写邻居 L1 信号量）加软件，没有专用 barrier 单元；Hopper 是专用 mbarrier 加 TMA 组播。

L0 定为 store 之后不需要新指令。信号 store 之前要有屏障保证数据已落到对方可见处，这一条靠 L1 的字节数或软件 fence。留一个后续项：Queen 的 `SIGNAL_EVENT` 只能置位本核的事件。下游核的等待要依赖本核的完成时，走 L0 的远程事件写，随 L2 一起定。

### 6.3 数据搬运小核

方案：加一个小核专门驱动 ForagerBee（push list / pop list），另一核做 VPU 和 GEMM。对应 Tensix 的 data-movement kernel + compute kernel。

事实核对：ForagerBee 当前入口直接收 `FbCmd`，链式描述符 FB-F018 已移除，atomic 完成标志 FB-F019 也已移除（[spec.md:147](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/foragerbee/doc/spec.md#L147)）。一条命令 35 个配置寄存器，受"最老才出队"约束，一条 DMA 命令要 30–100 拍（估算）。指令队列放进内存（4.4）之后，小核可以把指令提前填进队列；循环机制（4.4）落地后，逐 tile 重发配置的成本才会消失。

小核的真实价值在动态地址生成：KV cache 分页、变长序列、prefill/decode 混合、动态 shape 的 IM2COL，这些预生成不了。它的工作是动态地址的生成，不是逐 tile 重发全部配置。

实现选择：不必新设计核。coralnpu_google 已有 scalar-only 配置（CoreMiniAxi，不带 RVV），小核 = 该配置 + Hive，只接 DMA 端点。

归属规则（已裁定）：一个指令来源只编程一个端点。搬运核只写 DMA 端点，计算核写 GEMM 端点；每个核只写自己那个端点的队列，Queen 可配置寄存器检测越权（4.4）。SCHED 两边都要用，事件组按核划分。

建议顺序：先 4.4，再 6.2 的 L0，最后按需加搬运核。4.4 做完后，只有动态地址生成重到需要并行时才值得加。

## 7. 路线图

| 期 | 内容 | 验收 |
| :--- | :--- | :--- |
| P0 | arch.md 对齐实际（128 位、过渡态无本地 SRAM）；软件把轮询改成 QCTRL + IRQ/WFI | 文档与冒烟一致 |
| P1 | 本地 SRAM + VPU 访问路径（已计划） | A/B 口命中延迟 ≤ 4 拍 |
| P2 | 4.1 出队放宽；`QRD` 出错应答 | `QWR` 与标量流重叠，`RUN` 的 trap 仍精确；向量指令之后发 `SIGNAL_EVENT`、`WAIT_EVENT`、`RUN`，GEMM 等到 VPU 完成 |
| P3 | 4.4：Queen 内存队列；循环机制（放 Queen，控制寄存器定下后排入） | `QWR` 与标量流重叠，`RUN` 的 trap 仍精确；Score 提前发指令不再受队列深度限制 |
| P4a | Hive 口接 Loom；`FbCmd.mcGroup`；总线侧组播事务 TBD | 一份权重写 N 个核的 SRAM，DRAM 读一次 |
| P4b | 6.2 L0：Queen SCHED 事件区总线从口（只置位） | 对方核一条 store 置位本核事件，本地 WAIT 不变 |
| P4c | 6.2 L2：软件消息队列 | 上游核写命令表，下游核的 Score 取走后发给本核的 Queen |
| P4d | 6.2 L1：SoC 层 barrier；到达数先做，字节数随总线组播定 | N 个参与方到齐后事件置位 |
| P4e | 6.3：数据搬运小核（scalar-only + Hive，只接 DMA 端点） | 按需 |
| P5 | 按 Decode interlock 计数决定是否做 SMT；按交接开销实测决定是否加 VPU gate | 派发槽争用占比；GEMM → VPU 交接开销占比 |

各期的分模块修改点见第 9 章。

## 8. 待裁定

1. hwSignal 配置：作废。VPU 完成改由 Score 发 `SIGNAL_EVENT`（4.3）。
2. ForagerBee 的描述符取数口：作废，指令队列放在 Queen，设备不取描述符。
3. 多核的远程事件：已裁定直接写对方 Queen SCHED 的事件寄存器。
4. QRD 的阻塞语义：已裁定保持。
5. 总线侧组播（组成员表、复制点、完成聚合、错误）：TBD，等进入总线研究阶段。
6. 命令队列：已裁定放 Queen 的内存队列，`RUN` 即触发，不需要 doorbell。
7. 循环机制：已裁定放 Queen（Q-6）。Queen 的循环控制寄存器怎么定义、是否由软件声明参与循环的寄存器（4.4）：待定。
8. `QRD` 读设备寄存器：已裁定只用于调试，正常运行用中断加 `WFI`；调试访问走设备的 APB3.0 从口（W-1、F-6）。
9. Queen 的外部寄存器口：已裁定需要，供其他核写本核的事件；范围见 Q-4。
10. 指令进哪条队列：已裁定。指令按 endpoint 进队列，不按指令来源分队列；endpoint=GEMM/DMA 的指令（含 `POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_*`）进该端点的内存队列，endpoint=SCHED 的指令照旧进 SCHED 自己的片上队列，不写进内存（Q-5）。多 Score 下同一端点只由一个来源编程，属软件编程限制，硬件用配置寄存器检测越权。

## 9. 分模块修改点

按模块列出，供各模块的 agent 立项和实施。每条给出来源章节、与其它模块的契约和验收；寄存器地址、位域、状态机、时序由各模块的 agent 定。有依赖的条目标了对应编号，要同期交付。"不改"的行用来限定范围。

### 9.1 Queen

| 编号 | 修改点 | 来源 | 契约与验收 |
| :--- | :--- | :--- | :--- |
| Q-2 | QRD 出错应答：出错的读不再丢弃，回 `0xdeadbeef`（flush 期间已有此约定），错误走中断；fault 状态寄存器保持可读 | 4.1 | 与 S-2 同期。验收：QRD 出错时 Score 立即完成，不必等 Queen 空闲 |
| Q-3 | 指令队列改为内存队列，按 endpoint 分为 GEMM 队列和 DMA 队列：写侧把指令写进对应队列的内存，每条队列每遇到一条 `RUN` 或 `QRD`，截至该条（含该条）的写响应收齐后更新本队列的写指针，读侧从内存取指令；写侧收下指令时给 Score 应答，供 ROB 项退休；`QRD` 由读侧执行后应答；各队列基址可配置；多 Score 的越权检测配置寄存器怎么定义由 Queen 的 agent 定；指令进哪条队列见 Q-5；flush 时清读写指针 | 4.4 | 与 S-3 同期，多 Score（S-4）按需。ISA 编码不变，设备不变。两处由 Queen 和 Score 的 agent 共同定：读侧取指和 `POLL_EQ`、`ATOMIC_RMW` 的内存访问怎么仲裁；`RUN`、`QRD` 在哪个时刻应答 Score（写侧收下、写指针更新或读侧执行），约束是 `RUN` 的 trap 仍精确。验收：Score 提前发指令不再受深 8 的限制；越权指令报 fault |
| Q-4 | SCHED 事件区总线从口：只开放 `0x40..0x5F EVENT` 区的置位，写 1 置位 | 6.2 L0 | 远端置位和本地清零互不覆盖，配置区不对远端开放。验收：对方核一条 store 置位本核事件，本地 `WAIT_EVENT` 不变 |
| Q-5 | 指令按 endpoint 进队列，不按指令来源分队列：endpoint=GEMM/DMA 的指令进入该端点的内存队列，其中 `POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_EVENT`、`SIGNAL_TIMELINE` 由该队列的读侧按序执行，不再经过单独的 SCHED 派发点；`POLL_EQ` 只阻塞所在队列，排在它后面的指令（包括 `RUN`）等它，其他队列不受影响，超时中止后放行所在队列；`ATOMIC_RMW` 发出即放行；endpoint=SCHED 的指令（`SIGNAL_*` 写 SCHED、读写 SCHED 寄存器的 `QWR`/`QRD`、`FLUSH`、`TRACE_TAG`）和现在一样进 SCHED 自己的队列，不写进内存；event 和 timeline 状态全局一套 | 4.4 | 与 Q-3、S-6 同期。编码不变，`POLL_EQ`、`ATOMIC_RMW` 的 endpoint 合法值从固定 SCHED 改为 GEMM/DMA，`SIGNAL_*` 从固定 SCHED 放开到 GEMM/DMA/SCHED；Queen 的 agent 同步修改 `queenISA.md` 里“固定 SCHED”“阻塞 SCHED 派发点”的描述和非法编码清单。验收：一条队列里的 `POLL_EQ` 等待时，另一条队列的 `RUN` 照常执行；`SIGNAL_EVENT endpoint=GEMM` 在 GEMM 队列里按序执行；清 fault 的 `QWR1 endpoint=SCHED` 不被内存队列里未完成的 `POLL_EQ` 挡住 |
| Q-6 | 循环机制：配置一次，每轮给参与循环的寄存器加步长再 `RUN`，直到轮数用完；Queen 不写死寄存器含义，推荐由软件声明参与循环的寄存器偏移、各占几个字和各层步长，Queen 只做读出、加步长、写回、`RUN`；ISA 和设备不变 | 4.4 | 控制寄存器的定义待裁定（第 8 节第 7 条）：循环体怎么定位、最多几层、参与循环的寄存器最多几个。定下后排入 P3，验收随定义补 |
| 不改 | `QRD` 的阻塞语义；`POLL_EQ`、`ATOMIC_RMW` 不产生 CPU 可见完成通知 | 裁定 | — |
| 删除 | SCHED 的 `IDLE` 寄存器 | 裁定 | 没有意义，删除时机由 Queen 的 agent 定 |

### 9.2 Score（coralnpu_google 的 SCore / Decode / HiveCmdQueue / HiveQrdWriteback）

| 编号 | 修改点 | 来源 | 契约与验收 |
| :--- | :--- | :--- | :--- |
| S-2 | QRD 出错立即完成：HiveQrdWriteback 收到应答就写回（出错为 `0xdeadbeef`）并解除 stale，删除靠 Queen 空闲推断的逻辑；`io.fault` 有效期间 Decode 挡住后续 Queen 指令 | 4.1 | 与 Q-2 同期。挡 Queen 指令是为了不让哨兵值算出的地址进 `RUN` |
| S-3 | 出队条件放宽：`HiveCmdQueue`（[HiveCmdQueue.scala:115](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/hdl/chisel/src/coralnpu/hive/HiveCmdQueue.scala#L115)）里 QWR、非 RUN 的 QCTRL、QRD 不必等 ROB 最老；`SIGNAL_EVENT`、`SIGNAL_TIMELINE` 和 RUN 保持最老（RUN 加 slot 0 单发），静态非法仍在 Decode 截住 | 4.1、4.3 | Queen 收到的指令顺序不变，只是更早；ROB 项仍等 Queen 接手才退休。可单独先做；Q-3 落地后 `QWR` 的 ROB 项在 Queen 写侧接手时退休。验收：QWR 与标量流重叠，RUN 的 trap 仍精确 |
| S-4 | 接入多个 Score（按需）：每个 Score 一条到 Queen 的指令通路；队列按 endpoint 划分，不按来源划分，同一端点同一时间只由一个 Score 编程（软件编程限制）；Queen 侧的越权检测见 Q-3 | 4.4 | 与 Q-3 同期。HiveCmdQueue、ROB 最老门控（`RUN` 保留）、QRD 写回、`RUN` 串行化都保留。验收：两个核分别编程 WorkerBee 和 ForagerBee，互不影响对方的配置；越权指令报 fault |
| S-6 | Decode 的非法编码检查：`HiveEncoding.illegal`（[HiveEncoding.scala:54](file:///Users/wangliutailong/Qoder_Proj/coralnpu_google/hdl/chisel/src/coralnpu/hive/HiveEncoding.scala#L54)）现在把 `POLL_EQ`、`ATOMIC_RMW`、`SIGNAL_*` 的 endpoint≠SCHED 判为非法指令，改为：`POLL_EQ`、`ATOMIC_RMW` 只接受 GEMM/DMA，`SIGNAL_*` 接受 GEMM/DMA/SCHED；`FLUSH` 的检查不变 | 4.4 | 与 Q-5 同期，先于或晚于 Q-5 都会让合法的 `POLL_EQ`、`SIGNAL_EVENT` 被 trap 或非法编码进入队列。验收：`POLL_EQ endpoint=DMA`、`SIGNAL_EVENT endpoint=GEMM` 正常发出，`POLL_EQ endpoint=SCHED` 报非法指令 |
| S-5 | 搬运小核：scalar-only 配置加 Hive，只写 DMA 端点 | 6.3 | 按需。只写 DMA 端点是软件编程限制，越权检测的配置寄存器见 Q-3 |
| 软件 | Score 侧软件约定：向量指令之后发 `SIGNAL_EVENT`，后面的 GEMM 命令用 `WAIT_EVENT` 等它；GEMM → VPU 用设备完成的中断加 `WFI`；GEMM 与 DMA 的指令分在两条队列，先后靠 `WAIT_*`、`FENCE` 和事件表达；正常运行不用 `QRD` 读设备寄存器 | 4.3、4.4 | 不改 RTL |
| 不改 | QRD 之后 Queen 指令继续等写回；GEMM → VPU 方向不加 gate，用设备完成的中断加 `WFI` | 裁定 | gate 列入 P5 按实测决定 |

### 9.3 VPU（RVV）

| 编号 | 修改点 | 来源 | 契约与验收 |
| :--- | :--- | :--- | :--- |
| V-1 | 进事件图不改 RVV | 4.3 | Score 只用 `rvv_idle` 和 ROB 的 `isVector`；两个方向都不碰 RVV |
| V-2 | 访问本地 SRAM | 7 P1 | 已另有计划，不在本文展开 |

### 9.4 WorkerBee

| 编号 | 修改点 | 来源 | 契约与验收 |
| :--- | :--- | :--- | :--- |
| W-1 | 加 APB3.0 从口，调试时直接访问设备寄存器 | 4.4 | 与 Queen 写的是同一组寄存器；设备运行期间经 APB 写入的结果不作保证。验收：不经过 Queen 能读写全部寄存器 |
| 不改 | 算术、寄存器语义、A/B/C 口数据通路；命令仍由 Queen 写寄存器 | 4.4 | — |

### 9.5 ForagerBee

| 编号 | 修改点 | 来源 | 契约与验收 |
| :--- | :--- | :--- | :--- |
| F-5 | `FbCmd` 加 `mcGroup`（0 为单播），`numCfg` 加 1；写 beat 带组号送出 | 6.1 | 总线侧 TBD，本条只到命令和端口。组播完成聚合之后 `writeOutstandingDepth=1` 的语义不变，FB 不需要知道目标数 |
| F-6 | 加 APB3.0 从口，同 W-1 | 4.4 | 同 W-1 |
| 不改 | 各引擎算子、FbStreamBus 四通道；命令仍由 Queen 写寄存器 | 4.4 | — |

### 9.6 同期交付

| 期次 | 条目 |
| :--- | :--- |
| P2 | `QRD` 出错：Q-2、S-2。出队放宽：S-3 单独交付 |
| P3 | Queen 内存队列：Q-3、Q-5、S-3、S-6；循环机制：Q-6（控制寄存器定义定下后排入）；调试 APB 从口：W-1、F-6；多 Score 按需：S-4 |
| P4 | Q-4 单独交付；F-5 等总线侧；S-5 按需 |

不在五个模块里的项：本地 SRAM（P1）、SoC 层 barrier（P4d）、总线侧组播（TBD）。
