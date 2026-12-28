package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.util.List;

/**
 * 跨页选课通知证据完整性守卫。
 *
 * <p>同一句被拆成相邻页独立摘录时，必须同源、相邻页、同范围且全部有效才可进入模型；
 * 缺任一段时整组丢弃，防止只凭半句推断结论。</p>
 */
@FunctionalInterface
public interface NoticeEvidenceGroupPort {
    NoticeEvidenceGroupPort PASSTHROUGH = passages -> passages;

    List<RulePassage> requireCompleteGroups(List<RulePassage> passages);
}
