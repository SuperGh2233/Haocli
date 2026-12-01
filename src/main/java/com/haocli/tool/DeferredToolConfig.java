package com.haocli.tool;

import java.util.Locale;

/**
 * MCP 工具延迟加载的开关和参数（设计见 docs/plans/active/PLAN-20261201-deferred-tool-loading.md）。
 *
 * <p>第一版默认关闭：开关是系统属性 {@value #PROPERTY}（或环境变量 {@value #ENV}），取值 on / off。
 * 即使打开，也只在 MCP 工具定义估算超过输入预算的 {@code enablePercent}% 时才真正延迟；
 * 降到 {@code releasePercent}% 以下才恢复全量，中间不动，避免阈值附近来回切换让工具列表反复变化。</p>
 *
 * @param enabled       是否允许延迟
 * @param enablePercent MCP 工具定义占输入预算达到这个百分比才开始延迟
 * @param maxLoad       一次 tool_search 最多加载几个工具
 * @param maxLoaded     同时保持加载的工具总数；超过时丢掉最早加载的，避免反复搜索把工具列表越撑越大
 */
public record DeferredToolConfig(boolean enabled, int enablePercent, int maxLoad, int maxLoaded) {

    public static final String PROPERTY = "haocli.tools.defer";
    public static final String ENV = "HAOCLI_TOOLS_DEFER";
    public static final String THRESHOLD_PROPERTY = "haocli.tools.defer.threshold.percent";
    public static final String MAX_LOAD_PROPERTY = "haocli.tools.defer.max_load";
    public static final String MAX_LOADED_PROPERTY = "haocli.tools.defer.max_loaded";

    static final int DEFAULT_ENABLE_PERCENT = 10;
    static final int DEFAULT_MAX_LOAD = 10;
    static final int DEFAULT_MAX_LOADED = 30;

    public static final DeferredToolConfig OFF = new DeferredToolConfig(false, DEFAULT_ENABLE_PERCENT, DEFAULT_MAX_LOAD, DEFAULT_MAX_LOADED);

    public DeferredToolConfig {
        enablePercent = enablePercent > 0 && enablePercent <= 100 ? enablePercent : DEFAULT_ENABLE_PERCENT;
        maxLoad = maxLoad > 0 ? maxLoad : DEFAULT_MAX_LOAD;
        maxLoaded = maxLoaded > 0 ? maxLoaded : DEFAULT_MAX_LOADED;
    }

    /** 兼容旧调用：总上限用默认值。 */
    public DeferredToolConfig(boolean enabled, int enablePercent, int maxLoad) {
        this(enabled, enablePercent, maxLoad, DEFAULT_MAX_LOADED);
    }

    /** 降到这个百分比以下才恢复全量发送。 */
    public int releasePercent() {
        return Math.max(1, enablePercent / 2);
    }

    public static DeferredToolConfig fromSystem() {
        String value = System.getProperty(PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(ENV);
        }
        boolean on = value != null && switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "on", "true", "1", "yes" -> true;
            default -> false;
        };
        return new DeferredToolConfig(on,
                intProperty(THRESHOLD_PROPERTY, DEFAULT_ENABLE_PERCENT),
                intProperty(MAX_LOAD_PROPERTY, DEFAULT_MAX_LOAD),
                intProperty(MAX_LOADED_PROPERTY, DEFAULT_MAX_LOADED));
    }

    private static int intProperty(String key, int fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
