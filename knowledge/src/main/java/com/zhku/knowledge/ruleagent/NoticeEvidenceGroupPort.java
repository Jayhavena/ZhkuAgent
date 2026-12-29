package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 跨页选课通知证据完整性守卫。
 *
 * <p>同一句被拆成相邻页独立摘录时，必须同源、相邻页、同范围且全部有效才可进入模型；
 * 缺任一段时整组丢弃，防止只凭半句推断结论。</p>
 */
@FunctionalInterface
public interface NoticeEvidenceGroupPort {
    NoticeEvidenceGroupPort PASSTHROUGH = passages -> passages;

    record Scope(String cohort, String family) {}

    /** 仅返回有效索引的适用条件，不在对象未确认时读取正文。 */
    default List<Scope> scopes() { return List.of(); }

    List<RulePassage> requireCompleteGroups(List<RulePassage> passages);

    /**
     * 返回当前片段所属的跨页组标识（{@code chunkId -> groupId}）。
     *
     * <p>下游 TopK、span packing、token 预算淘汰、重写与最终引用校验均依赖同一份分组映射，
     * 避免在任意环节把已补齐的跨页组再次拆散成半组。</p>
     */
    default Map<UUID, UUID> groupIds(List<RulePassage> passages) {
        return Map.of();
    }
}
