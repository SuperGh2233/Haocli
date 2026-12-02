package com.haocli.memory;

/** 两段短文本是同一条、相近但不一致（可能新旧矛盾），还是无关。长期记忆的冲突检测和项目规则的提示共用这套判断。 */
public final class TextRelation {
    public enum Kind { SAME, SIMILAR, NONE }

    private static final double THRESHOLD = MemoryConflictDetector.DEFAULT_SIMILARITY_THRESHOLD;

    private TextRelation() {
    }

    public static Kind compare(String left, String right) {
        String a = MemoryDeduplicator.canonicalize(left == null ? "" : left);
        String b = MemoryDeduplicator.canonicalize(right == null ? "" : right);
        if (a.isEmpty() || b.isEmpty()) return Kind.NONE;
        if (a.equals(b)) return Kind.SAME;
        if (MemoryConflictDetector.isNumericVariant(a, b)
                || MemoryConflictDetector.bigramDice(a, b) >= THRESHOLD) {
            return Kind.SIMILAR;
        }
        return Kind.NONE;
    }
}
