package com.haocli.agent;

import com.haocli.runtime.CancellationContext;
import com.haocli.runtime.CancellationToken;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static org.junit.jupiter.api.Assertions.*;

class HaoRuntimeCancellationTest {
    @TempDir Path workspace;

    @Test
    void rejectedReentryKeepsOuterCancellation() {
        var model = ScriptedLlmClient.of(answer("不应返回"), answer("第二次正常执行"));
        var contexts = new ArrayList<String>();
        var runtime = HaoRuntime.builder().projectRoot(workspace).model(model)
                .context(task -> { contexts.add(task); return ""; }).build();
        model.onRequest((number, messages) -> {
            if (number == 1) {
                assertThrows(IllegalStateException.class, () -> runtime.run("重复调用"));
                runtime.cancel();
            }
        });

        assertEquals(HaoRuntime.Status.CANCELLED, runtime.run("外层").status());
        assertEquals(HaoRuntime.Status.COMPLETED, runtime.run("新任务").status());
        assertEquals(List.of("外层", "新任务"), contexts);
    }

    @Test
    void independentNestedRunRestoresOuterCancellation() {
        var inner = HaoRuntime.builder().projectRoot(workspace)
                .model(ScriptedLlmClient.of(answer("内部结果"))).build();
        var model = ScriptedLlmClient.of(answer("不应返回"));
        var outer = HaoRuntime.builder().projectRoot(workspace).model(model).build();
        model.onRequest((number, messages) -> {
            assertEquals(HaoRuntime.Status.COMPLETED, inner.run("内部任务").status());
            outer.cancel();
        });

        assertEquals(HaoRuntime.Status.CANCELLED, outer.run("外层").status());
    }

    @Test
    void setupFailureReleasesInstanceAndPreservesCaller() {
        var runtime = HaoRuntime.builder().projectRoot(workspace)
                .model(ScriptedLlmClient.of(answer("完成")))
                .context(task -> {
                    if (task.equals("初始化失败")) throw new IllegalArgumentException("缺少上下文");
                    return "";
                }).build();
        CancellationToken caller = CancellationContext.startRun();
        try {
            assertThrows(IllegalArgumentException.class, () -> runtime.run("初始化失败"));
            assertSame(caller, CancellationContext.current());
            assertEquals(HaoRuntime.Status.COMPLETED, runtime.run("重试").status());
            assertSame(caller, CancellationContext.current());
        } finally {
            CancellationContext.clear(caller);
        }
    }
}
