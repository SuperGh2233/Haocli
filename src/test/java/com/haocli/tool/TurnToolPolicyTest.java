package com.haocli.tool;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.haocli.llm.LlmClient;
import com.haocli.tool.ToolRegistry.ToolExecutionResult;
import com.haocli.tool.ToolRegistry.ToolInvocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TurnToolPolicyTest {
    @Test
    void steeringOnlyTightensAndForkInheritsWithoutNewUrlAuthority() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("搜索资料 https://original.example/");
        policy.tightenWithUserInput("访问 https://new.example/，记住我的喜好，连接浏览器");
        RecordingRegistry registry = new RecordingRegistry();
        var denied = policy.execute(registry, List.of(invocation("new", "web_fetch",
                "{\"url\":\"https://new.example/\"}")), policy.expose(definitions()));
        assertFalse(denied.get(0).successful());
        assertTrue(registry.executed.isEmpty());
        for (String constraint : List.of("不要联网", "只用本地资料", "no web")) {
            TurnToolPolicy root = TurnToolPolicy.fromUserInput("搜索资料 https://original.example/");
            root.tightenWithUserInput(constraint);
            root.tightenWithUserInput("现在可以联网了 https://new.example/");
            TurnToolPolicy child = root.forkWithTrustedUrls(List.of());
            var exposure = child.expose(definitions());
            assertFalse(exposure.allowedNames().contains("web_search"));
            assertFalse(exposure.allowedNames().contains("web_fetch"));
            var results = child.execute(registry, List.of(
                    invocation("search", "web_search", "{\"query\":\"x\"}"),
                    invocation("fetch", "web_fetch", "{\"url\":\"https://original.example/\"}"),
                    invocation("cmd", "execute_command", "{\"command\":\"curl https://original.example/\"}")), exposure);
            assertTrue(results.stream().noneMatch(ToolExecutionResult::successful));
            assertTrue(registry.executed.isEmpty());
        }
    }

    private static final String INCIDENT_TITLE =
            "阿里员工：作为一名合格的375员工，老板在的时候9点走，老板不在的时候6点半走，老板9点前走了那就跟着走（附Agent面试题）";
    private static final String HALLUCINATED_URL =
            "https://mp.weixin.qq.com/s/X1kQ_5tHZgO-zJfQrN1z2g";

    @Test
    void aBareTitleCannotMakeAGuessedUrlFetchable() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(INCIDENT_TITLE);
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}"),
                invocation("file", "read_file", "{\"path\":\"README.md\"}")), exposure);

        assertFalse(exposure.allowedNames().contains("web_fetch"));
        assertTrue(policy.visibleToolCalls(registry, List.of(
                toolCall("fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), exposure).isEmpty());
        assertEquals(List.of("read_file"), registry.executed.stream().map(ToolInvocation::name).toList());
        assertTrue(results.get(0).result().contains("[UNGROUNDED_URL]"), results.get(0).result());
    }

    @Test
    void headlinesNeverLoseLocalToolsOrGainUngroundedFetch() {
        // 标题再像命令也不会放开抓取：没有可信 URL 时 web_fetch 始终不能用
        List<String> headlines = List.of(
                "打开 Agent 世界的大门：从 Tool Calling 到 MCP",
                "搜索改变编程的方式：AI Agent 实战",
                "最新 Agent 面试题 50 道（2026版）",
                "DeepSeek V4 发布：百万上下文真的有用吗？（附面试题）",
                "DeepSeek V4 发布：百万上下文真的有用吗？");

        for (String headline : headlines) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(headline).expose(definitions());
            assertTrue(exposure.allowedNames().contains("read_file"), headline);
            assertTrue(exposure.allowedNames().contains("write_file"), headline);
            assertFalse(exposure.allowedNames().contains("web_fetch"), headline);
        }
    }

    @Test
    void sentencesThatLookLikeTitlesOrTextEditsKeepTheWebTools() {
        // 以前这些话会被当成“一个标题”或“改一段文本”，搜索、装依赖、拉代码都不让做
        for (String input : List.of(
                "登录报错：为什么 token 会过期？",
                "DeepSeek V4 发布：百万上下文真的有用吗？（附面试题）",
                "《Agent 工程实践》",
                "# 第一章 ReAct 循环",
                "把登录页的标题去掉，然后把依赖装上",
                "把这段重复代码删除，再拉一下最新代码",
                "润色这段文案")) {
            TurnToolPolicy policy = TurnToolPolicy.fromUserInput(input);
            RecordingRegistry registry = new RecordingRegistry();

            policy.execute(registry, List.of(
                    invocation("search", "web_search", "{\"query\":\"x\"}"),
                    command("npm install"),
                    command("git pull")), policy.expose(definitions()));

            assertEquals(List.of("web_search", "execute_command", "execute_command"),
                    registry.executed.stream().map(ToolInvocation::name).toList(), input);
        }
    }

    @Test
    void shortRepliesAndPlainTasksKeepCommands() {
        for (String task : List.of(
                "进入 demo 目录，编译并运行 Hello.java",
                "1",
                "是的",
                "继续",
                "把 Hello.java 里的 Hello World 改成 Hello Hao CLI",
                "帮我搜一下《Agent 工程实践》的作者")) {
            assertTrue(TurnToolPolicy.fromUserInput(task).expose(definitions())
                    .allowedNames().contains("execute_command"), task);
        }
    }

    @Test
    void commandsNamingUnknownUrlsAreRefusedWhereNobodyCanApprove() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("看看登录接口为什么报错");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        for (String command : List.of(
                "curl -s https://unknown.example/a",
                "curl localhost:8080/login",
                "git clone https://unknown.example/repo",
                "grep -rn 'https://unknown.example' src")) {
            ToolExecutionResult result = policy.execute(registry, List.of(command(command)), exposure).get(0);

            assertTrue(result.result().contains("[UNGROUNDED_URL]"), command + " -> " + result.result());
            assertEquals(ToolOutput.FailureCode.DENY_TURN_POLICY, result.failureCode(), command);
            assertFalse(shown(policy, registry, command), command);
        }
        assertTrue(registry.executed.isEmpty());
    }

    @Test
    void aUserAtTheTerminalIsAskedWithExactlyTheUnknownUrls() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("把 https://given.example/doc 存下来");
        RecordingRegistry registry = new RecordingRegistry();
        registry.approver = ToolRegistry.UrlApprover.USER;

        assertEquals("https://unknown.example/a\nhttps://unknown.example/b", askedAbout(policy, registry,
                "curl https://unknown.example/a https://given.example/doc https://unknown.example/b https://unknown.example/a"));
        assertTrue(askedAbout(policy, registry, "curl localhost:8080/login").contains("没有写明"));
        assertNull(askedAbout(policy, registry, "curl -s https://given.example/doc"), "用户给过的网址不用再问");
        assertNull(askedAbout(policy, registry, "ls -la"));

        // 只有命令能这样问；抓网页和浏览器照旧拒绝
        registry.executed.clear();
        List<ToolExecutionResult> others = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"https://unknown.example/a\"}"),
                invocation("open", "mcp__chrome-devtools__new_page", "{\"url\":\"https://unknown.example/a\"}")),
                policy.expose(definitions()));
        assertTrue(others.stream().allMatch(result -> result.result().contains("[UNGROUNDED_URL]")), others.toString());
        assertTrue(registry.executed.isEmpty());
    }

    @Test
    void commandsDecidedAtLaunchAreNotAskedAbout() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("装好依赖");
        RecordingRegistry registry = new RecordingRegistry();
        registry.approver = ToolRegistry.UrlApprover.LAUNCH_OPTIONS;

        assertNull(askedAbout(policy, registry, "pip install --index-url https://mirror.example/simple torch"));
    }

    @Test
    void aGitSuffixDoesNotMakeAGivenRepositoryUnknown() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "参考 https://github.com/ChaoningZhang/MobileSAM 和 https://git.example/a/b.git ，主页是 https://example.com");
        RecordingRegistry registry = new RecordingRegistry();
        registry.approver = ToolRegistry.UrlApprover.USER;

        assertNull(askedAbout(policy, registry, "git clone https://github.com/ChaoningZhang/MobileSAM.git"));
        assertNull(askedAbout(policy, registry, "git clone --depth 1 https://git.example/a/b"));
        for (String other : List.of(
                "https://github.com/ChaoningZhang/Other.git",
                "https://github.com.git/ChaoningZhang/MobileSAM",
                "https://example.com.git",
                "https://github.com/ChaoningZhang/MobileSAM?x=.git")) {
            assertEquals(other, askedAbout(policy, registry, "git clone " + other));
        }
        assertTrue(policy.execute(registry, List.of(invocation("fetch", "web_fetch",
                        "{\"url\":\"https://github.com/ChaoningZhang/MobileSAM.git\"}")), policy.expose(definitions()))
                .get(0).result().contains("[UNGROUNDED_URL]"), "放宽只给命令用，抓网页仍要一字不差");
    }

    @Test
    void askingWhetherCurlIsInstalledIsNotAWebCall() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("看看环境里有什么");
        RecordingRegistry registry = new RecordingRegistry();
        registry.approver = ToolRegistry.UrlApprover.USER;

        // 写法取自真实运行记录
        for (String lookup : List.of(
                "which gcc g++ make curl wget tar xz 2>&1; echo ---; gcc --version 2>&1 | head -3",
                "pwd && ls -la && which python3 curl",
                "command -v curl || echo NO_CURL; command -v wget || echo NO_WGET",
                "command -v curl >/dev/null 2>&1 && echo yes",
                "cat /etc/os-release\nwhich apt-get dpkg-deb curl wget 2>/dev/null\nls /opt",
                "type curl; whereis wget")) {
            assertNull(askedAbout(policy, registry, lookup), lookup);
        }
        assertFalse(policy.hasConsumedExternalContent(), "没读过外部内容，不影响写长期记忆");

        for (String realCall : List.of(
                "which curl; curl unknown.example/x",
                "which curl\ncurl unknown.example/x",
                "which curl && wget unknown.example/x",
                "which curl & curl unknown.example/x",
                "$(which curl ) unknown.example/x",
                "which curl | xargs -I{} {} unknown.example/x",
                "which curl 2>&1 | xargs -I{} {} unknown.example/x",
                "which curl > tool.txt; sh -c \"$(cat tool.txt) unknown.example/x\"")) {
            assertNotNull(askedAbout(policy, registry, realCall), realCall);
        }
    }

    @Test
    void noWebRefusesNetworkCommandsWhoeverCouldApprove() {
        for (ToolRegistry.UrlApprover approver : ToolRegistry.UrlApprover.values()) {
            TurnToolPolicy policy = TurnToolPolicy.fromUserInput("不要联网，先看代码");
            RecordingRegistry registry = new RecordingRegistry();
            registry.approver = approver;

            List<ToolExecutionResult> results = policy.execute(registry, List.of(
                    command("curl https://unknown.example/a"), command("npm install"), command("git pull")),
                    policy.expose(definitions()));

            assertTrue(results.stream().allMatch(result -> result.result().contains("[WEB_FORBIDDEN]")),
                    approver + " " + results);
            assertTrue(registry.executed.isEmpty());
        }
    }

    @Test
    void explicitSearchCanGroundOnlyTheExactUrlForTheNextIteration() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "1. 目标文章\n   https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        assertTrue(firstExposure.allowedNames().contains("web_search"));
        assertFalse(firstExposure.allowedNames().contains("web_fetch"));

        List<ToolExecutionResult> searchResults = policy.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"目标文章\"}")), firstExposure);
        assertEquals(1, searchResults.size());
        assertEquals(1, registry.executed.size());

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.allowedNames().contains("web_fetch"));

        List<ToolExecutionResult> allowedFetch = policy.execute(registry, List.of(
                invocation("fetch-ok", "web_fetch", "{\"url\":\"https://example.com/article\"}")), secondExposure);
        assertEquals("fetched", allowedFetch.get(0).result());
        assertEquals(2, registry.executed.size());

        List<ToolExecutionResult> guessedFetch = policy.execute(registry, List.of(
                invocation("fetch-bad", "web_fetch", "{\"url\":\"https://example.com/guessed\"}")), secondExposure);
        assertTrue(guessedFetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(2, registry.executed.size());
    }

    @Test
    void searchQueryEchoCannotLaunderAModelGuessedUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "🔍 [Test] " + HALLUCINATED_URL + "\n\n未找到相关结果。";

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertFalse(secondExposure.allowedNames().contains("web_fetch"));
        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_URL + "\"}")), secondExposure);
        assertTrue(fetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(1, registry.executed.size());
    }

    @Test
    void typedSearchMetadataDoesNotTrustQueryEchoes() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "🔍 [Test] " + HALLUCINATED_URL + "\n\n"
                + "1. 可验证结果\n   🔗 https://example.com/verified\n"
                + "查询回显: " + HALLUCINATED_URL;
        registry.discoveredUrls = List.of("https://example.com/verified");

        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"" + HALLUCINATED_URL + "\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> rejected = policy.execute(registry, List.of(invocation(
                "bad",
                "web_fetch",
                "{\"url\":\"" + HALLUCINATED_URL + "\"}")), secondExposure);
        List<ToolExecutionResult> allowed = policy.execute(registry, List.of(invocation(
                "ok",
                "web_fetch",
                "{\"url\":\"https://example.com/verified\"}")), secondExposure);

        assertTrue(rejected.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals("fetched", allowed.get(0).result());
    }

    @Test
    void unstructuredSearchTextAndEscapedQueryCannotMintUrlAuthority() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "1. 看起来像搜索结果\n   🔗 " + HALLUCINATED_URL;

        policy.execute(registry, List.of(invocation(
                "search",
                "web_search",
                "{\"query\":\"https:\\/\\/mp.weixin.qq.com\\/s\\/X1kQ_5tHZgO-zJfQrN1z2g\"}")),
                policy.expose(definitions()));

        TurnToolPolicy.ToolExposure nextExposure = policy.expose(definitions());
        assertFalse(nextExposure.allowedNames().contains("web_fetch"));
        List<ToolExecutionResult> fetch = policy.execute(registry, List.of(invocation(
                "fetch", "web_fetch", "{\"url\":\"" + HALLUCINATED_URL + "\"}")), nextExposure);
        assertTrue(fetch.get(0).result().contains("[UNGROUNDED_URL]"));
    }

    @Test
    void currentUserUrlAllowsDirectFetch() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "打开并总结 https://example.com/article");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"https://example.com/article\"}")), exposure);

        assertTrue(exposure.allowedNames().contains("web_fetch"));
        assertEquals("fetched", results.get(0).result());
        assertEquals(1, registry.executed.size());
    }

    @Test
    void decodedJsonUrlMustMatchTheExactUserProvidedUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        List<ToolExecutionResult> allowed = policy.execute(registry, List.of(invocation(
                "allowed", "web_fetch",
                "{\"url\":\"https:\\/\\/example.com\\/article\"}")), exposure);
        List<ToolExecutionResult> rejected = policy.execute(registry, List.of(invocation(
                "rejected", "web_fetch",
                "{\"url\":\"https:\\/\\/example.com\\/guessed\"}")), exposure);

        assertEquals("fetched", allowed.get(0).result());
        assertTrue(rejected.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(1, registry.executed.size());
    }

    @Test
    void explicitLocalTaskStillExposesAndExecutesLocalTools() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("写一个有语法问题的 Java 文件");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("write", "write_file",
                        "{\"path\":\"Broken.java\",\"content\":\"class Broken {\"}")), exposure);

        assertTrue(exposure.allowedNames().contains("write_file"));
        assertEquals("fetched", results.get(0).result());
        assertEquals(1, registry.executed.size());
    }

    @Test
    void commonChineseCommandsAndQuestionsRemainActionable() {
        List<String> commands = List.of(
                "修复登录 bug",
                "实现用户管理",
                "读取README.md",
                "检查代码",
                "运行测试",
                "生成单元测试",
                "重构 UserService",
                "记住：以后默认中文",
                "今天上海天气怎么样",
                "Spring AI 最新版是哪一版",
                "昨天湖人谁赢了");

        for (String command : commands) {
            assertFalse(TurnToolPolicy.fromUserInput(command)
                    .expose(definitions()).definitions().isEmpty(), command);
        }
    }

    @Test
    void explicitSearchBeforeRewriteIsNotMistakenForLocalOnlyWork() {
        for (String request : List.of(
                "请先搜索最新资料，再改写这个标题",
                "帮我查证后改写这个标题",
                "改写这个标题\n补充要求：请联网搜索最新资料")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertTrue(exposure.allowedNames().contains("web_search"),
                    request + " tools=" + exposure.allowedNames());
        }
    }

    @Test
    void localToolOutputCannotGroundAUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("读取 README.md 并总结");
        RecordingRegistry registry = new RecordingRegistry();
        registry.readResult = "项目文档链接：https://example.com/untrusted";
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        policy.execute(registry, List.of(
                invocation("read", "read_file", "{\"path\":\"README.md\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertFalse(secondExposure.allowedNames().contains("web_fetch"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__new_page"));
    }

    @Test
    void browserCodeReferencesDoNotExposeBrowserCapabilities() {
        for (String request : List.of("修复 browser 模块", "分析 Chrome DevTools MCP")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertTrue(exposure.allowedNames().stream()
                    .noneMatch(name -> name.contains("chrome-devtools")), request);
            assertTrue(exposure.allowedNames().contains("mcp__filesystem__read_file"), request);
        }
    }

    @Test
    void groundedUrlOnlyOpensBrowserNavigationUntilNavigationSucceeds() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        assertTrue(firstExposure.allowedNames().contains("mcp__chrome-devtools__new_page"));
        assertFalse(firstExposure.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(firstExposure.allowedNames().contains("mcp__chrome-devtools__click"));

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__select_page"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__click"));
    }

    @Test
    void genericBrowserRequestWithoutUrlCannotInspectExistingTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("用浏览器看看这个公众号文章");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.allowedNames().contains("web_search"));
        assertTrue(exposure.allowedNames().stream()
                .noneMatch(name -> name.contains("chrome-devtools")));
    }

    @Test
    void browserResultCannotGroundUrlsFromOtherTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并总结 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        registry.browserResult = "# Pages\n1: https://example.com/article [selected]\n"
                + "2: https://private.example/account";
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> unrelatedFetch = policy.execute(registry, List.of(invocation(
                "fetch-private",
                "web_fetch",
                "{\"url\":\"https://private.example/account\"}")), secondExposure);
        assertTrue(unrelatedFetch.get(0).result().contains("[UNGROUNDED_URL]"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(secondExposure.allowedNames().contains("mcp__chrome-devtools__select_page"));
        assertEquals(1, registry.executed.size());
    }

    @Test
    void explicitlyRequestedCurrentTabMayExposeSessionReadTools() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__select_page"));
        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__click"));
    }

    @Test
    void sharedSessionWithoutOwnedPageAllowsExplicitReadsButNotNavigationOrWrites() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "查看当前标签页的内容", true, false).expose(definitions());

        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__select_page"));
        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__click"));
        assertTrue(exposure.allowedNames().contains("browser_disconnect"));
        assertFalse(exposure.allowedNames().contains("browser_connect"));
    }

    @Test
    void sharedSessionUsesNewPageWhenNoAgentOwnedCurrentPageExists() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "打开 https://example.com/article", true, false).expose(definitions());

        assertTrue(exposure.allowedNames().contains("mcp__chrome-devtools__new_page"));
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
    }

    @Test
    void topLevelHistoryAndTabManagementPhrasesAreActionable() {
        TurnToolPolicy.ToolExposure history = TurnToolPolicy.fromUserInput(
                "浏览器后退", true, true).expose(definitions());
        TurnToolPolicy.ToolExposure tabs = TurnToolPolicy.fromUserInput(
                "列出标签页", true, false).expose(definitions());

        assertTrue(history.allowedNames().contains("mcp__chrome-devtools__navigate_page"));
        assertTrue(tabs.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertTrue(tabs.allowedNames().contains("mcp__chrome-devtools__select_page"));
    }

    @Test
    void loginPageReadEnablesBrowserConnectWithoutOpeningOtherTabs() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/private");
        RecordingRegistry registry = new RecordingRegistry();

        TurnToolPolicy.ToolExposure navigationExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/private\"}")), navigationExposure);

        registry.browserResult = "该页面需要登录后才能访问";
        TurnToolPolicy.ToolExposure readExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "snapshot",
                "mcp__chrome-devtools__take_snapshot",
                "{}")), readExposure);

        TurnToolPolicy.ToolExposure loginExposure = policy.expose(definitions());
        assertTrue(loginExposure.allowedNames().contains("browser_connect"));
        assertFalse(loginExposure.allowedNames().contains("mcp__chrome-devtools__list_pages"));
        assertFalse(loginExposure.allowedNames().contains("mcp__chrome-devtools__select_page"));
    }

    @Test
    void policyObservesRawBrowserResultBeforeOversizedOutputIsOffloaded(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/private");
        RecordingRegistry registry = new RecordingRegistry();
        registry.setProjectPath(tempDir.toString());
        registry.setToolResultOffloader(new ToolResultOffloader(tempDir, true, 5_000));
        policy.execute(registry, List.of(invocation(
                "navigate", "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/private\"}")),
                policy.expose(definitions()));

        registry.browserResult = "该页面需要登录后才能访问\n" + "uid=1 generic \"占位节点\"\n".repeat(1_000);
        ToolExecutionResult snapshot = policy.execute(registry, List.of(invocation(
                "snapshot", "mcp__chrome-devtools__take_snapshot", "{}")),
                policy.expose(definitions())).get(0);

        assertTrue(snapshot.result().startsWith("[工具输出过大"), "回灌上下文的是卸载摘要");
        assertTrue(policy.expose(definitions()).allowedNames().contains("browser_connect"),
                "登录态识别必须基于卸载前的原始结果");
    }

    @Test
    void ordinaryPageTextMentioningAfterLoginDoesNotEnableBrowserConnect() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/help");
        RecordingRegistry registry = new RecordingRegistry();
        policy.execute(registry, List.of(invocation(
                "navigate", "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/help\"}")),
                policy.expose(definitions()));
        registry.browserResult = "完成登录后可以在设置页修改头像。";
        policy.execute(registry, List.of(invocation(
                "snapshot", "mcp__chrome-devtools__take_snapshot", "{}")),
                policy.expose(definitions()));

        assertFalse(policy.expose(definitions()).allowedNames().contains("browser_connect"));
    }

    @Test
    void browserHistoryNavigationDoesNotRequireANewUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开 https://example.com/article");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"url\",\"url\":\"https://example.com/article\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        List<ToolExecutionResult> result = policy.execute(registry, List.of(invocation(
                "back",
                "mcp__chrome-devtools__navigate_page",
                "{\"type\":\"back\"}")), secondExposure);

        assertFalse(result.get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(2, registry.executed.size());
    }

    @Test
    void explicitBrowserControlRequestsExposeOnlyRequestedControls() {
        TurnToolPolicy.ToolExposure connect = TurnToolPolicy.fromUserInput("连接 Chrome 浏览器")
                .expose(definitions());
        TurnToolPolicy.ToolExposure disconnect = TurnToolPolicy.fromUserInput("断开 Chrome 浏览器")
                .expose(definitions());
        TurnToolPolicy.ToolExposure status = TurnToolPolicy.fromUserInput("查看浏览器状态")
                .expose(definitions());

        assertTrue(connect.allowedNames().contains("browser_connect"));
        assertFalse(connect.allowedNames().contains("browser_disconnect"));
        assertTrue(disconnect.allowedNames().contains("browser_disconnect"));
        assertTrue(status.allowedNames().contains("browser_status"));
        assertFalse(TurnToolPolicy.fromUserInput("修复登录 bug").expose(definitions())
                .allowedNames().contains("browser_status"));
    }

    @Test
    void chromeUrlNavigationStillRejectsMissingUrl() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        for (String arguments : List.of("{}", "{\"type\":\"url\"}")) {
            List<ToolExecutionResult> result = policy.execute(registry, List.of(invocation(
                    "navigate", "mcp__chrome-devtools__navigate_page", arguments)), exposure);
            assertTrue(result.get(0).result().contains("[UNGROUNDED_URL]"), arguments);
        }
        assertTrue(registry.executed.isEmpty());
    }

    @Test
    void playwrightActualNavigationAndReadAliasesAreClassified() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("打开并分析 https://example.com/app");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure firstExposure = policy.expose(definitions());
        assertTrue(firstExposure.allowedNames().contains("mcp__playwright__browser_navigate"));
        assertFalse(firstExposure.allowedNames().contains("mcp__playwright__browser_snapshot"));

        policy.execute(registry, List.of(invocation(
                "navigate",
                "mcp__playwright__browser_navigate",
                "{\"url\":\"https://example.com/app\"}")), firstExposure);

        TurnToolPolicy.ToolExposure secondExposure = policy.expose(definitions());
        assertTrue(secondExposure.allowedNames().contains("mcp__playwright__browser_navigate_back"));
        assertTrue(secondExposure.allowedNames().contains("mcp__playwright__browser_snapshot"));
        assertTrue(secondExposure.allowedNames().contains("mcp__playwright__browser_find"));
        assertTrue(secondExposure.allowedNames().contains("mcp__playwright__browser_network_request"));

        List<ToolExecutionResult> back = policy.execute(registry, List.of(invocation(
                "back", "mcp__playwright__browser_navigate_back", "{}")), secondExposure);
        assertFalse(back.get(0).result().contains("[UNGROUNDED_URL]"));
    }

    @Test
    void playwrightTabsReadIntentAllowsOnlyListAndSelectActions() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("查看当前标签页的内容");
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());

        assertTrue(exposure.allowedNames().contains("mcp__playwright__browser_tabs"));
        List<ToolExecutionResult> list = policy.execute(registry, List.of(invocation(
                "list", "mcp__playwright__browser_tabs", "{\"action\":\"list\"}")), exposure);
        List<ToolExecutionResult> close = policy.execute(registry, List.of(invocation(
                "close", "mcp__playwright__browser_tabs", "{\"action\":\"close\",\"index\":1}")), exposure);

        assertFalse(list.get(0).result().startsWith("🛡️"));
        assertTrue(close.get(0).result().contains("[TOOL_NOT_ADVERTISED]"));
    }

    @Test
    void selectingAnExplicitSharedTabEnablesReadsButNotWrites() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput("切换到第2个标签页", true, false);
        RecordingRegistry registry = new RecordingRegistry();
        TurnToolPolicy.ToolExposure first = policy.expose(definitions());

        policy.execute(registry, List.of(invocation(
                "select", "mcp__chrome-devtools__select_page", "{\"pageIdx\":2}")), first);

        TurnToolPolicy.ToolExposure second = policy.expose(definitions());
        assertTrue(second.allowedNames().contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(second.allowedNames().contains("mcp__chrome-devtools__click"));
        assertFalse(second.allowedNames().contains("mcp__chrome-devtools__navigate_page"));
    }

    @Test
    void unknownBrowserServerToolStaysHiddenForInteractionIntent() {
        TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(
                "点击当前浏览器页面的登录按钮").expose(definitions());
        assertFalse(exposure.allowedNames().contains("mcp__browser__unknown_mutation"));
    }

    @Test
    void parallelForksDoNotShareDiscoveredUrls() {
        TurnToolPolicy base = TurnToolPolicy.fromUserInput("帮我搜索这个标题的原文");
        TurnToolPolicy firstBranch = base.fork();
        TurnToolPolicy secondBranch = base.fork();
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");

        TurnToolPolicy.ToolExposure firstExposure = firstBranch.expose(definitions());
        firstBranch.execute(registry, List.of(
                invocation("search", "web_search", "{\"query\":\"标题\"}")), firstExposure);

        assertTrue(firstBranch.expose(definitions()).allowedNames().contains("web_fetch"));
        assertFalse(secondBranch.expose(definitions()).allowedNames().contains("web_fetch"));
    }

    @Test
    void siblingBranchesSerializeBrowserUseUntilTheLeaseIsReleased() throws Exception {
        TurnToolPolicy root = TurnToolPolicy.fromUserInput(
                "打开 https://example.com/one 和 https://example.com/two");
        TurnToolPolicy firstBranch = root.fork();
        TurnToolPolicy secondBranch = root.fork();
        BlockingBrowserRegistry registry = new BlockingBrowserRegistry();
        CountDownLatch secondAttempting = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<List<ToolExecutionResult>> first = executor.submit(() -> {
                try {
                    return firstBranch.execute(registry, List.of(invocation(
                            "first",
                            "mcp__chrome-devtools__new_page",
                            "{\"url\":\"https://example.com/one\"}")),
                            firstBranch.expose(definitions()));
                } finally {
                    firstBranch.releaseBrowserLease();
                }
            });
            assertTrue(registry.firstEntered.await(5, TimeUnit.SECONDS));

            Future<List<ToolExecutionResult>> second = executor.submit(() -> {
                secondAttempting.countDown();
                try {
                    return secondBranch.execute(registry, List.of(invocation(
                            "second",
                            "mcp__chrome-devtools__new_page",
                            "{\"url\":\"https://example.com/two\"}")),
                            secondBranch.expose(definitions()));
                } finally {
                    secondBranch.releaseBrowserLease();
                }
            });
            assertTrue(secondAttempting.await(5, TimeUnit.SECONDS));
            assertFalse(registry.secondEntered.await(200, TimeUnit.MILLISECONDS),
                    "第二个分支应等待第一个分支释放浏览器租约");

            registry.releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);

            assertTrue(registry.secondEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, registry.peak.get());
        } finally {
            registry.releaseFirst.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void dependencyMayInheritTypedSearchContextWithoutSharingBrowserState() {
        TurnToolPolicy root = TurnToolPolicy.fromUserInput("帮我搜索并抓取目标文章");
        TurnToolPolicy searchBranch = root.fork();
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");
        searchBranch.execute(registry, List.of(invocation(
                "search", "web_search", "{\"query\":\"目标文章\"}")),
                searchBranch.expose(definitions()));
        searchBranch.execute(registry, List.of(invocation(
                "navigate",
                "mcp__chrome-devtools__new_page",
                "{\"url\":\"https://example.com/article\"}")),
                searchBranch.expose(definitions()));

        TurnToolPolicy dependent = root.forkWithTrustedUrls(
                List.of(searchBranch.trustedUrlContext()));
        TurnToolPolicy sibling = root.fork();

        assertTrue(dependent.expose(definitions()).allowedNames().contains("web_fetch"));
        assertFalse(dependent.expose(definitions()).allowedNames()
                .contains("mcp__chrome-devtools__take_snapshot"));
        assertFalse(sibling.expose(definitions()).allowedNames().contains("web_fetch"));
    }

    @Test
    void inheritedSearchContextCannotOverrideExplicitNoWeb() {
        TurnToolPolicy source = TurnToolPolicy.fromUserInput("帮我搜索目标文章");
        RecordingRegistry registry = new RecordingRegistry();
        registry.searchResult = "结果：https://example.com/article";
        registry.discoveredUrls = List.of("https://example.com/article");
        source.execute(registry, List.of(invocation(
                "search", "web_search", "{\"query\":\"目标文章\"}")), source.expose(definitions()));

        TurnToolPolicy noWeb = TurnToolPolicy.fromUserInput("不需要联网，只根据已有内容")
                .forkWithTrustedUrls(List.of(source.trustedUrlContext()));

        assertFalse(noWeb.expose(definitions()).allowedNames().contains("web_search"));
        assertFalse(noWeb.expose(definitions()).allowedNames().contains("web_fetch"));
    }

    @Test
    void explicitNoWebOverridesAProvidedUrlAndNetworkCommand() {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(
                "不要联网，打开 https://example.com/article");
        TurnToolPolicy.ToolExposure exposure = policy.expose(definitions());
        RecordingRegistry registry = new RecordingRegistry();

        List<ToolExecutionResult> results = policy.execute(registry, List.of(
                invocation("fetch", "web_fetch", "{\"url\":\"https://example.com/article\"}"),
                invocation("curl", "execute_command", "{\"command\":\"curl https://example.com/article\"}")), exposure);

        assertFalse(exposure.allowedNames().contains("web_fetch"));
        assertTrue(registry.executed.isEmpty());
        assertTrue(results.stream().allMatch(result -> result.result().contains("[WEB_FORBIDDEN]")));
    }

    @Test
    void commonNoWebPhrasesHideExternalTools() {
        for (String request : List.of(
                "请勿联网，修复代码",
                "不许联网，检查 README",
                "不需要联网，直接根据已有内容",
                "不必联网，只分析这段文本",
                "仅使用本地资料完成分析",
                "只根据提供的内容改写",
                "不要再联网，分析这段文本",
                "不要使用浏览器，修复代码",
                "请不要再使用浏览器，修复代码",
                "请别用浏览器，检查 README",
                "请仅基于我提供的内容改写",
                "Please don't open the browser; fix the code",
                "Please do not use the browser; fix the code")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertFalse(exposure.allowedNames().contains("web_search"), request);
            assertFalse(exposure.allowedNames().contains("web_fetch"), request);
            assertTrue(exposure.allowedNames().stream()
                    .noneMatch(name -> name.contains("chrome-devtools")), request);
        }
    }

    @Test
    void aNoWebConstraintKeepsLocalToolsAndHidesWebTools() {
        for (String request : List.of("不要联网", "请别用浏览器", "offline only")) {
            TurnToolPolicy.ToolExposure exposure = TurnToolPolicy.fromUserInput(request).expose(definitions());
            assertTrue(exposure.allowedNames().contains("read_file"), request);
            assertFalse(exposure.allowedNames().contains("web_search"), request);
            assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__navigate_page"), request);
        }
    }

    @Test
    void everyToolIsListedWhateverTheUserSays() {
        List<String> expected = names(TurnToolPolicy.fromUserInput("修复登录 bug")
                .listTools(definitions(), new LinkedHashSet<>()));
        assertTrue(expected.containsAll(List.of("read_file", "web_search", "web_fetch", "browser_connect")),
                expected.toString());
        assertTrue(expected.stream().noneMatch(name -> name.startsWith("mcp__chrome-devtools__")),
                "浏览器 MCP 工具说明很长，用到之前不列");

        for (String input : List.of(INCIDENT_TITLE, "不要联网，只看本地代码", "把这段文本翻译成英文",
                "启动报错：端口 8080 被占用，该怎么处理？", "帮我搜索这个标题的原文")) {
            assertEquals(expected, names(TurnToolPolicy.fromUserInput(input)
                    .listTools(definitions(), new LinkedHashSet<>())), input);
        }
    }

    @Test
    void listedToolThatThisTurnMayNotUseIsRefusedWithAReason() {
        LlmClient.Tool search = new LlmClient.Tool("mcp__docs__lookup", "Search docs over HTTP",
                JsonNodeFactory.instance.objectNode());
        RecordingRegistry registry = new RecordingRegistry();

        TurnToolPolicy noWeb = TurnToolPolicy.fromUserInput("不要联网，只看本地代码");
        TurnToolPolicy.ToolExposure exposure = noWeb.expose(noWeb.listTools(List.of(search), new LinkedHashSet<>()));
        assertEquals(List.of(search), exposure.definitions());
        assertFalse(exposure.allowedNames().contains(search.name()));
        String denied = noWeb.execute(registry, List.of(invocation("m", search.name(), "{}")), exposure).get(0).result();
        assertTrue(denied.contains("[TOOL_NOT_ADVERTISED]") && denied.contains("用户要求不联网"), denied);

        TurnToolPolicy plain = TurnToolPolicy.fromUserInput("修复登录 bug");
        TurnToolPolicy.ToolExposure all = plain.expose(plain.listTools(definitions(), new LinkedHashSet<>()));
        String browser = plain.execute(registry, List.of(invocation("b", "browser_connect", "{}")), all).get(0).result();
        assertTrue(browser.contains("[TOOL_NOT_ADVERTISED]") && browser.contains("先用可信网址打开页面"), browser);

        String unlisted = plain.execute(registry, List.of(invocation("u", "mcp__chrome-devtools__click", "{}")), all)
                .get(0).result();
        assertTrue(unlisted.contains("该工具未向本轮模型开放"), unlisted);
        assertTrue(registry.executed.isEmpty());
    }

    @Test
    void browserMcpToolsAreAppendedOnFirstUseAndNeverRemoved() {
        LinkedHashSet<String> listedOnDemand = new LinkedHashSet<>();
        List<String> before = names(TurnToolPolicy.fromUserInput("看看这个项目")
                .listTools(definitions(), listedOnDemand));

        TurnToolPolicy open = TurnToolPolicy.fromUserInput("打开 https://example.com/app");
        List<String> opened = names(open.listTools(definitions(), listedOnDemand));
        assertEquals(before, opened.subList(0, before.size()), "新工具只能追加在末尾");
        assertTrue(opened.contains("mcp__chrome-devtools__navigate_page"));
        assertFalse(opened.contains("mcp__chrome-devtools__take_snapshot"), "还没打开页面，读取页面的工具先不列");

        RecordingRegistry registry = new RecordingRegistry();
        open.execute(registry, List.of(invocation("n", "mcp__chrome-devtools__navigate_page",
                        "{\"type\":\"url\",\"url\":\"https://example.com/app\"}")),
                open.expose(open.listTools(definitions(), listedOnDemand)));
        List<String> reading = names(open.listTools(definitions(), listedOnDemand));
        assertEquals(opened, reading.subList(0, opened.size()));
        assertTrue(reading.contains("mcp__chrome-devtools__take_snapshot"));

        TurnToolPolicy next = TurnToolPolicy.fromUserInput("好，按你说的改");
        List<LlmClient.Tool> kept = next.listTools(definitions(), listedOnDemand);
        assertEquals(reading, names(kept), "下一句话不涉及浏览器，列表也不变");
        TurnToolPolicy.ToolExposure exposure = next.expose(kept);
        assertFalse(exposure.allowedNames().contains("mcp__chrome-devtools__navigate_page"), "列着不等于能用");
        assertTrue(next.execute(registry, List.of(invocation("again", "mcp__chrome-devtools__navigate_page",
                        "{\"type\":\"url\",\"url\":\"https://example.com/app\"}")), exposure)
                .get(0).result().contains("[UNGROUNDED_URL]"));
        assertEquals(1, registry.executed.size());

        assertFalse(names(next.listTools(List.of(tool("read_file")), listedOnDemand))
                .contains("mcp__chrome-devtools__navigate_page"), "server 断开后不再列");
    }

    @Test
    void restrictedBranchOnlyListsItsOwnTools() {
        TurnToolPolicy readOnly = TurnToolPolicy.fromUserInput("打开 https://example.com/app")
                .forkRestrictedTo(java.util.Set.of("read_file", "web_search"));
        assertEquals(List.of("read_file", "web_search"),
                names(readOnly.listTools(definitions(), new LinkedHashSet<>())));
    }

    private static List<String> names(List<LlmClient.Tool> tools) {
        return tools.stream().map(LlmClient.Tool::name).toList();
    }

    private static List<LlmClient.Tool> definitions() {
        return List.of(
                tool("read_file"),
                tool("write_file"),
                tool("execute_command"),
                tool("web_search"),
                tool("web_fetch"),
                tool("save_memory"),
                tool("browser_connect"),
                tool("browser_disconnect"),
                tool("browser_status"),
                tool("mcp__chrome-devtools__new_page"),
                tool("mcp__chrome-devtools__navigate_page"),
                tool("mcp__chrome-devtools__list_pages"),
                tool("mcp__chrome-devtools__select_page"),
                tool("mcp__chrome-devtools__take_snapshot"),
                tool("mcp__chrome-devtools__click"),
                tool("mcp__chrome-devtools__type_text"),
                tool("mcp__chrome-devtools__click_at"),
                tool("mcp__chrome-devtools__file_upload"),
                tool("mcp__chrome-devtools__drop"),
                tool("mcp__playwright__browser_navigate"),
                tool("mcp__playwright__browser_navigate_back"),
                tool("mcp__playwright__browser_snapshot"),
                tool("mcp__playwright__browser_find"),
                tool("mcp__playwright__browser_network_request"),
                tool("mcp__playwright__browser_tabs"),
                tool("mcp__playwright__browser_click"),
                tool("mcp__filesystem__read_file"),
                tool("mcp__browser__unknown_mutation"));
    }

    private static LlmClient.Tool tool(String name) {
        return new LlmClient.Tool(name, name, JsonNodeFactory.instance.objectNode());
    }

    private static ToolInvocation invocation(String id, String name, String arguments) {
        return new ToolInvocation(id, name, arguments);
    }

    private static LlmClient.ToolCall toolCall(String id, String name, String arguments) {
        return new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(name, arguments));
    }

    private static ToolInvocation command(String command) {
        return invocation("command", "execute_command",
                JsonNodeFactory.instance.objectNode().put("command", command).toString());
    }

    private static boolean shown(TurnToolPolicy policy, ToolRegistry registry, String command) {
        ToolInvocation call = command(command);
        return !policy.visibleToolCalls(registry, List.of(toolCall(call.id(), call.name(), call.argumentsJson())),
                policy.expose(definitions())).isEmpty();
    }

    /** 命令交给了注册表执行；返回要用户点头的网址，不用问就是 null。 */
    private static String askedAbout(TurnToolPolicy policy, RecordingRegistry registry, String command) {
        registry.executed.clear();
        policy.execute(registry, List.of(command(command)), policy.expose(definitions()));
        assertEquals(1, registry.executed.size(), command);
        assertTrue(shown(policy, registry, command), "能执行的命令要照常显示: " + command);
        return registry.executed.get(0).unknownUrls();
    }

    private static final class RecordingRegistry extends ToolRegistry {
        private final List<ToolInvocation> executed = new ArrayList<>();
        private String searchResult = "searched";
        private List<String> discoveredUrls = List.of();
        private String readResult = "read";
        private String browserResult = "browser";
        /** 不设就是基类的默认值：没说谁能点头的入口一律拒绝。 */
        private UrlApprover approver = super.unknownUrlApprover();

        @Override
        protected UrlApprover unknownUrlApprover() {
            return approver;
        }

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
            executed.addAll(invocations);
            return invocations.stream()
                    .map(invocation -> new ToolExecutionResult(
                            invocation.id(),
                            invocation.name(),
                            invocation.argumentsJson(),
                            "web_search".equals(invocation.name())
                                    ? searchResult
                                    : invocation.name().contains("chrome-devtools") ? browserResult
                                    : "read_file".equals(invocation.name()) ? readResult : "fetched",
                            0,
                            false,
                            List.of(),
                            true,
                            "web_search".equals(invocation.name()) ? discoveredUrls : List.of()))
                    .toList();
        }
    }

    private static final class BlockingBrowserRegistry extends ToolRegistry {
        private final CountDownLatch firstEntered = new CountDownLatch(1);
        private final CountDownLatch secondEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirst = new CountDownLatch(1);
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger peak = new AtomicInteger();

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
            int now = active.incrementAndGet();
            peak.updateAndGet(previous -> Math.max(previous, now));
            try {
                ToolInvocation invocation = invocations.get(0);
                if (invocation.argumentsJson().contains("/one")) {
                    firstEntered.countDown();
                    if (!releaseFirst.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("等待测试释放首个浏览器分支超时");
                    }
                } else {
                    secondEntered.countDown();
                }
                return invocations.stream()
                        .map(call -> new ToolExecutionResult(
                                call.id(), call.name(), call.argumentsJson(),
                                "browser", 0, false, List.of()))
                        .toList();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("浏览器租约测试被中断", e);
            } finally {
                active.decrementAndGet();
            }
        }
    }
}
