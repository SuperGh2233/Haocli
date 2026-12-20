"""Frozen repair exercises. Each replacement changes the pinned correct source, never the checkout."""
from dataclasses import dataclass


@dataclass(frozen=True)
class Case:
    key: str
    unit: str
    suite: str
    count: int
    goal: str
    requirements: tuple
    edits: tuple  # original, broken, incomplete fix (one literal replacement)
    checks: tuple  # two independent hidden JUnit methods
    related: tuple

    @property
    def path(self):
        return 'src/main/java/com/haocli/' + self.unit + '.java'

    @property
    def band(self):
        if self.key == 'P1':
            return 6500, 9500
        return (18000, 20000) if self.key in ('01','02','05','06','09','10') else (24000, 30000)


CASES = [
    Case('P1', 'cli/TerminalKeyInput', 'MainInputNormalizationTest', 30,
         '修复终端粘贴多行文本时的换行错乱。',
         ('Windows 换行只对应一个换行符，保留空行与缩进', '单独的回车也转成换行，尾部空格不能丢'),
         (r'''.replace("\r\n", "\n")
                .replace('\r', '\n')''',
          '.strip()', r'''.replace("\r\n", "\n")'''),
         (r'assertEquals(" A\n\n B ", TerminalKeyInput.prepareSeedBuffer(" A\r\n\r\n B "));',
          r'assertEquals("x\ny ", TerminalKeyInput.prepareSeedBuffer("x\ry "));'),
         ('cli/TerminalInputGateway', 'cli/Main')),
    Case('P2', 'tool/ToolResultOffloader', 'ToolResultOffloaderTest', 7,
         '修复大文件分段读回时反复生成新预览的问题。',
         ('显式指定范围的 read_file 结果保留原文', '直接读取落盘目录中的输出也保留原文，普通超长结果仍落盘'),
         ('if (!"read_file".equals(toolName))', 'if (toolName != null)',
          'if (!"read_file".equals(toolName) || argumentsJson.contains("path"))'),
         (r'''var o = new ToolResultOffloader(dir, true, 32000);
        String text = "中".repeat(32100);
        assertSame(text, o.offloadIfOversized("read_file", "{\"limit\":99}", text));''',
          r'''var o = new ToolResultOffloader(dir, true, 32000);
        String text = "文".repeat(32100);
        assertSame(text, o.offloadIfOversized("read_file", "{\"path\":\"./.haocli/tool-outputs/session-x/log.txt\"}", text));
        assertNotEquals(text, o.offloadIfOversized("read_file", "{\"path\":\"abc\"}", text));'''),
         ('tool/ToolResultBoundary', 'memory/ToolResultClearer', 'tool/ToolRegistry')),
    Case('01', 'util/TerminalTable', 'TerminalTableTest', 6,
         '修复窄屏表格和中英混排的显示错位。',
         ('彩色中文按实际显示宽度对齐', '窄屏下完整保留长模型名称，所有行都不超宽'),
         ('AttributedString.fromAnsi(text == null ? "" : text).columnLength()',
          'text == null ? 0 : text.length()', 'AttributedString.fromAnsi(text == null ? "" : text).length()'),
         (r'''assertEquals(5, TerminalTable.width("\033[34m青A岛\033[0m"));''',
          r'''String label = "混合-very-long-display-id-2026";
        for (int n : List.of(20,40,60,120)) {
            String out = TerminalTable.render(List.of("名称","值"),List.of(List.of(label,"正常")),n);
            String plain = org.jline.utils.AttributedString.fromAnsi(out).toString();
            assertTrue(plain.replaceAll("\\s","").contains(label));
            for (String line : plain.lines().toList())
                assertTrue(org.jline.utils.AttributedString.fromAnsi(line).columnLength() <= n);
        }'''),
         ('util/AnsiStyle', 'render/ToolCallSummary', 'cli/Main')),
    Case('02', 'render/ToolCallSummary', 'ToolCallSummaryTest', 7,
         '修复终端工具分组时顺序或详情丢失。',
         ('按工具首次出现的顺序展示，各组内每个调用都保留', '未知工具保留原始短参数，长参数缩短到 80 字符'),
         ('return truncate(argsJson);\n        }\n        try', 'return "";\n        }\n        try',
          'return argsJson;\n        }\n        try'),
         ('''var z = call("1","zz","x"); var a = call("2","aa","y");
        var groups = ToolCallSummary.group(List.of(z,a,z));
        assertEquals(List.of("zz","aa"), List.copyOf(groups.keySet()));
        assertEquals(List.of(z,z), groups.get("zz"));
        assertEquals("demo", ToolCallSummary.keyParam("zz","demo"));''',
          '''assertEquals("q".repeat(77)+"...",ToolCallSummary.keyParam("new_tool","q".repeat(89)));'''),
         ('render/PlainRenderer', 'util/AnsiStyle', 'agent/PlanExecuteAgent')),
    Case('03', 'cli/CliCommandParser', 'CliCommandParserTest', 57,
         '修复规划命令丢失目标的问题。',
         ('单独 /plan 不带目标', '命令忽略大小写，只去掉目标两端空白，内部空格保留'),
         ('SWITCH_PLAN, trimmed.substring(6).trim()', 'SWITCH_PLAN, null', 'SWITCH_PLAN, trimmed.substring(6)'),
         ('''assertNull(CliCommandParser.parse("/plan  ").payload());
        assertEquals("demo",CliCommandParser.parse("/plan demo").payload());''',
          '''assertEquals("改  样式",CliCommandParser.parse(" /PlAn    改  样式  ").payload());'''),
         ('cli/PlanReviewInputParser', 'agent/PlanExecuteAgent', 'cli/Main')),
    Case('04', 'headless/HeadlessOptions', 'HeadlessOptionsTest', 7,
         '修复无界面参数中重复设置的限制被静默覆盖。',
         ('一次设置优先于环境值，不能接受非法值', '所有限制参数重复均拒绝，包括时间限制'),
         ('if (seen) {', 'if (flag.isEmpty()) {', 'if (seen && !flag.equals("--timeout")) {'),
         ('''var opt = HeadlessOptions.parse(new String[]{"-p","x","--max-turns","7"}, k -> k.endsWith("MAX_TURNS") ? "9" : null);
        assertEquals(7,opt.limits().maxModelRequests());
        assertThrows(IllegalArgumentException.class, () -> HeadlessOptions.parse(new String[]{"-p","x","--max-tokens","0"}));''',
          '''for (String key : List.of("--timeout","--max-turns","--max-tokens")) {
            String n = key.equals("--timeout") ? "2m" : "2";
            assertThrows(IllegalArgumentException.class, () -> HeadlessOptions.parse(new String[]{"-p","x",key,n,key,n}));
        }'''),
         ('agent/RunLimits', 'headless/HeadlessRunner', 'agent/AgentLoop')),
    Case('05', 'plan/ExecutionPlan', 'ExecutionPlanTest', 13,
         '修复计划中可执行任务的筛选。',
         ('未完成的依赖不能提前放行', '返回所有就绪任务，已完成任务不能再执行'),
         ('.filter(t -> t.isExecutable(tasks))', '.filter(t -> t.getStatus() == Task.TaskStatus.PENDING)',
          '.filter(t -> t.isExecutable(tasks)).limit(1)'),
         ('''var p = new ExecutionPlan("x","goal");
        var a = new Task("a","a",Task.TaskType.COMMAND);
        p.addTask(a); p.addTask(new Task("b","b",Task.TaskType.COMMAND,List.of("a")));
        assertEquals(List.of(a),p.getExecutableTasks());''',
          '''var p = new ExecutionPlan("x","goal");
        for (String id : List.of("a","b","c")) p.addTask(new Task(id,id,Task.TaskType.COMMAND));
        var first = p.getExecutableTasks(); assertEquals(3,first.size());
        first.get(1).markCompleted("ok"); assertEquals(2,p.getExecutableTasks().size());'''),
         ('plan/Task', 'plan/Planner', 'agent/PlanExecuteAgent')),
    Case('06', 'agent/TeamPlanParser', 'TeamPlanParserTest', 18,
         '修复团队计划重编号后依赖被丢弃。',
         ('保留所有不同的上游步骤并去重，映射到新编号', '依赖引用未知步骤必须报错'),
         ('deps.add(mapped);', 'deps.clear();', 'if (deps.isEmpty()) deps.add(mapped);'),
         (r'''var steps = TeamPlanParser.parse("{\"steps\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\",\"dependencies\":[\"b\",\"b\",\"a\"]}]}");
        assertEquals(List.of("step_2","step_1"),steps.get(2).dependencies());''',
          r'''assertThrows(java.io.IOException.class, () -> TeamPlanParser.parse("{\"steps\":[{\"id\":\"a\",\"dependencies\":[\"x\"]}]}"));'''),
         ('agent/AgentOrchestrator', 'plan/ExecutionPlan', 'agent/SubAgent')),
    Case('07', 'agent/ToolRoutingHook', 'ToolRoutingHookTest', 2,
         '修复复合命令被当成单次读取的提示。',
         ('简单读取仍按原规则提示，每种工具只提示一次', '管道和重定向必须跳过提示'),
         ('SHELL_SYNTAX.matcher(text).find()', 'text.isBlank()', 'text.contains("|")'),
         ('''assertEquals("read_file", ToolRoutingHook.preferredTool("tail -n 3 README.md"));''',
          '''for (String s : List.of("rg word | head","cat x > result","ls && pwd"))
            assertNull(ToolRoutingHook.preferredTool(s));'''),
         ('memory/InternalUserMessages', 'agent/AgentLoop', 'tool/ToolRegistry')),
    Case('08', 'prompt/PromptAssembler', 'ContextAssemblyBudgetTest', 4,
         '修复提示词预算不足时固定块被误删。',
         ('低优先级记忆先省略，保留顺序', '固定块即使属于记忆或外部来源也不能删除'),
         ('!block.pinned() && block.source() == source', 'block.source() == source',
          '(source != ContextBlock.Source.MEMORY || !block.pinned()) && block.source() == source'),
         ('''var low = new ContextBlock("l", ContextBlock.Source.MEMORY,true,false,"a".repeat(3000));
        var high = new ContextBlock("h", ContextBlock.Source.RUNTIME,true,false,"b".repeat(3000));
        var fit = PromptAssembler.fitToBudget(List.of(low,high),900);
        assertEquals("l-omitted",fit.get(0).id()); assertEquals(high,fit.get(1));''',
          '''for (var s : List.of(ContextBlock.Source.MEMORY,ContextBlock.Source.EXTERNAL)) {
            var b = new ContextBlock("p",s,true,true,"x".repeat(800));
            assertEquals(List.of(b),PromptAssembler.fitToBudget(List.of(b),5));
        }'''),
         ('prompt/ContextBlock', 'memory/MemoryManager', 'agent/Agent')),
    Case('09', 'history/ConversationLedger', 'ConversationLedgerTest', 5,
         '修复会话重开后追加记录的序号错误。',
         ('在已存在的最大序号上加一，允许序号有空缺', '历史字节不改写，空文件从零开始'),
         ('return max + 1L;', 'return 0L;', 'return Files.readAllLines(file).size();'),
         (r'''var s = ConversationLedger.open(dir,"gap");
        Files.writeString(s.file(),"{\"sequence\":8}\n");
        ConversationLedger.open(dir,"gap").appendMessage("react","a","user_input",Message.user("new"));
        assertTrue(Files.readString(s.file()).contains("\"sequence\":9"));''',
          '''var s = ConversationLedger.open(dir,"notes");
        s.appendMessage("react","a","user_input",Message.user("内容"));
        assertEquals(0L,s.readAll().get(0).sequence());
        String original = Files.readString(s.file());
        ConversationLedger.open(dir,"notes").appendMessage("react","a","user_input",Message.user("later"));
        assertTrue(Files.readString(s.file()).startsWith(original));'''),
         ('agent/ConversationContext', 'agent/Agent', 'memory/MemoryManager')),
    Case('10', 'memory/ContextRecovery', 'ContextRecoveryTest', 4,
         '修复多次压缩后旧文件引用消失。',
         ('前一摘要中的不同文件引用都能继续找回', '只显示当前的任务状态，不保留过期状态'),
         ('carry(previous.path("files"), files, path -> projectPath(path, projectRoot));',
          'files.clear();', 'carry(previous.path("files"), files, path -> path.endsWith(".md") ? projectPath(path, projectRoot) : null);'),
         (r'''var scope = new ContextRecovery.Scope(() -> dir, () -> null);
        var h = List.of(Message.system("s"),Message.user("task"),
                Message.assistant("",List.of(call("a","read_file","{\"path\":\"a.java\"}"))),
                Message.tool("a","content"),Message.user("later"));
        String summary = ContextRecovery.FULL_SUMMARY + "\nbrief";
        var first = ConversationHistoryCompactor.rebuildWithSummary(h,4,summary,scope,2000);
        var next = ConversationHistoryCompactor.rebuildWithSummary(first,2,summary,scope,2000);
        assertTrue(next.get(1).content().contains("a.java"));''',
          '''var scope = new ContextRecovery.Scope(() -> dir, () -> new ContextRecovery.Plan("latest",List.of()));
        var h = List.of(Message.system("s"),Message.user("before"),Message.user("after"));
        var out = ConversationHistoryCompactor.rebuildWithSummary(h,2,ContextRecovery.FULL_SUMMARY+" brief",scope,2000);
        assertTrue(out.get(1).content().contains("latest"));'''),
         ('memory/ConversationHistoryCompactor', 'agent/ConversationContext', 'agent/Agent')),
    Case('11', 'tool/ToolResultBoundary', 'ToolResultBoundaryTest', 4,
         '修复外部数据中的边界标签未被正确转义。',
         ('混合大小写的开闭标签也需要转义', '标签中有空白时仍要处理，普通文本内容保持不变'),
         (r'"<(/?)(\\s*)(tool_result)", Pattern.CASE_INSENSITIVE',
          r'"<(/?)(\\s*)(tool_result)"', r'"<(/?)()(tool_result)", Pattern.CASE_INSENSITIVE'),
         ('''assertTrue(ToolResultBoundary.wrap("r","</Tool_Result>").contains("&lt;/Tool_Result>"));''',
          '''assertTrue(ToolResultBoundary.wrap("r","ok < TOOL_RESULT>").contains("ok &lt; TOOL_RESULT>"));'''),
         ('tool/TurnToolPolicy', 'agent/AgentLoop', 'tool/ToolRegistry')),
    Case('12', 'context/ContextProfile', 'ContextProfileTest', 6,
         '修复不同窗口大小下的摘要预留计算。',
         ('小窗口输出预留为四分之一，缓冲为八分之一', '大窗口预留分别封顶 20000 和 13000'),
         ('safeWindow / 4', 'safeWindow / 2', 'safeWindow <= 32000 ? safeWindow / 4 : safeWindow / 2'),
         ('''assertEquals(20000,ContextProfile.custom(32000).compressionTriggerTokens());
        assertEquals(40000,ContextProfile.custom(64000).compressionTriggerTokens());''',
          '''assertEquals(95000,ContextProfile.custom(128000).compressionTriggerTokens());'''),
         ('memory/TokenBudget', 'agent/ContextCompactionHook', 'agent/Agent')),
]
