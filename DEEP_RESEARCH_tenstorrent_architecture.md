# Tenstorrent Tensix 架构深度分析：Wormhole 与 Blackhole，并逐项对照 Hive

- 日期：2026-12-08
- 范围：Wormhole（n150 / n300）与 Blackhole（p100 / p150）两代的 Tensix tile、片上网络、命令下发、指令与同步机制、多芯片扩展
- 对照对象：Hive 核（Score + RVV + Queen + WorkerBee + ForagerBee + 本地 SRAM）及其 N 核路线，以 [2026-12-03_hive_core_control_plane_evolution.md](file:///Users/wangliutailong/Qoder_Proj/Chisel_Learn/src/hive/doc/2026-12-03_hive_core_control_plane_evolution.md) 为准
- 证据标注：每条事实后带来源编号 [N]，关键结论带可信度 `[高]` `[中]` `[低]`。由多个数字相除得出的结果写明"推算"。Tenstorrent 没有公开的资料点在第八章列出

## 摘要 (TL;DR)

1. Tensix 的做法是"每个 tile 放 5 个很小的 RISC-V 核，让软件驱动一个没有取指能力的协处理器"。两个核搬数据，三个核分别把指令推给解包、矩阵运算、打包三个环节 [5][6][12]。矩阵单元每条指令做 2048 次乘加，乘法器只消费 5 位和 7 位尾数，所以 FP16 要靠软件跑最多四个"保真阶段"才能凑够精度 [8]。
2. 每核 1.5 MB 的 L1 是软件自己划的普通 RAM，没有缓存；32 个（Wormhole）或 64 个（Blackhole）circular buffer 是软件在 L1 里建的环形队列，不是硬件队列 [2][16]。
3. 两张独立的 NoC，256 位链路，每跳至少 9 拍；支持向一个矩形范围内的多个 tile 写同一地址（组播），支持对别的 tile 的 L1 做原子加；同一个核在同一张 NoC 上的写保证按程序序送达 [2][13][20]。
4. 同步只有两样：tile 内 8 个 4 位硬件信号量，以及放在 L1 里、靠远端原子加来修改的 32 位软件信号量。官方文档里没有跨 tile 的硬件 barrier [10][14][19]。
5. 命令放在主机内存里，由设备上专门空出来的一个 RISC-V 核去取并分发，每设备两个按序执行的命令队列 [5][22]。
6. 实测利用率很低：一篇有 Tenstorrent 员工参与合著的论文测得单颗 Blackhole 芯片在 32K prefill 上持续 45 TFLOP/s FP8，按公开峰值 664 TFLOPS 推算约为 7% [37][4]。
7. 对 Hive 的意义：Tensix 把"运行期的先后顺序"全部交给软件写信号量，把"算什么"交给编译期写死的 kernel。Hive 已经选的方向（Queen 的指令队列放进内存、组播走总线）里，"命令放内存"这一点与它一致；但 Hive 把运行期的先后顺序交给硬件事件图，不让软件写信号量，这一点与它不同。最值得重新评估的一点是：Tensix 靠"同一核同一 NoC 按序送达"解决"组播数据后发信号"的保序问题，Hive 第 6.1 节的同一问题目前打算用 barrier 的字节数计数解决，这两条路线需要对比。

## 一、执行摘要

Tenstorrent 的两代芯片都是同一个单元的复制：一个 tile 里有五个 32 位顺序单发射的 RISC-V 核、一个矩阵单元、一个 32 路向量单元、约 1.5 MB 的本地 SRAM 和两张 NoC 的接口 [1][6]。它没有指令预取意义上的"硬件调度器"：矩阵和向量单元自己不会取指令，全靠三个 RISC-V 核用普通 store 指令把 32 位指令一条条推进去 [7][11]。为了降低推送成本，前端有 MOP（把一条指令展开成一段循环，Wormhole 上最多 32639 条）和 Replay（把一段指令录下来重放）两种扩展器 [9]。

存储上没有缓存，只有软件管理的 SRAM。Wormhole 的 L1 分 16 个 bank，每个 bank 每周期做一次 128 位读或写；小核自己访问 L1 很慢（每 5 拍一次 32 位写），所以数据搬运一律交给 NoC 和解包、打包单元 [2]。Blackhole 加了一个 4 行的写通数据缓存，默认关闭 [3]。

片上互联是两张独立的 NoC。组播是 NoC 的一条命令：向一个矩形内的所有 tile 写入相同的本地地址。原子操作直接作用在目标 tile 的 L1 上 [13][14]。跨 tile 的同步完全建立在这两样之上：远端原子加做信号量，组播做"一次通知多个核"。官方 ISA 文档的 NoC 部分没有 barrier 或到达计数器 [14]。

软件分三层：TT-Metalium 是直接写 C++ kernel 的裸金属接口，TT-NN 是算子库，TT-Forge 是从 PyTorch / JAX / ONNX 下译的编译器 [24]。主机侧只负责往命令队列里写命令，由设备上的 RISC-V 核取走执行 [5]。

这个架构的强项是扩展和成本：每颗芯片自带以太网口，32 颗芯片可以组成一台 6U 服务器，跨芯片不需要主机参与 [36][37]。弱项是单核算力和软件负担：矩阵单元的有效算力被低精度乘法器限制，程序员要手工划分 L1、手工写全部跨核握手 [2][19][20]。实测数据表明，它的性价比来自"多颗便宜芯片的内存池"，而不是单芯片的性能 [37]。

## 二、现状：Tensix 的硬件结构

### 2.1 单个 tile 的内部结构

一个 Tensix tile 包含五个"baby" RISC-V 核，名字是 B、T0、T1、T2、NC；另有两个解包器、一个矩阵单元（文档里叫 FPU）、一个向量单元（SFPU，32 路、每路 32 位）、一个标量单元 ThCon 和四个打包器 [6]。官方给的分工是"两个 RISC-V 核照管 NoC，三个照管 Tensix 协处理器"[6]。按 TT-Metalium 的约定，B 和 NC 负责数据搬运，T0 负责 UNPACK 部分，T1 负责 MATH 部分，T2 负责 PACK 部分 [12][5]。

五个核都是 32 位顺序单发射，Blackhole 上时钟为 1.35 GHz [1]。指令集是 RV32IM 加 Zicsr、Zaamo、Zba、Zbb，部分实现 Zicntr、F、Zfh，T2 另外部分实现 V，再加上 Tenstorrent 自己的 `.ttinsn` 扩展 [1]。指令只能从 L1 里取，每个核有一个很小的 L0 指令缓存，它能把最多四条相邻的 `.ttinsn` 融合成一条 64、96 或 128 位的指令 [1]。

协处理器的指令由 RISC-V 核推入，而不是从内存里拉 [7]。推的方式是对地址 0xFFE4_0000 做一次普通的 32 位 store，被存储的那个字就是要执行的指令；`.ttinsn` 只是把这个 store 融合成一条指令 [11]。指令 FIFO 的容量是 32 条，NC 核不能推指令 [11]。协处理器前端有三部分：MOP 扩展器、Replay 扩展器和 Wait Gate；后端有九个执行单元，共享一组目标寄存器 Dst 和一组向量寄存器 LReg [7]。哪条线程驱动矩阵单元、哪条驱动解包器和打包器并不是写死的 [7]。

MOP 的配置方式（对照 Hive 循环机制时用到）[9]：

- 配置存在协处理器里，每个 Tensix 线程一套，共 9 个 32 位字（`MopCfg[0..8]`）。它映射在对应 RISC-V 核的地址空间里，只写不读。展开进行中软件不应改它，要先同步等展开结束。
- MOP 指令本身只带模板号、一个 7 位的数和一个 16 位掩码；循环体是 9 个字里存的若干条完整指令，轮数也在其中。模板 1 是两层循环：外层和内层各 7 位（Blackhole 上 10 位），另有起始指令、两条收尾指令和内层循环体指令；模板 0 是按掩码逐轮选发哪条指令。
- MOP 本身不修改任何操作数，只决定每轮发哪条指令。每轮取到不同的数据靠自动递增的计数器：矩阵和向量指令用一组计数器（RWCs）指定访问 Dst、SrcA、SrcB 的哪一行，指令里用两位索引一张预先配置好的增量表（AddrMod），决定访问完之后计数器加多少 [52]；解包器和打包器用的是另一组计数器（ADC）[52]。

矩阵单元的主指令是 MVMUL：SrcB 的一个 8x16 块乘 SrcA 的一个 16x16 块，累加到 Dst 的一个 8x16 块，每条指令 2048 次乘加 [8]。硬件乘法器最多只消费 SrcA 的 5 位和 SrcB 的 7 位尾数，所以软件可以分最多四个"保真阶段"重复执行来补足精度 [8]。在 1 GHz 下，MVMUL 执行一个阶段时每个矩阵单元是 4.096 TFLOP/s，两个、三个、四个阶段分别是 2.048、1.366、1.024 TFLOP/s；这组数字是 Wormhole 的 [8]。Dst 容量是 1024 行乘 16 列的 16 位数据，或 512 行乘 16 列的 32 位数据 [8]。向量单元的速度比矩阵单元慢得多 [8]。

tile 内的同步由 Sync Unit 提供 [10]。每个 tile 有 8 个硬件信号量，Value 和 Max 各 4 位，Max 默认是 15；操作有初始化、加一、减一，以及 SEMWAIT，等待条件是 Value 等于 0 或 Value 不小于 Max [10]。没有"等待并操作"合一的指令 [10]。另外有 7 个互斥量，供三个 T 核之间使用 [10]。协处理器自己也能等信号量，Wait Gate 每个周期重新检查一次条件 [10]。

### 2.2 存储层次

L1 是软件管理的普通 RAM。官方文档特意说明"L1"这个名字有误导性，它不是缓存 [2]。容量是 Wormhole 1464 KiB、Blackhole 1536 KiB [2]。Wormhole 的 L1 分 16 个 91.5 KiB 的 bank，每个 bank 每周期完成一次 128 位读或一次 128 位写，访问经 16 个端口仲裁，两个端口访问同一个 bank 会冲突 [2]。Blackhole 的 bank 数和位宽没有单独的文档，只说"功能相近但不完全相同"[2]。

各个访问方从 L1 拿到的带宽差别很大 [2]。小核的 store 每 5 拍才能做一次 32 位写，文档因此建议小核让别的部件代为访问 L1。解包器两个一起用时每周期最多读五个 128 位。四个打包器各自每周期写一个 128 位。每个 NoC 有四条 128 位的 L1 连接，两条读两条写。小核从 L1 加载，命中 L0 缓存时延迟 2 拍，否则至少 8 拍 [1]。

芯片里没有一致性缓存。Blackhole 在 L1 里加了一个 4 行、每行 16 字节的写通数据缓存，默认关闭；一个核写了某个地址后，另一个核只有在之前读过这个地址时才需要主动失效 [3]。

每个小核有自己的一小块私有数据 RAM：B 和 NC 核各 8 KiB，T0 到 T2 各 4 KiB，是 Wormhole 的两倍 [1]。Blackhole 另外增加了对 16 个 INT8 或 UINT8 做近存累加的功能 [2]。

circular buffer 是 TT-Metalium 在 L1 里定义的软件结构，不是硬件队列。数量由头文件规定：Wormhole 32 个，其他芯片 64 个；每个由 L1 里的 4 个字描述，依次是基址、总大小、页数和页大小，页数由软件决定 [16]。生产者调用 `cb_reserve_back` 等到有空位，写完后调用 `cb_push_back`；消费者调用 `cb_wait_front` 等数据，用完调用 `cb_pop_front` [17]。

地址空间是平铺的 32 位 [1]。L1 从 0x0000_0000 开始，NoC 0 和 NoC 1 的寄存器在 0xFFB2_0000 和 0xFFB3_0000，协处理器的通用寄存器在 0xFFE0_0000，指令缓冲从 0xFFE4_0000 开始，硬件信号量从 0xFFE8_0020 开始，邮箱从 0xFFEC_0000 开始 [1]。访问另一个 tile 的 SRAM 不是靠地址里编码坐标，而是通过 NoC 命令，见下一节。

### 2.3 片上网络

每个 tile 有两个 NoC 实例，编号 NOC0 和 NOC1；TT-Metalium 默认让 RISCV_0 核用 NOC0，RISCV_1 核用 NOC1 [20]。官方实验文档把 NoC 称为"高带宽的 2D torus"，连接所有 Tensix 核、DRAM 控制器、PCIe 接口和以太网核 [20]。`[中]` "torus"这个说法只见于实验文档和 Hot Chips 幻灯片，ISA 文档只描述坐标和路由器，没有用这个词 [30]。

物理参数以 Wormhole 文档为准：相邻路由器之间是 256 位链路，每一跳的延迟至少 9 拍 [2]。Tenstorrent 的社区测量给出的 tile 间传播延迟也大约是 9 拍 [40]。

软件看到的地址是三元组 (x, y, 本地地址) [17]。坐标只在本芯片内有效 [14]。发一次 NoC 事务的办法是往 NIU 的寄存器里写：每个 NIU 有四个请求发起端，每个发起端有目标地址、返回地址、命令控制等寄存器，目标 tile 的 X、Y 坐标放在 NOC_TARG_ADDR_HI 寄存器里，不在 32 位地址里 [13]。Blackhole 的坐标范围是 X 从 0 到 16、Y 从 0 到 11 [13]。

NoC 命令有三种：读、写、原子 [13]。写命令可以带上广播标志，一次写给一个矩形范围内的所有 tile；矩形用起止 X、Y 给出，起止颠倒时按环绕解释 [13]。单次事务在两端都是 L1 地址时最长 16384 字节，每个发起端有一个最多 16 个请求的 FIFO [13]。

原子操作有 32 位加一、比较并交换（比较值和交换值各只有 4 位）和交换，作用在接收方 L1 的 128 位行上，也可以广播到矩形范围 [14]。原子请求的目标必须是 Tensix tile 或以太网 tile 的 L1 [13]。小核没有实现 RISC-V 的 A 扩展，原子操作要交给 NoC 或标量单元去做 [2]。

NoC 文档明确给出一条保序规则：同一个核在同一张 NoC 上发出的写，保证按程序顺序送达 [20]。`[中]` NoC 的说明、原子操作和排序三份文档里都没有 barrier 或到达计数器这类原语 [14]。这个判断来自文档没有记载，没有任何来源正面陈述"没有"。

## 三、软硬接口：编程、调度、指令

### 3.1 命令下发与 kernel 启动

TT-Metalium 的快速下发是这样工作的：设备上为每个命令队列空出一个 RISC-V 核来处理排队命令，这个核通常放在一个没有其他用途的以太网 tile 上 [5]。每台设备有两个命令队列，按约定队列 0 跑计算任务，队列 1 做数据传输，两个队列之间靠事件同步 [5]。命令序列存放在主机内存里，设备自己去取并执行，执行严格按序 [5]。设置环境变量 `TT_METAL_SLOW_DISPATCH_MODE` 为 1 会关闭这个机制，主机每一步都要等设备做完 [5]。命令队列是按序执行的先进先出队列，命令包括上传数据和运行程序 [22]。

一个程序由主机侧的 C++ 代码构造：创建若干 kernel，为它们分配 circular buffer 和信号量，再指定每个 kernel 运行在哪些 tile 上 [17][20]。每个核拿到的运行时参数是一个 32 位无符号整数数组，kernel 里用 `get_arg_val` 按下标读取；编译期参数会改进 kernel 的代码，运行时参数只决定这次启动做什么 [5][21]。每颗核处理哪一段数据，就是靠启动前给它不同的运行时参数来指定的 [5]。计算 kernel 会被编译三遍，分别得到运行在 T0、T1、T2 上的三份二进制 [5][18]。

`[低]` Blackhole 上具体哪几个核作为下发核、它们的数量和名字，没有查到一手资料。能确认的只有两点：这些核的位置写在一个核描述文件里 [28]；一条第三方补丁提到一条命令队列需要三个空闲以太网核，分别做预取、分发和发送启动信号 [51]。发布说明里提到"Quasar 支持双命令队列"[26]；Quasar 是 Tenstorrent 一个尚未流片的架构 [27]，它的做法不能当作在售芯片的行为。

### 3.2 同步与数据流编程模型

TT-Metalium 把一个 tile 上的程序分成数据搬运 0、数据搬运 1、解包、数学、打包五个 kernel，分别跑在五个核上 [5]。核与核之间靠 circular buffer 和硬件互斥量交接数据 [5]。最基本的 tile 大小是 32x32 [5]。

数据搬运 kernel 的典型写法是这样的 [17]：先调用 `cb_reserve_back` 等缓冲有空位，再用 `noc_async_read` 从 DRAM 读到缓冲，调用 `noc_async_read_barrier` 等读完成，最后调用 `cb_push_back`。NoC 写和组播写的接口是 `noc_async_write` 和 `noc_async_write_multicast`，后者要给出目的 tile 的数量 [19]。

跨核信号量是放在 L1 里的一个 32 位字 [19]。本地用法是 `noc_semaphore_set` 置零、`noc_semaphore_wait` 等到指定值；远端用法是 `noc_semaphore_inc`，对另一个核里的信号量做原子加一 [19]。它还可以组播：一次把一整片 tile 上的同名信号量置位 [20]。

官方的多核矩阵乘法例子把这套机制用到了极致 [20]。只有每行最左边的核从 DRAM 读 A 的 tile，然后沿这一行组播给其他核；只有每列最顶上的核读 B 的 tile，沿这一列组播。发送方在发数据之前，要等所有接收方就绪：每个接收方对发送方 SRAM 里的一个信号量做一次单播的原子加一，发送方等到计数够了再组播 [20]。文档强调，数据组播和信号量组播走的是同一张 NoC，依靠的正是上面说的按序送达规则 [20]。

`[中]` 这个模型要求程序员手工完成的事有：划分 L1 并决定每个 circular buffer 的页数 [16]；写出全部跨核握手 [19][20]；在 Blackhole 上按需失效 L1 数据缓存 [3]。有一张用户报告的单子，一块 60 MB 的缓冲无法在 L1 里分配，原因是跨 bank 分配失败 [29]。一篇论文测得一个解码步要发出 130 到 484 次集合通信，作者因此放弃了从主机用 Python 逐条下发，改成录下一个解码步、从设备队列回放 [37]。

### 3.3 软件栈的分层

官方文档把软件栈分成几层 [24][25]。TT-Metalium 是底层的裸金属 C++ 接口，直接暴露 RISC-V 核、NoC、矩阵单元和向量单元 [24]。TT-NN 在它之上提供预先优化好的算子 [24]。TT-Forge 是基于 MLIR 的编译器，从 PyTorch、JAX、ONNX 模型下译到 TT-Metalium [24]。TT-XLA 是对接 JAX 的 PJRT 前端 [25]。TT-Lang 是一个用来写融合算子的 Python 领域语言，仓库说明它仍在积极开发中 [25][26]。TT-MLIR 是后端编译基础设施 [25]。

## 四、趋势：多芯片扩展与两代演进

### 4.1 多芯片扩展

Wormhole 整片有 16 个以太网 tile，每个提供双向 100 GbE，带 256 KiB L1 和一个 RISC-V 核 [15]。Blackhole 的以太网 tile 带 512 KiB L1、两个 RISC-V 核、一条 400 GbE 链路，以及 3 个发送队列和 3 个接收队列；每两个以太网 tile 接一个 QSFP-DD 端口，端口上是 800 GbE [15]。Blackhole 整片有 14 个以太网 tile，p150 启用 12 个，p100 一个也不启用 [50]。整片有 140 个 Tensix tile，现行固件只启用 120 个 [50]。

NoC 的坐标只在本芯片内有效，ISA 里没有"写到另一颗芯片"的 NoC 地址 [14]。跨芯片的数据包先到达以太网 tile：在 TT-link 模式下，接收队列收到一种"L1 写包"，里面带一个 L1 地址和数据，队列把数据写进这个以太网 tile 自己的 L1 [15]。再往上的路由由 TT-Fabric 完成，它是建在 NoC 和以太网之上的软件和固件：以太网控制器按包头里的地址把数据交给路由层，设备用 MeshId 和 DeviceId 标识，一个 mesh 内的数据包一律源路由 [23]。

Galaxy 把 32 颗 Blackhole 芯片装进一台 6U 服务器，每一层都切分到 16 颗芯片组成的 4x4 mesh 上 [36]。每颗芯片的以太网核直接驱动自己的 400 GbE 端口，所以一颗芯片访问邻居走的是自己的 NoC，不经过主机，也不经过 PCIe 交换机 [37]。

跨芯片路径的代价有实测数字 [37]。64 KiB 的 all-gather 在 4 颗芯片上用 15.0 微秒，8 颗上用 21.0 微秒。64 MiB 的 all-gather 每颗芯片只跑到 85 到 86 GB/s，大约是端口能承载的 400 到 500 GB/s 的五分之一；论文把这个差距归因于软件实际用了几条链路。

### 4.2 两代规格

| 项目 | Wormhole n150 | Wormhole n300 | Blackhole p150 |
| :--- | :--- | :--- | :--- |
| Tensix tile | 每 ASIC 80 个，启用 72 个 | 两颗 ASIC 共 128 个 | 120 个 |
| SRAM | 每 ASIC 120 MB | 每 ASIC 120 MB | 180 MB |
| DRAM | 12 GB GDDR6，192 位 | 24 GB GDDR6 | 32 GB GDDR6 |
| DRAM 带宽 | 288 GB/s | 576 GB/s | 512 GB/s |
| 时钟 | 1 GHz | 未查到 | 最高 1.35 GHz |
| 峰值算力 | 262 TFLOPS FP8，148 TFLOPS BLOCKFP8，74 TFLOPS FP16 | 466 TFLOPS FP8，131 TFLOPS FP16 | 664 TFLOPS BLOCKFP8 |
| 功耗 | 160 W | 300 W | 300 W |

来源：[35][4][15]。p150 另有 16 个"大 RISC-V"核和 PCIe 5.0 x16 [4]。Tensix 支持的数据格式包括 FP8、FP16、BFLOAT16、BLOCKFP2、BLOCKFP4、BLOCKFP8、INT8、UINT8 和 TF32 [4]。`[中]` 这 16 个大核的型号只有一条论坛帖子说是 SiFive x280 [47]。

网格的尺寸是 [3]：Wormhole 的 Tensix 网格总共 8 乘 10，其中 8 乘 8 用作计算；Blackhole 是 14 乘 10，其中 13 乘 10 用作计算。DRAM 从 Wormhole 的 12 组变成 Blackhole 的 8 组，每组约 4 GB [3]。

关于 Blackhole 的核数有一个需要说清的差异。整片芯片有 140 个 Tensix tile，而 p100、p150、p300 板卡的现行固件只启用其中 120 个 [50]。所以早期资料写 140 核 [30][41]，现在官方规格页写 120 核 [4]。一篇第三方博客说 2026 年 2 月的固件 v19.5.0 把公布数字从 140 核、210 MB 改成 120 核、180 MB，BLOCKFP8 峰值从 774 改成 664 TFLOPS [34]；论文里则仍然按每颗 210 MB 计算 [37]。`[中]` 改数字的原因和固件版本号只有博客这一个来源。

Blackhole 相对 Wormhole 在 tile 内的变化有五项 [6][2][1][9][39]：时钟更高；L1 带宽更高，容量从 1464 KiB 增加到 1536 KiB；RISC-V 指令集增强；小核的私有数据 RAM 翻倍；Replay 深度从 32 增加到 64。工艺从 12 nm 换到 6 nm [39]。`[中]` 官方没有单独说明 Blackhole 的矩阵单元阵列有没有变化，两代共用同一份矩阵单元文档，并注明"相近但不完全相同"[8]。

## 五、批判性评估

### 5.1 实测与峰值的差距

实测数据几乎全部来自一篇预印本，它的一位作者是 Tenstorrent 的员工 [37]。在 32K 上下文的 prefill 上，一颗 Galaxy Blackhole 芯片持续 45 TFLOP/s FP8；按公开的 664 TFLOPS 峰值推算，这大约是 7%，这个百分比是本文推算的，论文没有直接给出。同一篇论文里，RTX PRO 6000 Blackwell 达到了它稠密峰值的 49%。单颗芯片解码 Llama-3.1-8B 的速度是单张 RTX PRO 6000 的 0.13 到 0.17 倍；在 32K 上下文下每颗芯片每秒生成 81 个 token（8 位）或 47 个（BF16）。

这台机器的优势在别处。按每美元的 token 数算，Galaxy 是 8 张 RTX PRO 6000 服务器的 1.07 到 2.24 倍。论文对此的表述是：收益来自"通过高速链路把多颗芯片的内存汇到一起"，而不是来自芯片本身 [37]。另一项工作报告，64 个 Tensix 核做 FFT 比 24 核的 CPU 慢 2.3 倍，但功耗只有 CPU 的六分之一，所以能效高 3.6 倍 [31]。

### 5.2 设计的代价

这个架构把能交给软件的都交给了软件，代价体现在四处。

第一处是精度。矩阵单元的乘法器只消费 5 位和 7 位尾数 [8]。按 n150 的 74 TFLOPS FP16 除以 72 个核推算，一个 tile 的 FP16 算力约 1.03 TFLOPS，和文档里四个保真阶段时的 1.024 TFLOP/s 对得上。也就是说，FP16 矩阵乘的峰值算力只有单阶段数字的四分之一，这个代价直接来自乘法器的位宽选择。

第二处是调度开销。每一层、每一个 tile 都要跑五份 kernel，跨核握手全靠软件 [5][20]。集群效率论文的作者测到一个解码步有 130 到 484 次集合通信，最后只能靠设备侧回放来避免主机逐条下发 [37]。这说明在 Tensix 上，细粒度的动态调度是暴露出来的。

第三处是软件成熟度。`[低]` 关于软件"变化很快、各算子性能不均衡"的说法只来自论坛 [45]；"第三方独立基准还很少"来自一篇第三方博客 [34]。Blackhole 的 DRAM 地址映射文档被用户指出不完整 [44]。公开资料里没有查到 Tenstorrent 的 MLPerf 提交结果，这是没查到，不等于没有。

第四处是带宽。Wormhole 每个 tile 推算只有 4 GB/s 的 DRAM 带宽（288 GB/s 除以 72），L1 容量 1.5 MB。`[中]` 用 GDDR6 而不是 HBM 是常见批评。

### 5.3 逐项对照 Hive

Hive 核由一个标量核 Score、向量单元 RVV、硬件调度器 Queen、矩阵引擎 WorkerBee、搬运引擎 ForagerBee 和 512 KiB 本地 SRAM 组成，并计划扩展成 N 核。下面按十个方面对照。Hive 一侧的事实取自控制面演进文档，其中标为"计划"的尚未实现。

**1. tile 内的核数与分工。** Tensix 用五个小核，其中三个只做一件事：把指令推给协处理器 [7][11]。Hive 用一个 Score，把顺序控制交给硬件：Score 发指令，Queen 从自己的指令队列里取指、写设备寄存器、执行，WorkerBee 和 ForagerBee 不取指令。两边的出发点相同，都是让执行单元保持简单；区别在于由谁来当"序列器"。Tensix 选了三个通用核加 MOP、Replay 两个扩展器；Hive 选了固定功能的指令队列（已裁定放进内存）。Tensix 的 MOP 把一条指令展开成一段循环；Hive 对应的循环机制（配置一次、每轮加步长再执行）已裁定放在 Queen。

**2. 矩阵单元。** Tensix 的 MVMUL 每条指令 2048 次乘加，靠多个保真阶段凑精度，FP16 有效算力约为单阶段的四分之一 [8]。Hive 的 WorkerBee 是脉动阵列，支持 MX、FP8、INT8 等窄格式。`[低]` 两边都选择了"窄乘法器加多趟"的路线，但 WorkerBee 的阵列规模和各格式的每拍乘加数本文没有核对，这一条只到方向层面。

**3. 向量单元。** Tensix 的 SFPU 是 32 路、每路 32 位的固定功能单元，速度比矩阵单元慢得多 [8]。Hive 的 RVV 是 Score 的协处理器，指令由 Score 直接发出。Hive 的向量单元更通用；Tensix 的更省面积，但非矩阵类运算只能靠它和 ThCon。

**4. 存储层次。** Tensix 每核约 1.5 MB 软件管理的 SRAM，16 个 bank，没有缓存 [2]。Hive 计划每核 512 KiB 本地 SRAM。容量约为其三分之一，这是两边的硬件差别里最大的一项。Tensix 的 circular buffer 是软件在 L1 里划的环形队列，用 4 个字描述 [16]；Hive 的缓冲由编译器分配生命周期。Tensix 的经验是缓冲的页数和大小要由人或编译器逐个决定，并且跨 bank 分配会失败 [29]。

**5. 片上网络。** Tensix 有两张 NoC，256 位链路，每跳至少 9 拍，寻址用 (x, y, 本地地址) 三元组 [2][13][17]。Hive 用 Loom（CHI 互连），组播功能在 IR 里是一个尚未启用的开关。Tensix 的组播要求所有目的 tile 用同一个本地地址 [20]；Hive 的每个核有自己的 SRAM 和相同的本地地址空间，这个前提天然满足。

**6. 同步原语。** Tensix 有 tile 内 8 个 4 位硬件信号量、L1 里靠远端原子加的 32 位软件信号量，以及信号量组播 [10][19][20]。Hive 有 Queen 的事件和时间线、逐 job 的完成信号，并计划让远端直接置位本核的 Queen 事件寄存器。Tensix 的"接收方对发送方 SRAM 里的信号量做加一"就是放在生产者一侧的到达计数；Hive 计划的 barrier 把计数放在一个独立的 barrier 对象里。两者解决的都是"到齐了没有"，Hive 多了一项"数据到齐了没有"。

**7. 命令下发。** Tensix 把命令放在主机内存，由设备上空出的一个 RISC-V 核取走并分发，每设备两个按序队列 [5]。Hive 已裁定把 Queen 的指令队列放进内存：Score 照旧发指令，`RUN` 即触发，Queen 从队列取指后写设备寄存器并执行，设备自己不取。两者都是"命令放内存"，区别是 Tensix 用一个通用核分发，灵活但每个队列要占一个核；Hive 用固定功能的队列，省面积，指令格式就是现有 ISA。内存队列只解除队列深度对提前提交的限制，不减少每 tile 的指令条数。Tensix 上"一个解码步几百次集合通信、最后要靠设备侧回放"的实测 [37]，是 Hive 的循环机制想要避免的情况。

**8. 动态 shape 的处理。** Tensix 靠数据搬运 kernel 里的 C++ 代码和每个核各自的运行时参数来处理地址计算 [5]。Hive 计划在循环里由硬件按步长更新地址寄存器，其余动态地址由 Score 发指令修改，必要时再加一个专门搬运的小核。Tensix 的做法说明动态地址生成确实需要可编程能力，这支持 Hive 把搬运小核列为可选项。

**9. 跨芯片。** Tensix 每颗芯片自带以太网口，可以组成 32 颗芯片的服务器 [36][37]。Hive 的 N 核路线目前只在单芯片内，跨芯片不在规划里。

**10. 软件形态。** Tensix 的底层要为五种核各写一份 C++ kernel [5]。Hive 的底层是一条由 Score 逐条发出的设备寄存器写入和同步指令。Tensix 上层的 TT-NN 和 TT-Forge 负责把模型下译成这些 kernel；Hive 对应的是 model_eval 产出的任务图。

### 5.4 对 Hive 现有方案的影响

对照之后，Hive 控制面文档里的裁定大多数得到支持，有三处值得重新评估。以下是建议，不是已定的改动。

**得到支持的裁定。**

- Queen 的指令队列放进内存：Tensix 的命令队列也是"命令放内存"，它的解码场景调度开销有实测 [5][37]；Hive 每 tile 指令条数的减少要另外靠循环机制。
- 组播由总线承担、由搬运命令携带参数：Tensix 的组播是 NoC 的一条命令，对软件只表现为一个写接口 [13][20]。
- 搬运小核按需再加：Tensix 的动态地址全部在数据搬运 kernel 里完成 [5]。

**值得重新评估的三处。**

- 组播后的保序。Hive 文档 6.1 节的问题是：组播完成只说明源端收到了全部应答，不说明数据已经写进各核的 SRAM；目前的解法是 barrier 里带字节数计数，要求每个目标的写通路按地址归入 barrier 并累加。Tensix 遇到的是同一个问题，它的解法分两步：先组播数据，再在同一条 NoC 上组播信号量，依靠"同一个核在同一个 NoC 上的写按序送达"保证每个目标先看到数据、后看到信号 [20]。如果 Hive 的组播在网络内复制，并且从同一个源发往同一个目标的副本和信号保持先后顺序，字节数计数就可以省掉。这取决于 Loom 的多播实现能否给出这条保序承诺，目前还没有定论。
- 到达计数的宽度。Tensix 的硬件信号量只有 4 位，最大计到 15 [10]。Hive 的 barrier 到达数要按核数定宽度，16 核至少需要 5 位。
- 本地 SRAM 的容量。Tensix 用 1.5 MB 支撑一个矩阵加向量的工作集，Hive 计划的 512 KiB 是否够放下一层的输入、权重和输出 tile，需要用 decode 场景的数字算一次。

## 六、行动计划

以下是对照之后建议在 Hive 侧做的事。每一条都对应控制面文档里的一个章节，没有新开方向。

- [ ] 在 6.1 节补一条备选方案：评估"Loom 组播对同一源、同一目标保序"是否成立。如果成立，barrier 的字节数部分可以改为"组播数据后紧跟一次组播信号"。负责人：Loom 与总线研究阶段。
- [ ] 在 6.2 节的 L1 barrier 设计里，把到达数计数器的宽度按最大核数定下来，不沿用 Queen 事件寄存器的位宽。
- [ ] 在控制面文档 4.4 节的循环机制（已裁定放 Queen）里参考 Tensix 的 MOP：循环范围由软件写配置寄存器指定，硬件照配置展开。定义循环控制寄存器时确认轮数和步长由谁配置，以及循环体内能否夹带同步指令。
- [ ] 用 decode 场景的 tile 尺寸算一次每核工作集（输入、权重、输出各一块），和计划的 512 KiB 本地 SRAM 比较；结论写进本地 SRAM 的计划（P1）。
- [ ] 核对 WorkerBee 各格式每拍的乘加数和各格式需要几趟，确认它与 Tensix"窄乘法器加多个保真阶段"的做法在算力上的差异；结果用于第 5.3 节第 2 条的结论升级。
- [ ] 把 6.3 节搬运小核的理由补一条外部证据：Tensix 的动态地址生成全部在数据搬运 kernel 里完成，Hive 若不加小核，Score 发的指令要能覆盖 KV cache 分页和变长序列两种情况。
- [ ] 在文档里补一条对比：Tensix 的接收方在发送方的信号量上做到达计数；写明 Hive 的到达计数放在 barrier 对象里而不是生产者一侧，并说明理由。

## 七、开放问题

以下问题在公开资料里没有找到答案。

1. Blackhole 上具体哪些核充当命令队列的下发核，数量是多少 [28]。只知道它们的位置写在核描述文件里。
2. 命令记录的格式，以及完成信号如何从设备回到主机。
3. Blackhole 的 L1 分成几个 bank、位宽多少 [2]。
4. Blackhole 的矩阵单元阵列与 Wormhole 是否相同 [8]。
5. 裸片面积没有官方数字；Wormhole 的 670 平方毫米只有一个二手来源 [42]。
6. 命令队列是否支持多个主机进程同时使用。
7. 固件 v19.5.0 调整 p150 公布规格的原因 [34][50]。
8. Hive 侧待定的问题：Loom 的组播能否对同一目标保序；本地 SRAM 的容量是否需要调整。

## 八、研究方法

- 检索分两轮。第一轮由四个检索代理分别负责 tile 微架构与存储、NoC 与编程模型、多芯片与实测、一手来源，第二轮由两个代理补查命令下发和 tile 内规格。
- 合并去重后保留 52 条来源，其中 Tenstorrent 官方文档、官方代码仓库和官方规格页 30 条，学术论文和会议报告 8 条，其余为第三方分析、论坛和新闻。
- 可信度标注：`[高]` 表示至少两条独立来源一致且其中有官方文档；`[中]` 表示只有一份官方文档，或多条来源数字不一致；`[低]` 表示只有论坛、博客或单一预印本支持。
- 抽查：对 10 条关键数字做了回到原文的核对，6 条完全支持，4 条部分支持。据此改正了三处：Blackhole 的以太网 tile 数量（整片 14 个，p150 启用 12 个）、"140 核变 120 核"的出处（ISA 文档，不是论文）、"约 7% 峰值"为本文推算。
- 局限：实测数据主要来自一篇有厂商员工参与合著的预印本，独立的第三方基准很少；"没有 barrier 原语"是从官方文档没有记载得出的判断。

## 九、参考资料

1. Tenstorrent — tt-isa-documentation: BlackholeA0/TensixTile/BabyRISCV/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/TensixTile/BabyRISCV/README.md — 官方文档 — Tier 1
2. Tenstorrent — tt-isa-documentation: WormholeB0/TensixTile/L1.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/L1.md — 官方文档 — Tier 1
3. Tenstorrent — tt-metal tech report: Blackhole Bring-Up Programming Guide — https://github.com/tenstorrent/tt-metal/blob/main/tech_reports/Blackhole/BlackholeBringUpProgrammingGuide.md — 官方文档 — Tier 1
4. Tenstorrent — Blackhole PCIe Cards specifications — https://docs.tenstorrent.com/aibs/blackhole/index.html — 官方规格页 — Tier 1
5. Tenstorrent — tt-metal: METALIUM_GUIDE.md — https://github.com/tenstorrent/tt-metal/blob/main/METALIUM_GUIDE.md — 官方文档 — Tier 1
6. Tenstorrent — tt-isa-documentation: BlackholeA0/TensixTile/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/TensixTile/README.md — 官方文档 — Tier 1
7. Tenstorrent — tt-isa-documentation: WormholeB0/TensixTile/TensixCoprocessor/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/TensixCoprocessor/README.md — 官方文档 — Tier 1
8. Tenstorrent — tt-isa-documentation: MatrixUnit.md、MVMUL.md、Dst.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/TensixCoprocessor/MatrixUnit.md — 官方文档 — Tier 1
9. Tenstorrent — tt-isa-documentation: MOPExpander.md、REPLAY.md、MOP.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/TensixCoprocessor/MOPExpander.md — 官方文档 — Tier 1
10. Tenstorrent — tt-isa-documentation: SyncUnit.md、SEMWAIT.md、SEMPOST.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/TensixCoprocessor/SyncUnit.md — 官方文档 — Tier 1
11. Tenstorrent — tt-isa-documentation: BlackholeA0/TensixTile/BabyRISCV/PushTensixInstruction.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/TensixTile/BabyRISCV/PushTensixInstruction.md — 官方文档 — Tier 1
12. Tenstorrent — tt-isa-documentation: WormholeB0/TensixTile/BabyRISCV/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/BabyRISCV/README.md — 官方文档 — Tier 1
13. Tenstorrent — tt-isa-documentation: BlackholeA0/NoC/MemoryMap.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/NoC/MemoryMap.md — 官方文档 — Tier 1
14. Tenstorrent — tt-isa-documentation: BlackholeA0/NoC 下的 README.md、Atomics.md、Coordinates.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/NoC/README.md — 官方文档 — Tier 1
15. Tenstorrent — tt-isa-documentation: WormholeB0/README.md 及两代的 EthernetTile/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/README.md — 官方文档 — Tier 1
16. Tenstorrent — tt-metal: circular_buffer_constants.h、circular_buffer_init.h — https://github.com/tenstorrent/tt-metal/blob/main/tt_metal/hw/inc/api/circular_buffer_constants.h — 官方代码 — Tier 1
17. Tenstorrent — TT-Metalium: Memory from a kernel developer's perspective — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/advanced_topics/memory_for_kernel_developers.html — 官方文档 — Tier 1
18. Tenstorrent — TT-Metalium: Compute Engines and Data Flow within Tensix — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/advanced_topics/compute_engines_and_dataflow_within_tensix.html — 官方文档 — Tier 1
19. Tenstorrent — TT-Metalium: Device 2.0 Data Movement API Migration Guide — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/apis/kernel_apis/data_movement/device_api_migration_guide.html — 官方文档 — Tier 1
20. Tenstorrent — TT-Metalium: Lab 3, Multicast for Improved Data Reuse — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/labs/matmul/lab3/lab3.html — 官方文档 — Tier 1
21. Tenstorrent — TT-Metalium: Lab 1, Single Core Matrix Multiplication — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/labs/matmul/lab1/lab1.html — 官方文档 — Tier 1
22. Tenstorrent — TT-Metalium: DRAM Loopback example — https://docs.tenstorrent.com/tt-metal/latest/tt-metalium/tt_metal/examples/dram_loopback.html — 官方文档 — Tier 1
23. Tenstorrent — tt-metal tech report: TT-Fabric Architecture — https://github.com/tenstorrent/tt-metal/blob/main/tech_reports/TT-Fabric/TT-Fabric-Architecture.md — 官方文档 — Tier 1
24. Tenstorrent — Building with Tenstorrent Software — https://docs.tenstorrent.com/getting-started/tt-software-stack.html — 官方文档 — Tier 1
25. Tenstorrent — Documentation home — https://docs.tenstorrent.com/ — 官方文档 — Tier 1
26. Tenstorrent — Planet Tenstorrent release feed — https://docs.tenstorrent.com/tt-awesome/planet/ — 官方发布摘要 — Tier 1
27. Tenstorrent — TT Developer Toolkit extension changelog — https://open-vsx.org/extension/Tenstorrent/tt-vscode-toolkit/changes — 第三方索引上的官方更新日志 — Tier 3
28. tenstorrent/tt-metal — issue #8986, Update Blackhole core descriptor to specify correct compute grid & dispatch cores — https://github.com/tenstorrent/tt-metal/issues/8986 — 官方仓库问题单 — Tier 1
29. tenstorrent/tt-metal — issue #15310, circular buffer OOM — https://github.com/tenstorrent/tt-metal/issues/15310 — 官方仓库问题单 — Tier 2
30. Tenstorrent — Blackhole & TT-Metalium, Hot Chips 2024 — https://hc2024.hotchips.org/assets/program/conference/day1/88_HC2024.Tenstorrent.Jasmina.Davor.v7.pdf — 会议幻灯片（仅摘要） — Tier 2
31. EPCC, University of Edinburgh — Exploring Fast Fourier Transforms on the Tenstorrent Wormhole, ISC 2025；arXiv 2506.15437 — https://arxiv.org/html/2506.15437v1 — 会议论文 — Tier 2
32. Moreh — Moreh-Tenstorrent AI Data Center Solution System Architecture — https://moreh.io/assets/moreh-tenstorrent-ai-data-center-solution-system-architecture-251118.pdf — 合作方文档（仅摘要） — Tier 2
33. Tenstorrent — Cards — https://tenstorrent.com/hardware/cards — 官方产品页 — Tier 1
34. GPU.NET 博客 — Inside the Tenstorrent Chips: Grayskull, Wormhole, Blackhole, and Galaxy — https://blog.gpu.net/posts/2026/june/new-blog-june11/ — 第三方博客 — Tier 3
35. Tenstorrent — Wormhole PCIe Cards — https://docs.tenstorrent.com/aibs/wormhole/index.html — 官方规格页 — Tier 1
36. Tenstorrent — Galaxy reaches industry-leading 5300 t/s/u decode speed on gpt-oss-120b — https://tenstorrent.com/newsroom/tenstorrents-galaxy-blackhole-gpt-oss-12 — 厂商新闻稿 — Tier 1（描述）/ 自测数据
37. arXiv 2611.02975 — Introducing Cluster Efficiency to LLM Serving: Pooling Economical Accelerators over Fast Interconnects — https://arxiv.org/html/2611.02975v1 — 预印本，一位作者为 Tenstorrent 员工 — Tier 1
38. arXiv 2611.04740 — A RISC-V Simulator for the Tenstorrent Tensix Architecture — https://arxiv.org/html/2611.04740 — 预印本 — Tier 2
39. arXiv 2605.07599 — Stencil Computations on Tenstorrent Wormhole — https://arxiv.org/html/2605.07599v1 — 预印本 — Tier 2
40. Tenstorrent — Wormhole Series Part 3: NoC propagation delay — https://tenstorrent.com/zh/newsroom/community-highlight-tenstorrent-wormhole-series-part-3-noc-propagation-delay — 官方社区文章 — Tier 2
41. Tenstorrent — HPCAsia 2025 slides — http://riscv.epcc.ed.ac.uk/assets/files/hpcasia25/Tenstorrent.pdf — 会议幻灯片（仅摘要） — Tier 2
42. SemiAnalysis — Tenstorrent Wormhole Analysis — https://newsletter.semianalysis.com/p/tenstorrent-wormhole-analysis-a-scale — 分析文章（仅摘要） — Tier 2
43. Corsix — Tenstorrent Wormhole Series Part 1: Physicalities — https://www.corsix.org/content/tt-wh-part1 — 个人技术文章 — Tier 2
44. tt-isa-documentation — issue #41, Document Blackhole DRAM tile address space layout — https://github.com/tenstorrent/tt-isa-documentation/issues/41 — 官方仓库问题单 — Tier 2
45. r/LocalLLaMA — Tenstorrent Blackhole Cards — https://www.reddit.com/r/LocalLLaMA/comments/1lpep3m/tenstorrent_blackhole_cards/ — 论坛 — Tier 3
46. Hacker News — Tenstorrent Launches Blackhole Developer Products — https://news.ycombinator.com/item?id=43573310 — 论坛 — Tier 3
47. r/RISCV — Tenstorrent Blackhole cards available — https://www.reddit.com/r/RISCV/comments/1jqrjjd/tenstorrent_blackhole_cards_available/ — 论坛 — Tier 3
48. Terapines — Tenstorrent 数据流芯片 Grayskull 和 Wormhole 解析 — https://www.terapines.com/articles/2024/06/05/Tenstorrent-%E6%95%B0%E6%8D%AE%E6%B5%81%E8%8A%AF%E7%89%87-Grayskull-%E5%92%8C-Wormhole-%E8%A7%A3%E6%9E%90 — 第三方中文分析 — Tier 3
49. Anuraag — Tenstorrent Blackhole architecture guide — https://anuraagw.me/blog/blackhole-architecture — 个人博客（仅摘要） — Tier 3
50. Tenstorrent — tt-isa-documentation: BlackholeA0/README.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/BlackholeA0/README.md — 官方文档 — Tier 1
51. changh95 — tt-metal-eth-dispatch.patch — https://huggingface.co/changh95/vggt-1b-p150/blob/main/patches/tt-metal-eth-dispatch.patch — 第三方补丁（仅摘要） — Tier 3
52. Tenstorrent — tt-isa-documentation: WormholeB0/TensixTile/TensixCoprocessor/RWCs.md — https://github.com/tenstorrent/tt-isa-documentation/blob/main/WormholeB0/TensixTile/TensixCoprocessor/RWCs.md — 官方文档 — Tier 1

## 十、来源摘录

- 来源 2："Each Tensix tile has 1464 KiB (Wormhole) or 1536 KiB (Blackhole) of scratchpad RAM. This RAM is called 'L1', but this is somewhat of a misnomer ... this is plain RAM."
- 来源 2："Baby RISCV store bandwidth: one 32-bit write every five cycles."；"RISC-V cores are strongly encouraged to instruct other clients to access L1 on their behalf."
- 来源 8："The hardware multipliers consume at most 5 bits of SrcA magnitude/mantissa and at most 7 bits of SrcB magnitude/mantissa, so software may wish to execute up to four separate fidelity phases."
- 来源 10："uint4_t Value = 0; uint4_t Max = 15; } Semaphores[8];"；"SEMWAIT ... Value == 0 or Value >= Max."
- 来源 13："Writing `1` to the low bit indicates that software wishes to initiate a request using the fields of this initiator".
- 来源 20："multicast implicitly assumes that destination memory addresses are the same on all destination cores."；"the hardware guarantees that writes from a single core on one NoC are delivered in program order"
- 来源 16：`NUM_CIRCULAR_BUFFERS = 32`（Wormhole）、`64`（其余）
- 来源 5："Fast dispatch stores command sequences in host memory and allows the device to fetch and execute them independently."；"each device provides two dedicated command queues"
- 来源 37："86 GB/s per chip is about a fifth of the 400 to 500 GB/s its cabled ports could carry."；"the gain comes from pooling over the fast links, not from the chips on their own."
- 来源 50："140x Tensix tile ... current firmware for p100, p150 and p300 boards leaves 120 enabled"
- 来源 52："Matrix Unit (FPU) and Vector Unit (SFPU) instructions use RWCs as auto-incrementing addressing counters"；"an instruction uses two bits (three on Blackhole) to specify an index into an array of pre-configured increments"
- 来源 34："In February 2026, Tenstorrent issued firmware v19.5.0 which reduced the published Tensix core count on the p150 cards from 140 to 120, and SRAM from 210 MB to 180 MB"

## 十一、出处不一致的数字

以下数字在不同来源之间不一致，正文里已分别注明。

| 数字 | 说法一 | 说法二 |
| :--- | :--- | :--- |
| Blackhole Tensix 核数 | 140（整片 tile 数，Hot Chips 幻灯片与 HPCAsia 幻灯片）[30][41] | 120（p150 固件启用数）[4][50] |
| Blackhole SRAM | 210 MB（整片）[37] | 180 MB（启用部分）[4] |
| Blackhole BLOCKFP8 峍值 | 774 TFLOPS（早期）[41] | 664 TFLOPS（现行规格页）[4] |
| Blackhole 以太网 tile | 14（整片）[50] | 12（p150 启用数，p100 为 0）[50] |
| n300 每 ASIC 核数 | 64（官方规格页）[35] | 60（EPCC 的 FFT 报告）[31] |
