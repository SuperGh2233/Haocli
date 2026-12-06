package com.haocli.runtime;

import java.util.concurrent.atomic.AtomicReference;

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
