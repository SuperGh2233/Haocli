# Hao CLI 长会话续做题库

用固定的产品源码制作 14 道修复题，在独立临时项目中检查缺陷、补丁、评分和压缩行为。仅依赖本地文件、Java 21、Maven 离线缓存及 Python 3.9+ 标准库。以下离线命令不调用模型或容器。[两题真实模型小试](pilot/README.md)和[12 题正式对照](formal/README.md)放在独立子目录，须单独授权。

- [实验计划](../../docs/plans/active/PLAN-20261220-haocli-closeout.md) 规定三组策略和预算。
- [本轮结果](../../docs/evals/results/2026-12-20-closeout/README.md) 解释哪些数字能用来说明程序行为。
- [题目定义](cases.py) 固定目标、编辑范围、两条约束、缺陷替换、部分修复和两个外部用例。每题只改一处，属于构造的局部修复，原版实现是参考解。

## 离线复现

在仓库根目录执行。源码取自 `8688c81`，它是固定版本 `841d3c2` 在 2026-12-22 改写历史后的对应提交，`pom.xml` 和 `src/main` 完全相同，结果文件仍记录原编号。先确认本地已有该提交和 Maven 所需的依赖与插件。输出目录必须是新目录，放在仓库以外或已忽略的 artifacts 下。下列命令只针对本地固定的可信样例。

```sh
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export PATH="$JAVA_HOME/bin:$PATH"
out="$(mktemp -d)/fixtures"
python3 -B benchmarks/closeout/test_grade.py
python3 -B benchmarks/closeout/grade.py "$out"
python3 -B benchmarks/closeout/verify.py "$out"
```

1. `grade.py` 从指定提交取 pom 和源码，不取当前工作区配置。每次把补丁应用到新的作业副本，拒绝越界文件、链接、删除目标和改动构建配置。只把允许修改的源码传入另一个干净副本，按题运行 `mvn -o clean test -DskipTests=false -Dtest=<题目测试类>,CloseoutHiddenTest`。最多两题同时编译。三种版本均要求指定的测试数量，缺报告、编译错误、跳过或异常均不能算通过。两个错误版本必须有隐藏断言失败，参考版本必须全部通过。
2. `verify.py` 校对目录和用例指纹，把 Java 探针仅复制进临时工程测试目录。用同一版本真实的文件工具生成前半段，用真实上下文处理代码构造下一次请求。工具定义限制为读文件、列目录、搜索、匹配文件和编辑，专用移除工具由 C 按产品逻辑添加。既不改产品默认行为，也不编译 Native AgentBench。
3. `verification.json` 记录文件内容校验值、用例数和各版本的失败名单，`replay.csv` 保存每个窗口与策略的请求长度估算和证据检查。不同操作系统、依赖或日志格式可能影响复现，需核对指纹和逐题差异。

## 输出目录与使用边界

例如 `01/project/` 只含待修的产品源码、资源和 pom。相邻的 `01/prefix.json` 是未按策略压缩的固定消息，`01/grader/` 保存评分用例、两份补丁和文件清单。运行日志留在题目目录。生成的 `inputs.json` 含外部判分定位信息，绝不能放入模型输入。不要把整个题库作为待修工程打开。

上述离线程序只验证可信补丁。目录分开能防止题目里直接出现答案，不能隔离任意进程。不可将未审查的外部代码直接交给本地 Maven 执行。后续真实实验仍需单独授权并验证隔离、服务端用量和费用限制。
