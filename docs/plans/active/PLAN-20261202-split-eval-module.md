---
status: active
---

# PLAN-20261202 把 eval 评测框架拆成独立模块

## 1. 问题与目标

主代码 98,162 行里，`com.haocli.eval`（AgentBench 评测框架）占 34,161 行，对应测试 29,181 行。它不属于终端 Agent 的运行时功能，却和产品代码放在同一个 jar、同一套测试里。

目标：把 eval 拆到独立的 Maven 项目 `haocli-eval/`，主产品不再包含评测代码。**不删除任何功能**，评测能力仍可构建、测试、运行。

这是「把项目代码减半」的第一步。拆完后主代码约 64,000 行（-35%）。第二步（合并重复实现）另行规划，目前没有可安全删除的死代码（未被引用的非 eval 类只有 6 个、588 行）。

## 2. 范围与非目标

范围：

- 移动 `src/main/java/com/haocli/eval`、`src/test/java/com/haocli/eval`、`src/main/resources/benchmark` 到 `haocli-eval/`。
- 移动两个引用 eval 的非 eval 测试：`ToolRegistryWebDependenciesTest`（用 `D4WebMock`）、`TeamExecutionObservationTest`（用 `TeamObservationWire`），包路径不变。
- 根 `pom.xml` 删除 `agentbench-trusted-runner` 的 jar execution、`quick` 里对 eval 的排除、`benchmark` profile；这些迁到 `haocli-eval/pom.xml`。
- 同步文档里的命令（AGENTS.md、README.md、CI、评测 runbook）。

非目标：不改任何类的包名；不改评测逻辑；不跑真实模型评测（AGENTS.md 暂停项）；不改 `benchmarks/` 下用户自己的脚本改动。

## 3. 现状证据

- 非 eval 主代码没有任何类引用 `com.haocli.eval`（grep 为空），依赖是单向的：eval → 核心包。
- eval 引用的核心包：llm、hitl、web、agent、tool、plan、render、mcp、prompt、memory、config、history。
- `src/main/resources/benchmark/` 的 16 个 python 脚本只被 eval 的 `*CaseMaterializer` 读取。
- 根 `pom.xml` 的 shade 会把根 jar 变成含全部依赖的 fat jar；`haocli-eval` 依赖该 jar。

## 4. 方案

不改成多模块聚合（那要把整棵 `src/` 搬进子目录，所有脚本、文档里的路径和 `target/` 位置都会变）。改成**两个独立的 Maven 项目**：

```
haocli/                  根 pom：产品 jar（路径、产物名全部不变）
haocli-eval/pom.xml      依赖 com.haocli:haocli:1.0-SNAPSHOT
```

使用顺序：先在根目录 `mvn install -DskipTests`，再 `cd haocli-eval && mvn test -Pbenchmark`。

产物名变化：`agentbench-runner` jar 由 `haocli-eval/target/haocli-eval-1.0-SNAPSHOT-agentbench-runner.jar` 产出，原来是 `target/haocli-1.0-SNAPSHOT-agentbench-runner.jar`。runbook 里引用旧名的位置要同步。

## 5. 验收

1. 根项目 `mvn install -DskipTests` 通过，`haocli-1.0-SNAPSHOT.jar` 里没有 `com/haocli/eval` 类。
2. `haocli-eval` 里 `mvn package -DskipTests` 通过，产出 `agentbench-runner` jar，且只含 `BenchmarkRelayWorkerMain*`、`BenchmarkToolRegistry*`、`BenchmarkToolProfile*`、`relay/**`。
3. 主项目 `mvn test -Pquick -DskipTests=false` 通过（用户自己跑）。
4. `haocli-eval` 的测试结果与拆分前一致：拆分前有一批已知失败，比较失败名单，不新增失败。
5. 主代码行数 ≤ 64,100，且 eval 行数之和等于拆分前的 34,161。

## 6. 回滚

一次提交内完成；回滚即 `git revert`。文件只做 `git mv`，不改内容（仅修改上述 pom 与文档）。

## 7. 验证记录（2026-12-02，构建副本）

- 根项目 `mvn install -DskipTests` 通过；`haocli-1.0-SNAPSHOT.jar` 中 `com/haocli/eval` 与 `benchmark/` 资源均为 0 个。
- `haocli-eval` `mvn package -DskipTests` 通过；`agentbench-runner` jar 只含 `com/haocli/eval/benchmark` 与 `relay` 两个包路径。
- 行数：主代码 98,162 → 64,001；eval 34,161（与拆分前一致）。
- 评测测试对比（`-Pbenchmark`）：拆分前 1177 个、206 失败、15 报错；拆分后 1202 个（含搬来的 2 个测试类）、203 失败、17 报错。失败名单有 2 个互换，单独重跑 4 个相关类两次，失败集合每次不同（`TeamRelayEvidenceTest` 一次失败一次通过），属于原有不稳定，不是拆分引入。
- 未做：根项目 `mvn test -Pquick -DskipTests=false` 全量回归（由用户本地运行）。
- 已知遗留：`benchmarks/haocli-native-agentbench-v0.1/` 下的 RUNBOOK 仍写旧产物路径 `target/haocli-1.0-SNAPSHOT-agentbench-runner.jar` 和在根目录跑 `-Dtest=com.haocli.eval...`；这些是历史评测记录，未改，按本计划 §4 的新路径执行。

## 8. 修订记录

- 2026-12-02 初稿。
