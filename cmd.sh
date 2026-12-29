#!/usr/bin/env bash
# hive 各仓库的常用命令速查。每条命令都在对应仓库目录下运行（sbt 的 run/test 以仓库根为工作目录）。
# 生成 FST 波形加 `-- -DemitFst=1`，产物落在该仓库的 sim/。
# 本机提示：Verilator 的 FST writer 需要 lz4 头文件——Linux 装 liblz4-dev；
# macOS 运行前 export CPATH=/opt/homebrew/include LIBRARY_PATH=/opt/homebrew/lib

S=~/.local/opt/sbt-1.10.1/bin/sbt
JVM="-J-Xmx6G"

# ── utils：公共库 ─────────────────────────────────────────────────────────────
(cd ../utils && $S $JVM -batch Test/compile)

# ── queen：冒烟套件 + RTL ─────────────────────────────────────────────────────
(cd ../queen && $S $JVM -batch "testOnly hive.queen.QueenDsaRegIfSpec hive.queen.QueenConfigPathSpec")
(cd ../queen && $S $JVM -batch "runMain hive.queen.QueenElaborate")            # → queen/verilog

# ── workerbee：冒烟套件 + RTL + 带波形的仿真 ─────────────────────────────────
(cd ../workerbee && $S $JVM -batch "testOnly hive.workerbee.WorkerBeeRegIfSpec")
(cd ../workerbee && $S $JVM -batch "runMain hive.workerbee.WorkerBeeElaborate") # → workerbee/verilog
(cd ../workerbee && $S $JVM -batch "testOnly hive.workerbee.WorkerBeeSimCase -- -DemitFst=1")

# ── foragerbee：冒烟套件 + RTL ───────────────────────────────────────────────
(cd ../foragerbee && $S $JVM -batch "testOnly hive.foragerbee.ForagerBeeRegSpec")
(cd ../foragerbee && $S $JVM -batch "runMain hive.foragerbee.ForagerBeeElaborate") # → foragerbee/verilog

# ── llc：冒烟套件 + RTL ──────────────────────────────────────────────────────
(cd ../llc && $S $JVM -batch "testOnly hive.llc.LlcTest")
(cd ../llc && $S $JVM -batch "runMain hive.llc.LlcElaborate")                   # → llc/verilog

# ── loom：冒烟套件 + 示例发射 ────────────────────────────────────────────────
(cd ../loom && $S $JVM -batch "testOnly loom.IrSpec loom.CheckV2Spec")
(cd ../loom && $S $JVM -batch "runMain loom.LoomMain check --config examples/ring_4.json --out /tmp/loom-ring")

# ── hive（本仓库）：跨模块联调环境，解析全部已发布模块 ──────────────────────
$S $JVM -batch Test/compile
