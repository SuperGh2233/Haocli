package com.haocli.runtime;

/**
 * 自己能被取消、同时跟随另一个令牌的令牌：后台子 Agent 用它，既能被单独停止，
 * 又会在启动它的那一轮被用户取消时一起停止。父令牌只读，不会被它取消。
 */
public final class LinkedCancellationToken extends CancellationToken {
    private final CancellationToken parent;

    public LinkedCancellationToken(CancellationToken parent) {
        this.parent = parent;
    }

    @Override
    public boolean isCancelled() {
        // 注意：父令牌的 isCancelled 也包含"当前线程被中断"，这里的当前线程就是检查的线程，语义一致
        return super.isCancelled() || (parent != null && parent.isCancelled());
    }
}
