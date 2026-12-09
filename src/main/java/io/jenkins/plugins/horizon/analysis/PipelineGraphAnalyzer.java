package io.jenkins.plugins.horizon.analysis;

import hudson.model.Result;
import hudson.scm.ChangeLogSet;
import hudson.tasks.test.AbstractTestResultAction;
import io.jenkins.plugins.horizon.model.ArtifactModel;
import io.jenkins.plugins.horizon.model.BuildParameterModel;
import io.jenkins.plugins.horizon.model.DownstreamBuildModel;
import io.jenkins.plugins.horizon.model.JobParameterModel;
import io.jenkins.plugins.horizon.model.JobSummaryModel;
import io.jenkins.plugins.horizon.model.PendingInputModel;
import io.jenkins.plugins.horizon.model.QueueItemModel;
import io.jenkins.plugins.horizon.model.RunDetailSectionModel;
import io.jenkins.plugins.horizon.model.RunDetailsModel;
import io.jenkins.plugins.horizon.model.RunSummaryModel;
import io.jenkins.plugins.horizon.model.StageModel;
import io.jenkins.plugins.horizon.model.StageTrendModel;
import io.jenkins.plugins.horizon.model.StepModel;
import io.jenkins.plugins.horizon.model.SubStageModel;
import io.jenkins.plugins.horizon.model.TestCaseModel;
import io.jenkins.plugins.horizon.util.EncodingUtils;
import io.jenkins.plugins.horizon.util.ScmLinkResolver;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.ErrorAction;
import org.jenkinsci.plugins.workflow.actions.LabelAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.actions.QueueItemAction;
import org.jenkinsci.plugins.workflow.actions.TagsAction;
import org.jenkinsci.plugins.workflow.actions.ThreadNameAction;
import org.jenkinsci.plugins.workflow.actions.TimingAction;
import org.jenkinsci.plugins.workflow.actions.WorkspaceAction;
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.graph.BlockEndNode;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.StepNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;


