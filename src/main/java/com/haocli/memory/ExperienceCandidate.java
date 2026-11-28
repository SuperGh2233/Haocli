package com.haocli.memory;

import java.util.List;

/**
 * 第一阶段（单次会话提炼）的产物：一条还没进长期记忆的经验候选。
 *
 * @param sessionId   来源会话
 * @param project     来源会话的项目（与长期记忆的 project 作用域同一口径）
 * @param kind        preference / project_fact / pitfall / procedure
 * @param content     一句独立可用的陈述
 * @param evidence    支撑它的会话行号（{@link SessionTranscript} 的行号）
 * @param userStated  证据里有用户自己说的话
 * @param observedAt  来源会话的最后活动时间（毫秒）。整合按它排先后，而不是按提炼时间：
 *                    历史会话可能倒着提炼，新旧事实的先后要以会话发生的时间为准
 */
public record ExperienceCandidate(String sessionId, String project, String kind, String content,
                                  List<Integer> evidence, boolean userStated, long observedAt) {
    public ExperienceCandidate {
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
    }

    /** 证据引用，形如 {@code 20261128-abcd#12}，可以回到原始会话核对。 */
    public List<String> evidenceRefs() {
        return evidence.stream().map(index -> sessionId + "#" + index).toList();
    }
}
