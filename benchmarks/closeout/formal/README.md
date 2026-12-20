# 12 道正式题的真实模型对照

这里记录正式对照（每组每题一次，共 36 次）的运行条件，供核对[结果](../../../docs/evals/results/2026-12-20-formal/README.md)。没有批量启动的默认命令，再次发请求前须单独获得批准。

## 离线复核

用 Python 3.9 及以上版本，在仓库根目录执行。只读取已有记录，不连接 magpie。

```sh
python3 -B benchmarks/closeout/formal/export.py benchmarks/closeout/artifacts/formal-20261220 "$(mktemp -d)/results"
```

[导出程序](export.py) 按冻结顺序读取 36 份样本，逐笔核对 magpie 请求编号、模型、订阅通道、输入、缓存和输出，核对测试数量、失败名单和待测文件内容。之后导出逐组、逐次请求、工具事件、补丁和 summary.json。summary.json 包含各组合计、成对得失和按题重抽样区间。原始目录只留在本机，公开表只保留请求编号摘要。

## 运行条件

1. 沿用[预实验](../pilot/README.md)的隔离方式：新建 `/private/tmp/haocli-formal.*` 工作目录，从 `841d3c2` 离线构建运行包，和私有 JDK、Maven 及依赖缓存一起放在 isolated 下，再用 javac 编译 `Pilot.java`、`PilotRegistry.java`、`OldestFirst.java` 和本目录的 `Formal.java`。模型进程只能连本机 3425 端口，验收进程禁网。
2. [调度脚本](experiment.py) 用种子 20261220 打乱 12 道题，六种组别顺序各用两次，同一题的三组相邻运行，总上限 1,500 万 Token。`dry` 用模拟回复检查 36 组首轮，并写下冻结清单 manifest.json，记录顺序、模型、运行包和九个输入与实验文件的校验值。`start NAME` 每次只发起一组，`judge NAME` 只验收一组。每次启动前都会核对清单未变、预跑齐全、模型可用、之前各组都有验收记录、剩余额度至少还有 35 万，并且目录未用过。失败不重跑。
3. [模型入口](Formal.java) 继承预实验入口，三点不同：按文件、行号和原文同时判断缺陷行是否可见，避免把别处相同的代码算进去；固定前半段里不限行数的读取重新经过产品的大结果处理，只有 C 组开着这一层，所以只有 C 的前缀可能被改写成预览；记录 B 组每次截断替换了几条结果。缺陷行号只用于记录，不会发给模型。
4. 每组结束后先看用量和文件差异，人工检查补丁，再运行 judge。它只把目标文件放进干净源码，加入隐藏用例，在禁网沙箱里离线运行原有测试和隐藏测试。

本轮 01-A 由上一个会话启动，其余 35 组由接手的会话依次执行。两段都使用同一份 manifest.json，导出时再次核对顺序。

## 修复后重跑（2026-12-21）

[结果](../../../docs/evals/results/2026-12-21-rerun/README.md)。复核命令把目录换成 `benchmarks/closeout/artifacts/formal-20261221`，导出时设 `HAOCLI_CLOSEOUT_CAP=10000000`。和上一轮相比有三处不同：

- `HAOCLI_CLOSEOUT_CAP` 指定总上限，这次是 1,000 万。
- `HAOCLI_CLOSEOUT_FREE_C=1` 时，C 组的首次请求大小和初始可见性只记录、不和上一轮的离线重放比对，因为修复本身改变了它们。这个开关写进冻结清单，A、B 组的检查不变。
- 网关记录按“输入加缓存、输出”逐条配对，其他客户端的同期请求另存为 `gateway-foreign.json`。`recheck NAME` 只给已跑完、还没核对的一组补做核对，不调用模型。这项改动是在 07-B 之后加的，修订前的清单另存为 `manifest-1.json`，修订记录在 `manifest-amendments.json`。