import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PipelineGraphAnalyzer {

    private static final Logger LOGGER = Logger.getLogger(PipelineGraphAnalyzer.class.getName());
    private static final Pattern ARCHIVE_ARTIFACTS_ARGUMENT = Pattern.compile(
            "(?i)(?:^|[,\\s{])artifacts\\s*[:=]\\s*(?:'([^']*)'|\\\"([^\\\"]*)\\\"|([^,}]+))");
    private static final int MAX_PREVIEW_ARTIFACT_STAT_COUNT = 500;
    private static final long MAX_PREVIEW_ARTIFACT_STAT_NANOS = 150_000_000L;

    /**
     * Historical stage averages are shared by live polling requests. The previous implementation
     * re-traversed up to ten completed FlowGraphs every time a running build refreshed, even
     * though that history cannot change until a new build completes.
     */
    private static final Map<String, StageHistorySnapshot> STAGE_HISTORY_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, StageHistorySnapshot>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, StageHistorySnapshot> eldest) {
                    return size() > 128;
                }
            });

    /**
     * Per-build cache of stage durations for completed runs, keyed by {@code run.getExternalizableId()}.
     * Ensures each historical build's {@code FlowExecution} is scanned at most once across the JVM lifetime.
     */
    private static final Map<String, Map<String, List<Long>>> COMPLETED_RUN_STAGE_DURATIONS_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, Map<String, List<Long>>>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, List<Long>>> eldest) {
                    return size() > 512;
                }
            });

    /**
     * Bounded LRU cache of immutable {@link RunSummaryModel} instances for completed builds,
     * keyed by {@code run.getExternalizableId()}. Avoids re-parsing changelogs, parameters,
     * and SCM actions across 30 builds on every Job summary poll.
     */
    private static final Map<String, RunSummaryModel> COMPLETED_RUN_SUMMARY_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, RunSummaryModel>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RunSummaryModel> eldest) {
                    return size() > 512;
                }
            });

    public static void clearCaches() {
        STAGE_HISTORY_CACHE.clear();
        COMPLETED_RUN_STAGE_DURATIONS_CACHE.clear();
        COMPLETED_RUN_SUMMARY_CACHE.clear();
    }

    private static final class StageHistorySnapshot {
        private final int lastCompletedBuildNumber;
        private final Map<String, List<Long>> durationsByStage;

        private StageHistorySnapshot(int lastCompletedBuildNumber, Map<String, List<Long>> durationsByStage) {
            this.lastCompletedBuildNumber = lastCompletedBuildNumber;
            this.durationsByStage = durationsByStage;
        }
    }

    /**
     * Keeps the first canvas response focused on the data required to draw and
     * interact with the execution graph. The remaining sections have focused,
     * on-demand endpoints in {@code HorizonRunAction}.
     */
    public enum AnalysisScope {
        FULL(true, true, true, true),
        COMPARE(true, false, false, false),
        CANVAS(false, false, false, false);

        private final boolean includeTestCases;
        private final boolean includeArtifacts;
        private final boolean includeStageTrends;
        private final boolean includeOriginalScript;

        AnalysisScope(boolean includeTestCases, boolean includeArtifacts,
                      boolean includeStageTrends, boolean includeOriginalScript) {
            this.includeTestCases = includeTestCases;
            this.includeArtifacts = includeArtifacts;
            this.includeStageTrends = includeStageTrends;
            this.includeOriginalScript = includeOriginalScript;
        }
    }

    private static final class ArtifactSummary {
        private final List<ArtifactModel> artifacts;
        private final long totalSize;

        private ArtifactSummary(List<ArtifactModel> artifacts, long totalSize) {
            this.artifacts = artifacts;
            this.totalSize = totalSize;
        }
    }

    /**
     * Builds full details and graph representation for a specific build run.
     */
    public static RunDetailsModel buildRunDetails(WorkflowRun run) {
        return buildRunDetails(run, AnalysisScope.FULL);
    }

    /**
     * Builds only the information required for the initial pipeline canvas.
     * Large test, artifact, replay, and historical-trend payloads are fetched
     * separately once a user asks to see them.
     */
    public static RunDetailsModel buildCanvasDetails(WorkflowRun run) {
        return buildRunDetails(run, AnalysisScope.CANVAS);
    }

    /**
     * Builds the lightweight subset required for run-to-run build comparisons
     * (stages, test cases, parameters, and agents) without loading replay scripts,
     * artifact directory trees, or scanning historical runs for trends.
     */
    public static RunDetailsModel buildCompareDetails(WorkflowRun run) {
        return buildRunDetails(run, AnalysisScope.COMPARE);
    }

    /**
     * Builds a zero-FlowGraph, zero-artifact-scan header summary from metadata
     * already present on the {@link WorkflowRun} object. Safe for instant SSR even
     * on cold large jobs.
     */
    public static RunDetailsModel buildFastRunSummary(WorkflowRun run) {
        RunDetailsModel summary = new RunDetailsModel();
        if (run == null) {
            return summary;
        }
        populateFastHeaderMetadata(run, summary);
        return summary;
    }

    /**
     * Derives a slim, cache-friendly preview copy from an already-computed
     * {@link RunDetailsModel} (for example, when full build details are already cached)
     * without re-traversing the FlowGraph or enumerating artifacts.
     */
    public static RunDetailsModel extractPreviewFromDetails(RunDetailsModel source) {
        if (source == null) {
            return null;
        }
        RunDetailsModel preview = new RunDetailsModel();
        preview.setNumber(source.getNumber());
        preview.setId(source.getId());
        preview.setDisplayName(source.getDisplayName());
        preview.setBuilding(source.isBuilding());
        preview.setPausedForInput(source.isPausedForInput());
        preview.setTimestamp(source.getTimestamp());
        preview.setDuration(source.getDuration());
        preview.setResult(source.getResult());
        preview.setUrl(source.getUrl());
        preview.setHorizonUrl(source.getHorizonUrl());
        preview.setTotalTests(source.getTotalTests());
        preview.setFailedTests(source.getFailedTests());
        preview.setSkippedTests(source.getSkippedTests());
        preview.setArtifactCount(source.getArtifactCount());
        preview.setTotalArtifactSize(source.getTotalArtifactSize());
        preview.setFormattedTotalArtifactSize(source.getFormattedTotalArtifactSize());
        List<StageModel> slimStages = copySlimStages(source.getStages());
        preview.setStages(slimStages);
        preview.setStageCount(slimStages.size());
        preview.setFailedStageCount(countFailedStages(slimStages));
        return preview;
    }

    private static List<StageModel> copySlimStages(List<StageModel> sourceStages) {
        if (sourceStages == null || sourceStages.isEmpty()) {
            return Collections.emptyList();
        }
        List<StageModel> slimList = new ArrayList<>(sourceStages.size());
        for (StageModel s : sourceStages) {
            if (s == null) {
                continue;
            }
            StageModel slim = new StageModel();
            slim.setId(s.getId());
            slim.setName(s.getName());
            slim.setStatus(s.getStatus());
            slim.setDurationMillis(s.getDurationMillis());
            slim.setParallelBranch(s.isParallelBranch());
            slim.setBranchName(s.getBranchName());
            slim.setOptional(s.isOptional());
            slim.setPausedForInput(s.isPausedForInput());
            slim.setHasArtifacts(s.isHasArtifacts());
            slim.setArtifactCount(s.getArtifactCount());
            if (s.getChildren() != null && !s.getChildren().isEmpty()) {
                slim.setChildren(copySlimStages(s.getChildren()));
            }
            slimList.add(slim);
        }
        return slimList;
    }

    /**
     * Builds an ultra-lightweight stage-only preview representation for job homepage
     * and build summary widgets ({@code floatingBox.jelly} and {@code summary.jelly}).
     * Skips step extraction, step argument deserialization, JUnit XML case loading,
     * changelog/SCM reflection, and historical multi-build trend traversal.
     */
    public static RunDetailsModel buildPreviewDetails(WorkflowRun run) {
        if (run == null) {
            return new RunDetailsModel();
        }
        RunDetailsModel details = new RunDetailsModel();
        details.setTestCasesLoaded(false);
        details.setArtifactsLoaded(false);
        details.setReplayScriptLoaded(false);
        details.setStageTrendsLoaded(false);
        populateFastHeaderMetadata(run, details);
        populateTestSummaryCounts(run, details, false);

        FlowExecution exec = run.getExecution();
        boolean hasArtifacts = false;
        try {
            hasArtifacts = run.getHasArtifacts();
        } catch (Throwable ignored) {
        }

        if (exec == null) {
            if (hasArtifacts) {
                collectPreviewArtifacts(run, details, Collections.emptyList(), Collections.emptyMap());
            }
            return details;
        }

        List<FlowNode> allNodes = new DepthFirstScanner().allNodes(exec);
        if (allNodes.isEmpty()) {
            if (hasArtifacts) {
                collectPreviewArtifacts(run, details, Collections.emptyList(), Collections.emptyMap());
            }
            return details;
        }

        Collections.reverse(allNodes);

        Map<String, FlowNode> blockNodeMap = new HashMap<>();
        Map<String, BlockEndNode> startToEndMap = new HashMap<>();
        List<BlockStartNode> blockStartNodes = new ArrayList<>();
        List<FlowNode> warningNodes = new ArrayList<>();
        List<FlowNode> archiverNodes = new ArrayList<>();

        for (FlowNode n : allNodes) {
            if (n instanceof BlockStartNode) {
                blockNodeMap.put(n.getId(), n);
                blockStartNodes.add((BlockStartNode) n);
            } else if (n instanceof BlockEndNode) {
                BlockEndNode end = (BlockEndNode) n;
                startToEndMap.put(end.getStartNode().getId(), end);
            }

            if (n.getPersistentAction(org.jenkinsci.plugins.workflow.actions.WarningAction.class) != null) {
                warningNodes.add(n);
            }
            if (hasArtifacts && n instanceof StepNode && isArchiveArtifactsStep(n)) {
                archiverNodes.add(n);
            }
        }

        Map<String, Integer> branchDirectInnerStageCount = computeBranchDirectInnerStageCounts(blockStartNodes);
        Set<String> ignoredAgents = new HashSet<>();
        List<StageModel> rawStages = extractRawStages(
                blockStartNodes, startToEndMap, branchDirectInnerStageCount, null, ignoredAgents);
        sortStagesChronologically(rawStages);

        Map<String, List<String>> stageArtifactPatterns = new HashMap<>();
        if (!warningNodes.isEmpty() || !archiverNodes.isEmpty()) {
            Map<String, StageModel> stageById = new HashMap<>(rawStages.size() * 2);
            for (StageModel stage : rawStages) {
                stageById.put(stage.getId(), stage);
            }
            for (FlowNode wNode : warningNodes) {
                List<StageModel> enclosingStages = resolveEnclosingStages(
                        wNode, stageById, rawStages, blockNodeMap, startToEndMap);
                for (StageModel stage : enclosingStages) {
                    applyWarningToStage(wNode, stage);
                }
            }
            for (FlowNode aNode : archiverNodes) {
                List<StageModel> enclosingStages = resolveEnclosingStages(
                        aNode, stageById, rawStages, blockNodeMap, startToEndMap);
                if (!enclosingStages.isEmpty()) {
                    String pattern = extractArchivePattern(aNode);
                    for (StageModel stage : enclosingStages) {
                        stageArtifactPatterns.computeIfAbsent(stage.getId(), k -> new ArrayList<>()).add(pattern);
                    }
                }
            }
        }

        if (hasArtifacts) {
            collectPreviewArtifacts(run, details, rawStages, stageArtifactPatterns);
        }

        if (details.isBuilding()) {
            populatePendingInputs(run, details, rawStages, startToEndMap);
        }

        List<StageModel> consolidatedStages = consolidateStages(rawStages, blockNodeMap, startToEndMap);
        details.setStages(consolidatedStages);
        details.setStageCount(consolidatedStages.size());
        details.setFailedStageCount(countFailedStages(consolidatedStages));
        return details;
    }

    public static RunDetailsModel buildRunDetails(WorkflowRun run, AnalysisScope scope) {
        if (run == null) {
            return new RunDetailsModel();
        }
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.log(Level.FINE, "Analyzing pipeline graph for build {0}", run.getFullDisplayName());
        }
        RunDetailsModel details = new RunDetailsModel();
        details.setTestCasesLoaded(scope.includeTestCases);
        details.setArtifactsLoaded(scope.includeArtifacts);
        details.setReplayScriptLoaded(scope.includeOriginalScript);
        details.setStageTrendsLoaded(scope.includeStageTrends);
        populateSummaryMetadata(run, details);
        details.setAbortEnabled(run.isBuilding());

        WorkflowRun prev = run.getPreviousBuild();
        if (prev != null) {
            details.setPreviousBuildNumber(prev.getNumber());
        }

        WorkflowRun next = run.getNextBuild();
        if (next != null) {
            details.setNextBuildNumber(next.getNumber());
        }

        // Test results if JUnit or similar test reporting plugin was run
        populateTestSummaryCounts(run, details, scope.includeTestCases);

        FlowExecution exec = run.getExecution();
        if (exec == null) {
            return details;
        }

        DepthFirstScanner scanner = new DepthFirstScanner();
        List<FlowNode> allNodes = scanner.allNodes(exec);
        if (allNodes.isEmpty()) {
            return details;
        }

        // Order nodes chronologically
        Collections.reverse(allNodes);

        // Controller Queue Wait Calculation (time waiting in Jenkins build queue before execution)
        long runScheduled = run.getTimeInMillis();
        long runStarted = run.getStartTimeInMillis();
        long controllerQueueWait = (runStarted > 0 && runScheduled > 0 && runStarted > runScheduled) ? (runStarted - runScheduled) : 0L;
        details.setControllerQueueWaitMillis(controllerQueueWait);
        details.setFormattedControllerQueueWait(formatDuration(controllerQueueWait));

        // Map start and end block nodes
        Map<String, FlowNode> nodeMap = new HashMap<>();
        Map<String, BlockEndNode> startToEndMap = new HashMap<>();
        List<BlockStartNode> blockStartNodes = new ArrayList<>();
        for (FlowNode n : allNodes) {
            nodeMap.put(n.getId(), n);
            if (n instanceof BlockStartNode) {
                blockStartNodes.add((BlockStartNode) n);
            } else if (n instanceof BlockEndNode) {
                BlockEndNode end = (BlockEndNode) n;
                startToEndMap.put(end.getStartNode().getId(), end);
            }
        }

        // Detect default agent for whole run if any WorkspaceAction exists
        String defaultAgent = null;
        for (FlowNode n : allNodes) {
            WorkspaceAction wa = n.getAction(WorkspaceAction.class);
            if (wa != null) {
                defaultAgent = formatAgentName(wa.getNode());
                break;
            }
        }

        // Identify Stages & Branches
        Set<String> allAgentsUsed = new HashSet<>();
        if (defaultAgent != null) {
            allAgentsUsed.add(defaultAgent);
        }

        Map<String, Integer> branchDirectInnerStageCount = computeBranchDirectInnerStageCounts(blockStartNodes);
        List<StageModel> rawStages = extractRawStages(
                blockStartNodes, startToEndMap, branchDirectInnerStageCount, defaultAgent, allAgentsUsed);
        sortStagesChronologically(rawStages);

        if (!run.isBuilding()) {
            try {
                String runExtId = run.getExternalizableId();
                if (!COMPLETED_RUN_STAGE_DURATIONS_CACHE.containsKey(runExtId)) {
                    Map<String, List<Long>> runStageDurations = new HashMap<>();
                    for (StageModel s : rawStages) {
                        if (s.getName() != null && s.getDurationMillis() > 0L) {
                            runStageDurations.computeIfAbsent(s.getName(), k -> new ArrayList<>()).add(s.getDurationMillis());
                        }
                    }
                    COMPLETED_RUN_STAGE_DURATIONS_CACHE.put(runExtId, runStageDurations);
                }
            } catch (Throwable ignored) {
            }
        }

        // Enclosure resolution is relatively expensive in workflow-api. Resolve it once per
        // node and keep a stage lookup map so the step/stage pass is linear in the number of
        // FlowNodes instead of repeating getAllEnclosingIds() for every stage.
        Map<String, StageModel> stageById = new HashMap<>();
        for (StageModel stage : rawStages) {
            stageById.put(stage.getId(), stage);
        }
        Map<String, List<String>> enclosingIdsByNode = new HashMap<>();
        for (FlowNode node : allNodes) {
            try {
                List<String> enclosing = node.getAllEnclosingIds();
                enclosingIdsByNode.put(node.getId(), enclosing.isEmpty()
                        ? Collections.emptyList()
                        : new ArrayList<>(enclosing));
            } catch (Throwable ignored) {
                enclosingIdsByNode.put(node.getId(), Collections.emptyList());
            }
        }

        long[] nextStrictlyGreaterTime = computeNextStrictlyGreaterTimes(allNodes);

        Map<String, RetryBodyInfo> retryByBodyId = new HashMap<>();
        Map<String, TimeoutBlockInfo> timeoutByStartId = new HashMap<>();
        indexRetryAndTimeoutContexts(allNodes, startToEndMap, retryByBodyId, timeoutByStartId);
        Map<String, DownstreamBuildModel> downstreamByNodeId = extractDownstreamBuildsByNodeId(run, allNodes);
        Map<String, Map<String, Integer>> stageRetryBlockMaxExtra = new HashMap<>();

        Map<String, List<String>> stageArtifactPatterns = new HashMap<>();

        // Collect steps within each stage
        for (int i = 0; i < allNodes.size(); i++) {
            FlowNode n = allNodes.get(i);
            List<StageModel> enclosingStages = resolveEnclosingStagesFromCache(
                    n, enclosingIdsByNode, stageById, rawStages, nodeMap, startToEndMap);

            List<String> nodeEnclosing = enclosingIdsByNode.getOrDefault(n.getId(), Collections.emptyList());
            RetryBodyInfo nodeRetry = findNearestRetryBody(n.getId(), nodeEnclosing, retryByBodyId);
            TimeoutBlockInfo nodeTimeout = findNearestTimeoutBlock(n.getId(), nodeEnclosing, timeoutByStartId);
            DownstreamBuildModel nodeDownstream = downstreamByNodeId.get(n.getId());

            for (StageModel stage : enclosingStages) {
                    WorkspaceAction wa = n.getAction(WorkspaceAction.class);
                    if (wa != null) {
                        String stageAgent = formatAgentName(wa.getNode());
                        stage.setAgent(stageAgent);
                        allAgentsUsed.add(stageAgent);
                    }

                    if (scope.includeArtifacts && isArchiveArtifactsStep(n)) {
                        String pattern = extractArchivePattern(n);
                        stageArtifactPatterns.computeIfAbsent(stage.getId(), k -> new ArrayList<>()).add(pattern);
                    }

                    if (isStepNode(n)) {
                        StepModel step = createStepModel(n, startToEndMap, nextStrictlyGreaterTime, i);
                        if (nodeRetry != null) {
                            step.setRetryAttempt(nodeRetry.attempt);
                            step.setRetryTotal(nodeRetry.total);
                            if (nodeRetry.attempt > 1) {
                                Map<String, Integer> byBlock = stageRetryBlockMaxExtra.computeIfAbsent(stage.getId(), k -> new HashMap<>());
                                int extra = nodeRetry.attempt - 1;
                                Integer prevExtra = byBlock.get(nodeRetry.retryStartId);
                                if (prevExtra == null || extra > prevExtra) {
                                    byBlock.put(nodeRetry.retryStartId, extra);
                                }
                            }
                        }
                        if (nodeTimeout != null) {
                            if (nodeTimeout.limitLabel != null && !nodeTimeout.limitLabel.isEmpty()) {
                                step.setTimeoutLimit(nodeTimeout.limitLabel);
                            }
                            if (nodeTimeout.timedOut && ("ABORTED".equals(step.getStatus()) || "FAILED".equals(step.getStatus()))) {
                                step.setTimedOut(true);
                            }
                        }
                        if (step.isTimedOut()) {
                            stage.setTimedOut(true);
                            if ((stage.getTimeoutLimit() == null || stage.getTimeoutLimit().isEmpty())
                                    && step.getTimeoutLimit() != null && !step.getTimeoutLimit().isEmpty()) {
                                stage.setTimeoutLimit(step.getTimeoutLimit());
                            }
                        }
                        if (nodeDownstream != null) {
                            step.setDownstreamBuild(nodeDownstream);
                            addDownstreamBuildUnique(stage, nodeDownstream);
                        }
                        stage.addStep(step);
                        if ("SKIPPED".equalsIgnoreCase(step.getStatus()) || "NOT_EXECUTED".equalsIgnoreCase(step.getStatus())) {
                            stage.setSkippedStepsCount(stage.getSkippedStepsCount() + 1);
                        }
                    }

                    // Check for WarningAction indicating unstable execution in stage
                    applyWarningToStage(n, stage);
            }
        }

        // Apply aggregated retry counts onto raw stages
        for (Map.Entry<String, Map<String, Integer>> entry : stageRetryBlockMaxExtra.entrySet()) {
            StageModel stage = stageById.get(entry.getKey());
            if (stage != null) {
                int totalRetries = 0;
                for (Integer extra : entry.getValue().values()) {
                    totalRetries += extra;
                }
                if (totalRetries > 0) {
                    stage.setRetryCount(totalRetries);
                }
            }
        }

        // Count overall total steps and failures across run
        int totalStepsCount = 0;
        int failedStepsCount = 0;
        for (FlowNode n : allNodes) {
            if (isStepNode(n)) {
                totalStepsCount++;
                if (n.getError() != null) {
                    failedStepsCount++;
                }
            }
        }

        // Agent Allocation & Queue Wait Calculation
        long totalAgentAllocationMillis = 0L;
        boolean runWaitingForAgent = false;
        String runWaitingReason = null;

        // Index body nodes once. The previous implementation searched the remainder of the
        // graph for every node step start, which made large fan-out pipelines quadratic.
        Map<String, StepStartNode> bodyNodeByEnclosingId = new HashMap<>();
        for (FlowNode candidate : allNodes) {
            if (!(candidate instanceof StepStartNode) || !((StepStartNode) candidate).isBody()) {
                continue;
            }
            StepStartNode bodyNode = (StepStartNode) candidate;
            try {
                for (FlowNode parent : candidate.getParents()) {
                    bodyNodeByEnclosingId.putIfAbsent(parent.getId(), bodyNode);
                }
                for (BlockStartNode enclosing : candidate.iterateEnclosingBlocks()) {
                    bodyNodeByEnclosingId.putIfAbsent(enclosing.getId(), bodyNode);
                }
            } catch (Throwable ignored) {
            }
        }

        for (int i = 0; i < allNodes.size(); i++) {
            FlowNode n = allNodes.get(i);
            if (isNodeStepStart(n)) {
                long reqStart = TimingAction.getStartTime(n);
                StepStartNode bodyNode = bodyNodeByEnclosingId.get(n.getId());

                long allocTime = 0L;
                boolean isNodeQueued = false;
                String nodeQueueReason = null;

                try {
                    QueueItemAction.QueueState qState = QueueItemAction.getNodeState(n);
                    if (qState == QueueItemAction.QueueState.QUEUED) {
                        isNodeQueued = true;
                        hudson.model.Queue.Item qItem = QueueItemAction.getQueueItem(n);
                        if (qItem != null) {
                            nodeQueueReason = qItem.getWhy();
                        }
                    }
                } catch (Throwable ignored) {
                }

                if (bodyNode != null) {
                    long bodyStart = TimingAction.getStartTime(bodyNode);
                    if (reqStart > 0 && bodyStart >= reqStart) {
                        allocTime = bodyStart - reqStart;
                    }
                } else if (isNodeQueued) {
                    if (reqStart > 0) {
                        allocTime = Math.max(0, System.currentTimeMillis() - reqStart);
                    }
                }

                totalAgentAllocationMillis += allocTime;
                if (isNodeQueued) {
                    runWaitingForAgent = true;
                    if (runWaitingReason == null) {
                        runWaitingReason = nodeQueueReason != null ? nodeQueueReason : "Waiting for available agent executor";
                    }
                }

                // Associate with innermost enclosing stage if applicable
                StageModel enclosingStage = null;
                try {
                    List<String> nodeEnclosingIds = enclosingIdsByNode.get(n.getId());
                    for (String encId : nodeEnclosingIds) {
                        enclosingStage = stageById.get(encId);
                        if (enclosingStage != null) {
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }

                if (enclosingStage != null) {
                    long stageAlloc = enclosingStage.getAgentAllocationMillis() + allocTime;
                    enclosingStage.setAgentAllocationMillis(stageAlloc);
                    enclosingStage.setFormattedAgentAllocation(formatDuration(stageAlloc));
                    if (isNodeQueued) {
                        enclosingStage.setWaitingForAgent(true);
                        enclosingStage.setAgentQueueReason(nodeQueueReason != null ? nodeQueueReason : "Waiting for available agent executor");
                    }
                }
            }
        }

        // Check if any FlowNode in allNodes is currently queued
        for (FlowNode n : allNodes) {
            try {
                if (QueueItemAction.getNodeState(n) == QueueItemAction.QueueState.QUEUED) {
                    runWaitingForAgent = true;
                    if (runWaitingReason == null) {
                        hudson.model.Queue.Item item = QueueItemAction.getQueueItem(n);
                        if (item != null && item.getWhy() != null) {
                            runWaitingReason = item.getWhy();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        details.setAgentAllocationMillis(totalAgentAllocationMillis);
        details.setFormattedAgentAllocation(formatDuration(totalAgentAllocationMillis));
        details.setWaitingForAgent(runWaitingForAgent);
        details.setAgentQueueReason(runWaitingReason);

        long combinedQueueWait = controllerQueueWait + totalAgentAllocationMillis;
        details.setQueueWaitMillis(combinedQueueWait);
        details.setFormattedQueueWait(formatDuration(combinedQueueWait));

        // Archived artifact enumeration can be expensive for builds with large archives.
        // Retain it for the legacy/full API response, but defer it from the first canvas load.
        if (scope.includeArtifacts) {
            ArtifactSummary artifactSummary = collectArtifacts(run);
            details.setArtifacts(artifactSummary.artifacts);
            details.setArtifactCount(artifactSummary.artifacts.size());
            details.setTotalArtifactSize(artifactSummary.totalSize);
            details.setFormattedTotalArtifactSize(formatBytes(artifactSummary.totalSize));
            associateArtifactsWithStages(rawStages, artifactSummary.artifacts, stageArtifactPatterns);
        }

        // Detect active InputStepExecutions and associate with stages & steps
        populatePendingInputs(run, details, rawStages, startToEndMap);

        // Group parallel branches into their parent stage
        List<StageModel> consolidatedStages = consolidateStages(rawStages, nodeMap, startToEndMap);

        // Propagate agent to stages and nested parallel children recursively
        propagateAgentsRecursively(consolidatedStages, null, defaultAgent, allAgentsUsed);
        if (allAgentsUsed.isEmpty()) {
            allAgentsUsed.add("Built-In Node");
        }

        // Post-process stage steps to identify closures, hierarchy depth, and self-duration
        postProcessAllStageSteps(consolidatedStages, nodeMap);

        details.setStages(consolidatedStages);
        details.setStageCount(consolidatedStages.size());
        details.setFailedStageCount(countFailedStages(consolidatedStages));
        details.setTotalSteps(totalStepsCount);
        details.setFailedSteps(failedStepsCount);
        details.setAgentsUsed(new ArrayList<>(allAgentsUsed));

        // Historical comparisons require traversing prior FlowGraphs. They are useful,
        // but not a prerequisite for an interactive first paint.
        if (scope.includeStageTrends) {
            applyStageTrends(consolidatedStages, buildStageTrends(run, consolidatedStages));
        }

        // Restart Declarative Pipeline detection
        try {
            org.jenkinsci.plugins.pipeline.modeldefinition.actions.RestartDeclarativePipelineAction restartAction =
                    run.getAction(org.jenkinsci.plugins.pipeline.modeldefinition.actions.RestartDeclarativePipelineAction.class);
            if (restartAction != null && restartAction.isRestartEnabled()) {
                details.setRestartEnabled(true);
                List<String> restartable = restartAction.getRestartableStages();
                if (restartable != null) {
                    details.setRestartableStages(new ArrayList<>(restartable));
                    Set<String> restartSet = new HashSet<>(restartable);
                    propagateRestartableRecursively(consolidatedStages, restartSet, false);
                }
            }
        } catch (Throwable ignored) {
        }

        // Replay Action detection
        try {
            org.jenkinsci.plugins.workflow.cps.replay.ReplayAction replayAction =
                    run.getAction(org.jenkinsci.plugins.workflow.cps.replay.ReplayAction.class);
            if (replayAction != null && replayAction.isEnabled()) {
                details.setReplayEnabled(true);
                if (scope.includeOriginalScript) {
                    details.setOriginalScript(EncodingUtils.fixMojibake(replayAction.getOriginalScript()));
                }
            }
        } catch (Throwable ignored) {
        }

        // Rebuild capability
        details.setRebuildEnabled(run.getParent().isBuildable());

        return details;
    }

    private static void populateTestSummaryCounts(WorkflowRun run, RunDetailsModel details, boolean includeTestCases) {
        try {
            AbstractTestResultAction<?> testAction = run.getAction(AbstractTestResultAction.class);
            if (testAction != null) {
                details.setTotalTests(testAction.getTotalCount());
                details.setFailedTests(testAction.getFailCount());
                details.setSkippedTests(testAction.getSkipCount());
                if (includeTestCases) {
                    details.setTestCases(extractTestCases(testAction));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void propagateAgentsRecursively(
            List<StageModel> stages,
            String inheritedAgent,
            String defaultAgent,
            Set<String> allAgentsUsed) {
        if (stages == null || stages.isEmpty()) {
            return;
        }
        for (StageModel s : stages) {
            if (s == null) {
                continue;
            }
            if (s.getAgent() == null || s.getAgent().trim().isEmpty()) {
                if (inheritedAgent != null && !inheritedAgent.trim().isEmpty()) {
                    s.setAgent(inheritedAgent);
                } else if (defaultAgent != null && !defaultAgent.trim().isEmpty()) {
                    s.setAgent(defaultAgent);
                    allAgentsUsed.add(defaultAgent);
                } else {
                    String st = s.getStatus() != null ? s.getStatus().toUpperCase(java.util.Locale.ROOT) : "";
                    if (!st.startsWith("SKIPPED") && !"NOT_EXECUTED".equals(st)) {
                        s.setAgent("Built-In Node");
                        allAgentsUsed.add("Built-In Node");
                    }
                }
            } else {
                allAgentsUsed.add(s.getAgent());
            }
            if (s.getChildren() != null && !s.getChildren().isEmpty()) {
                propagateAgentsRecursively(s.getChildren(), s.getAgent(), defaultAgent, allAgentsUsed);
                long maxChildAlloc = s.getAgentAllocationMillis();
                for (StageModel child : s.getChildren()) {
                    if (child.isWaitingForAgent()) {
                        s.setWaitingForAgent(true);
                        if (s.getAgentQueueReason() == null) {
                            s.setAgentQueueReason(child.getAgentQueueReason());
                        }
                    }
                    if (child.getAgentAllocationMillis() > maxChildAlloc) {
                        maxChildAlloc = child.getAgentAllocationMillis();
                    }
                }
                if (maxChildAlloc > s.getAgentAllocationMillis()) {
                    s.setAgentAllocationMillis(maxChildAlloc);
                    s.setFormattedAgentAllocation(formatDuration(maxChildAlloc));
                }
            }
        }
    }

    private static void propagateRestartableRecursively(
            List<StageModel> stages,
            Set<String> restartSet,
            boolean ancestorRestartable) {
        if (stages == null || stages.isEmpty()) {
            return;
        }
        for (StageModel s : stages) {
            if (s == null) {
                continue;
            }
            boolean isRestartable = ancestorRestartable || (s.getName() != null && restartSet.contains(s.getName()));
            if (isRestartable) {
                s.setRestartable(true);
            }
            if (s.getChildren() != null && !s.getChildren().isEmpty()) {
                propagateRestartableRecursively(s.getChildren(), restartSet, isRestartable);
            }
        }
    }

    /**
     * Pre-scans candidate stage nodes to count how many direct inner stages each branch node encloses.
     * If a {@code Branch: ...} node wraps a single direct stage (and no nested parallel branches),
     * we skip the wrapper and let that inner stage represent the branch; if it encloses multiple
     * sequential stages or nested parallel branches, we preserve it.
     */
    private static Map<String, Integer> computeBranchDirectInnerStageCounts(List<? extends FlowNode> blockStartNodes) {
        Map<String, Integer> counts = new HashMap<>();
        for (FlowNode node : blockStartNodes) {
            LabelAction la = node.getAction(LabelAction.class);
            String laDisp = la != null ? la.getDisplayName() : null;
            if (laDisp != null) {
                boolean isNestedBranch = laDisp.trim().startsWith("Branch: ");
                int weight = isNestedBranch ? 2 : 1;
                try {
                    for (BlockStartNode bsn : node.iterateEnclosingBlocks()) {
                        if (bsn.getId().equals(node.getId())) {
                            continue;
                        }
                        if (bsn.getAction(ThreadNameAction.class) != null) {
                            counts.merge(bsn.getId(), weight, Integer::sum);
                            break;
                        }
                        LabelAction parentLa = bsn.getAction(LabelAction.class);
                        String parentLaDisp = parentLa != null ? parentLa.getDisplayName() : null;
                        if (parentLaDisp != null && !parentLaDisp.trim().startsWith("Branch: ")) {
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return counts;
    }

    private static List<StageModel> extractRawStages(
            List<? extends FlowNode> blockStartNodes,
            Map<String, BlockEndNode> startToEndMap,
            Map<String, Integer> branchDirectInnerStageCount,
            String defaultAgent,
            Set<String> allAgentsUsed) {
        List<StageModel> rawStages = new ArrayList<>();
        for (FlowNode node : blockStartNodes) {
            LabelAction labelAction = node.getAction(LabelAction.class);
            ThreadNameAction threadNameAction = node.getAction(ThreadNameAction.class);

            String rawLabelName = labelAction != null ? labelAction.getDisplayName() : null;
            if (rawLabelName != null) {
                String labelName = rawLabelName.trim();
                if (labelName.startsWith("Branch: ")) {
                    if (branchDirectInnerStageCount.getOrDefault(node.getId(), 0) == 1) {
                        continue;
                    }
                    labelName = labelName.substring("Branch: ".length()).trim();
                }

                StageModel stage = createStageModel(node, labelName, startToEndMap.get(node.getId()), defaultAgent);

                ThreadNameAction tna = threadNameAction;
                if (tna == null) {
                    try {
                        for (BlockStartNode bsn : node.iterateEnclosingBlocks()) {
                            tna = bsn.getAction(ThreadNameAction.class);
                            if (tna != null) break;
                        }
                    } catch (Throwable ignored) {
                    }
                }

                if (tna != null) {
                    stage.setParallelBranch(true);
                    stage.setBranchName(EncodingUtils.fixMojibake(tna.getThreadName()));
                }

                if (stage.getAgent() != null && allAgentsUsed != null) {
                    allAgentsUsed.add(stage.getAgent());
                }

                rawStages.add(stage);
            }
        }
        return rawStages;
    }

    private static void sortStagesChronologically(List<StageModel> rawStages) {
        rawStages.sort(Comparator.comparingLong(s -> {
            try {
                return Long.parseLong(s.getId());
            } catch (NumberFormatException e) {
                return 0L;
            }
        }));
    }

    private static List<StageModel> resolveEnclosingStages(
            FlowNode node,
            Map<String, StageModel> stageById,
            List<StageModel> rawStages,
            Map<String, FlowNode> nodeMap,
            Map<String, BlockEndNode> startToEndMap) {
        List<String> enclosingIds = Collections.emptyList();
        try {
            List<String> ids = node.getAllEnclosingIds();
            if (!ids.isEmpty()) {
                enclosingIds = ids;
            }
        } catch (Throwable ignored) {
        }
        return resolveStagesForIdsOrRange(node, enclosingIds, stageById, rawStages, nodeMap, startToEndMap);
    }

    private static List<StageModel> resolveEnclosingStagesFromCache(
            FlowNode node,
            Map<String, List<String>> enclosingIdsByNode,
            Map<String, StageModel> stageById,
            List<StageModel> rawStages,
            Map<String, FlowNode> nodeMap,
            Map<String, BlockEndNode> startToEndMap) {
        return resolveStagesForIdsOrRange(
                node, enclosingIdsByNode.get(node.getId()), stageById, rawStages, nodeMap, startToEndMap);
    }

    private static List<StageModel> resolveStagesForIdsOrRange(
            FlowNode node,
            List<String> enclosingIds,
            Map<String, StageModel> stageById,
            List<StageModel> rawStages,
            Map<String, FlowNode> nodeMap,
            Map<String, BlockEndNode> startToEndMap) {
        List<StageModel> enclosingStages = new ArrayList<>();
        if (enclosingIds != null && !enclosingIds.isEmpty()) {
            for (String enclosingId : enclosingIds) {
                StageModel stage = stageById.get(enclosingId);
                if (stage != null && (stage.getStatus() == null || !stage.getStatus().startsWith("SKIPPED"))) {
                    enclosingStages.add(stage);
                }
            }
            return enclosingStages;
        }
        // Fallback for synthetic/incomplete FlowGraphs without enclosing IDs
        long currentId;
        try {
            currentId = Long.parseLong(node.getId());
        } catch (NumberFormatException e) {
            return enclosingStages;
        }
        for (StageModel stage : rawStages) {
            if (stage.getStatus() != null && stage.getStatus().startsWith("SKIPPED")) {
                continue;
            }
            try {
                FlowNode startNode = nodeMap.get(stage.getId());
                BlockEndNode endNode = startToEndMap.get(stage.getId());
                long stageStartIndex = Long.parseLong(startNode.getId());
                long stageEndIndex = endNode != null ? Long.parseLong(endNode.getId()) : Long.MAX_VALUE;
                if (currentId > stageStartIndex && currentId < stageEndIndex) {
                    enclosingStages.add(stage);
                }
            } catch (RuntimeException ignored) {
            }
        }
        return enclosingStages;
    }

    private static void applyWarningToStage(FlowNode node, StageModel stage) {
        org.jenkinsci.plugins.workflow.actions.WarningAction warningAction =
                node.getPersistentAction(org.jenkinsci.plugins.workflow.actions.WarningAction.class);
        if (warningAction != null) {
            if (!"FAILED".equals(stage.getStatus())) {
                stage.setStatus("UNSTABLE");
            }
            String warnMsg = warningAction.getMessage();
            if (warnMsg != null && warnMsg.toLowerCase(java.util.Locale.ROOT).contains("optional")) {
                stage.setOptional(true);
            }
        }
    }

    private static int countFailedStages(List<StageModel> stages) {
        if (stages == null || stages.isEmpty()) {
            return 0;
        }
        int failed = 0;
        for (StageModel st : stages) {
            if (st != null && ("FAILED".equalsIgnoreCase(st.getStatus()) || "FAILURE".equalsIgnoreCase(st.getStatus()))) {
                failed++;
            }
        }
        return failed;
    }

    /**
     * Computes, for each FlowNode index {@code i}, the timestamp of the next node {@code k > i}
     * with strictly greater start time, in strict O(N) time via jump pointers.
     */
    private static long[] computeNextStrictlyGreaterTimes(List<FlowNode> allNodes) {
        int n = allNodes.size();
        long[] times = new long[n];
        for (int i = 0; i < n; i++) {
            times[i] = TimingAction.getStartTime(allNodes.get(i));
        }
        int[] nextIdx = new int[n];
        long[] nextGreater = new long[n];
        for (int i = n - 1; i >= 0; i--) {
            int j = i + 1;
            while (j < n && times[j] <= times[i]) {
                j = nextIdx[j];
            }
            nextIdx[i] = j;
            nextGreater[i] = (j < n) ? times[j] : 0L;
        }
        return nextGreater;
    }

    /**
     * Builds the optional data for a single deferred build-view section.
     */
    public static RunDetailSectionModel buildDetailSection(WorkflowRun run, String section,
                                                           List<StageModel> stages) {
        RunDetailSectionModel sectionDetails = new RunDetailSectionModel();
        sectionDetails.setSection(section);
        if (run == null || section == null) {
            return sectionDetails;
        }

        if ("tests".equals(section)) {
            try {
                AbstractTestResultAction<?> testAction = run.getAction(AbstractTestResultAction.class);
                if (testAction != null) {
                    sectionDetails.setTestCases(extractTestCases(testAction));
                }
            } catch (Throwable ignored) {
                // Individual test details are an enhancement; preserve the canvas if a test plugin misbehaves.
            }
        } else if ("artifacts".equals(section)) {
            ArtifactSummary artifactSummary = collectArtifacts(run);
            associateArtifactsWithStageIds(stages, artifactSummary.artifacts);
            sectionDetails.setArtifacts(artifactSummary.artifacts);
            sectionDetails.setArtifactCount(artifactSummary.artifacts.size());
            sectionDetails.setTotalArtifactSize(artifactSummary.totalSize);
            sectionDetails.setFormattedTotalArtifactSize(formatBytes(artifactSummary.totalSize));
        } else if ("replay".equals(section)) {
            try {
                org.jenkinsci.plugins.workflow.cps.replay.ReplayAction replayAction =
                        run.getAction(org.jenkinsci.plugins.workflow.cps.replay.ReplayAction.class);
                if (replayAction != null && replayAction.isEnabled()) {
                    sectionDetails.setOriginalScript(EncodingUtils.fixMojibake(replayAction.getOriginalScript()));
                }
            } catch (Throwable ignored) {
                // A missing Replay plugin must not prevent the view from loading.
            }
        } else if ("trends".equals(section)) {
            List<StageTrendModel> trends = buildStageTrends(run, stages);
            applyStageTrends(stages, trends);
            sectionDetails.setStageTrends(trends);
        }
        return sectionDetails;
    }

    /**
     * Returns historical timing comparisons without mutating the cached canvas graph.
     */
    public static List<StageTrendModel> buildStageTrends(WorkflowRun currentRun,
                                                         List<StageModel> currentStages) {
        if (currentRun == null || currentStages == null || currentStages.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            WorkflowJob job = currentRun.getParent();
            WorkflowRun lastCompleted = job.getLastCompletedBuild();
            int lastCompletedBuildNumber = lastCompleted != null ? lastCompleted.getNumber() : -1;
            String historyKey = job.getFullName() + "#" + currentRun.getNumber();
            StageHistorySnapshot cached = STAGE_HISTORY_CACHE.get(historyKey);
            Map<String, List<Long>> historyMap;
            if (cached != null && cached.lastCompletedBuildNumber == lastCompletedBuildNumber) {
                historyMap = cached.durationsByStage;
            } else {
                historyMap = collectStageHistory(currentRun, job);
                STAGE_HISTORY_CACHE.put(historyKey, new StageHistorySnapshot(lastCompletedBuildNumber, historyMap));
            }

            List<StageTrendModel> trends = new ArrayList<>();
            collectStageTrends(currentStages, historyMap, trends);
            return trends;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static Map<String, List<Long>> collectStageHistory(WorkflowRun currentRun, WorkflowJob job) {
        Map<String, List<Long>> historyMap = new HashMap<>();
        int checked = 0;
        int inspected = 0;
        for (WorkflowRun previousRun : job.getBuilds()) {
            if (previousRun == null || previousRun.equals(currentRun)) {
                continue;
            }
            if (++inspected > 15) {
                break;
            }
            if (previousRun.isBuilding()) {
                continue;
            }
            String prevExtId = null;
            try {
                prevExtId = previousRun.getExternalizableId();
            } catch (Throwable ignored) {
            }
            Map<String, List<Long>> perRunDurations = prevExtId != null
                    ? COMPLETED_RUN_STAGE_DURATIONS_CACHE.get(prevExtId)
                    : null;
            if (perRunDurations == null) {
                perRunDurations = extractStageDurationsForRun(previousRun);
                if (prevExtId != null) {
                    COMPLETED_RUN_STAGE_DURATIONS_CACHE.put(prevExtId, perRunDurations);
                }
            }
            for (Map.Entry<String, List<Long>> entry : perRunDurations.entrySet()) {
                List<Long> durs = entry.getValue();
                if (durs != null && !durs.isEmpty()) {
                    historyMap.computeIfAbsent(entry.getKey(), key -> new ArrayList<>()).addAll(durs);
                }
            }
            if (++checked >= 10) {
                break;
            }
        }
        return historyMap;
    }

    static String buildStageTrendKey(String parentPath, String stageName, int occurrenceIndex) {
        String prefix = (parentPath == null || parentPath.isEmpty())
                ? stageName
                : (parentPath + " / " + stageName);
        return prefix + "##" + occurrenceIndex;
    }

    private static boolean isSkippedStageStatus(String status) {
        if (status == null) {
            return false;
        }
        String upper = status.toUpperCase(java.util.Locale.ROOT);
        return upper.startsWith("SKIPPED") || "NOT_EXECUTED".equals(upper);
    }

    static Map<String, List<Long>> extractStageDurationsFromStages(List<StageModel> consolidatedStages) {
        Map<String, List<Long>> runDurations = new HashMap<>();
        if (consolidatedStages == null || consolidatedStages.isEmpty()) {
            return runDurations;
        }
        Map<String, Integer> pathOccurrence = new HashMap<>();
        Map<String, Integer> plainNameTotalCount = new HashMap<>();
        Map<String, List<Long>> plainCandidates = new HashMap<>();

        collectDurationsFromStageTree(
                consolidatedStages, "", pathOccurrence, plainNameTotalCount, runDurations, plainCandidates);

        for (Map.Entry<String, List<Long>> entry : plainCandidates.entrySet()) {
            if (plainNameTotalCount.getOrDefault(entry.getKey(), 0) == 1) {
                runDurations.put(entry.getKey(), entry.getValue());
            }
        }
        return runDurations;
    }

    private static void collectDurationsFromStageTree(
            List<StageModel> stages,
            String parentPath,
            Map<String, Integer> pathOccurrence,
            Map<String, Integer> plainNameTotalCount,
            Map<String, List<Long>> runDurations,
            Map<String, List<Long>> plainCandidates) {
        if (stages == null) {
            return;
        }
        for (StageModel st : stages) {
            if (st == null || st.getName() == null || st.getName().trim().isEmpty()) {
                continue;
            }
            String stageName = st.getName();
            String pathKey = parentPath.isEmpty() ? stageName : (parentPath + " / " + stageName);
            int occ = pathOccurrence.merge(pathKey, 1, Integer::sum);
            plainNameTotalCount.merge(stageName, 1, Integer::sum);

            if (!isSkippedStageStatus(st.getStatus()) && st.getDurationMillis() > 0L) {
                String trendKey = buildStageTrendKey(parentPath, stageName, occ);
                runDurations.computeIfAbsent(trendKey, k -> new ArrayList<>()).add(st.getDurationMillis());
                plainCandidates.computeIfAbsent(stageName, k -> new ArrayList<>()).add(st.getDurationMillis());
            }

            if (st.getChildren() != null && !st.getChildren().isEmpty()) {
                collectDurationsFromStageTree(
                        st.getChildren(), pathKey, pathOccurrence, plainNameTotalCount, runDurations, plainCandidates);
            }
        }
    }

    private static Map<String, List<Long>> extractStageDurationsForRun(WorkflowRun previousRun) {
        FlowExecution exec = previousRun.getExecution();
        if (exec != null) {
            try {
                List<FlowNode> allNodes = new DepthFirstScanner().allNodes(exec);
                if (allNodes.isEmpty()) {
                    return Collections.emptyMap();
                }
                Collections.reverse(allNodes);
                Map<String, FlowNode> blockNodeMap = new HashMap<>();
                Map<String, BlockEndNode> startToEndMap = new HashMap<>();
                List<BlockStartNode> blockStartNodes = new ArrayList<>();
                for (FlowNode n : allNodes) {
                    if (n instanceof BlockStartNode) {
                        blockNodeMap.put(n.getId(), n);
                        blockStartNodes.add((BlockStartNode) n);
                    } else if (n instanceof BlockEndNode) {
                        BlockEndNode end = (BlockEndNode) n;
                        startToEndMap.put(end.getStartNode().getId(), end);
                    }
                }
                Map<String, Integer> branchCounts = computeBranchDirectInnerStageCounts(blockStartNodes);
                List<StageModel> rawStages = extractRawStages(
                        blockStartNodes, startToEndMap, branchCounts, null, null);
                sortStagesChronologically(rawStages);
                List<StageModel> consolidated = consolidateStages(rawStages, blockNodeMap, startToEndMap);
                return extractStageDurationsFromStages(consolidated);
            } catch (Throwable ignored) {
                // A corrupted or partially discarded historical FlowGraph is safely skipped.
            }
        }
        return Collections.emptyMap();
    }

    static void collectStageTrends(List<StageModel> stages, Map<String, List<Long>> historyMap,
                                   List<StageTrendModel> trends) {
        if (stages == null || stages.isEmpty() || historyMap == null || historyMap.isEmpty()) {
            return;
        }
        Map<String, Integer> plainNameTotalCount = new HashMap<>();
        countPlainStageNames(stages, plainNameTotalCount);
        Map<String, Integer> pathOccurrence = new HashMap<>();
        collectStageTrendsRecursive(stages, "", pathOccurrence, plainNameTotalCount, historyMap, trends);
    }

    private static void countPlainStageNames(List<StageModel> stages, Map<String, Integer> plainNameTotalCount) {
        if (stages == null) {
            return;
        }
        for (StageModel stage : stages) {
            if (stage == null) {
                continue;
            }
            if (stage.getName() != null && !stage.getName().trim().isEmpty()) {
                plainNameTotalCount.merge(stage.getName(), 1, Integer::sum);
            }
            if (stage.getChildren() != null && !stage.getChildren().isEmpty()) {
                countPlainStageNames(stage.getChildren(), plainNameTotalCount);
            }
        }
    }

    private static void collectStageTrendsRecursive(
            List<StageModel> stages,
            String parentPath,
            Map<String, Integer> pathOccurrence,
            Map<String, Integer> plainNameTotalCount,
            Map<String, List<Long>> historyMap,
            List<StageTrendModel> trends) {
        if (stages == null) {
            return;
        }
        for (StageModel stage : stages) {
            if (stage == null || stage.getName() == null || stage.getName().trim().isEmpty()) {
                continue;
            }
            String stageName = stage.getName();
            String pathKey = parentPath.isEmpty() ? stageName : (parentPath + " / " + stageName);
            int occ = pathOccurrence.merge(pathKey, 1, Integer::sum);
            boolean isUniquePlainName = plainNameTotalCount.getOrDefault(stageName, 0) <= 1;

            if (!isSkippedStageStatus(stage.getStatus())) {
                String trendKey = buildStageTrendKey(parentPath, stageName, occ);
                List<Long> priorDurations = historyMap.get(trendKey);
                if ((priorDurations == null || priorDurations.isEmpty()) && isUniquePlainName) {
                    priorDurations = historyMap.get(stageName);
                }
                StageTrendModel trend = calculateStageTrendFromDurations(stage, priorDurations);
                if (trend != null) {
                    trends.add(trend);
                }
            }

            if (stage.getChildren() != null && !stage.getChildren().isEmpty()) {
                collectStageTrendsRecursive(
                        stage.getChildren(), pathKey, pathOccurrence, plainNameTotalCount, historyMap, trends);
            }
        }
    }

    private static StageTrendModel calculateStageTrendFromDurations(StageModel stage, List<Long> priorDurations) {
        if (stage == null || stage.getName() == null || stage.getDurationMillis() <= 0L) {
            return null;
        }
        if (priorDurations == null || priorDurations.isEmpty()) {
            return null;
        }
        long total = 0L;
        int validCount = 0;
        for (Long duration : priorDurations) {
            if (duration != null && duration > 0L) {
                total += duration;
                validCount++;
            }
        }
        if (validCount == 0) {
            return null;
        }
        long average = total / validCount;
        if (average <= 0L) {
            return null;
        }

        double difference = (double) (stage.getDurationMillis() - average);
        double percentage = (difference / (double) average) * 100.0;
        StageTrendModel trend = new StageTrendModel();
        trend.setStageId(stage.getId());
        trend.setAvgDurationMillis(average);
        trend.setVariancePercent(percentage);
        trend.setFormattedVariance(String.format(java.util.Locale.ROOT, "%+.0f%%", percentage));
        trend.setSpike(percentage >= 30.0 && difference >= 3000.0);
        trend.setFaster(percentage <= -20.0 && difference <= -3000.0);
        return trend;
    }

    private static void applyStageTrends(List<StageModel> stages, List<StageTrendModel> trends) {
        if (stages == null || stages.isEmpty() || trends == null || trends.isEmpty()) {
            return;
        }
        Map<String, StageTrendModel> trendsByStageId = new HashMap<>();
        for (StageTrendModel trend : trends) {
            if (trend != null && trend.getStageId() != null) {
                trendsByStageId.put(trend.getStageId(), trend);
            }
        }
        applyStageTrends(stages, trendsByStageId);
    }

    private static void applyStageTrends(List<StageModel> stages,
                                         Map<String, StageTrendModel> trendsByStageId) {
        if (stages == null) {
            return;
        }
        for (StageModel stage : stages) {
            StageTrendModel trend = trendsByStageId.get(stage.getId());
            if (trend != null) {
                stage.setAvgDurationMillis(trend.getAvgDurationMillis());
                stage.setVariancePercent(trend.getVariancePercent());
                stage.setFormattedVariance(trend.getFormattedVariance());
                stage.setSpike(trend.isSpike());
                stage.setFaster(trend.isFaster());
            }
            applyStageTrends(stage.getChildren(), trendsByStageId);
        }
    }

    public static String formatDuration(long millis) {
        if (millis <= 0) return "0s";
        long seconds = millis / 1000;
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        long remSeconds = seconds % 60;
        if (minutes < 60) return minutes + "m " + remSeconds + "s";
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        return hours + "h " + remMinutes + "m";
    }

    public static String formatBytes(long bytes) {
        if (bytes <= 0) return "0 B";
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        char pre = "KMGTPE".charAt(exp - 1);
        return String.format(java.util.Locale.US, "%.1f %cB", bytes / Math.pow(1024, exp), pre);
    }

    /**
     * Builds summary of a Job including recent runs and parameters.
     */
    public static JobSummaryModel buildJobSummary(WorkflowJob job) {
        JobSummaryModel model = new JobSummaryModel();
        model.setName(job.getName());
        model.setFullName(job.getFullName());
        model.setUrl(job.getUrl());
        model.setHorizonUrl(job.getUrl() + "horizon/");
        model.setDescription(job.getDescription());
        model.setBuildable(job.isBuildable());
        model.setParameterized(job.isParameterized());
        model.setWeatherScore(job.getBuildHealth().getScore());

        WorkflowRun lastBuild = job.getLastBuild();
        if (lastBuild != null) {
            model.setLastBuildNumber(lastBuild.getNumber());
        }
        WorkflowRun lastSuccess = job.getLastSuccessfulBuild();
        if (lastSuccess != null) {
            model.setLastSuccessfulBuildNumber(lastSuccess.getNumber());
        }
        WorkflowRun lastFailed = job.getLastFailedBuild();
        if (lastFailed != null) {
            model.setLastFailedBuildNumber(lastFailed.getNumber());
        }

        // Populate parameters if parameterized
        if (job.isParameterized()) {
            hudson.model.ParametersDefinitionProperty prop = job.getProperty(hudson.model.ParametersDefinitionProperty.class);
            if (prop != null) {
                for (hudson.model.ParameterDefinition pd : prop.getParameterDefinitions()) {
                    JobParameterModel param = new JobParameterModel();
                    param.setName(pd.getName());
                    param.setType(pd.getType());
                    param.setDescription(pd.getDescription());
                    hudson.model.ParameterValue defParamVal = pd.getDefaultParameterValue();
                    if (defParamVal != null) {
                        param.setDefaultValue(String.valueOf(defParamVal.getValue()));
                    }
                    if (pd instanceof hudson.model.ChoiceParameterDefinition) {
                        param.setChoices(((hudson.model.ChoiceParameterDefinition) pd).getChoices());
                    }
                    model.getParameters().add(param);
                }
            }
        }

        // Collect recent runs (up to 30), using cached RunSummaryModel for completed builds
        List<RunSummaryModel> runs = new ArrayList<>();
        int count = 0;
        for (WorkflowRun r : job.getBuilds()) {
            if (count++ >= 30) {
                break;
            }
            runs.add(getOrBuildRunSummary(r));
        }
        model.setRuns(runs);

        // Collect queued items for this job
        List<QueueItemModel> queueItems = new ArrayList<>();
        try {
            jenkins.model.Jenkins j = jenkins.model.Jenkins.getInstanceOrNull();
            if (j != null) {
                hudson.model.Queue queue = j.getQueue();
                if (queue != null) {
                    for (hudson.model.Queue.Item item : queue.getItems()) {
                        if (item != null && job.equals(item.task)) {
                            QueueItemModel qm = new QueueItemModel();
                            qm.setId(item.getId());
                            qm.setWhy(item.getWhy());
                            qm.setInQueueSince(item.getInQueueSince());
                            long durationInQueue = Math.max(0, System.currentTimeMillis() - item.getInQueueSince());
                            qm.setTimeInQueue(formatDuration(durationInQueue));
                            qm.setBlocked(item.isBlocked());
                            qm.setBuildable(item.isBuildable());
                            qm.setStuck(item.isStuck());

                            try {
                                qm.setCanCancel(item.hasCancelPermission());
                            } catch (Throwable t) {
                                qm.setCanCancel(job.hasPermission(hudson.model.Item.CANCEL));
                            }

                            if (item.getCauses() != null) {
                                for (hudson.model.Cause c : item.getCauses()) {
                                    if (c != null) {
                                        if (c.getShortDescription() != null) {
                                            qm.getCauses().add(c.getShortDescription());
                                        }
                                        if (qm.getTriggeredByUserId() == null && c instanceof hudson.model.Cause.UserIdCause) {
                                            hudson.model.Cause.UserIdCause uic = (hudson.model.Cause.UserIdCause) c;
                                            String uId = uic.getUserId();
                                            if (uId != null) {
                                                qm.setTriggeredByUserId(uId);
                                                if (!uId.trim().isEmpty()) {
                                                    qm.setTriggeredByUserUrl("/user/" + uId + "/");
                                                }
                                            }
                                            qm.setTriggeredByUserName(uic.getUserName());
                                        }
                                    }
                                }
                            }

                            hudson.model.ParametersAction pa = item.getAction(hudson.model.ParametersAction.class);
                            if (pa != null && pa.getParameters() != null) {
                                Map<String, String> pMap = new LinkedHashMap<>();
                                for (hudson.model.ParameterValue pv : pa.getParameters()) {
                                    if (pv != null && pv.getName() != null && pv.getValue() != null) {
                                        pMap.put(pv.getName(), String.valueOf(pv.getValue()));
                                    }
                                }
                                qm.setParameters(pMap);
                            }

                            queueItems.add(qm);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        model.setQueueItems(queueItems);

        return model;
    }

    private static RunSummaryModel getOrBuildRunSummary(WorkflowRun run) {
        if (run == null) {
            return new RunSummaryModel();
        }
        if (run.isBuilding()) {
            RunSummaryModel liveSummary = new RunSummaryModel();
            populateSummaryMetadata(run, liveSummary);
            return liveSummary;
        }
        String cacheKey = null;
        try {
            cacheKey = run.getExternalizableId();
        } catch (Throwable ignored) {
        }
        if (cacheKey != null) {
            RunSummaryModel cached = COMPLETED_RUN_SUMMARY_CACHE.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        boolean wasCompletedBefore = !run.isBuilding();
        RunSummaryModel summary = new RunSummaryModel();
        populateSummaryMetadata(run, summary);
        if (wasCompletedBefore && !run.isBuilding() && cacheKey != null) {
            COMPLETED_RUN_SUMMARY_CACHE.put(cacheKey, summary);
        }
        return summary;
    }

    private static void populateFastHeaderMetadata(WorkflowRun run, RunSummaryModel summary) {
        summary.setNumber(run.getNumber());
        summary.setId(run.getId());
        summary.setDisplayName(run.getDisplayName());
        boolean building = run.isBuilding();
        summary.setBuilding(building);
        long startTime = run.getStartTimeInMillis();
        summary.setTimestamp(startTime);
        long runDuration = run.getDuration();
        summary.setDuration(runDuration > 0L ? runDuration : (startTime > 0L ? Math.max(0L, System.currentTimeMillis() - startTime) : 0L));
        summary.setUrl(run.getUrl());
        summary.setHorizonUrl(run.getUrl() + "horizon/");

        Result result = run.getResult();
        if (building) {
            summary.setResult("IN_PROGRESS");
            try {
                org.jenkinsci.plugins.workflow.support.steps.input.InputAction inputAction =
                        run.getAction(org.jenkinsci.plugins.workflow.support.steps.input.InputAction.class);
                if (inputAction != null) {
                    List<org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution> executions = inputAction.getExecutions();
                    if (executions != null && !executions.isEmpty()) {
                        summary.setPausedForInput(true);
                    }
                }
            } catch (Throwable ignored) {
            }
        } else if (result != null) {
            summary.setResult(result.toString());
        } else {
            summary.setResult("UNKNOWN");
        }
    }

    private static void populateSummaryMetadata(WorkflowRun run, RunSummaryModel summary) {
        populateFastHeaderMetadata(run, summary);

        // Causes & Trigger Identity
        for (hudson.model.Cause c : run.getCauses()) {
            if (c != null) {
                if (c.getShortDescription() != null) {
                    summary.getCauses().add(c.getShortDescription());
                }
                if (summary.getTriggeredByUserId() == null && c instanceof hudson.model.Cause.UserIdCause) {
                    hudson.model.Cause.UserIdCause uic = (hudson.model.Cause.UserIdCause) c;
                    String uId = uic.getUserId();
                    if (uId != null) {
                        summary.setTriggeredByUserId(uId);
                        if (!uId.trim().isEmpty()) {
                            summary.setTriggeredByUserUrl("/user/" + uId + "/");
                        }
                    }
                    summary.setTriggeredByUserName(uic.getUserName());
                } else if (summary.getUpstreamProject() == null && c instanceof hudson.model.Cause.UpstreamCause) {
                    hudson.model.Cause.UpstreamCause uc = (hudson.model.Cause.UpstreamCause) c;
                    summary.setUpstreamProject(uc.getUpstreamProject());
                    summary.setUpstreamBuild(uc.getUpstreamBuild());
                    String upUrl = uc.getUpstreamUrl();
                    if (upUrl != null && !upUrl.isEmpty()) {
                        if (!upUrl.startsWith("/")) {
                            upUrl = "/" + upUrl;
                        }
                        if (!upUrl.endsWith("/")) {
                            upUrl = upUrl + "/";
                        }
                        summary.setUpstreamUrl(upUrl);
                    }
                }
            }
        }

        // Parameters
        hudson.model.ParametersAction pa = run.getAction(hudson.model.ParametersAction.class);
        if (pa != null && pa.getParameters() != null) {
            Map<String, hudson.model.ParameterDefinition> defMap = new HashMap<>();
            try {
                if (run.getParent().isParameterized()) {
                    hudson.model.ParametersDefinitionProperty prop = run.getParent().getProperty(hudson.model.ParametersDefinitionProperty.class);
                    if (prop != null && prop.getParameterDefinitions() != null) {
                        for (hudson.model.ParameterDefinition pd : prop.getParameterDefinitions()) {
                            if (pd != null) {
                                defMap.put(pd.getName(), pd);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            List<BuildParameterModel> bParams = new ArrayList<>();
            for (hudson.model.ParameterValue pv : pa.getParameters()) {
                if (pv != null && pv.getName() != null) {
                    BuildParameterModel bpm = new BuildParameterModel();
                    bpm.setName(pv.getName());
                    boolean sensitive = pv.isSensitive();
                    bpm.setSensitive(sensitive);

                    if (sensitive) {
                        bpm.setValue("********");
                        summary.getParameters().put(pv.getName(), "********");
                    } else if (pv.getValue() != null) {
                        String strVal = String.valueOf(pv.getValue());
                        bpm.setValue(strVal);
                        summary.getParameters().put(pv.getName(), strVal);
                    } else {
                        bpm.setValue("");
                        summary.getParameters().put(pv.getName(), "");
                    }

                    String typeName = pv.getClass().getSimpleName();
                    if (typeName.endsWith("ParameterValue")) {
                        typeName = typeName.substring(0, typeName.length() - "ParameterValue".length());
                    }
                    bpm.setType(typeName);

                    String desc = pv.getDescription();
                    if ((desc == null || desc.trim().isEmpty()) && defMap.containsKey(pv.getName())) {
                        hudson.model.ParameterDefinition pd = defMap.get(pv.getName());
                        if (pd != null) {
                            desc = pd.getDescription();
                        }
                    }
                    bpm.setDescription(desc != null ? desc : "");

                    bParams.add(bpm);
                }
            }
            summary.setBuildParameters(bParams);
        }

        // Branch extraction (Multibranch or Git)
        if (summary.getBranch() == null && run.getParent().getParent() instanceof org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject) {
            summary.setBranch(run.getParent().getDisplayName());
        }

        // Git SCM details & ChangeLog
        int changeCount = 0;
        Set<String> culpritNames = new LinkedHashSet<>();
        for (ChangeLogSet<? extends ChangeLogSet.Entry> changeSet : run.getChangeSets()) {
            for (ChangeLogSet.Entry entry : changeSet) {
                changeCount++;
                if (summary.getCommitSha() == null && entry.getCommitId() != null) {
                    summary.setCommitSha(entry.getCommitId());
                }
                if (summary.getCommitMessage() == null && entry.getMsg() != null) {
                    summary.setCommitMessage(EncodingUtils.fixMojibake(entry.getMsg()));
                }
                if (entry.getAuthor() != null) {
                    String authorName = EncodingUtils.fixMojibake(entry.getAuthor().getDisplayName());
                    if (summary.getCommitAuthor() == null) {
                        summary.setCommitAuthor(authorName);
                    }
                    if (authorName != null && !authorName.trim().isEmpty()) {
                        culpritNames.add(authorName);
                    }
                }
            }
        }
        summary.setChangeSetCount(changeCount);

        // Fallback Git action extraction if commit SHA or branch not found from ChangeLog
        if (summary.getCommitSha() == null || summary.getBranch() == null) {
            for (hudson.model.Action a : run.getAllActions()) {
                if (a != null) {
                    String actionName = a.getClass().getName();
                    if (summary.getCommitSha() == null && actionName.contains("SCMRevisionAction")) {
                        try {
                            Object rev = a.getClass().getMethod("getRevision").invoke(a);
                            if (rev != null) {
                                try {
                                    Object h = rev.getClass().getMethod("getHash").invoke(rev);
                                    if (h != null) {
                                        summary.setCommitSha(String.valueOf(h));
                                    }
                                } catch (Throwable t) {
                                    summary.setCommitSha(String.valueOf(rev));
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    } else if (actionName.contains("BuildData")) {
                        try {
                            Object rev = a.getClass().getMethod("getLastBuiltRevision").invoke(a);
                            if (rev != null) {
                                if (summary.getCommitSha() == null) {
                                    Object sha = rev.getClass().getMethod("getSha1String").invoke(rev);
                                    if (sha != null) {
                                        summary.setCommitSha(String.valueOf(sha));
                                    }
                                }
                                if (summary.getBranch() == null) {
                                    java.util.Collection<?> branches = (java.util.Collection<?>) rev.getClass().getMethod("getBranches").invoke(rev);
                                    if (branches != null && !branches.isEmpty()) {
                                        Object firstBranch = branches.iterator().next();
                                        if (firstBranch != null) {
                                            Object bName = firstBranch.getClass().getMethod("getName").invoke(firstBranch);
                                            if (bName != null) {
                                                String branchStr = String.valueOf(bName);
                                                // strip remote prefix like "refs/remotes/origin/"
                                                int lastSlash = branchStr.lastIndexOf('/');
                                                summary.setBranch(lastSlash >= 0 ? branchStr.substring(lastSlash + 1) : branchStr);
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }

        // SCM Web Links (GitHub, GitLab, Bitbucket, Azure DevOps, Gitea, etc.)
        ScmLinkResolver.ScmLinks scmLinks = ScmLinkResolver.resolve(run, summary.getCommitSha(), summary.getBranch());
        if (scmLinks != null) {
            summary.setRepositoryUrl(scmLinks.getRepositoryUrl());
            summary.setCommitUrl(scmLinks.getCommitUrl());
            summary.setBranchUrl(scmLinks.getBranchUrl());
        }

        // Culprits: derive from this run's changeset authors or persisted culpritIds without
        // calling run.getCulprits() (which recursively walks backwards across build history on disk).
        try {
            if (culpritNames.isEmpty()) {
                Set<String> culpritIds = run.getCulpritIds();
                if (culpritIds != null && !culpritIds.isEmpty()) {
                    for (String cId : culpritIds) {
                        if (cId != null && !cId.trim().isEmpty()) {
                            hudson.model.User u = hudson.model.User.getById(cId, false);
                            culpritNames.add(EncodingUtils.fixMojibake(u != null ? u.getDisplayName() : cId));
                        }
                    }
                }
            }
            summary.getCulprits().addAll(culpritNames);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isStepNode(FlowNode node) {
        String funcName = node.getDisplayFunctionName();
        if (funcName == null || funcName.isEmpty()) {
            return false;
        }
        if ("stage".equals(funcName) || "parallel".equals(funcName) || "getContext".equals(funcName) || "script".equals(funcName)) {
            return false;
        }
        if ("{".equals(funcName) || "}".equals(funcName) || funcName.startsWith("//")) {
            return false;
        }
        return (node instanceof StepNode) || (node.getAction(LogAction.class) != null);
    }

    private static StageModel createStageModel(FlowNode startNode, String stageName, BlockEndNode endNode, String defaultAgent) {
        StageModel stage = new StageModel();
        stage.setId(startNode.getId());
        String cleanStageName = EncodingUtils.fixMojibake(stageName);
        stage.setName(cleanStageName);
        stage.setAgent(defaultAgent);

        if (cleanStageName != null && cleanStageName.toLowerCase(java.util.Locale.ROOT).matches(".*\\boptional\\b.*")) {
            stage.setOptional(true);
        }

        long startTime = TimingAction.getStartTime(startNode);
        stage.setStartTimeMillis(startTime);

        if (endNode != null) {
            long endTime = TimingAction.getStartTime(endNode);
            stage.setDurationMillis(Math.max(0, endTime - startTime));
        } else if (startNode.isActive()) {
            stage.setDurationMillis(System.currentTimeMillis() - startTime);
        }

        // Status & Condition analysis
        TagsAction tags = startNode.getAction(TagsAction.class);
        String syntheticType = detectSyntheticStageType(tags, cleanStageName);
        if (syntheticType != null) {
            stage.setSyntheticType(syntheticType);
        }
        if (tags != null) {
            String stageStatus = tags.getTagValue("STAGE_STATUS");
            if ("SKIPPED_FOR_CONDITIONAL".equals(stageStatus)) {
                stage.setStatus("SKIPPED_CONDITIONAL");
                stage.setSkipReason("when condition evaluated to false");
                return stage;
            } else if ("SKIPPED_FOR_FAILURE".equals(stageStatus)) {
                stage.setStatus("SKIPPED_UPSTREAM");
                stage.setSkipReason("Skipped due to upstream failure");
                return stage;
            } else if ("SKIPPED_FOR_UNSTABLE".equals(stageStatus)) {
                stage.setStatus("SKIPPED_UNSTABLE");
                stage.setSkipReason("Skipped due to unstable upstream");
                return stage;
            }
        }

        ErrorAction errorAction = startNode.getAction(ErrorAction.class);
        if (endNode != null && errorAction == null) {
            errorAction = endNode.getAction(ErrorAction.class);
        }

        if (errorAction != null) {
            Throwable th = errorAction.getError();
            if (isTimeoutThrowable(th)) {
                stage.setTimedOut(true);
            }
            boolean isAborted = (th instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException)
                    || (th.getMessage() != null && th.getMessage().toLowerCase(java.util.Locale.ROOT).contains("abort"))
                    || (th.getClass().getName().contains("Interrupted"));
            if (isAborted) {
                stage.setStatus("ABORTED");
                stage.setError(EncodingUtils.fixMojibake(th.getMessage() != null ? th.getMessage() : "Stage was aborted"));
            } else {
                stage.setStatus("FAILED");
                stage.setError(EncodingUtils.fixMojibake(th.getMessage() != null ? th.getMessage() : "Stage failed"));
            }
        } else if (startNode.isActive()) {
            stage.setStatus("IN_PROGRESS");
        } else {
            stage.setStatus("SUCCESS");
        }

        return stage;
    }

    /**
     * Recursively searches for a stage by ID across top-level and parallel child stages.
     */
    public static StageModel findStageById(List<StageModel> stages, String stageId) {
        if (stages == null || stageId == null || stageId.isEmpty()) {
            return null;
        }
        for (StageModel st : stages) {
            if (stageId.equals(st.getId())) {
                return st;
            }
            if (st.getChildren() != null && !st.getChildren().isEmpty()) {
                StageModel found = findStageById(st.getChildren(), stageId);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static StepModel createStepModel(FlowNode node, Map<String, BlockEndNode> startToEndMap, long[] nextStrictlyGreaterTime, int nodeIndex) {
        StepModel step = new StepModel();
        step.setId(node.getId());
        step.setName(EncodingUtils.fixMojibake(node.getDisplayFunctionName()));
        String dispName = EncodingUtils.fixMojibake(node.getDisplayName());
        if (dispName != null) {
            if (dispName.endsWith(" : Start")) {
                dispName = dispName.substring(0, dispName.length() - " : Start".length()).trim();
            }
            if (dispName.endsWith(" : Body")) {
                dispName = dispName.substring(0, dispName.length() - " : Body".length()).trim();
            }
        }
        step.setDisplayName(dispName);

        try {
            String argsStr = ArgumentsAction.getStepArgumentsAsString(node);
            if (argsStr == null || argsStr.trim().isEmpty()) {
                Map<String, Object> args = ArgumentsAction.getArguments(node);
                if (!args.isEmpty()) {
                    List<String> parts = new ArrayList<>();
                    for (Map.Entry<String, Object> entry : args.entrySet()) {
                        String key = entry.getKey();
                        Object rawVal = entry.getValue();
                        String val = rawVal != null ? rawVal.toString().trim() : "";
                        if (val.isEmpty() || "OVERSIZE_VALUE".equals(val) || "OVERSIZE_VALUE".equals(key)) {
                            continue;
                        }
                        if ("<anonymous>".equals(key)) {
                            parts.add(val);
                        } else {
                            parts.add(key + ": " + val);
                        }
                    }
                    if (!parts.isEmpty()) {
                        argsStr = String.join(", ", parts);
                    }
                }
            }
            if (argsStr != null && !argsStr.trim().isEmpty()) {
                step.setArguments(EncodingUtils.fixMojibake(argsStr.trim()));
            }
        } catch (Throwable ignored) {}

        if (step.getName() != null && step.getName().toLowerCase(java.util.Locale.ROOT).contains("optional")
                || (step.getDisplayName() != null && step.getDisplayName().toLowerCase(java.util.Locale.ROOT).contains("optional"))) {
            step.setOptional(true);
        }

        long startTime = TimingAction.getStartTime(node);
        step.setStartTimeMillis(startTime);
        step.setHasLogs(node.getAction(LogAction.class) != null);

        // Calculate step execution duration
        long duration = 0;
        if (startToEndMap != null && startToEndMap.containsKey(node.getId())) {
            BlockEndNode end = startToEndMap.get(node.getId());
            if (end != null) {
                long endTime = TimingAction.getStartTime(end);
                duration = Math.max(0, endTime - startTime);
            }
        } else if (nextStrictlyGreaterTime != null && nodeIndex >= 0 && nodeIndex < nextStrictlyGreaterTime.length) {
            long nextTime = nextStrictlyGreaterTime[nodeIndex];
            if (nextTime > startTime) {
                duration = nextTime - startTime;
            }
        }
        if (duration == 0 && node.isActive()) {
            duration = Math.max(0, System.currentTimeMillis() - startTime);
        }
        step.setDurationMillis(duration);
        step.setSelfDurationMillis(duration);

        BlockEndNode stepEnd = startToEndMap != null ? startToEndMap.get(node.getId()) : null;
        TagsAction stepTags = node.getAction(TagsAction.class);
        if (stepTags != null) {
            String tagStatus = stepTags.getTagValue("STAGE_STATUS");
            if (tagStatus != null && tagStatus.startsWith("SKIPPED")) {
                step.setStatus("SKIPPED");
                return step;
            }
        }

        ErrorAction ea = node.getAction(ErrorAction.class);
        if (ea == null && stepEnd != null) {
            ea = stepEnd.getAction(ErrorAction.class);
        }
        if (ea != null) {
            Throwable th = ea.getError();
            if (isTimeoutThrowable(th)) {
                step.setTimedOut(true);
            }
            boolean isAborted = (th instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException)
                    || (th.getMessage() != null && th.getMessage().toLowerCase(java.util.Locale.ROOT).contains("abort"))
                    || (th.getClass().getName().contains("Interrupted"));
            if (isAborted) {
                step.setStatus("ABORTED");
                step.setError(EncodingUtils.fixMojibake(th.getMessage() != null ? th.getMessage() : "Step was aborted"));
            } else {
                step.setStatus("FAILED");
                step.setError(EncodingUtils.fixMojibake(th.getMessage() != null ? th.getMessage() : "Step failed"));
            }
        } else {
            org.jenkinsci.plugins.workflow.actions.WarningAction wa = node.getAction(org.jenkinsci.plugins.workflow.actions.WarningAction.class);
            if (wa == null && stepEnd != null) {
                wa = stepEnd.getAction(org.jenkinsci.plugins.workflow.actions.WarningAction.class);
            }
            if (wa != null) {
                step.setStatus("UNSTABLE");
                String waMsg = wa.getMessage();
                if (waMsg != null && waMsg.toLowerCase(java.util.Locale.ROOT).contains("optional")) {
                    step.setOptional(true);
                }
            } else if (node.isActive()) {
                step.setStatus("IN_PROGRESS");
            } else {
                step.setStatus("SUCCESS");
            }
        }

        return step;
    }

    static String formatMatrixAxes(String rawAxes, boolean shortFormat) {
        if (rawAxes == null || rawAxes.trim().isEmpty()) {
            return "";
        }
        String[] parts = rawAxes.split(",\\s*");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            int eqIdx = part.indexOf('=');
            if (eqIdx != -1) {
                String key = part.substring(0, eqIdx).trim();
                String val = part.substring(eqIdx + 1).trim();
                if ((val.startsWith("'") && val.endsWith("'")) || (val.startsWith("\"") && val.endsWith("\""))) {
                    val = val.substring(1, val.length() - 1).trim();
                }
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                if (shortFormat) {
                    sb.append(val);
                } else {
                    sb.append(key).append(": ").append(val);
                }
            } else {
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                sb.append(part);
            }
        }
        return sb.toString();
    }

    static boolean isParallelChildOf(FlowNode childNode, FlowNode parentNode) {
        if (childNode == null || parentNode == null) {
            return false;
        }
        if (childNode.getAction(ThreadNameAction.class) != null) {
            return true;
        }
        try {
            for (BlockStartNode bsn : childNode.iterateEnclosingBlocks()) {
                if (bsn.getId().equals(parentNode.getId())) {
                    break;
                }
                if (bsn.getAction(ThreadNameAction.class) != null) {
                    return true;
                }
                if (bsn instanceof StepStartNode) {
                    StepDescriptor desc = ((StepStartNode) bsn).getDescriptor();
                    if (desc != null && "parallel".equals(desc.getFunctionName())) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    static List<StageModel> consolidateStages(
            List<StageModel> stages,
            Map<String, FlowNode> nodeMap,
            Map<String, BlockEndNode> startToEndMap) {
        if (stages == null || stages.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, StageModel> stageById = new HashMap<>();
        for (StageModel s : stages) {
            if (s != null && s.getId() != null) {
                stageById.put(s.getId(), s);
            }
        }

        Map<String, String> parentIdByStageId = new HashMap<>();
        Set<String> parallelChildIds = new HashSet<>();

        for (StageModel s : stages) {
            if (s == null || s.getId() == null) {
                continue;
            }
            FlowNode sNode = nodeMap != null ? nodeMap.get(s.getId()) : null;
            StageModel parentStage = null;
            boolean isParallelChild = false;

            // 1. Primary resolution: Use FlowNode enclosing blocks hierarchy
            if (sNode != null) {
                try {
                    for (BlockStartNode bsn : sNode.iterateEnclosingBlocks()) {
                        StageModel candidate = stageById.get(bsn.getId());
                        if (candidate != null && candidate != s) {
                            parentStage = candidate;
                            FlowNode parentNode = nodeMap.get(candidate.getId());
                            isParallelChild = isParallelChildOf(sNode, parentNode);
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            } else if (startToEndMap != null) {
                // Secondary fallback ONLY for synthetic graphs or unit-test mocks where nodeMap is absent:
                // pick the innermost enclosing stage range (largest start ID < sId with end ID > sId).
                long sId = parseStageIdNumeric(s.getId());
                if (sId > 0L) {
                    long bestParentStart = -1L;
                    for (StageModel candidateParent : stages) {
                        if (candidateParent == null || candidateParent == s) {
                            continue;
                        }
                        BlockEndNode parentEnd = startToEndMap.get(candidateParent.getId());
                        if (parentEnd != null) {
                            long parentStartId = parseStageIdNumeric(candidateParent.getId());
                            long parentEndId = parseStageIdNumeric(parentEnd.getId());
                            if (parentStartId > 0L && sId > parentStartId && sId < parentEndId && parentStartId > bestParentStart) {
                                bestParentStart = parentStartId;
                                parentStage = candidateParent;
                                isParallelChild = s.isParallelBranch();
                            }
                        }
                    }
                }
            }

            if (parentStage != null && parentStage.getId() != null) {
                parentIdByStageId.put(s.getId(), parentStage.getId());
                if (isParallelChild) {
                    parallelChildIds.add(s.getId());
                }
            }
        }

        return consolidateStageHierarchy(stages, parentIdByStageId, parallelChildIds);
    }

    static List<StageModel> consolidateStageHierarchy(
            List<StageModel> stages,
            Map<String, String> parentIdByStageId,
            Set<String> parallelChildIds) {
        if (stages == null || stages.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, StageModel> stageById = new HashMap<>();
        for (StageModel s : stages) {
            if (s != null && s.getId() != null) {
                stageById.put(s.getId(), s);
            }
        }

        Map<String, List<StageModel>> parallelChildrenMap = new LinkedHashMap<>();
        Map<String, List<StageModel>> sequentialChildrenMap = new LinkedHashMap<>();
        List<StageModel> rootStages = new ArrayList<>();

        for (StageModel s : stages) {
            if (s == null || s.getId() == null) {
                continue;
            }
            String parentId = parentIdByStageId != null ? parentIdByStageId.get(s.getId()) : null;
            StageModel parentStage = (parentId != null && !parentId.equals(s.getId())) ? stageById.get(parentId) : null;
            if (parentStage != null) {
                boolean isPar = parallelChildIds != null && parallelChildIds.contains(s.getId());
                if (isPar) {
                    s.setParallelBranch(true);
                    parallelChildrenMap.computeIfAbsent(parentStage.getId(), k -> new ArrayList<>()).add(s);
                } else {
                    s.setParallelBranch(false);
                    sequentialChildrenMap.computeIfAbsent(parentStage.getId(), k -> new ArrayList<>()).add(s);
                }
            } else {
                rootStages.add(s);
            }
        }

        List<StageModel> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        for (StageModel root : rootStages) {
            result.addAll(consolidateSequentialSubtree(root, parallelChildrenMap, sequentialChildrenMap, visited));
        }
        return result;
    }

    private static List<StageModel> consolidateSequentialSubtree(
            StageModel stage,
            Map<String, List<StageModel>> parallelChildrenMap,
            Map<String, List<StageModel>> sequentialChildrenMap,
            Set<String> visited) {
        if (stage == null || stage.getId() == null || !visited.add(stage.getId())) {
            return Collections.emptyList();
        }

        List<StageModel> rawPar = parallelChildrenMap.get(stage.getId());
        List<StageModel> resolvedPar = new ArrayList<>();
        if (rawPar != null) {
            for (StageModel pc : rawPar) {
                StageModel resolvedBranch = consolidateBranchSubtree(pc, parallelChildrenMap, sequentialChildrenMap, visited);
                if (resolvedBranch != null) {
                    resolvedPar.add(resolvedBranch);
                }
            }
        }

        List<StageModel> rawSeq = sequentialChildrenMap.get(stage.getId());
        List<StageModel> resolvedSeq = new ArrayList<>();
        if (rawSeq != null) {
            for (StageModel sc : rawSeq) {
                resolvedSeq.addAll(consolidateSequentialSubtree(sc, parallelChildrenMap, sequentialChildrenMap, visited));
            }
        }

        if (!resolvedPar.isEmpty()) {
            applyMatrixMetadataToParent(stage, resolvedPar);
            stage.setChildren(resolvedPar);
            syncParallelParentFromChildren(stage);
            if (resolvedSeq.isEmpty()) {
                return Collections.singletonList(stage);
            }
            pruneStepsBelongingToStages(stage, resolvedSeq);
            List<StageModel> combined = new ArrayList<>(resolvedSeq.size() + 1);
            combined.addAll(resolvedSeq);
            combined.add(stage);
            sortStagesChronologically(combined);
            return combined;
        }

        if (!resolvedSeq.isEmpty()) {
            if (resolvedSeq.size() == 1) {
                StageModel onlyChild = resolvedSeq.get(0);
                mergeSingleSequentialChildIntoWrapper(stage, onlyChild);
                return Collections.singletonList(stage);
            }
            // Arbitrary N-level outer/intermediate sequential wrapper enclosing 2+ sequential stages:
            // flatten resolved children cleanly without emitting an empty outer wrapper card.
            return resolvedSeq;
        }

        return Collections.singletonList(stage);
    }

    private static StageModel consolidateBranchSubtree(
            StageModel branch,
            Map<String, List<StageModel>> parallelChildrenMap,
            Map<String, List<StageModel>> sequentialChildrenMap,
            Set<String> visited) {
        if (branch == null || branch.getId() == null || !visited.add(branch.getId())) {
            return null;
        }

        applyMatrixMetadataToBranch(branch);

        List<StageModel> rawPar = parallelChildrenMap.get(branch.getId());
        List<StageModel> resolvedPar = new ArrayList<>();
        if (rawPar != null) {
            for (StageModel pc : rawPar) {
                StageModel nestedBranch = consolidateBranchSubtree(pc, parallelChildrenMap, sequentialChildrenMap, visited);
                if (nestedBranch != null) {
                    resolvedPar.add(nestedBranch);
                }
            }
        }

        List<StageModel> rawSeq = sequentialChildrenMap.get(branch.getId());
        List<StageModel> resolvedSeq = new ArrayList<>();
        if (rawSeq != null) {
            for (StageModel sc : rawSeq) {
                resolvedSeq.addAll(consolidateSequentialSubtree(sc, parallelChildrenMap, sequentialChildrenMap, visited));
            }
        }

        if (!resolvedPar.isEmpty()) {
            // Nested parallel-inside-parallel branch
            applyMatrixMetadataToParent(branch, resolvedPar);
            if (!resolvedSeq.isEmpty()) {
                mergeMultipleSubStagesIntoBranch(branch, resolvedSeq, false);
            }
            branch.setChildren(resolvedPar);
            syncParallelParentFromChildren(branch);
            branch.setParallelBranch(true);
            return branch;
        }

        if (!resolvedSeq.isEmpty()) {
            if (resolvedSeq.size() == 1) {
                StageModel sub = resolvedSeq.get(0);
                mergeSingleSubStageIntoBranch(branch, sub);
            } else {
                mergeMultipleSubStagesIntoBranch(branch, resolvedSeq, true);
            }
        }

        branch.setParallelBranch(true);
        return branch;
    }

    private static void applyMatrixMetadataToBranch(StageModel child) {
        String rawMatrixStr = null;
        if (child.getName() != null && (child.getName().startsWith("Matrix - ") || child.getName().startsWith("Matrix: "))) {
            rawMatrixStr = child.getName().replaceFirst("^Matrix\\s*[-:]\\s*", "").trim();
        } else if (child.getBranchName() != null && (child.getBranchName().startsWith("Matrix - ") || child.getBranchName().startsWith("Matrix: "))) {
            rawMatrixStr = child.getBranchName().replaceFirst("^Matrix\\s*[-:]\\s*", "").trim();
        }
        if (rawMatrixStr != null) {
            child.setMatrix(true);
            String shortAxes = formatMatrixAxes(rawMatrixStr, true);
            String fullAxes = formatMatrixAxes(rawMatrixStr, false);
            child.setMatrixShortAxes(shortAxes);
            child.setMatrixCell(fullAxes);
            if (child.getName() != null && (child.getName().startsWith("Matrix - ") || child.getName().startsWith("Matrix: "))) {
                child.setName(!shortAxes.isEmpty() ? shortAxes : fullAxes);
            }
        }
    }

    private static void applyMatrixMetadataToParent(StageModel parent, List<StageModel> parallelChildren) {
        for (StageModel child : parallelChildren) {
            applyMatrixMetadataToBranch(child);
            if (child.isMatrix()) {
                parent.setMatrix(true);
            }
        }
    }

    private static void mergeSingleSequentialChildIntoWrapper(StageModel wrapper, StageModel child) {
        String childName = child.getName() != null ? child.getName().trim() : "";
        String wrapperName = wrapper.getName() != null ? wrapper.getName().trim() : "";
        if (!childName.isEmpty() && !childName.equalsIgnoreCase(wrapperName)) {
            if (child.getBranchName() != null && !child.getBranchName().trim().isEmpty()
                    && !child.getBranchName().trim().equalsIgnoreCase(childName)) {
                wrapper.setBranchName(childName + " \u2192 " + child.getBranchName().trim());
            } else {
                wrapper.setBranchName(childName);
            }
        } else if (child.getBranchName() != null && !child.getBranchName().trim().isEmpty()) {
            wrapper.setBranchName(child.getBranchName().trim());
        }

        mergeStepsPreservingSubStages(wrapper, child, null, null);
        if (child.getSubStages() != null && !child.getSubStages().isEmpty()) {
            wrapper.setSubStages(new ArrayList<>(child.getSubStages()));
        }
        if (wrapper.getDurationMillis() <= 0L && child.getDurationMillis() > 0L) {
            wrapper.setDurationMillis(child.getDurationMillis());
        }
        if ((wrapper.getAgent() == null || wrapper.getAgent().isEmpty()) && child.getAgent() != null) {
            wrapper.setAgent(child.getAgent());
        }
        if (child.isPausedForInput()) {
            wrapper.setPausedForInput(true);
        }
        if (child.getStatus() != null && !"SUCCESS".equalsIgnoreCase(child.getStatus())) {
            wrapper.setStatus(child.getStatus());
        }
        if (child.getSkipReason() != null && (wrapper.getSkipReason() == null || wrapper.getSkipReason().isEmpty())) {
            wrapper.setSkipReason(child.getSkipReason());
        }
        if (child.getError() != null && wrapper.getError() == null) {
            wrapper.setError(child.getError());
        }
        mergeStageArtifacts(wrapper, child);
        mergeStageTriageMetadata(wrapper, child);
        if (child.isMatrix()) {
            wrapper.setMatrix(true);
        }
        if (child.getChildren() != null && !child.getChildren().isEmpty()) {
            wrapper.setChildren(new ArrayList<>(child.getChildren()));
            syncParallelParentFromChildren(wrapper);
        }
    }

    private static void mergeSingleSubStageIntoBranch(StageModel child, StageModel sub) {
        if (child.isMatrix()) {
            if (sub.getName() != null && !sub.getName().trim().isEmpty()) {
                child.setName(sub.getName().trim());
                String axes = child.getMatrixShortAxes();
                child.setBranchName(axes != null && !axes.isEmpty() ? axes : sub.getName().trim());
            }
        } else {
            String subName = sub.getName() != null ? sub.getName().trim() : "";
            String childName = child.getName() != null ? child.getName().trim() : "";
            if (!subName.isEmpty() && !subName.equalsIgnoreCase(childName)) {
                if (sub.getBranchName() != null && !sub.getBranchName().trim().isEmpty()
                        && !sub.getBranchName().trim().equalsIgnoreCase(subName)) {
                    child.setBranchName(subName + " \u2192 " + sub.getBranchName().trim());
                } else {
                    child.setBranchName(subName);
                }
            } else if (sub.getBranchName() != null && !sub.getBranchName().trim().isEmpty()) {
                child.setBranchName(sub.getBranchName().trim());
            }
        }

        mergeStepsPreservingSubStages(child, sub, null, null);
        if (sub.getSubStages() != null && !sub.getSubStages().isEmpty()) {
            child.setSubStages(new ArrayList<>(sub.getSubStages()));
        }
        if (child.getDurationMillis() <= 0L && sub.getDurationMillis() > 0L) {
            child.setDurationMillis(sub.getDurationMillis());
        }
        if ((child.getAgent() == null || child.getAgent().isEmpty()) && sub.getAgent() != null) {
            child.setAgent(sub.getAgent());
        }
        if (sub.isPausedForInput()) {
            child.setPausedForInput(true);
        }
        if (sub.getStatus() != null && !"SUCCESS".equalsIgnoreCase(sub.getStatus())) {
            child.setStatus(sub.getStatus());
        }
        if (sub.getSkipReason() != null && (child.getSkipReason() == null || child.getSkipReason().isEmpty())) {
            child.setSkipReason(sub.getSkipReason());
        }
        if (sub.getError() != null && child.getError() == null) {
            child.setError(sub.getError());
        }
        mergeStageArtifacts(child, sub);
        mergeStageTriageMetadata(child, sub);
        if (sub.getChildren() != null && !sub.getChildren().isEmpty()) {
            if (sub.isMatrix()) {
                child.setMatrix(true);
            }
            child.setChildren(new ArrayList<>(sub.getChildren()));
            syncParallelParentFromChildren(child);
        }
    }

    private static void mergeMultipleSubStagesIntoBranch(
            StageModel child,
            List<StageModel> subStagesList,
            boolean updateBranchDisplaySummary) {
        long totalSubDur = 0L;
        List<String> subNames = new ArrayList<>();
        List<SubStageModel> subModels = new ArrayList<>(subStagesList.size());
        boolean subHasFailure = false;
        boolean subHasAborted = false;
        boolean subHasPaused = false;
        boolean subHasInProgress = false;
        boolean subHasUnstable = false;
        boolean subAllSkipped = true;
        String firstSkipStatus = null;
        String firstSkipReason = null;

        for (StageModel sub : subStagesList) {
            if (sub == null) {
                continue;
            }
            String cleanSubName = sub.getName() != null ? sub.getName().trim() : "";
            if (!cleanSubName.isEmpty()) {
                subNames.add(cleanSubName);
            }
            if (sub.getDurationMillis() > 0L) {
                totalSubDur += sub.getDurationMillis();
            }
            if ((child.getAgent() == null || child.getAgent().isEmpty()) && sub.getAgent() != null) {
                child.setAgent(sub.getAgent());
            }

            if (sub.getSubStages() != null && !sub.getSubStages().isEmpty()) {
                subModels.addAll(sub.getSubStages());
            } else {
                int stepCnt = sub.getSteps() != null ? sub.getSteps().size() : 0;
                subModels.add(new SubStageModel(
                        sub.getId(),
                        cleanSubName.isEmpty() ? "Sub-stage" : cleanSubName,
                        sub.getStatus() != null ? sub.getStatus() : "SUCCESS",
                        sub.getDurationMillis(),
                        stepCnt));
            }

            mergeStepsPreservingSubStages(
                    child,
                    sub,
                    sub.getId(),
                    cleanSubName.isEmpty() ? "Sub-stage" : cleanSubName);

            String subSt = sub.getStatus() != null ? sub.getStatus().toUpperCase(java.util.Locale.ROOT) : "SUCCESS";
            if (!subSt.startsWith("SKIPPED") && !"NOT_EXECUTED".equals(subSt)) {
                subAllSkipped = false;
            } else if (firstSkipStatus == null) {
                firstSkipStatus = sub.getStatus();
                firstSkipReason = sub.getSkipReason();
            }
            if ("FAILED".equals(subSt) || "FAILURE".equals(subSt)) {
                subHasFailure = true;
            } else if ("ABORTED".equals(subSt)) {
                subHasAborted = true;
            } else if ("PAUSED_INPUT".equals(subSt) || sub.isPausedForInput()) {
                subHasPaused = true;
                child.setPausedForInput(true);
            } else if ("IN_PROGRESS".equals(subSt)) {
                subHasInProgress = true;
            } else if ("UNSTABLE".equals(subSt)) {
                subHasUnstable = true;
            }
            if (sub.getError() != null && (child.getError() == null || child.getError().isEmpty())) {
                child.setError(sub.getError());
            }
            mergeStageArtifacts(child, sub);
            mergeStageTriageMetadata(child, sub);
        }

        child.setSubStages(subModels);

        if (updateBranchDisplaySummary && !subNames.isEmpty()) {
            String compactSummary = subNames.size() <= 3
                    ? String.join(" \u2192 ", subNames)
                    : (subNames.get(0) + " \u2192 \u2026 \u2192 " + subNames.get(subNames.size() - 1) + " (" + subNames.size() + " stages)");
            if (child.isMatrix()) {
                child.setName(compactSummary);
                String axes = child.getMatrixShortAxes();
                child.setBranchName(axes != null && !axes.isEmpty() ? axes : compactSummary);
            } else {
                child.setBranchName(compactSummary);
            }
        }

        if (subHasFailure) {
            child.setStatus("FAILED");
        } else if (subHasAborted) {
            child.setStatus("ABORTED");
        } else if (subHasPaused) {
            child.setStatus("PAUSED_INPUT");
        } else if (subHasInProgress) {
            child.setStatus("IN_PROGRESS");
        } else if (subHasUnstable) {
            child.setStatus("UNSTABLE");
        } else if (subAllSkipped && firstSkipStatus != null) {
            child.setStatus(firstSkipStatus);
            if (child.getSkipReason() == null || child.getSkipReason().isEmpty()) {
                child.setSkipReason(firstSkipReason);
            }
        } else if (child.getStatus() == null || child.getStatus().startsWith("SKIPPED")) {
            child.setStatus("SUCCESS");
        }
        if (child.getDurationMillis() <= 0L && totalSubDur > 0L) {
            child.setDurationMillis(totalSubDur);
        }
    }

    private static void mergeStepsPreservingSubStages(
            StageModel target,
            StageModel source,
            String fallbackSubStageId,
            String fallbackSubStageName) {
        if (source.getSteps() == null || source.getSteps().isEmpty()) {
            return;
        }
        if (target.getSteps() == null) {
            target.setSteps(new ArrayList<>());
        }
        Map<String, StepModel> existingById = new HashMap<>();
        for (StepModel exStep : target.getSteps()) {
            if (exStep != null && exStep.getId() != null) {
                existingById.put(exStep.getId(), exStep);
            }
        }
        for (StepModel cStep : source.getSteps()) {
            if (cStep == null || cStep.getId() == null) {
                continue;
            }
            String subId = cStep.getSubStageId() != null ? cStep.getSubStageId() : fallbackSubStageId;
            String subName = cStep.getSubStageName() != null ? cStep.getSubStageName() : fallbackSubStageName;
            if (subId != null) {
                cStep.setSubStageId(subId);
            }
            if (subName != null) {
                cStep.setSubStageName(subName);
            }
            StepModel existing = existingById.get(cStep.getId());
            if (existing != null) {
                if (subId != null) {
                    existing.setSubStageId(subId);
                }
                if (subName != null) {
                    existing.setSubStageName(subName);
                }
            } else {
                target.addStep(cStep);
                existingById.put(cStep.getId(), cStep);
            }
        }
    }

    private static void mergeStageArtifacts(StageModel target, StageModel source) {
        if (!source.isHasArtifacts()) {
            return;
        }
        target.setHasArtifacts(true);
        if (source.getArtifacts() != null && !source.getArtifacts().isEmpty()) {
            if (target.getArtifacts() == null) {
                target.setArtifacts(new ArrayList<>());
            }
            for (ArtifactModel art : source.getArtifacts()) {
                if (!target.getArtifacts().contains(art)) {
                    target.addArtifact(art);
                }
            }
            target.setArtifactCount(Math.max(target.getArtifacts().size(), target.getArtifactCount()));
        } else {
            target.setArtifactCount(target.getArtifactCount() + source.getArtifactCount());
        }
    }

    private static void pruneStepsBelongingToStages(StageModel target, List<StageModel> otherStages) {
        if (target.getSteps() == null || target.getSteps().isEmpty() || otherStages == null || otherStages.isEmpty()) {
            return;
        }
        Set<String> childStepIds = new HashSet<>();
        for (StageModel other : otherStages) {
            if (other != null && other.getSteps() != null) {
                for (StepModel st : other.getSteps()) {
                    if (st != null && st.getId() != null) {
                        childStepIds.add(st.getId());
                    }
                }
            }
        }
        if (!childStepIds.isEmpty()) {
            target.getSteps().removeIf(st -> st != null && childStepIds.contains(st.getId()));
        }
    }

    private static void syncParallelParentFromChildren(StageModel parent) {
        if (parent == null || parent.getChildren() == null || parent.getChildren().isEmpty()) {
            return;
        }
        boolean hasFailure = false;
        boolean hasAborted = false;
        boolean hasUnstable = false;
        boolean hasInProgress = false;
        boolean hasPausedInput = false;
        boolean allSkipped = true;
        long maxChildDuration = 0L;

        for (StageModel child : parent.getChildren()) {
            if (child == null) {
                continue;
            }
            mergeStageArtifacts(parent, child);
            mergeStageTriageMetadata(parent, child);
            String cStatus = child.getStatus();
            if ("FAILED".equals(cStatus) || "FAILURE".equals(cStatus)) {
                hasFailure = true;
            } else if ("ABORTED".equals(cStatus)) {
                hasAborted = true;
            } else if ("UNSTABLE".equals(cStatus)) {
                hasUnstable = true;
            } else if ("PAUSED_INPUT".equals(cStatus) || child.isPausedForInput()) {
                hasPausedInput = true;
            } else if ("IN_PROGRESS".equals(cStatus)) {
                hasInProgress = true;
            }

            if (cStatus == null || (!cStatus.contains("SKIPPED") && !"NOT_EXECUTED".equals(cStatus))) {
                allSkipped = false;
            }

            if (child.getDurationMillis() > maxChildDuration) {
                maxChildDuration = child.getDurationMillis();
            }
        }

        if (parent.getDurationMillis() <= 0L && maxChildDuration > 0L) {
            parent.setDurationMillis(maxChildDuration);
        }

        if (hasPausedInput) {
            parent.setPausedForInput(true);
            parent.setStatus("PAUSED_INPUT");
        } else if (hasInProgress) {
            parent.setStatus("IN_PROGRESS");
        } else if (hasFailure) {
            parent.setStatus("FAILED");
        } else if (hasAborted) {
            parent.setStatus("ABORTED");
        } else if (hasUnstable) {
            parent.setStatus("UNSTABLE");
        } else if (allSkipped) {
            parent.setStatus("SKIPPED_CONDITIONAL");
        }
    }

    private static long parseStageIdNumeric(String id) {
        if (id == null) {
            return -1L;
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    static void postProcessAllStageSteps(List<StageModel> stages, Map<String, FlowNode> nodeMap) {
        if (stages == null) {
            return;
        }
        for (StageModel s : stages) {
            postProcessStageSteps(s, nodeMap);
            if (s.getChildren() != null) {
                postProcessAllStageSteps(s.getChildren(), nodeMap);
            }
        }
    }

    static void postProcessStageSteps(StageModel stage, Map<String, FlowNode> nodeMap) {
        if (stage == null || stage.getSteps() == null || stage.getSteps().isEmpty()) {
            return;
        }

        List<StepModel> steps = stage.getSteps();
        Map<String, StepModel> stepById = new HashMap<>();
        for (StepModel st : steps) {
            stepById.put(st.getId(), st);
            st.setSelfDurationMillis(st.getDurationMillis());
            st.setDepth(0);
            st.setParentStepId(null);
            st.setBlock(false);
            st.setClosure(false);
            st.setChildStepsCount(0);
        }

        // 1. Determine immediate parent step for each step using enclosing IDs
        for (StepModel st : steps) {
            FlowNode fn = nodeMap != null ? nodeMap.get(st.getId()) : null;
            if (fn != null) {
                try {
                    for (String encId : fn.getAllEnclosingIds()) {
                        if (stepById.containsKey(encId) && !encId.equals(st.getId())) {
                            st.setParentStepId(encId);
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        // 2. Build parent -> children map
        Map<String, List<StepModel>> childrenMap = new LinkedHashMap<>();
        for (StepModel st : steps) {
            if (st.getParentStepId() != null) {
                childrenMap.computeIfAbsent(st.getParentStepId(), k -> new ArrayList<>()).add(st);
            }
        }

        // 3. Compute depth for each step
        for (StepModel st : steps) {
            int depth = 0;
            String currParent = st.getParentStepId();
            Set<String> visited = new HashSet<>();
            while (currParent != null && visited.add(currParent)) {
                depth++;
                StepModel p = stepById.get(currParent);
                currParent = (p != null) ? p.getParentStepId() : null;
            }
            st.setDepth(depth);
        }

        // 4. Mark closures and calculate self-duration
        for (StepModel st : steps) {
            List<StepModel> immediateChildren = childrenMap.get(st.getId());
            if (immediateChildren != null && !immediateChildren.isEmpty()) {
                st.setBlock(true);
                st.setClosure(true);
                st.setChildStepsCount(immediateChildren.size());

                long childrenDurationSum = 0;
                for (StepModel child : immediateChildren) {
                    childrenDurationSum += child.getDurationMillis();
                }
                long selfDuration = Math.max(0, st.getDurationMillis() - childrenDurationSum);
                st.setSelfDurationMillis(selfDuration);
            }
        }
    }


    private static void populatePendingInputs(
            WorkflowRun run,
            RunDetailsModel details,
            List<StageModel> rawStages,
            Map<String, BlockEndNode> startToEndMap) {
        if (!run.isBuilding()) {
            return;
        }
        try {
            org.jenkinsci.plugins.workflow.support.steps.input.InputAction inputAction =
                    run.getAction(org.jenkinsci.plugins.workflow.support.steps.input.InputAction.class);
            if (inputAction == null) {
                return;
            }
            List<org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution> executions = inputAction.getExecutions();
            if (executions == null || executions.isEmpty()) {
                return;
            }

            List<PendingInputModel> pendingList = new ArrayList<>();
            for (org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution execItem : executions) {
                if (execItem == null || execItem.isSettled()) {
                    continue;
                }
                PendingInputModel model = new PendingInputModel();
                model.setId(execItem.getId());

                org.jenkinsci.plugins.workflow.support.steps.input.InputStep inputStep = execItem.getInput();
                if (inputStep != null) {
                    model.setMessage(inputStep.getMessage() != null && !inputStep.getMessage().trim().isEmpty()
                            ? inputStep.getMessage().trim()
                            : "Proceed or Abort pipeline execution?");
                    model.setOk(inputStep.getOk() != null && !inputStep.getOk().trim().isEmpty()
                            ? inputStep.getOk().trim()
                            : "Proceed");
                    model.setSubmitter(inputStep.getSubmitter());

                    List<hudson.model.ParameterDefinition> paramDefs = inputStep.getParameters();
                    if (paramDefs != null) {
                        for (hudson.model.ParameterDefinition pd : paramDefs) {
                            JobParameterModel jp = new JobParameterModel();
                            jp.setName(pd.getName());
                            jp.setType(pd.getType());
                            jp.setDescription(pd.getDescription());
                            hudson.model.ParameterValue defVal = pd.getDefaultParameterValue();
                            if (defVal != null && defVal.getValue() != null) {
                                jp.setDefaultValue(String.valueOf(defVal.getValue()));
                            }
                            if (pd instanceof hudson.model.ChoiceParameterDefinition) {
                                jp.setChoices(((hudson.model.ChoiceParameterDefinition) pd).getChoices());
                            }
                            model.getParameters().add(jp);
                        }
                    }
                } else {
                    model.setMessage("Proceed or Abort pipeline execution?");
                    model.setOk("Proceed");
                }

                // Associate with enclosing stage & step
                StageModel matchedStage = null;
                try {
                    FlowNode inputNode = execItem.getContext().get(FlowNode.class);
                    if (inputNode != null) {
                        model.setStepId(inputNode.getId());
                        List<String> enclosingIds = inputNode.getAllEnclosingIds();
                        for (StageModel s : rawStages) {
                            if (s.getSteps() != null) {
                                for (StepModel st : s.getSteps()) {
                                    if (inputNode.getId().equals(st.getId())) {
                                        st.setStatus("PAUSED_INPUT");
                                        matchedStage = s;
                                    }
                                }
                            }
                            if (enclosingIds.contains(s.getId())) {
                                matchedStage = s;
                            }
                        }
                        if (matchedStage == null) {
                            long nodeIdLong = Long.parseLong(inputNode.getId());
                            for (StageModel s : rawStages) {
                                long sStart = Long.parseLong(s.getId());
                                BlockEndNode end = startToEndMap != null ? startToEndMap.get(s.getId()) : null;
                                long sEnd = end != null ? Long.parseLong(end.getId()) : Long.MAX_VALUE;
                                if (nodeIdLong >= sStart && nodeIdLong <= sEnd) {
                                    matchedStage = s;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }

                if (matchedStage == null) {
                    for (StageModel s : rawStages) {
                        if ("IN_PROGRESS".equals(s.getStatus())) {
                            matchedStage = s;
                        }
                    }
                }

                if (matchedStage != null) {
                    matchedStage.setPausedForInput(true);
                    matchedStage.setStatus("PAUSED_INPUT");
                    model.setStageId(matchedStage.getId());
                    model.setStageName(matchedStage.getName());
                }

                pendingList.add(model);
            }

            if (!pendingList.isEmpty()) {
                details.setPausedForInput(true);
                details.setPendingInputs(pendingList);
            }
        } catch (Throwable ignored) {
        }
    }

    private static List<TestCaseModel> extractTestCases(AbstractTestResultAction<?> testAction) {
        List<TestCaseModel> cases = new ArrayList<>();
        try {
            Object rawResult = testAction.getResult();
            if (rawResult instanceof hudson.tasks.junit.TestResult) {
                hudson.tasks.junit.TestResult junitResult = (hudson.tasks.junit.TestResult) rawResult;
                int ownerNumber = (testAction.run != null) ? testAction.run.getNumber() : 0;
                for (hudson.tasks.junit.SuiteResult suite : junitResult.getSuites()) {
                    String suiteName = suite.getName();
                    for (hudson.tasks.junit.CaseResult cr : suite.getCases()) {
                        TestCaseModel tc = new TestCaseModel();
                        tc.setName(cr.getName());
                        tc.setClassName(cr.getClassName());
                        tc.setSuiteName(suiteName);
                        tc.setDurationSeconds(cr.getDuration());
                        tc.setFormattedDuration(formatTestDuration(cr.getDuration()));

                        if (cr.isSkipped()) {
                            tc.setAge(0);
                            tc.setStatus("SKIPPED");
                            tc.setSkippedMessage(cr.getSkippedMessage());
                        } else if (!cr.isPassed()) {
                            int failedSince = cr.getFailedSince();
                            int age = (failedSince > 0 && ownerNumber >= failedSince)
                                    ? (ownerNumber - failedSince + 1)
                                    : 1;
                            tc.setAge(age);
                            tc.setStatus("FAILED");
                            tc.setErrorDetails(cr.getErrorDetails());
                            tc.setErrorStackTrace(cr.getErrorStackTrace());
                        } else {
                            tc.setAge(0);
                            tc.setStatus("PASSED");
                        }
                        cases.add(tc);
                    }
                }
            } else if (testAction.getFailedTests() != null) {
                for (hudson.tasks.test.TestResult tr : testAction.getFailedTests()) {
                    TestCaseModel tc = new TestCaseModel();
                    tc.setName(tr.getName());
                    tc.setClassName(tr.getParent() != null ? tr.getParent().getDisplayName() : "");
                    tc.setStatus("FAILED");
                    tc.setDurationSeconds(tr.getDuration());
                    tc.setFormattedDuration(formatTestDuration(tr.getDuration()));
                    tc.setErrorDetails(tr.getErrorDetails());
                    tc.setErrorStackTrace(tr.getErrorStackTrace());
                    cases.add(tc);
                }
            }
        } catch (Throwable ignored) {
        }

        if (!cases.isEmpty()) {
            cases.sort((a, b) -> {
                int rankA = getTestStatusRank(a.getStatus());
                int rankB = getTestStatusRank(b.getStatus());
                if (rankA != rankB) {
                    return Integer.compare(rankA, rankB);
                }
                return Double.compare(b.getDurationSeconds(), a.getDurationSeconds());
            });
            if (cases.size() > 300) {
                cases = new ArrayList<>(cases.subList(0, 300));
            }
        }
        return cases;
    }

    private static int getTestStatusRank(String status) {
        if ("REGRESSION".equals(status)) return 0;
        if ("FAILED".equals(status)) return 1;
        if ("SKIPPED".equals(status)) return 2;
        if ("FIXED".equals(status)) return 3;
        return 4;
    }

    private static String formatTestDuration(double seconds) {
        if (seconds <= 0d) return "<1ms";
        if (seconds < 1.0d) {
            long ms = Math.max(1L, Math.round(seconds * 1000d));
            return ms + "ms";
        }
        if (seconds < 60d) {
            return String.format(java.util.Locale.US, "%.2fs", seconds);
        }
        int mins = (int) (seconds / 60d);
        double rem = seconds - (mins * 60d);
        return String.format(java.util.Locale.US, "%dm %.1fs", mins, rem);
    }

    private static ArtifactSummary collectArtifacts(WorkflowRun run) {
        if (run == null) {
            return new ArtifactSummary(Collections.emptyList(), 0L);
        }
        List<ArtifactModel> artifacts = new ArrayList<>();
        long totalSize = 0L;
        try {
            List<? extends hudson.model.Run<?, ?>.Artifact> rawArtifacts = run.getArtifacts();
            for (hudson.model.Run<?, ?>.Artifact artifact : rawArtifacts) {
                long size = artifact.getFileSize();
                totalSize += Math.max(0L, size);
                artifacts.add(new ArtifactModel(
                        artifact.getFileName(),
                        artifact.relativePath,
                        artifact.getDisplayPath(),
                        artifact.getHref(),
                        size,
                        formatBytes(size)
                ));
            }
        } catch (Throwable ignored) {
            // Artifact managers may be remote or temporarily unavailable. An empty section is safer than failing the view.
        }
        return new ArtifactSummary(artifacts, totalSize);
    }

    private static boolean isArchiveArtifactsStep(FlowNode node) {
        String funcName = node.getDisplayFunctionName();
        if (funcName != null && ("archiveArtifacts".equalsIgnoreCase(funcName) || funcName.toLowerCase(java.util.Locale.ROOT).contains("archiveartifact"))) {
            return true;
        }
        return false;
    }

    private static String extractArchivePattern(FlowNode node) {
        try {
            Map<String, Object> args = ArgumentsAction.getArguments(node);
            Object art = args.get("artifacts");
            if (art == null) {
                art = args.get("<anonymous>");
            }
            if (art != null) {
                return art.toString();
            }
        } catch (Throwable ignored) {
        }
        return "**";
    }

    /**
     * Associates deferred artifact details with the already-built canvas tree
     * without re-walking the complete FlowGraph.
     */
    private static void associateArtifactsWithStageIds(List<StageModel> stages, List<ArtifactModel> artifacts) {
        if (stages == null || stages.isEmpty() || artifacts == null || artifacts.isEmpty()) {
            return;
        }

        Map<String, StageModel> archiverStages = new LinkedHashMap<>();
        Map<String, List<String>> stagePatterns = new LinkedHashMap<>();
        collectArtifactStages(stages, archiverStages, stagePatterns);
        if (archiverStages.isEmpty()) {
            return;
        }

        for (StageModel st : archiverStages.values()) {
            st.getArtifacts().clear();
            st.setHasArtifacts(false);
            st.setArtifactCount(0);
        }

        assignArtifactsToStages(artifacts, archiverStages, stagePatterns);
    }

    private static void collectArtifactStages(List<StageModel> stages, Map<String, StageModel> archiverStages,
                                              Map<String, List<String>> stagePatterns) {
        if (stages == null) {
            return;
        }
        for (StageModel stage : stages) {
            boolean isContainer = stage.getChildren() != null && !stage.getChildren().isEmpty();
            if (!isContainer) {
                List<String> patterns = new ArrayList<>();
                if (stage.getSteps() != null) {
                    for (StepModel step : stage.getSteps()) {
                        if (isArchiveArtifactsStep(step)) {
                            patterns.add(extractArchivePattern(step.getArguments()));
                        }
                    }
                }
                if (!patterns.isEmpty()) {
                    archiverStages.put(stage.getId(), stage);
                    stagePatterns.put(stage.getId(), patterns);
                }
            } else {
                collectArtifactStages(stage.getChildren(), archiverStages, stagePatterns);
            }
        }
    }

    private static boolean isArchiveArtifactsStep(StepModel step) {
        if (step == null || step.getName() == null) {
            return false;
        }
        String name = step.getName();
        return "archiveArtifacts".equalsIgnoreCase(name)
                || name.toLowerCase(java.util.Locale.ROOT).contains("archiveartifact");
    }

    private static String extractArchivePattern(String stepArguments) {
        if (stepArguments == null || stepArguments.trim().isEmpty()) {
            return "**";
        }
        Matcher matcher = ARCHIVE_ARTIFACTS_ARGUMENT.matcher(stepArguments);
        if (matcher.find()) {
            String pattern = matcher.group(1);
            if (pattern == null) {
                pattern = matcher.group(2);
            }
            if (pattern == null) {
                pattern = matcher.group(3);
            }
            if (pattern != null && !pattern.trim().isEmpty()) {
                return pattern.trim();
            }
        }

        String candidate = stepArguments.trim();
        if (candidate.indexOf(':') < 0 && candidate.indexOf('=') < 0 && candidate.indexOf(',') < 0) {
            if ((candidate.startsWith("\"") && candidate.endsWith("\""))
                    || (candidate.startsWith("'") && candidate.endsWith("'"))) {
                candidate = candidate.substring(1, candidate.length() - 1);
            }
            if (!candidate.isEmpty()) {
                return candidate;
            }
        }
        return "**";
    }

    private static void associateArtifactsWithStages(List<StageModel> rawStages, List<ArtifactModel> artifacts, Map<String, List<String>> stageArtifactPatterns) {
        if (artifacts.isEmpty() || rawStages.isEmpty()) {
            return;
        }

        // Filter stages that actually executed archiveArtifacts
        Map<String, StageModel> archiverStages = new LinkedHashMap<>();
        for (StageModel stage : rawStages) {
            if (stageArtifactPatterns.containsKey(stage.getId())) {
                archiverStages.put(stage.getId(), stage);
            }
        }
        assignArtifactsToStages(artifacts, archiverStages, stageArtifactPatterns);
    }

    private static void assignArtifactsToStages(
            List<ArtifactModel> artifacts,
            Map<String, StageModel> archiverStages,
            Map<String, List<String>> stageArtifactPatterns) {
        if (archiverStages == null || archiverStages.isEmpty() || artifacts == null || artifacts.isEmpty()) {
            return;
        }

        if (archiverStages.size() == 1) {
            StageModel stage = archiverStages.values().iterator().next();
            for (ArtifactModel artifact : artifacts) {
                artifact.setStageId(stage.getId());
                artifact.setStageName(stage.getName());
                stage.addArtifact(artifact);
            }
            stage.setHasArtifacts(true);
            stage.setArtifactCount(stage.getArtifacts().size());
            return;
        }

        for (ArtifactModel artifact : artifacts) {
            StageModel matchedStage = matchArchiverStage(
                    artifact.getRelativePath(), archiverStages, stageArtifactPatterns);
            if (matchedStage != null) {
                artifact.setStageId(matchedStage.getId());
                artifact.setStageName(matchedStage.getName());
                matchedStage.addArtifact(artifact);
                matchedStage.setHasArtifacts(true);
                matchedStage.setArtifactCount(matchedStage.getArtifacts().size());
            }
        }
    }

    private static StageModel matchArchiverStage(
            String relativePath,
            Map<String, StageModel> archiverStages,
            Map<String, List<String>> stageArtifactPatterns) {
        if (archiverStages.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, StageModel> entry : archiverStages.entrySet()) {
            List<String> patterns = stageArtifactPatterns != null ? stageArtifactPatterns.get(entry.getKey()) : null;
            if (patterns != null) {
                for (String pattern : patterns) {
                    if (matchesAntPattern(pattern, relativePath)) {
                        return entry.getValue();
                    }
                }
            }
        }
        return archiverStages.values().iterator().next();
    }

    /**
     * Collects lightweight artifact counts and stage attribution for preview widgets
     * without retaining full {@link ArtifactModel} lists and with bounded stat() work on huge archives.
     */
    private static void collectPreviewArtifacts(
            WorkflowRun run,
            RunDetailsModel details,
            List<StageModel> rawStages,
            Map<String, List<String>> stageArtifactPatterns) {
        if (run == null || details == null) {
            return;
        }
        try {
            List<? extends hudson.model.Run<?, ?>.Artifact> rawArtifacts = run.getArtifacts();
            if (rawArtifacts.isEmpty()) {
                return;
            }
            int totalCount = rawArtifacts.size();
            details.setArtifactCount(totalCount);

            long totalSize = 0L;
            boolean sizedAll = totalCount <= MAX_PREVIEW_ARTIFACT_STAT_COUNT;
            if (sizedAll) {
                long startedAt = System.nanoTime();
                int idx = 0;
                for (hudson.model.Run<?, ?>.Artifact artifact : rawArtifacts) {
                    if ((idx++ & 31) == 31 && (System.nanoTime() - startedAt) > MAX_PREVIEW_ARTIFACT_STAT_NANOS) {
                        sizedAll = false;
                        break;
                    }
                    long size = artifact.getFileSize();
                    if (size > 0L) {
                        totalSize += size;
                    }
                }
            }
            if (sizedAll) {
                details.setTotalArtifactSize(totalSize);
                details.setFormattedTotalArtifactSize(formatBytes(totalSize));
            }

            if (rawStages == null || rawStages.isEmpty() || stageArtifactPatterns == null || stageArtifactPatterns.isEmpty()) {
                return;
            }

            Map<String, StageModel> archiverStages = new LinkedHashMap<>();
            for (StageModel stage : rawStages) {
                if (stageArtifactPatterns.containsKey(stage.getId())) {
                    archiverStages.put(stage.getId(), stage);
                }
            }
            if (archiverStages.isEmpty()) {
                return;
            }
            if (archiverStages.size() == 1) {
                StageModel singleStage = archiverStages.values().iterator().next();
                singleStage.setHasArtifacts(true);
                singleStage.setArtifactCount(totalCount);
                return;
            }
            for (hudson.model.Run<?, ?>.Artifact artifact : rawArtifacts) {
                StageModel matchedStage = matchArchiverStage(
                        artifact.relativePath, archiverStages, stageArtifactPatterns);
                if (matchedStage != null) {
                    matchedStage.setHasArtifacts(true);
                    matchedStage.setArtifactCount(matchedStage.getArtifactCount() + 1);
                }
            }
        } catch (Throwable ignored) {
            // Remote or unavailable artifact managers must never break the preview card.
        }
    }

    public static boolean matchesAntPattern(String pattern, String path) {
        if (pattern == null || pattern.isEmpty() || path == null) {
            return false;
        }
        String normPath = path.replace('\\', '/').trim();
        String normPat = pattern.replace('\\', '/').trim();
        if (normPat.equals("*") || normPat.equals("**") || normPat.equals("**/*") || normPat.equals(normPath)) {
            return true;
        }
        try {
            StringBuilder sb = new StringBuilder();
            int len = normPat.length();
            for (int i = 0; i < len; i++) {
                char c = normPat.charAt(i);
                if (c == '*') {
                    if (i + 1 < len && normPat.charAt(i + 1) == '*') {
                        i++;
                        if (i + 1 < len && normPat.charAt(i + 1) == '/') {
                            i++;
                            sb.append("(?:.+/)?");
                        } else {
                            sb.append(".*");
                        }
                    } else {
                        sb.append("[^/]*");
                    }
                } else if (c == '?') {
                    sb.append("[^/]");
                } else if (".+()[]{}|^$\\".indexOf(c) != -1) {
                    sb.append('\\').append(c);
                } else {
                    sb.append(c);
                }
            }
            String regex = sb.toString();
            return normPath.matches("^" + regex + "$");
        } catch (RuntimeException e) {
            return normPath.contains(normPat);
        }
    }

    private static String formatAgentName(String rawNode) {
        if (rawNode == null || rawNode.trim().isEmpty()) {
            return "Built-In Node";
        }
        return rawNode.trim();
    }

    private static boolean isNodeStepStart(FlowNode n) {
        if (n instanceof StepStartNode) {
            StepStartNode ssn = (StepStartNode) n;
            if (!ssn.isBody()) {
                try {
                    if ("node".equals(ssn.getDisplayFunctionName())) {
                        return true;
                    }
                    org.jenkinsci.plugins.workflow.steps.StepDescriptor desc = ssn.getDescriptor();
                    if (desc != null && "node".equals(desc.getFunctionName())) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (n.getAction(QueueItemAction.class) != null) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    private static final class RetryBodyInfo {
        final String retryStartId;
        final int attempt;
        int total;

        RetryBodyInfo(String retryStartId, int attempt, int total) {
            this.retryStartId = retryStartId;
            this.attempt = attempt;
            this.total = total;
        }
    }

    private static final class TimeoutBlockInfo {
        final String limitLabel;
        final boolean timedOut;

        TimeoutBlockInfo(String limitLabel, boolean timedOut) {
            this.limitLabel = limitLabel;
            this.timedOut = timedOut;
        }
    }

    static String detectSyntheticStageType(TagsAction tags, String stageName) {
        if (tags != null) {
            String ctx = tags.getTagValue("STAGE_CONTEXT");
            if (ctx != null) {
                String upper = ctx.trim().toUpperCase(java.util.Locale.ROOT);
                if ("PRE".equals(upper) || "POST".equals(upper)) {
                    return upper;
                }
            }
        }
        if (stageName != null) {
            String trimmed = stageName.trim();
            if (trimmed.startsWith("Declarative:")) {
                String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("post")) {
                    return "POST";
                }
                if (lower.contains("checkout") || lower.contains("tool") || lower.contains("agent") || lower.contains("setup")) {
                    return "PRE";
                }
            }
        }
        return null;
    }

    private static String getStepFunctionName(StepStartNode ssn) {
        try {
            StepDescriptor desc = ssn.getDescriptor();
            if (desc != null && desc.getFunctionName() != null) {
                return desc.getFunctionName();
            }
        } catch (Throwable ignored) {
        }
        return ssn.getDisplayFunctionName();
    }

    private static void indexRetryAndTimeoutContexts(
            List<FlowNode> allNodes,
            Map<String, BlockEndNode> startToEndMap,
            Map<String, RetryBodyInfo> retryByBodyId,
            Map<String, TimeoutBlockInfo> timeoutByStartId) {
        Map<String, Integer> retryDeclaredCount = new HashMap<>();
        Map<String, List<RetryBodyInfo>> retryBodiesByStart = new HashMap<>();

        for (FlowNode n : allNodes) {
            if (!(n instanceof StepStartNode)) {
                continue;
            }
            StepStartNode ssn = (StepStartNode) n;
            String fn = getStepFunctionName(ssn);
            if (!ssn.isBody()) {
                if ("retry".equals(fn)) {
                    int declared = extractRetryCountArg(ssn);
                    retryDeclaredCount.put(ssn.getId(), declared);
                    retryBodiesByStart.put(ssn.getId(), new ArrayList<>());
                } else if ("timeout".equals(fn)) {
                    String limitLabel = extractTimeoutLimitArg(ssn);
                    boolean timedOut = false;
                    ErrorAction ea = ssn.getAction(ErrorAction.class);
                    if (ea == null && startToEndMap != null) {
                        BlockEndNode end = startToEndMap.get(ssn.getId());
                        if (end != null) {
                            ea = end.getAction(ErrorAction.class);
                        }
                    }
                    if (ea != null && isTimeoutThrowable(ea.getError())) {
                        timedOut = true;
                    }
                    timeoutByStartId.put(ssn.getId(), new TimeoutBlockInfo(limitLabel, timedOut));
                }
            } else if ("retry".equals(fn)) {
                // Find the immediate enclosing retry start node
                String retryStartId = null;
                try {
                    for (BlockStartNode enc : ssn.iterateEnclosingBlocks()) {
                        if (retryDeclaredCount.containsKey(enc.getId())) {
                            retryStartId = enc.getId();
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (retryStartId != null) {
                    List<RetryBodyInfo> list = retryBodiesByStart.computeIfAbsent(retryStartId, k -> new ArrayList<>());
                    int attempt = list.size() + 1;
                    int declared = retryDeclaredCount.getOrDefault(retryStartId, attempt);
                    RetryBodyInfo info = new RetryBodyInfo(retryStartId, attempt, Math.max(declared, attempt));
                    list.add(info);
                    retryByBodyId.put(ssn.getId(), info);
                }
            }
        }

        // Ensure all attempts of a retry block share the consistent total count
        for (Map.Entry<String, List<RetryBodyInfo>> entry : retryBodiesByStart.entrySet()) {
            List<RetryBodyInfo> list = entry.getValue();
            int declared = retryDeclaredCount.getOrDefault(entry.getKey(), list.size());
            int finalTotal = Math.max(declared, list.size());
            for (RetryBodyInfo info : list) {
                info.total = finalTotal;
            }
        }
    }

    private static int extractRetryCountArg(FlowNode node) {
        try {
            Map<String, Object> args = ArgumentsAction.getArguments(node);
            Object raw = args.get("count");
            if (raw == null) {
                raw = args.get("<anonymous>");
            }
            if (raw instanceof Number) {
                return Math.max(1, ((Number) raw).intValue());
            }
            if (raw != null) {
                return Math.max(1, Integer.parseInt(raw.toString().trim()));
            }
        } catch (Throwable ignored) {
        }
        return 1;
    }

    private static String extractTimeoutLimitArg(FlowNode node) {
        try {
            Map<String, Object> args = ArgumentsAction.getArguments(node);
            Object timeObj = args.get("time");
            if (timeObj == null) {
                timeObj = args.get("<anonymous>");
            }
            Object unitObj = args.get("unit");
            return formatTimeoutLimit(timeObj, unitObj != null ? unitObj.toString() : null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String formatTimeoutLimit(Object timeObj, String unit) {
        if (timeObj == null) {
            return null;
        }
        String timeStr = timeObj.toString().trim();
        if (timeStr.isEmpty()) {
            return null;
        }
        String u = (unit == null || unit.trim().isEmpty()) ? "MINUTES" : unit.trim().toUpperCase(java.util.Locale.ROOT);
        switch (u) {
            case "NANOSECONDS":
                return timeStr + "ns";
            case "MICROSECONDS":
                return timeStr + "us";
            case "MILLISECONDS":
                return timeStr + "ms";
            case "SECONDS":
                return timeStr + "s";
            case "MINUTES":
                return timeStr + "m";
            case "HOURS":
                return timeStr + "h";
            case "DAYS":
                return timeStr + "d";
            default:
                return timeStr + " " + u.toLowerCase(java.util.Locale.ROOT);
        }
    }

    static boolean isTimeoutThrowable(Throwable th) {
        if (th == null) {
            return false;
        }
        if (th instanceof org.jenkinsci.plugins.workflow.steps.FlowInterruptedException) {
            org.jenkinsci.plugins.workflow.steps.FlowInterruptedException fie =
                    (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException) th;
            try {
                for (jenkins.model.CauseOfInterruption cause : fie.getCauses()) {
                    if (cause == null) {
                        continue;
                    }
                    String clsName = cause.getClass().getName();
                    if (clsName.contains("ExceededTimeout") || clsName.toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
                        return true;
                    }
                    String desc = cause.getShortDescription();
                    if (desc != null && desc.toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        String msg = th.getMessage();
        if (msg != null) {
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("exceeded timeout") || lower.contains("timed out") || lower.contains("timeout after")) {
                return true;
            }
        }
        return false;
    }

    private static RetryBodyInfo findNearestRetryBody(
            String nodeId,
            List<String> enclosingIds,
            Map<String, RetryBodyInfo> retryByBodyId) {
        if (retryByBodyId.isEmpty()) {
            return null;
        }
        RetryBodyInfo direct = retryByBodyId.get(nodeId);
        if (direct != null) {
            return direct;
        }
        if (enclosingIds != null) {
            for (String encId : enclosingIds) {
                RetryBodyInfo info = retryByBodyId.get(encId);
                if (info != null) {
                    return info;
                }
            }
        }
        return null;
    }

    private static TimeoutBlockInfo findNearestTimeoutBlock(
            String nodeId,
            List<String> enclosingIds,
            Map<String, TimeoutBlockInfo> timeoutByStartId) {
        if (timeoutByStartId.isEmpty()) {
            return null;
        }
        TimeoutBlockInfo direct = timeoutByStartId.get(nodeId);
        if (direct != null) {
            return direct;
        }
        if (enclosingIds != null) {
            for (String encId : enclosingIds) {
                TimeoutBlockInfo info = timeoutByStartId.get(encId);
                if (info != null) {
                    return info;
                }
            }
        }
        return null;
    }

    private static Map<String, DownstreamBuildModel> extractDownstreamBuildsByNodeId(WorkflowRun run, List<FlowNode> allNodes) {
        Map<String, DownstreamBuildModel> byNodeId = new HashMap<>();
        if (run != null) {
            try {
                for (hudson.model.Action action : run.getAllActions()) {
                    if (action == null) {
                        continue;
                    }
                    String clsName = action.getClass().getName();
                    if (!clsName.contains("DownstreamBuildAction")) {
                        continue;
                    }
                    Object rawList = action.getClass().getMethod("getDownstreamBuilds").invoke(action);
                    if (!(rawList instanceof java.util.Collection<?>)) {
                        continue;
                    }
                    for (Object item : (java.util.Collection<?>) rawList) {
                        if (item == null) {
                            continue;
                        }
                        DownstreamBuildModel model = extractDownstreamBuildEntry(item, null);
                        if (model != null && model.getFlowNodeId() != null && !model.getFlowNodeId().isEmpty()) {
                            byNodeId.putIfAbsent(model.getFlowNodeId(), model);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (allNodes != null) {
            for (FlowNode n : allNodes) {
                if (n == null || byNodeId.containsKey(n.getId())) {
                    continue;
                }
                try {
                    for (hudson.model.Action action : n.getAllActions()) {
                        if (action == null) {
                            continue;
                        }
                        String clsName = action.getClass().getName();
                        if (clsName.contains("DownstreamBuildAction")) {
                            Object rawList = action.getClass().getMethod("getDownstreamBuilds").invoke(action);
                            if (rawList instanceof java.util.Collection<?>) {
                                for (Object item : (java.util.Collection<?>) rawList) {
                                    DownstreamBuildModel model = extractDownstreamBuildEntry(item, n.getId());
                                    if (model != null) {
                                        byNodeId.putIfAbsent(n.getId(), model);
                                        break;
                                    }
                                }
                            }
                        } else if (clsName.contains("BuildTriggerAction")) {
                            DownstreamBuildModel model = extractDownstreamBuildEntry(action, n.getId());
                            if (model != null) {
                                byNodeId.putIfAbsent(n.getId(), model);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return byNodeId;
    }

    static DownstreamBuildModel extractDownstreamBuildEntry(Object entry, String fallbackFlowNodeId) {
        if (entry == null) {
            return null;
        }
        try {
            String flowNodeId = invokeStringGetter(entry, "getFlowNodeId");
            if (flowNodeId == null || flowNodeId.isEmpty()) {
                flowNodeId = fallbackFlowNodeId;
            }
            String jobFullName = invokeStringGetter(entry, "getJobFullName");
            int buildNumber = invokeIntGetter(entry, "getBuildNumber", 0);
            hudson.model.Run<?, ?> targetRun = null;
            try {
                Object runObj = entry.getClass().getMethod("getBuild").invoke(entry);
                if (runObj instanceof hudson.model.Run<?, ?>) {
                    targetRun = (hudson.model.Run<?, ?>) runObj;
                }
            } catch (Throwable ignored) {
            }
            if (targetRun == null && jobFullName != null && !jobFullName.isEmpty() && buildNumber > 0) {
                jenkins.model.Jenkins jenkinsInstance = jenkins.model.Jenkins.getInstanceOrNull();
                if (jenkinsInstance != null) {
                    hudson.model.Job<?, ?> job = jenkinsInstance.getItemByFullName(jobFullName, hudson.model.Job.class);
                    if (job != null) {
                        targetRun = job.getBuildByNumber(buildNumber);
                    }
                }
            }
            return buildDownstreamModel(flowNodeId, jobFullName, buildNumber, targetRun);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static DownstreamBuildModel buildDownstreamModel(
            String flowNodeId,
            String jobFullName,
            int buildNumber,
            hudson.model.Run<?, ?> targetRun) {
        String resolvedJob = jobFullName;
        int resolvedNum = buildNumber;
        String displayName = null;
        String status = "UNKNOWN";
        String url = null;
        String horizonUrl = null;
        long durationMillis = 0L;

        if (targetRun != null) {
            if (resolvedJob == null || resolvedJob.isEmpty()) {
                resolvedJob = targetRun.getParent().getFullName();
            }
            if (resolvedNum <= 0) {
                resolvedNum = targetRun.getNumber();
            }
            displayName = EncodingUtils.fixMojibake(targetRun.getFullDisplayName());
            if (targetRun.isBuilding()) {
                status = "IN_PROGRESS";
                long start = targetRun.getStartTimeInMillis();
                durationMillis = start > 0 ? Math.max(0L, System.currentTimeMillis() - start) : 0L;
            } else {
                Result res = targetRun.getResult();
                if (res == Result.SUCCESS) {
                    status = "SUCCESS";
                } else if (res == Result.UNSTABLE) {
                    status = "UNSTABLE";
                } else if (res == Result.ABORTED) {
                    status = "ABORTED";
                } else if (res == Result.NOT_BUILT) {
                    status = "NOT_EXECUTED";
                } else {
                    status = "FAILED";
                }
                durationMillis = Math.max(0L, targetRun.getDuration());
            }
            String runUrl = targetRun.getUrl();
            if (!runUrl.isEmpty()) {
                String cleanUrl = runUrl.endsWith("/") ? runUrl : (runUrl + "/");
                url = cleanUrl;
                if (targetRun instanceof WorkflowRun) {
                    horizonUrl = cleanUrl + "horizon/";
                }
            }
        }

        if ((resolvedJob == null || resolvedJob.isEmpty()) && (displayName == null || displayName.isEmpty())) {
            return null;
        }
        if (displayName == null || displayName.isEmpty()) {
            displayName = resolvedNum > 0 ? (resolvedJob + " #" + resolvedNum) : resolvedJob;
        }
        return new DownstreamBuildModel(
                flowNodeId,
                resolvedJob,
                displayName,
                resolvedNum,
                status,
                url,
                horizonUrl,
                durationMillis);
    }

    private static String invokeStringGetter(Object obj, String methodName) {
        try {
            Object val = obj.getClass().getMethod(methodName).invoke(obj);
            return val != null ? val.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int invokeIntGetter(Object obj, String methodName, int fallback) {
        try {
            Object val = obj.getClass().getMethod(methodName).invoke(obj);
            if (val instanceof Number) {
                return ((Number) val).intValue();
            }
            if (val != null) {
                return Integer.parseInt(val.toString().trim());
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static void addDownstreamBuildUnique(StageModel stage, DownstreamBuildModel db) {
        if (stage == null || db == null) {
            return;
        }
        List<DownstreamBuildModel> existing = stage.getDownstreamBuilds();
        for (DownstreamBuildModel cur : existing) {
            if (cur == null) {
                continue;
            }
            boolean sameNode = db.getFlowNodeId() != null && db.getFlowNodeId().equals(cur.getFlowNodeId());
            boolean sameBuild = db.getJobFullName() != null
                    && db.getJobFullName().equals(cur.getJobFullName())
                    && db.getBuildNumber() == cur.getBuildNumber();
            if (sameNode || sameBuild) {
                return;
            }
        }
        stage.addDownstreamBuild(db);
    }

    private static void mergeStageTriageMetadata(StageModel target, StageModel source) {
        if (target == null || source == null) {
            return;
        }
        if (source.getRetryCount() > 0) {
            target.setRetryCount(Math.max(target.getRetryCount(), source.getRetryCount()));
        }
        if (source.isTimedOut()) {
            target.setTimedOut(true);
            if ((target.getTimeoutLimit() == null || target.getTimeoutLimit().isEmpty())
                    && source.getTimeoutLimit() != null && !source.getTimeoutLimit().isEmpty()) {
                target.setTimeoutLimit(source.getTimeoutLimit());
            }
        }
        if (source.getDownstreamBuilds() != null && !source.getDownstreamBuilds().isEmpty()) {
            for (DownstreamBuildModel db : source.getDownstreamBuilds()) {
                addDownstreamBuildUnique(target, db);
            }
        }
    }
}
