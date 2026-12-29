package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * PR 3 在线混合检索查证工厂，实现 {@link RuleAgentTaskStore.Factory}，无缝接入 PR 1 异步短事务 CAS 状态机。
 */
public final class HybridOnlineRuleAgentFactory implements RuleAgentTaskStore.Factory {

    private final HybridOnlineRuleAgentPipeline pipeline;
    private final Predicate<Evidence> evidenceRevalidator;
    private final RuleAgentProviderCallBudget callBudget;
    private final RuleAgentTokenBudget tokenBudget;

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName
    ) {
        this(retriever, chatClient, config, embeddingModelName, rerankModelName, evidence -> true);
    }

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName,
            Predicate<Evidence> evidenceRevalidator
    ) {
        this(retriever, chatClient, config, embeddingModelName, rerankModelName, evidenceRevalidator,
                RuleAgentProviderCallBudget.unlimited());
    }

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName,
            Predicate<Evidence> evidenceRevalidator,
            RuleAgentProviderCallBudget callBudget
    ) {
        this(retriever, chatClient, config, embeddingModelName, rerankModelName, evidenceRevalidator,
                callBudget,
                chatClient instanceof DashScopeHttpRuleChatClient dash
                        ? dash.tokenBudget() : RuleAgentTokenBudget.unlimited());
    }

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName,
            Predicate<Evidence> evidenceRevalidator,
            RuleAgentProviderCallBudget callBudget,
            RuleAgentTokenBudget tokenBudget
    ) {
        this(retriever, chatClient, config, embeddingModelName, rerankModelName, evidenceRevalidator,
                callBudget, tokenBudget, CrossReferenceLookupPort.NOOP);
    }

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName,
            Predicate<Evidence> evidenceRevalidator,
            RuleAgentProviderCallBudget callBudget,
            RuleAgentTokenBudget tokenBudget,
            CrossReferenceLookupPort crossReferenceLookup
    ) {
        this(retriever, chatClient, config, embeddingModelName, rerankModelName,
                evidenceRevalidator, callBudget, tokenBudget, crossReferenceLookup,
                NoticeEvidenceGroupPort.PASSTHROUGH);
    }

    public HybridOnlineRuleAgentFactory(
            RuleRetrievalPort retriever,
            RuleChatClient chatClient,
            HybridOnlinePipelineConfig config,
            String embeddingModelName,
            String rerankModelName,
            Predicate<Evidence> evidenceRevalidator,
            RuleAgentProviderCallBudget callBudget,
            RuleAgentTokenBudget tokenBudget,
            CrossReferenceLookupPort crossReferenceLookup,
            NoticeEvidenceGroupPort noticeEvidenceGroups
    ) {
        this.callBudget = Objects.requireNonNull(callBudget, "callBudget 不能为空");
        this.tokenBudget = Objects.requireNonNull(tokenBudget, "tokenBudget 不能为空");
        this.pipeline = new HybridOnlineRuleAgentPipeline(
                retriever, chatClient, config, embeddingModelName, rerankModelName,
                callBudget, tokenBudget, crossReferenceLookup, noticeEvidenceGroups);
        this.evidenceRevalidator = Objects.requireNonNull(evidenceRevalidator, "evidenceRevalidator 不能为空");
    }

    public RuleAgentProviderCallBudget callBudget() {
        return callBudget;
    }

    public RuleAgentTokenBudget tokenBudget() {
        return tokenBudget;
    }

    @Override
    public RuleAgentTaskStore.Work open(Owner owner, UUID taskId) {
        Objects.requireNonNull(owner, "owner 不能为空");
        Objects.requireNonNull(taskId, "taskId 不能为空");
        return new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                return pipeline.run(context, input);
            }

            @Override
            public boolean revalidate(ResultEnvelope previous) {
                if (previous == null || previous.evidence() == null) {
                    return false;
                }
                return previous.evidence().stream().allMatch(evidenceRevalidator);
            }
        };
    }
}
