package com.haocli.runtime;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public final class CancellationContext {
    private static final AtomicReference<CancellationToken> CURRENT = new AtomicReference<>();
    private static final InheritableThreadLocal<CancellationToken> LOCAL = new InheritableThreadLocal<>();

    private CancellationContext() {
    }

    public static CancellationToken startRun() {
        CancellationToken token = new CancellationToken();
        CURRENT.set(token);
        LOCAL.set(token);
        return token;
    }

    public static CancellationToken startIsolatedRun() {
        CancellationToken token = new CancellationToken();
        LOCAL.set(token);
        return token;
    }

    /** 在当前线程上用指定的令牌开始一次隔离的运行（后台子 Agent 用，令牌由调用方创建和取消）。 */
    public static CancellationToken startIsolatedRun(CancellationToken token) {
        LOCAL.set(token);
        return token;
    }

    /** SDK 允许同线程嵌套调用其他实例。只覆盖本线程的令牌，返回时恢复原来的绑定。 */
    public static <T> T withIsolatedRun(CancellationToken token, Supplier<T> task) {
        CancellationToken previous = LOCAL.get();
        LOCAL.set(token);
        try {
            return task.get();
        } finally {
            if (previous == null) {
                LOCAL.remove();
            } else {
                LOCAL.set(previous);
            }
        }
    }

    public static CancellationToken current() {
        CancellationToken token = LOCAL.get();
        return token == null ? CURRENT.get() : token;
    }

    public static boolean isCancelled() {
        CancellationToken token = current();
        return token != null && token.isCancelled();
    }

    public static void clear(CancellationToken token) {
        if (LOCAL.get() == token) {
            LOCAL.remove();
        }
        CURRENT.compareAndSet(token, null);
    }
}
