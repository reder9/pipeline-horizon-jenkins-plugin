package io.jenkins.plugins.horizon;

import hudson.model.Item;
import hudson.model.Run;
import io.jenkins.plugins.horizon.analysis.PipelineGraphAnalyzer;
import io.jenkins.plugins.horizon.model.RunDetailSectionModel;
import io.jenkins.plugins.horizon.model.RunDetailsModel;
import io.jenkins.plugins.horizon.model.StageModel;
import io.jenkins.plugins.horizon.model.StepModel;
import io.jenkins.plugins.horizon.util.EncodingUtils;
import jenkins.model.RunAction2;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.graph.FlowGraphWalker;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public class HorizonRunAction implements RunAction2 {

    private transient Run<?, ?> run;

    public HorizonRunAction(Run<?, ?> run) {
        this.run = run;
    }

    @Override
    public void onAttached(Run<?, ?> target) {
        this.run = target;
    }

    @Override
    public void onLoad(Run<?, ?> target) {
        this.run = target;
    }

    public Run<?, ?> getRun() {
        return run;
    }

    @Override
    public String getIconFileName() {
        return "symbol-pulse-outline plugin-ionicons-api";
    }

    @Override
    public String getDisplayName() {
        return "Pipeline Horizon";
    }

    @Override
    public String getUrlName() {
        return "horizon";
    }

    public RunDetailsModel getRunDetails() {
        if (run instanceof WorkflowRun) {
            return getOrBuildRunDetails((WorkflowRun) run, true);
        }
        return null;
    }

    /**
     * Returns an already-cached lightweight preview for this build without
     * blocking SSR on cold FlowGraph or artifact scans. Returns {@code null}
     * on cache miss or while the build is still in progress.
     */
    public RunDetailsModel getCachedRunPreview() {
        if (run instanceof WorkflowRun) {
            return getCachedRunPreviewIfPresent((WorkflowRun) run);
        }
        return null;
    }

    /**
     * Zero-FlowGraph header summary safe for instant SSR on cold cache or live runs.
     */
    public RunDetailsModel getFastRunSummary() {
        if (run instanceof WorkflowRun) {
            return buildFastRunSummary((WorkflowRun) run);
        }
        return null;
    }

    public String formatDuration(long millis) {
        return PipelineGraphAnalyzer.formatDuration(millis);
    }

    private static final Logger LOGGER = Logger.getLogger(HorizonRunAction.class.getName());

    /**
     * Bounded thread-safe LRU cache for immutable completed builds. A single entry
     * carries the canvas, legacy/full, and on-demand detail representations so
     * opening a secondary panel does not evict the already-rendered canvas.
     */
    private static final Map<String, CachedRunAnalysis> COMPLETED_RUN_DETAILS_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedRunAnalysis>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedRunAnalysis> eldest) {
                    return size() > HorizonGlobalConfiguration.get().getMaxCacheEntries();
                }
            });

    /**
     * Separate larger LRU cache exclusively for compact job/run preview cards
     * (~2-4 KB each) so viewing hundreds of job homepages neither blocks SSR nor
     * evicts full run graph caches.
     */
    private static final Map<String, RunDetailsModel> COMPLETED_RUN_PREVIEW_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, RunDetailsModel>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RunDetailsModel> eldest) {
                    return size() > 1024;
                }
            });

    private static final ConcurrentHashMap<String, CompletableFuture<RunDetailsModel>> IN_FLIGHT_PREVIEWS =
            new ConcurrentHashMap<>();

    private static final class CachedRunAnalysis {
        private RunDetailsModel canvasDetails;
        private RunDetailsModel compareDetails;
        private RunDetailsModel fullDetails;
        private final Map<String, RunDetailSectionModel> sections = new LinkedHashMap<>();
    }

    static RunDetailsModel getOrBuildRunCompareDetails(WorkflowRun wfRun) {
        if (wfRun == null) {
            return null;
        }
        if (wfRun.isBuilding()) {
            return PipelineGraphAnalyzer.buildCompareDetails(wfRun);
        }
        String cacheKey = wfRun.getExternalizableId();
        synchronized (COMPLETED_RUN_DETAILS_CACHE) {
            CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
            if (cached != null) {
                if (cached.fullDetails != null) {
                    return cached.fullDetails;
                }
                if (cached.compareDetails != null) {
                    return cached.compareDetails;
                }
            }
        }
        RunDetailsModel built = PipelineGraphAnalyzer.buildCompareDetails(wfRun);
        if (!wfRun.isBuilding()) {
            synchronized (COMPLETED_RUN_DETAILS_CACHE) {
                CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.computeIfAbsent(cacheKey, k -> new CachedRunAnalysis());
                cached.compareDetails = built;
            }
        }
        return built;
    }

    public static void invalidateRunDetailsCache(String runExternalizableId) {
        if (runExternalizableId != null) {
            COMPLETED_RUN_DETAILS_CACHE.remove(runExternalizableId);
            COMPLETED_RUN_PREVIEW_CACHE.remove(runExternalizableId);
        }
    }

    public static void clearRunDetailsCache() {
        COMPLETED_RUN_DETAILS_CACHE.clear();
        COMPLETED_RUN_PREVIEW_CACHE.clear();
        PipelineGraphAnalyzer.clearCaches();
    }

    public static RunDetailsModel buildFastRunSummary(WorkflowRun wfRun) {
        return PipelineGraphAnalyzer.buildFastRunSummary(wfRun);
    }

    public static RunDetailsModel getCachedRunPreviewIfPresent(WorkflowRun wfRun) {
        if (wfRun == null || wfRun.isBuilding()) {
            return null;
        }
        String cacheKey = wfRun.getExternalizableId();
        RunDetailsModel preview = COMPLETED_RUN_PREVIEW_CACHE.get(cacheKey);
        if (preview != null) {
            return preview;
        }
        RunDetailsModel fullCached = null;
        synchronized (COMPLETED_RUN_DETAILS_CACHE) {
            CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
            if (cached != null && cached.fullDetails != null) {
                fullCached = cached.fullDetails;
            }
        }
        if (fullCached != null) {
            RunDetailsModel derived = PipelineGraphAnalyzer.extractPreviewFromDetails(fullCached);
            if (derived != null && !wfRun.isBuilding()) {
                COMPLETED_RUN_PREVIEW_CACHE.put(cacheKey, derived);
                return derived;
            }
        }
        return null;
    }

    public static RunDetailsModel getOrBuildRunPreview(WorkflowRun wfRun) {
        if (wfRun == null) {
            return null;
        }
        RunDetailsModel cached = getCachedRunPreviewIfPresent(wfRun);
        if (cached != null) {
            return cached;
        }
        if (wfRun.isBuilding()) {
            return PipelineGraphAnalyzer.buildPreviewDetails(wfRun);
        }

        String cacheKey = wfRun.getExternalizableId();
        CompletableFuture<RunDetailsModel> existing = IN_FLIGHT_PREVIEWS.get(cacheKey);
        if (existing != null) {
            RunDetailsModel joined = awaitInFlightPreview(existing);
            return joined != null ? joined : PipelineGraphAnalyzer.buildPreviewDetails(wfRun);
        }

        CompletableFuture<RunDetailsModel> ours = new CompletableFuture<>();
        CompletableFuture<RunDetailsModel> racer = IN_FLIGHT_PREVIEWS.putIfAbsent(cacheKey, ours);
        if (racer != null) {
            RunDetailsModel joined = awaitInFlightPreview(racer);
            return joined != null ? joined : PipelineGraphAnalyzer.buildPreviewDetails(wfRun);
        }

        try {
            RunDetailsModel builtPreview = PipelineGraphAnalyzer.buildPreviewDetails(wfRun);
            if (!wfRun.isBuilding()) {
                COMPLETED_RUN_PREVIEW_CACHE.put(cacheKey, builtPreview);
            }
            ours.complete(builtPreview);
            return builtPreview;
        } catch (RuntimeException | Error t) {
            ours.completeExceptionally(t);
            throw t;
        } finally {
            IN_FLIGHT_PREVIEWS.remove(cacheKey, ours);
        }
    }

    private static RunDetailsModel awaitInFlightPreview(CompletableFuture<RunDetailsModel> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    public static JSONObject serializePreviewJson(RunDetailsModel details) {
        JSONObject json = new JSONObject();
        if (details == null) {
            json.put("hasBuild", false);
            return json;
        }
        json.put("hasBuild", true);
        json.put("number", details.getNumber());
        json.put("result", details.getResult());
        json.put("building", details.isBuilding());
        json.put("pausedForInput", details.isPausedForInput());
        json.put("duration", details.getDuration());
        json.put("formattedDuration", PipelineGraphAnalyzer.formatDuration(details.getDuration()));
        json.put("stageCount", details.getStageCount());
        json.put("failedStageCount", details.getFailedStageCount());
        json.put("totalTests", details.getTotalTests());
        json.put("failedTests", details.getFailedTests());
        json.put("skippedTests", details.getSkippedTests());
        json.put("artifactCount", details.getArtifactCount());
        json.put("formattedTotalArtifactSize", details.getFormattedTotalArtifactSize());

        JSONArray stagesArr = new JSONArray();
        if (details.getStages() != null) {
            for (StageModel st : details.getStages()) {
                if (st == null) {
                    continue;
                }
                JSONObject stObj = new JSONObject();
                stObj.put("id", st.getId());
                stObj.put("name", st.getName());
                stObj.put("status", st.getStatus());
                stObj.put("durationMillis", st.getDurationMillis());
                stObj.put("formattedDuration", PipelineGraphAnalyzer.formatDuration(st.getDurationMillis()));
                stObj.put("hasArtifacts", st.isHasArtifacts());
                stObj.put("artifactCount", st.getArtifactCount());
                stagesArr.add(stObj);
            }
        }
        json.put("stages", stagesArr);
        return json;
    }

    /**
     * REST API: Returns lightweight preview metadata and stages for the classic
     * build summary widget ({@code summary.jelly}).
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiRunPreview(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        if (run != null) {
            run.checkPermission(Item.READ);
        }
        if (run instanceof WorkflowRun) {
            long startedAt = System.nanoTime();
            RunDetailsModel preview = getOrBuildRunPreview((WorkflowRun) run);
            setAnalysisTimingHeader(rsp, startedAt);
            serializePreviewJson(preview).write(rsp.getWriter());
        } else {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"error\": \"Horizon only supports Pipeline (WorkflowRun) builds\"}");
        }
    }

    /**
     * REST API: Returns graph, stages, steps, status, timings, and agents for this build.
     * The default remains the legacy full response; {@code view=canvas} omits
     * large, nonessential data for a faster first render.
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiGraph(StaplerRequest2 req, StaplerResponse2 rsp,
                           @QueryParameter(fixEmpty = true) String view) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        if (run != null) {
            run.checkPermission(Item.READ);
        }
        if (run instanceof WorkflowRun) {
            long startedAt = System.nanoTime();
            WorkflowRun wfRun = (WorkflowRun) run;
            RunDetailsModel details = "canvas".equalsIgnoreCase(view)
                    ? getOrBuildRunGraphDetails(wfRun)
                    : getOrBuildRunDetails(wfRun);
            setAnalysisTimingHeader(rsp, startedAt);
            JSONObject.fromObject(details).write(rsp.getWriter());
        } else {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"error\": \"Horizon only supports Pipeline (WorkflowRun) builds\"}");
        }
    }

    /**
     * REST API: Returns one expensive build-detail section after it is requested
     * by the user, rather than making the pipeline canvas wait for it.
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiDetails(StaplerRequest2 req, StaplerResponse2 rsp,
                             @QueryParameter(fixEmpty = true) String section) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        if (run != null) {
            run.checkPermission(Item.READ);
        }
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"error\": \"Horizon only supports Pipeline (WorkflowRun) builds\"}");
            return;
        }

        String normalizedSection = normalizeDetailSection(section);
        if (normalizedSection == null) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"error\": \"Unsupported detail section\"}");
            return;
        }

        long startedAt = System.nanoTime();
        WorkflowRun wfRun = (WorkflowRun) run;
        RunDetailSectionModel details = getOrBuildRunDetailSection(wfRun, normalizedSection);
        setAnalysisTimingHeader(rsp, startedAt);
        JSONObject.fromObject(details).write(rsp.getWriter());
    }

    public RunDetailsModel getOrBuildRunDetails(WorkflowRun wfRun) {
        return getOrBuildRunDetails(wfRun, false);
    }

    /**
     * Returns the initial-view representation, which excludes deferred sections.
     */
    public RunDetailsModel getOrBuildRunGraphDetails(WorkflowRun wfRun) {
        return getOrBuildRunDetails(wfRun, true);
    }

    private RunDetailsModel getOrBuildRunDetails(WorkflowRun wfRun, boolean canvasOnly) {
        if (wfRun == null) {
            return null;
        }
        if (wfRun.isBuilding()) {
            return canvasOnly
                    ? PipelineGraphAnalyzer.buildCanvasDetails(wfRun)
                    : PipelineGraphAnalyzer.buildRunDetails(wfRun);
        }

        String cacheKey = wfRun.getExternalizableId();
        synchronized (COMPLETED_RUN_DETAILS_CACHE) {
            CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
            if (cached != null) {
                RunDetailsModel details = canvasOnly ? cached.canvasDetails : cached.fullDetails;
                if (details != null) {
                    return details;
                }
            }
        }

        RunDetailsModel builtDetails = canvasOnly
                ? PipelineGraphAnalyzer.buildCanvasDetails(wfRun)
                : PipelineGraphAnalyzer.buildRunDetails(wfRun);
        if (wfRun.isBuilding()) {
            return builtDetails;
        }

        synchronized (COMPLETED_RUN_DETAILS_CACHE) {
            CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
            if (cached == null) {
                cached = new CachedRunAnalysis();
                COMPLETED_RUN_DETAILS_CACHE.put(cacheKey, cached);
            }
            RunDetailsModel existing = canvasOnly ? cached.canvasDetails : cached.fullDetails;
            if (existing != null) {
                return existing;
            }
            if (canvasOnly) {
                cached.canvasDetails = builtDetails;
            } else {
                cached.fullDetails = builtDetails;
            }
            return builtDetails;
        }
    }

    private RunDetailSectionModel getOrBuildRunDetailSection(WorkflowRun wfRun, String section) {
        if (wfRun == null) {
            return new RunDetailSectionModel();
        }
        boolean wasCompletedBefore = !wfRun.isBuilding();
        if (wasCompletedBefore) {
            String cacheKey = wfRun.getExternalizableId();
            synchronized (COMPLETED_RUN_DETAILS_CACHE) {
                CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
                if (cached != null) {
                    RunDetailSectionModel existing = cached.sections.get(section);
                    if (existing != null) {
                        return existing;
                    }
                }
            }

            RunDetailsModel canvasDetails = getOrBuildRunGraphDetails(wfRun);
            RunDetailSectionModel builtSection = PipelineGraphAnalyzer.buildDetailSection(
                    wfRun, section, canvasDetails != null ? canvasDetails.getStages() : Collections.emptyList());
            if (!wfRun.isBuilding()) {
                synchronized (COMPLETED_RUN_DETAILS_CACHE) {
                    CachedRunAnalysis cached = COMPLETED_RUN_DETAILS_CACHE.get(cacheKey);
                    if (cached == null) {
                        cached = new CachedRunAnalysis();
                        COMPLETED_RUN_DETAILS_CACHE.put(cacheKey, cached);
                    }
                    RunDetailSectionModel existing = cached.sections.get(section);
                    if (existing != null) {
                        return existing;
                    }
                    cached.sections.put(section, builtSection);
                }
            }
            return builtSection;
        }

        RunDetailsModel canvasDetails = getOrBuildRunGraphDetails(wfRun);
        return PipelineGraphAnalyzer.buildDetailSection(
                wfRun, section, canvasDetails != null ? canvasDetails.getStages() : Collections.emptyList());
    }

    private static String normalizeDetailSection(String section) {
        if (section == null) {
            return null;
        }
        String normalized = section.trim().toLowerCase(java.util.Locale.ROOT);
        if ("tests".equals(normalized) || "artifacts".equals(normalized)
                || "replay".equals(normalized) || "trends".equals(normalized)) {
            return normalized;
        }
        return null;
    }

    public static void setAnalysisTimingHeader(StaplerResponse2 rsp, long startedAtNanos) {
        long elapsedMillis = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        rsp.setHeader("Server-Timing", "horizon;dur=" + elapsedMillis);
    }

    private void collectStageStepIds(StageModel stage, List<String> stepIds) {
        if (stage == null) {
            return;
        }
        if (stage.getSteps() != null) {
            for (StepModel s : stage.getSteps()) {
                if (s != null && s.getId() != null) {
                    stepIds.add(s.getId());
                }
            }
        }
        if (stage.getChildren() != null) {
            for (StageModel child : stage.getChildren()) {
                collectStageStepIds(child, stepIds);
            }
        }
    }

    private static final long MAX_LOG_BYTES = 512L * 1024L;

    /**
     * REST API: Returns log output for a specific step or entire stage FlowNode.
     * When nodeId points to a stage, aggregates logs across all enclosed steps in chronological order.
     * Supports incremental byte-offset polling via startOffset parameter, tail-safe inline truncation (last 512 KB),
     * and full streams for downloads.
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiLog(StaplerRequest2 req, StaplerResponse2 rsp,
                         @QueryParameter(fixEmpty = true) String nodeId,
                         @QueryParameter(fixEmpty = true) String download,
                         @QueryParameter(fixEmpty = true) String startOffset) throws IOException {
        rsp.setContentType("text/plain;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        rsp.setHeader("Access-Control-Expose-Headers", "X-Text-Size, X-More-Data");
        if (run != null) {
            run.checkPermission(Item.READ);
        }
        if (!(run instanceof WorkflowRun) || nodeId == null) {
            rsp.getWriter().write("");
            return;
        }

        WorkflowRun wfRun = (WorkflowRun) run;
        FlowExecution exec = wfRun.getExecution();
        if (exec == null) {
            rsp.getWriter().write("");
            return;
        }

        FlowNode node = exec.getNode(nodeId);
        if (node == null) {
            rsp.getWriter().write("Node not found: " + nodeId);
            return;
        }

        boolean isDownload = "true".equalsIgnoreCase(download) || (req != null && "true".equalsIgnoreCase(req.getParameter("download")));
        if (isDownload) {
            String nodeName = node.getDisplayName();
            if (nodeName == null || nodeName.trim().isEmpty()) {
                nodeName = "node-" + nodeId;
            }
            String safeFileName = (nodeName + "-build-" + wfRun.getNumber() + ".txt")
                    .replaceAll("[^a-zA-Z0-9_.-]", "_");
            rsp.setHeader("Content-Disposition", "attachment; filename=\"" + safeFileName + "\"");
        }

        if (startOffset == null && req != null) {
            startOffset = req.getParameter("startOffset");
        }
        long reqOffset = -1L;
        if (startOffset != null && !startOffset.trim().isEmpty()) {
            try {
                reqOffset = Long.parseLong(startOffset.trim());
            } catch (NumberFormatException ignored) {}
        }

        LogAction logAction = node.getAction(LogAction.class);
        if (logAction != null && logAction.getLogText() != null) {
            hudson.console.AnnotatedLargeText<? extends FlowNode> logText = logAction.getLogText();
            long totalLen = Math.max(0L, logText.length());
            boolean hasMore = !logText.isComplete();
            rsp.setHeader("X-Text-Size", String.valueOf(totalLen));
            rsp.setHeader("X-More-Data", String.valueOf(hasMore));

            if (reqOffset >= 0) {
                // Incremental byte-offset streaming: return empty if no new bytes
                if (reqOffset >= totalLen) {
                    return;
                }
                try (OutputStream os = rsp.getOutputStream()) {
                    long written = logText.writeLogTo(reqOffset, os);
                    if (written < 0) {
                        os.flush();
                    }
                }
                return;
            }

            // Initial view or download (reqOffset < 0)
            long fromByte = (!isDownload && totalLen > MAX_LOG_BYTES) ? (totalLen - MAX_LOG_BYTES) : 0L;
            try (OutputStream os = rsp.getOutputStream()) {
                if (fromByte > 0) {
                    String banner = String.format(
                            java.util.Locale.US,
                            "[... Log truncated for inline performance: showing last %s of %s total. Use 'Raw' or 'Download' for full output ...]%n",
                            PipelineGraphAnalyzer.formatBytes(MAX_LOG_BYTES),
                            PipelineGraphAnalyzer.formatBytes(totalLen)
                    );
                    os.write(banner.getBytes(StandardCharsets.UTF_8));
                }
                long written = logText.writeLogTo(fromByte, os);
                if (written < 0) {
                    os.flush();
                }
            }
        } else {
            // Node has no direct LogAction (e.g. it is a Stage or Container block).
            // Directly resolve enclosed step FlowNodes in O(1) via StageModel; fall back to FlowGraphWalker if unmodeled.
            List<FlowNode> enclosedNodes = new ArrayList<>();
            RunDetailsModel details = getOrBuildRunGraphDetails(wfRun);
            StageModel targetStage = (details != null && details.getStages() != null)
                    ? PipelineGraphAnalyzer.findStageById(details.getStages(), nodeId)
                    : null;

            if (targetStage != null) {
                List<String> stepIds = new ArrayList<>();
                collectStageStepIds(targetStage, stepIds);
                for (String stepId : stepIds) {
                    try {
                        FlowNode sn = exec.getNode(stepId);
                        if (sn != null) {
                            LogAction la = sn.getAction(LogAction.class);
                            if (la != null && la.getLogText() != null) {
                                enclosedNodes.add(sn);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            } else {
                try {
                    for (FlowNode n : new FlowGraphWalker(exec)) {
                        try {
                            List<String> enclosing = n.getAllEnclosingIds();
                            if (enclosing.contains(nodeId)) {
                                LogAction la = n.getAction(LogAction.class);
                                if (la != null && la.getLogText() != null) {
                                    enclosedNodes.add(n);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    Collections.reverse(enclosedNodes); // Chronological order
                } catch (Throwable ignored) {}
            }

            if (!enclosedNodes.isEmpty()) {
                long totalStageBytes = 0L;
                for (FlowNode en : enclosedNodes) {
                    LogAction la = en.getAction(LogAction.class);
                    if (la != null && la.getLogText() != null) {
                        totalStageBytes += Math.max(0L, la.getLogText().length());
                    }
                }
                rsp.setHeader("X-Text-Size", String.valueOf(totalStageBytes));
                rsp.setHeader("X-More-Data", String.valueOf(wfRun.isBuilding()));

                if (reqOffset >= 0 && reqOffset >= totalStageBytes) {
                    return; // No new log data
                }

                long bytesToSkip = (reqOffset >= 0)
                        ? reqOffset
                        : ((!isDownload && totalStageBytes > MAX_LOG_BYTES) ? (totalStageBytes - MAX_LOG_BYTES) : 0L);

                try (OutputStream os = rsp.getOutputStream()) {
                    if (reqOffset < 0 && bytesToSkip > 0) {
                        String banner = String.format(
                                java.util.Locale.US,
                                "[... Stage log truncated for inline performance: showing last %s of %s total. Use 'Download' for full output ...]%n",
                                PipelineGraphAnalyzer.formatBytes(MAX_LOG_BYTES),
                                PipelineGraphAnalyzer.formatBytes(totalStageBytes)
                        );
                        os.write(banner.getBytes(StandardCharsets.UTF_8));
                    }
                    long skippedSoFar = 0L;
                    for (FlowNode en : enclosedNodes) {
                        LogAction la = en.getAction(LogAction.class);
                        if (la != null && la.getLogText() != null) {
                            long len = Math.max(0L, la.getLogText().length());
                            if (skippedSoFar + len <= bytesToSkip) {
                                skippedSoFar += len;
                                continue;
                            }
                            long nodeOffset = Math.max(0L, bytesToSkip - skippedSoFar);
                            skippedSoFar = bytesToSkip;
                            long written = la.getLogText().writeLogTo(nodeOffset, os);
                            if (written < 0) {
                                os.flush();
                            }
                        }
                    }
                }
            } else {
                rsp.setHeader("X-Text-Size", "0");
                rsp.setHeader("X-More-Data", String.valueOf(wfRun.isBuilding()));
                rsp.getWriter().write("[No console output recorded for this stage]");
            }
        }
    }

    private static final int MAX_SEARCH_QUERY_LEN = 200;
    private static final int DEFAULT_SEARCH_MAX_MATCHES = 200;
    private static final int HARD_SEARCH_MAX_MATCHES = 500;
    private static final long MAX_SEARCH_STEP_BYTES = 4L * 1024L * 1024L;
    private static final long MAX_SEARCH_TOTAL_BYTES = 32L * 1024L * 1024L;
    private static final int MAX_SNIPPET_LINE_LEN = 360;
    private static final Pattern ANSI_AND_CONSOLE_NOTE_PATTERN = Pattern.compile(
            "\\u001B\\[8mha:[^\\u001B]*\\u001B\\[0m|\\u001B\\[[;?\\d]*[ -/]*[@-~]");

    private static final class SearchableStageEntry {
        final StageModel stage;
        final String parentStageName;

        SearchableStageEntry(StageModel stage, String parentStageName) {
            this.stage = stage;
            this.parentStageName = parentStageName;
        }
    }

    /**
     * REST API: Global full-run log search across all stages and steps (or scoped to one stageId).
     * Strips ANSI escape sequences and Jenkins console notes before matching, enforces byte and
     * match caps for controller safety, and returns line-accurate matches for direct deep-jumping.
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiSearchLogs(StaplerRequest2 req, StaplerResponse2 rsp,
                                @QueryParameter(fixEmpty = true) String q,
                                @QueryParameter(fixEmpty = true) String regex,
                                @QueryParameter(fixEmpty = true) String caseSensitive,
                                @QueryParameter(fixEmpty = true) String stageId,
                                @QueryParameter(fixEmpty = true) String maxMatches) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        if (run != null) {
            run.checkPermission(Item.READ);
        }

        if (q == null && req != null) {
            q = req.getParameter("q");
        }
        if (regex == null && req != null) {
            regex = req.getParameter("regex");
        }
        if (caseSensitive == null && req != null) {
            caseSensitive = req.getParameter("caseSensitive");
        }
        if (stageId == null && req != null) {
            stageId = req.getParameter("stageId");
        }
        if (maxMatches == null && req != null) {
            maxMatches = req.getParameter("maxMatches");
        }

        if (q == null || q.trim().isEmpty()) {
            rsp.setStatus(400);
            JSONObject err = new JSONObject();
            err.put("status", "error");
            err.put("message", "Search query 'q' must not be empty.");
            rsp.getWriter().write(err.toString());
            return;
        }
        if (q.length() > MAX_SEARCH_QUERY_LEN) {
            rsp.setStatus(400);
            JSONObject err = new JSONObject();
            err.put("status", "error");
            err.put("message", "Search query exceeds maximum length of " + MAX_SEARCH_QUERY_LEN + " characters.");
            rsp.getWriter().write(err.toString());
            return;
        }

        boolean useRegex = "true".equalsIgnoreCase(regex) || "1".equals(regex);
        boolean isCaseSensitive = "true".equalsIgnoreCase(caseSensitive) || "1".equals(caseSensitive);
        int limit = DEFAULT_SEARCH_MAX_MATCHES;
        if (maxMatches != null && !maxMatches.trim().isEmpty()) {
            try {
                limit = Math.max(1, Math.min(HARD_SEARCH_MAX_MATCHES, Integer.parseInt(maxMatches.trim())));
            } catch (NumberFormatException ignored) {
            }
        }

        Pattern compiledPattern = null;
        if (useRegex) {
            try {
                int flags = isCaseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                compiledPattern = Pattern.compile(q, flags);
            } catch (PatternSyntaxException e) {
                rsp.setStatus(400);
                JSONObject err = new JSONObject();
                err.put("status", "error");
                err.put("message", "Invalid regular expression: " + e.getDescription());
                rsp.getWriter().write(err.toString());
                return;
            }
        }

        long searchStartMs = System.currentTimeMillis();
        JSONArray matchesArr = new JSONArray();
        boolean truncated = false;
        boolean byteCapReached = false;
        int searchedStages = 0;
        int searchedSteps = 0;

        if (run instanceof WorkflowRun) {
            WorkflowRun wfRun = (WorkflowRun) run;
            FlowExecution exec = wfRun.getExecution();
            RunDetailsModel details = getOrBuildRunGraphDetails(wfRun);
            if (exec != null && details != null && details.getStages() != null) {
                List<SearchableStageEntry> targetStages = new ArrayList<>();
                collectSearchableStages(details.getStages(), null, stageId, targetStages);

                Set<String> seenStepIds = new HashSet<>();
                long totalBytesRead = 0L;

                outer:
                for (SearchableStageEntry entry : targetStages) {
                    StageModel stage = entry.stage;
                    searchedStages++;
                    List<StepModel> steps = stage.getSteps();
                    if (steps == null || steps.isEmpty()) {
                        continue;
                    }
                    for (StepModel step : steps) {
                        if (step == null || step.getId() == null || !seenStepIds.add(step.getId())) {
                            continue;
                        }
                        if (matchesArr.size() >= limit) {
                            truncated = true;
                            break outer;
                        }
                        if (totalBytesRead >= MAX_SEARCH_TOTAL_BYTES) {
                            truncated = true;
                            byteCapReached = true;
                            break outer;
                        }
                        FlowNode node = null;
                        try {
                            node = exec.getNode(step.getId());
                        } catch (Throwable ignored) {
                        }
                        if (node == null) {
                            continue;
                        }
                        LogAction la = node.getAction(LogAction.class);
                        if (la == null || la.getLogText() == null) {
                            continue;
                        }

                        searchedSteps++;
                        hudson.console.AnnotatedLargeText<? extends FlowNode> logText = la.getLogText();
                        long logLen = Math.max(0L, logText.length());
                        if (logLen == 0L) {
                            continue;
                        }

                        long bytesToRead = Math.min(logLen, Math.min(MAX_SEARCH_STEP_BYTES, MAX_SEARCH_TOTAL_BYTES - totalBytesRead));
                        long startByte = (logLen > bytesToRead) ? (logLen - bytesToRead) : 0L;
                        LineScanningOutputStream scanner = new LineScanningOutputStream(
                                bytesToRead,
                                q,
                                compiledPattern,
                                isCaseSensitive,
                                stage,
                                entry.parentStageName,
                                step,
                                limit,
                                matchesArr);
                        try {
                            long written = logText.writeLogTo(startByte, scanner);
                            if (written >= 0L) {
                                scanner.finish();
                            }
                        } catch (Throwable ignored) {
                            scanner.finish();
                        }
                        totalBytesRead += scanner.getBytesConsumed();
                        if (scanner.isLimitReached()) {
                            truncated = true;
                            break outer;
                        }
                    }
                }
            }
        }

        long elapsedMs = Math.max(0L, System.currentTimeMillis() - searchStartMs);
        rsp.setHeader("X-Horizon-Analysis-Ms", String.valueOf(elapsedMs));
        JSONObject resp = new JSONObject();
        resp.put("status", "ok");
        resp.put("query", q);
        resp.put("regex", useRegex);
        resp.put("caseSensitive", isCaseSensitive);
        resp.put("totalMatches", matchesArr.size());
        resp.put("truncated", truncated);
        resp.put("byteCapReached", byteCapReached);
        resp.put("searchedStages", searchedStages);
        resp.put("searchedSteps", searchedSteps);
        resp.put("durationMillis", elapsedMs);
        resp.put("matches", matchesArr);
        rsp.getWriter().write(resp.toString());
    }

    private static void collectSearchableStages(
            List<StageModel> stages,
            String parentName,
            String filterStageId,
            List<SearchableStageEntry> out) {
        if (stages == null) {
            return;
        }
        for (StageModel st : stages) {
            if (st == null) {
                continue;
            }
            boolean hasChildren = st.getChildren() != null && !st.getChildren().isEmpty();
            boolean matchesFilter = (filterStageId == null || filterStageId.trim().isEmpty()
                    || filterStageId.equals(st.getId()));
            if (hasChildren) {
                String nextParent = st.getName() != null ? st.getName() : parentName;
                if (matchesFilter && filterStageId != null && !filterStageId.trim().isEmpty()) {
                    // User scoped search to a parallel parent: include all its nested leaf branches
                    collectSearchableStages(st.getChildren(), nextParent, null, out);
                } else {
                    collectSearchableStages(st.getChildren(), nextParent, filterStageId, out);
                }
            } else if (matchesFilter) {
                out.add(new SearchableStageEntry(st, parentName));
            }
        }
    }

    private static final int MAX_STREAM_LINE_BYTES = 16 * 1024;

    /**
     * Streaming, O(1)-memory OutputStream that scans log lines on the fly as
     * {@code AnnotatedLargeText.writeLogTo} emits UTF-8 bytes, keeping only a single
     * rolling context line in memory instead of buffering multi-MB step logs.
     */
    static final class LineScanningOutputStream extends OutputStream {
        private final long maxBytes;
        private final String lowerQuery;
        private final Pattern compiledPattern;
        private final boolean caseSensitive;
        private final StageModel stage;
        private final String parentStageName;
        private final StepModel step;
        private final int maxMatches;
        private final JSONArray matchesOut;

        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(512);
        private long bytesConsumed = 0L;
        private int lineNumber = 0;
        private String previousLine = "";
        private int pendingContextAfterMatchIndex = -1;
        private boolean limitReached = false;

        LineScanningOutputStream(
                long maxBytes,
                String query,
                Pattern compiledPattern,
                boolean caseSensitive,
                StageModel stage,
                String parentStageName,
                StepModel step,
                int maxMatches,
                JSONArray matchesOut) {
            this.maxBytes = maxBytes;
            this.lowerQuery = caseSensitive ? query : query.toLowerCase(java.util.Locale.ROOT);
            this.compiledPattern = compiledPattern;
            this.caseSensitive = caseSensitive;
            this.stage = stage;
            this.parentStageName = parentStageName;
            this.step = step;
            this.maxMatches = maxMatches;
            this.matchesOut = matchesOut;
            if (matchesOut.size() >= maxMatches) {
                this.limitReached = true;
            }
        }

        long getBytesConsumed() {
            return bytesConsumed;
        }

        boolean isLimitReached() {
            return limitReached;
        }

        @Override
        public void write(int b) {
            if (bytesConsumed >= maxBytes || (limitReached && pendingContextAfterMatchIndex < 0)) {
                return;
            }
            bytesConsumed++;
            if (b == '\n') {
                flushCurrentLine();
            } else if (b != '\r' && lineBuf.size() < MAX_STREAM_LINE_BYTES) {
                lineBuf.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (len <= 0 || bytesConsumed >= maxBytes || (limitReached && pendingContextAfterMatchIndex < 0)) {
                return;
            }
            int allow = (int) Math.min(len, maxBytes - bytesConsumed);
            int end = off + allow;
            int chunkStart = off;
            for (int i = off; i < end; i++) {
                byte ch = b[i];
                if (ch == '\n') {
                    appendChunk(b, chunkStart, i - chunkStart);
                    bytesConsumed += (i - chunkStart) + 1L;
                    flushCurrentLine();
                    chunkStart = i + 1;
                    if (limitReached && pendingContextAfterMatchIndex < 0) {
                        return;
                    }
                }
            }
            if (chunkStart < end) {
                int rem = end - chunkStart;
                appendChunk(b, chunkStart, rem);
                bytesConsumed += rem;
            }
        }

        private void appendChunk(byte[] b, int off, int len) {
            if (len <= 0 || lineBuf.size() >= MAX_STREAM_LINE_BYTES) {
                return;
            }
            int trimLen = len;
            if (b[off + trimLen - 1] == '\r') {
                trimLen--;
            }
            if (trimLen <= 0) {
                return;
            }
            int cap = Math.min(trimLen, MAX_STREAM_LINE_BYTES - lineBuf.size());
            lineBuf.write(b, off, cap);
        }

        void finish() {
            if (lineBuf.size() > 0) {
                flushCurrentLine();
            }
            pendingContextAfterMatchIndex = -1;
        }

        private void flushCurrentLine() {
            lineNumber++;
            String rawLine = lineBuf.size() > 0
                    ? new String(lineBuf.toByteArray(), StandardCharsets.UTF_8)
                    : "";
            lineBuf.reset();
            String cleaned = stripLogAnsiAndNotes(rawLine);

            if (pendingContextAfterMatchIndex >= 0 && pendingContextAfterMatchIndex < matchesOut.size()) {
                matchesOut.getJSONObject(pendingContextAfterMatchIndex)
                        .put("contextAfter", EncodingUtils.fixMojibake(truncateContextLine(cleaned)));
                pendingContextAfterMatchIndex = -1;
                if (limitReached) {
                    previousLine = cleaned;
                    return;
                }
            }

            if (!cleaned.isEmpty() && !limitReached) {
                int matchStart = -1;
                int matchLen = 0;
                if (compiledPattern != null) {
                    Matcher m = compiledPattern.matcher(cleaned);
                    if (m.find()) {
                        matchStart = m.start();
                        matchLen = Math.max(1, m.end() - m.start());
                    }
                } else {
                    String haystack = caseSensitive ? cleaned : cleaned.toLowerCase(java.util.Locale.ROOT);
                    matchStart = haystack.indexOf(lowerQuery);
                    if (matchStart >= 0) {
                        matchLen = lowerQuery.length();
                    }
                }

                if (matchStart >= 0) {
                    String snippet = cleaned;
                    int adjStart = matchStart;
                    if (snippet.length() > MAX_SNIPPET_LINE_LEN) {
                        int winStart = Math.max(0, matchStart - 100);
                        int winEnd = Math.min(snippet.length(), winStart + MAX_SNIPPET_LINE_LEN);
                        String prefix = winStart > 0 ? "\u2026" : "";
                        String suffix = winEnd < snippet.length() ? "\u2026" : "";
                        snippet = prefix + snippet.substring(winStart, winEnd) + suffix;
                        adjStart = (matchStart - winStart) + prefix.length();
                    }

                    JSONObject mObj = new JSONObject();
                    mObj.put("stageId", stage != null ? stage.getId() : "");
                    mObj.put("stageName", stage != null && stage.getName() != null ? stage.getName() : "");
                    mObj.put("stageStatus", stage != null && stage.getStatus() != null ? stage.getStatus() : "SUCCESS");
                    if (parentStageName != null && !parentStageName.isEmpty()) {
                        mObj.put("parentStageName", parentStageName);
                    }
                    mObj.put("stepId", step != null ? step.getId() : "");
                    String stepLabel = step != null && step.getDisplayName() != null && !step.getDisplayName().isEmpty()
                            ? step.getDisplayName()
                            : (step != null && step.getName() != null ? step.getName() : "Step");
                    mObj.put("stepName", stepLabel);
                    mObj.put("stepStatus", step != null && step.getStatus() != null ? step.getStatus() : "SUCCESS");
                    mObj.put("lineNumber", lineNumber);
                    mObj.put("lineText", EncodingUtils.fixMojibake(snippet));
                    mObj.put("matchStart", adjStart);
                    mObj.put("matchLength", Math.min(matchLen, Math.max(0, snippet.length() - adjStart)));
                    mObj.put("contextBefore", EncodingUtils.fixMojibake(truncateContextLine(previousLine)));
                    mObj.put("contextAfter", "");
                    pendingContextAfterMatchIndex = matchesOut.size();
                    matchesOut.add(mObj);

                    if (matchesOut.size() >= maxMatches) {
                        limitReached = true;
                    }
                }
            }
            previousLine = cleaned;
        }
    }

    static String stripLogAnsiAndNotes(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return ANSI_AND_CONSOLE_NOTE_PATTERN.matcher(text).replaceAll("");
    }

    static boolean searchSingleLogText(
            String rawLog,
            String query,
            Pattern compiledPattern,
            boolean caseSensitive,
            StageModel stage,
            String parentStageName,
            StepModel step,
            int maxMatches,
            JSONArray matchesOut) {
        if (rawLog == null || rawLog.isEmpty() || matchesOut.size() >= maxMatches) {
            return matchesOut.size() >= maxMatches;
        }
        String cleaned = stripLogAnsiAndNotes(rawLog);
        String[] lines = cleaned.split("\\r?\\n", -1);
        String needle = caseSensitive ? query : query.toLowerCase(java.util.Locale.ROOT);

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int matchStart = -1;
            int matchLen = 0;

            if (compiledPattern != null) {
                Matcher m = compiledPattern.matcher(line);
                if (m.find()) {
                    matchStart = m.start();
                    matchLen = Math.max(1, m.end() - m.start());
                }
            } else {
                String haystack = caseSensitive ? line : line.toLowerCase(java.util.Locale.ROOT);
                matchStart = haystack.indexOf(needle);
                if (matchStart >= 0) {
                    matchLen = needle.length();
                }
            }

            if (matchStart >= 0) {
                String snippet = line;
                int adjStart = matchStart;
                if (snippet.length() > MAX_SNIPPET_LINE_LEN) {
                    int winStart = Math.max(0, matchStart - 100);
                    int winEnd = Math.min(snippet.length(), winStart + MAX_SNIPPET_LINE_LEN);
                    String prefix = winStart > 0 ? "\u2026" : "";
                    String suffix = winEnd < snippet.length() ? "\u2026" : "";
                    snippet = prefix + snippet.substring(winStart, winEnd) + suffix;
                    adjStart = (matchStart - winStart) + prefix.length();
                }

                String ctxBefore = (i > 0) ? truncateContextLine(lines[i - 1]) : "";
                String ctxAfter = (i + 1 < lines.length) ? truncateContextLine(lines[i + 1]) : "";

                JSONObject mObj = new JSONObject();
                mObj.put("stageId", stage != null ? stage.getId() : "");
                mObj.put("stageName", stage != null && stage.getName() != null ? stage.getName() : "");
                mObj.put("stageStatus", stage != null && stage.getStatus() != null ? stage.getStatus() : "SUCCESS");
                if (parentStageName != null && !parentStageName.isEmpty()) {
                    mObj.put("parentStageName", parentStageName);
                }
                mObj.put("stepId", step != null ? step.getId() : "");
                String stepLabel = step != null && step.getDisplayName() != null && !step.getDisplayName().isEmpty()
                        ? step.getDisplayName()
                        : (step != null && step.getName() != null ? step.getName() : "Step");
                mObj.put("stepName", stepLabel);
                mObj.put("stepStatus", step != null && step.getStatus() != null ? step.getStatus() : "SUCCESS");
                mObj.put("lineNumber", i + 1);
                mObj.put("lineText", EncodingUtils.fixMojibake(snippet));
                mObj.put("matchStart", adjStart);
                mObj.put("matchLength", Math.min(matchLen, Math.max(0, snippet.length() - adjStart)));
                mObj.put("contextBefore", EncodingUtils.fixMojibake(ctxBefore));
                mObj.put("contextAfter", EncodingUtils.fixMojibake(ctxAfter));
                matchesOut.add(mObj);

                if (matchesOut.size() >= maxMatches) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String truncateContextLine(String line) {
        if (line == null) {
            return "";
        }
        String trimmed = line.trim();
        if (trimmed.length() > 200) {
            return trimmed.substring(0, 200) + "\u2026";
        }
        return trimmed;
    }

    /**
     * REST API: Compares this build against a baseline build (default: lastSuccessful, or previous, or explicit build number).
     * Returns stage duration/status regressions, newly failing/fixed tests, parameter changes, agent diffs, and commits in between.
     */
    @org.kohsuke.stapler.verb.GET
    @SuppressWarnings("lgtm[jenkins/csrf]")
    public void doApiCompare(StaplerRequest2 req, StaplerResponse2 rsp,
                             @QueryParameter(fixEmpty = true) String baseBuild) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        if (run != null) {
            run.checkPermission(Item.READ);
        }
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            JSONObject err = new JSONObject();
            err.put("status", "error");
            err.put("message", "Build comparison is only supported for Pipeline runs.");
            rsp.getWriter().write(err.toString());
            return;
        }
        if (baseBuild == null && req != null) {
            baseBuild = req.getParameter("baseBuild");
        }

        WorkflowRun curRun = (WorkflowRun) run;
        org.jenkinsci.plugins.workflow.job.WorkflowJob job = curRun.getParent();
        WorkflowRun lastSuccess = job.getLastSuccessfulBuild();
        int lastSuccessNum = lastSuccess != null ? lastSuccess.getNumber() : -1;

        // Collect up to 15 recent comparable builds for the baseline switcher dropdown
        JSONArray availableBases = new JSONArray();
        WorkflowRun walker = job.getLastBuild();
        int scanned = 0;
        while (walker != null && availableBases.size() < 15 && scanned++ < 40) {
            if (walker.getNumber() != curRun.getNumber() && !walker.isBuilding()) {
                JSONObject b = new JSONObject();
                b.put("number", walker.getNumber());
                hudson.model.Result r = walker.getResult();
                b.put("status", r != null ? r.toString() : "UNKNOWN");
                b.put("durationMillis", walker.getDuration());
                b.put("timestamp", walker.getTimeInMillis());
                b.put("isLastSuccessful", walker.getNumber() == lastSuccessNum);
                availableBases.add(b);
            }
            walker = walker.getPreviousBuild();
        }

        WorkflowRun resolvedBase = resolveBaselineRun(curRun, job, baseBuild);
        if (resolvedBase == null) {
            JSONObject empty = new JSONObject();
            empty.put("status", "no_baseline");
            empty.put("message", "No previous completed build is available to compare against.");
            empty.put("availableBases", availableBases);
            rsp.getWriter().write(empty.toString());
            return;
        }

        long compareStartNanos = System.nanoTime();
        RunDetailsModel curDetails = getOrBuildRunCompareDetails(curRun);
        RunDetailsModel baseDetails = getOrBuildRunCompareDetails(resolvedBase);

        JSONObject payload = buildRunComparisonJson(curRun, resolvedBase, curDetails, baseDetails, availableBases);
        setAnalysisTimingHeader(rsp, compareStartNanos);
        rsp.getWriter().write(payload.toString());
    }

    private static WorkflowRun resolveBaselineRun(
            WorkflowRun curRun,
            org.jenkinsci.plugins.workflow.job.WorkflowJob job,
            String baseBuildParam) {
        if (baseBuildParam != null && !baseBuildParam.trim().isEmpty()) {
            String trimmed = baseBuildParam.trim();
            if ("previous".equalsIgnoreCase(trimmed)) {
                return curRun.getPreviousCompletedBuild();
            }
            if (!"lastSuccessful".equalsIgnoreCase(trimmed)) {
                try {
                    int targetNum = Integer.parseInt(trimmed);
                    WorkflowRun explicit = job.getBuildByNumber(targetNum);
                    if (explicit != null && explicit.getNumber() != curRun.getNumber()) {
                        return explicit;
                    }
                    return null;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        // Default: lastSuccessfulBuild (if different from current), else previousSuccessfulBuild, else previousCompletedBuild
        WorkflowRun lastSuccess = job.getLastSuccessfulBuild();
        if (lastSuccess != null && lastSuccess.getNumber() != curRun.getNumber()) {
            return lastSuccess;
        }
        WorkflowRun prevSuccess = curRun.getPreviousSuccessfulBuild();
        if (prevSuccess != null) {
            return prevSuccess;
        }
        return curRun.getPreviousCompletedBuild();
    }

    private static final class FlatCompareStage {
        final String stagePath;
        final String id;
        final String name;
        final String parentName;
        final String status;
        final long durationMillis;

        FlatCompareStage(String stagePath, String id, String name, String parentName, String status, long durationMillis) {
            this.stagePath = stagePath;
            this.id = id;
            this.name = name;
            this.parentName = parentName;
            this.status = status;
            this.durationMillis = durationMillis;
        }
    }

    static JSONObject buildRunComparisonJson(
            WorkflowRun curRun,
            WorkflowRun baseRun,
            RunDetailsModel curDetails,
            RunDetailsModel baseDetails,
            JSONArray availableBases) {
        JSONObject out = new JSONObject();
        out.put("status", "ok");
        out.put("availableBases", availableBases != null ? availableBases : new JSONArray());

        long curDur = curDetails != null ? curDetails.getDuration() : (curRun != null ? curRun.getDuration() : 0L);
        long baseDur = baseDetails != null ? baseDetails.getDuration() : (baseRun != null ? baseRun.getDuration() : 0L);
        long durDelta = curDur - baseDur;
        Double durDeltaPct = baseDur > 0L ? (durDelta * 100.0 / baseDur) : null;

        JSONObject curMeta = new JSONObject();
        curMeta.put("number", curRun != null ? curRun.getNumber() : 0);
        curMeta.put("status", curDetails != null && curDetails.getResult() != null ? curDetails.getResult() : "UNKNOWN");
        curMeta.put("durationMillis", curDur);
        out.put("currentBuild", curMeta);

        JSONObject baseMeta = new JSONObject();
        baseMeta.put("number", baseRun != null ? baseRun.getNumber() : 0);
        baseMeta.put("status", baseDetails != null && baseDetails.getResult() != null ? baseDetails.getResult() : "UNKNOWN");
        baseMeta.put("durationMillis", baseDur);
        if (baseRun != null) {
            String u = baseRun.getUrl();
            String cleanU = u.endsWith("/") ? u : (u + "/");
            baseMeta.put("url", cleanU);
            baseMeta.put("horizonUrl", cleanU + "horizon/");
        }
        out.put("baseBuild", baseMeta);

        out.put("durationDeltaMillis", durDelta);
        if (durDeltaPct != null) {
            out.put("durationDeltaPercent", Math.round(durDeltaPct * 10.0) / 10.0);
        }

        // 1. Stage Diffs
        List<FlatCompareStage> curStages = new ArrayList<>();
        List<FlatCompareStage> baseStages = new ArrayList<>();
        flattenStagesForCompare(curDetails != null ? curDetails.getStages() : null, "", curStages);
        flattenStagesForCompare(baseDetails != null ? baseDetails.getStages() : null, "", baseStages);

        Map<String, FlatCompareStage> baseByPath = new LinkedHashMap<>();
        for (FlatCompareStage bs : baseStages) {
            baseByPath.put(bs.stagePath, bs);
        }
        Set<String> matchedBasePaths = new HashSet<>();
        List<JSONObject> stageDiffList = new ArrayList<>();

        for (FlatCompareStage cs : curStages) {
            FlatCompareStage bs = baseByPath.get(cs.stagePath);
            JSONObject sd = new JSONObject();
            sd.put("stageId", cs.id);
            sd.put("stageName", cs.name);
            sd.put("parentStageName", cs.parentName);
            sd.put("currentStatus", cs.status);
            sd.put("currentDurationMillis", cs.durationMillis);

            if (bs == null) {
                sd.put("baseStatus", "");
                sd.put("baseDurationMillis", 0L);
                sd.put("deltaMillis", cs.durationMillis);
                sd.put("changeType", "ADDED");
                sd.put("sortRank", 3);
            } else {
                matchedBasePaths.add(cs.stagePath);
                sd.put("baseStatus", bs.status);
                sd.put("baseDurationMillis", bs.durationMillis);
                long delta = cs.durationMillis - bs.durationMillis;
                sd.put("deltaMillis", delta);
                if (bs.durationMillis > 0L) {
                    sd.put("deltaPercent", Math.round((delta * 1000.0) / bs.durationMillis) / 10.0);
                }
                boolean statusDiff = !cs.status.equalsIgnoreCase(bs.status);
                if (statusDiff && isWorseStageStatus(cs.status, bs.status)) {
                    sd.put("changeType", "STATUS_REGRESSED");
                    sd.put("sortRank", 0);
                } else if (statusDiff && isBetterStageStatus(cs.status, bs.status)) {
                    sd.put("changeType", "STATUS_FIXED");
                    sd.put("sortRank", 4);
                } else if (statusDiff) {
                    sd.put("changeType", "STATUS_CHANGED");
                    sd.put("sortRank", 1);
                } else if (delta >= 500L && (bs.durationMillis <= 0L || (delta * 100.0 / bs.durationMillis) >= 15.0)) {
                    sd.put("changeType", "SLOWER");
                    sd.put("sortRank", 2);
                } else if (delta <= -500L && bs.durationMillis > 0L && (Math.abs(delta) * 100.0 / bs.durationMillis) >= 15.0) {
                    sd.put("changeType", "FASTER");
                    sd.put("sortRank", 5);
                } else {
                    sd.put("changeType", "UNCHANGED");
                    sd.put("sortRank", 6);
                }
            }
            stageDiffList.add(sd);
        }

        for (FlatCompareStage bs : baseStages) {
            if (matchedBasePaths.contains(bs.stagePath)) {
                continue;
            }
            JSONObject sd = new JSONObject();
            sd.put("stageId", "");
            sd.put("stageName", bs.name);
            sd.put("parentStageName", bs.parentName);
            sd.put("baseStatus", bs.status);
            sd.put("currentStatus", "");
            sd.put("baseDurationMillis", bs.durationMillis);
            sd.put("currentDurationMillis", 0L);
            sd.put("deltaMillis", -bs.durationMillis);
            sd.put("changeType", "REMOVED");
            sd.put("sortRank", 3);
            stageDiffList.add(sd);
        }

        stageDiffList.sort((a, b) -> {
            int ra = a.optInt("sortRank", 9);
            int rb = b.optInt("sortRank", 9);
            if (ra != rb) {
                return Integer.compare(ra, rb);
            }
            return Long.compare(Math.abs(b.optLong("deltaMillis", 0L)), Math.abs(a.optLong("deltaMillis", 0L)));
        });
        JSONArray stageDiffsArr = new JSONArray();
        for (JSONObject sd : stageDiffList) {
            sd.remove("sortRank");
            stageDiffsArr.add(sd);
        }
        out.put("stageDiffs", stageDiffsArr);

        // 2. Test Regressions Diff
        out.put("testDiff", computeTestDiffJson(
                curDetails != null ? curDetails.getTestCases() : null,
                baseDetails != null ? baseDetails.getTestCases() : null,
                curDetails != null ? curDetails.getTotalTests() : 0,
                baseDetails != null ? baseDetails.getTotalTests() : 0,
                curDetails != null ? curDetails.getFailedTests() : 0,
                baseDetails != null ? baseDetails.getFailedTests() : 0));

        // 3. Parameter Diff
        out.put("parameterDiffs", computeParameterDiffJson(
                curDetails != null ? curDetails.getBuildParameters() : null,
                baseDetails != null ? baseDetails.getBuildParameters() : null));

        // 4. Agent Diff
        Set<String> curAgents = new java.util.LinkedHashSet<>(
                curDetails != null && curDetails.getAgentsUsed() != null ? curDetails.getAgentsUsed() : Collections.emptyList());
        Set<String> baseAgents = new java.util.LinkedHashSet<>(
                baseDetails != null && baseDetails.getAgentsUsed() != null ? baseDetails.getAgentsUsed() : Collections.emptyList());
        JSONArray addedAgents = new JSONArray();
        JSONArray removedAgents = new JSONArray();
        JSONArray commonAgents = new JSONArray();
        for (String a : curAgents) {
            if (baseAgents.contains(a)) {
                commonAgents.add(a);
            } else {
                addedAgents.add(a);
            }
        }
        for (String a : baseAgents) {
            if (!curAgents.contains(a)) {
                removedAgents.add(a);
            }
        }
        JSONObject agentDiff = new JSONObject();
        agentDiff.put("added", addedAgents);
        agentDiff.put("removed", removedAgents);
        agentDiff.put("common", commonAgents);
        out.put("agentDiff", agentDiff);

        // 5. Commits in between (baseRun.number, curRun.number]
        out.put("commitsBetween", collectCommitsBetween(curRun, baseRun));

        return out;
    }

    private static void flattenStagesForCompare(List<StageModel> stages, String parentPath, List<FlatCompareStage> out) {
        if (stages == null || stages.isEmpty()) {
            return;
        }
        Map<String, Integer> occByName = new HashMap<>();
        for (StageModel st : stages) {
            if (st == null) {
                continue;
            }
            String name = st.getName() != null ? st.getName().trim() : "Stage";
            int occ = occByName.merge(name, 1, Integer::sum);
            String key = parentPath.isEmpty() ? (name + "##" + occ) : (parentPath + " / " + name + "##" + occ);
            if (st.getChildren() != null && !st.getChildren().isEmpty()) {
                String nextParent = parentPath.isEmpty() ? name : (parentPath + " / " + name);
                flattenStagesForCompare(st.getChildren(), nextParent, out);
            } else {
                out.add(new FlatCompareStage(
                        key,
                        st.getId() != null ? st.getId() : "",
                        name,
                        parentPath,
                        st.getStatus() != null ? st.getStatus() : "SUCCESS",
                        st.getDurationMillis()));
            }
        }
    }

    private static int statusSeverityRank(String st) {
        if (st == null) {
            return 2;
        }
        String u = st.toUpperCase(java.util.Locale.ROOT);
        if ("FAILED".equals(u) || "FAILURE".equals(u)) return 4;
        if ("ABORTED".equals(u)) return 3;
        if ("UNSTABLE".equals(u)) return 2;
        if ("SUCCESS".equals(u)) return 0;
        return 1;
    }

    private static boolean isWorseStageStatus(String cur, String base) {
        return statusSeverityRank(cur) > statusSeverityRank(base);
    }

    private static boolean isBetterStageStatus(String cur, String base) {
        return statusSeverityRank(cur) < statusSeverityRank(base);
    }

    private static JSONObject computeTestDiffJson(
            List<io.jenkins.plugins.horizon.model.TestCaseModel> curTests,
            List<io.jenkins.plugins.horizon.model.TestCaseModel> baseTests,
            int curTotal,
            int baseTotal,
            int curFailed,
            int baseFailed) {
        Map<String, io.jenkins.plugins.horizon.model.TestCaseModel> curFailedMap = new LinkedHashMap<>();
        Map<String, io.jenkins.plugins.horizon.model.TestCaseModel> baseFailedMap = new LinkedHashMap<>();

        if (curTests != null) {
            for (io.jenkins.plugins.horizon.model.TestCaseModel tc : curTests) {
                if (tc != null && ("FAILED".equalsIgnoreCase(tc.getStatus()) || "REGRESSION".equalsIgnoreCase(tc.getStatus()))) {
                    String k = (tc.getClassName() != null ? tc.getClassName() : "") + "::" + (tc.getName() != null ? tc.getName() : "");
                    curFailedMap.put(k, tc);
                }
            }
        }
        if (baseTests != null) {
            for (io.jenkins.plugins.horizon.model.TestCaseModel tc : baseTests) {
                if (tc != null && ("FAILED".equalsIgnoreCase(tc.getStatus()) || "REGRESSION".equalsIgnoreCase(tc.getStatus()))) {
                    String k = (tc.getClassName() != null ? tc.getClassName() : "") + "::" + (tc.getName() != null ? tc.getName() : "");
                    baseFailedMap.put(k, tc);
                }
            }
        }

        JSONArray newlyFailing = new JSONArray();
        int stillFailingCount = 0;
        for (Map.Entry<String, io.jenkins.plugins.horizon.model.TestCaseModel> e : curFailedMap.entrySet()) {
            if (baseFailedMap.containsKey(e.getKey())) {
                stillFailingCount++;
            } else if (newlyFailing.size() < 50) {
                io.jenkins.plugins.horizon.model.TestCaseModel tc = e.getValue();
                JSONObject obj = new JSONObject();
                obj.put("className", tc.getClassName() != null ? tc.getClassName() : "");
                obj.put("name", tc.getName() != null ? tc.getName() : "");
                obj.put("duration", tc.getDurationSeconds());
                obj.put("errorDetails", tc.getErrorDetails() != null ? tc.getErrorDetails() : "");
                newlyFailing.add(obj);
            }
        }

        JSONArray fixed = new JSONArray();
        for (Map.Entry<String, io.jenkins.plugins.horizon.model.TestCaseModel> e : baseFailedMap.entrySet()) {
            if (!curFailedMap.containsKey(e.getKey()) && fixed.size() < 50) {
                io.jenkins.plugins.horizon.model.TestCaseModel tc = e.getValue();
                JSONObject obj = new JSONObject();
                obj.put("className", tc.getClassName() != null ? tc.getClassName() : "");
                obj.put("name", tc.getName() != null ? tc.getName() : "");
                fixed.add(obj);
            }
        }

        JSONObject testDiff = new JSONObject();
        testDiff.put("currentTotal", curTotal);
        testDiff.put("baseTotal", baseTotal);
        testDiff.put("currentFailed", curFailed);
        testDiff.put("baseFailed", baseFailed);
        testDiff.put("stillFailingCount", stillFailingCount);
        testDiff.put("newlyFailing", newlyFailing);
        testDiff.put("fixed", fixed);
        return testDiff;
    }

    private static JSONArray computeParameterDiffJson(
            List<io.jenkins.plugins.horizon.model.BuildParameterModel> curParams,
            List<io.jenkins.plugins.horizon.model.BuildParameterModel> baseParams) {
        Map<String, io.jenkins.plugins.horizon.model.BuildParameterModel> curMap = new LinkedHashMap<>();
        Map<String, io.jenkins.plugins.horizon.model.BuildParameterModel> baseMap = new LinkedHashMap<>();
        if (curParams != null) {
            for (io.jenkins.plugins.horizon.model.BuildParameterModel p : curParams) {
                if (p != null && p.getName() != null) curMap.put(p.getName(), p);
            }
        }
        if (baseParams != null) {
            for (io.jenkins.plugins.horizon.model.BuildParameterModel p : baseParams) {
                if (p != null && p.getName() != null) baseMap.put(p.getName(), p);
            }
        }

        JSONArray out = new JSONArray();
        for (Map.Entry<String, io.jenkins.plugins.horizon.model.BuildParameterModel> e : curMap.entrySet()) {
            String name = e.getKey();
            io.jenkins.plugins.horizon.model.BuildParameterModel cp = e.getValue();
            io.jenkins.plugins.horizon.model.BuildParameterModel bp = baseMap.get(name);
            String curVal = cp.isSensitive() ? "********" : (cp.getValue() != null ? cp.getValue() : "");
            if (bp == null) {
                JSONObject pd = new JSONObject();
                pd.put("name", name);
                pd.put("baseValue", "");
                pd.put("currentValue", curVal);
                pd.put("sensitive", cp.isSensitive());
                pd.put("changeType", "ADDED");
                out.add(pd);
            } else {
                String baseVal = bp.isSensitive() ? "********" : (bp.getValue() != null ? bp.getValue() : "");
                if (!curVal.equals(baseVal)) {
                    JSONObject pd = new JSONObject();
                    pd.put("name", name);
                    pd.put("baseValue", baseVal);
                    pd.put("currentValue", curVal);
                    pd.put("sensitive", cp.isSensitive() || bp.isSensitive());
                    pd.put("changeType", "CHANGED");
                    out.add(pd);
                }
            }
        }
        for (Map.Entry<String, io.jenkins.plugins.horizon.model.BuildParameterModel> e : baseMap.entrySet()) {
            if (!curMap.containsKey(e.getKey())) {
                io.jenkins.plugins.horizon.model.BuildParameterModel bp = e.getValue();
                JSONObject pd = new JSONObject();
                pd.put("name", e.getKey());
                pd.put("baseValue", bp.isSensitive() ? "********" : (bp.getValue() != null ? bp.getValue() : ""));
                pd.put("currentValue", "");
                pd.put("sensitive", bp.isSensitive());
                pd.put("changeType", "REMOVED");
                out.add(pd);
            }
        }
        return out;
    }

    private static JSONArray collectCommitsBetween(WorkflowRun curRun, WorkflowRun baseRun) {
        JSONArray commits = new JSONArray();
        if (curRun == null || baseRun == null) {
            return commits;
        }
        int baseNum = baseRun.getNumber();
        int curNum = curRun.getNumber();
        WorkflowRun cursor = curNum >= baseNum ? curRun : baseRun;
        int stopNum = Math.min(curNum, baseNum);
        int buildsScanned = 0;

        while (cursor != null && cursor.getNumber() > stopNum && buildsScanned++ < 20 && commits.size() < 50) {
            try {
                for (hudson.scm.ChangeLogSet<? extends hudson.scm.ChangeLogSet.Entry> cs : cursor.getChangeSets()) {
                    for (hudson.scm.ChangeLogSet.Entry entry : cs) {
                        if (commits.size() >= 50) {
                            break;
                        }
                        JSONObject c = new JSONObject();
                        c.put("buildNumber", cursor.getNumber());
                        c.put("sha", entry.getCommitId() != null ? entry.getCommitId() : "");
                        c.put("author", entry.getAuthor() != null ? EncodingUtils.fixMojibake(entry.getAuthor().getDisplayName()) : "");
                        c.put("message", entry.getMsg() != null ? EncodingUtils.fixMojibake(entry.getMsg()) : "");
                        commits.add(c);
                    }
                }
            } catch (Throwable ignored) {
            }
            cursor = cursor.getPreviousBuild();
        }
        return commits;
    }

    /**
     * REST API: Stops/aborts an in-progress pipeline build.
     */
    @RequirePOST
    public void doApiAbort(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Only pipeline builds can be aborted.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        wfRun.checkPermission(hudson.model.Item.CANCEL);

        if (!wfRun.isBuilding()) {
            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Build is already finished.");
            result.write(rsp.getWriter());
            return;
        }

        try {
            hudson.model.User currentUser = hudson.model.User.current();
            String userId = currentUser != null ? currentUser.getId() : "anonymous";
            jenkins.model.CauseOfInterruption.UserInterruption cause =
                    new jenkins.model.CauseOfInterruption.UserInterruption(userId);

            hudson.model.Executor oneOff = wfRun.getOneOffExecutor();
            if (oneOff != null) {
                oneOff.interrupt(hudson.model.Result.ABORTED, cause);
            }
            hudson.model.Executor exec = wfRun.getExecutor();
            if (exec != null) {
                exec.interrupt(hudson.model.Result.ABORTED, cause);
            }
            FlowExecution flowExec = wfRun.getExecution();
            if (flowExec != null) {
                flowExec.interrupt(hudson.model.Result.ABORTED, cause);
            }

            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Stop signal sent to Build #" + wfRun.getNumber() + ".");
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    /**
     * REST API: Submits/proceeds a pending pipeline input step with optional parameters.
     */
    @RequirePOST
    public void doApiInputSubmit(StaplerRequest2 req, StaplerResponse2 rsp,
                                 @QueryParameter(fixEmpty = true) String inputId) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Only pipeline builds support input steps.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        wfRun.checkPermission(hudson.model.Item.BUILD);

        try {
            JSONObject bodyJson = null;
            if (req.getContentType() != null && req.getContentType().contains("application/json")) {
                try {
                    String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!body.isEmpty()) {
                        bodyJson = JSONObject.fromObject(body);
                        if ((inputId == null || inputId.trim().isEmpty()) && bodyJson.has("inputId")) {
                            inputId = bodyJson.optString("inputId", null);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            org.jenkinsci.plugins.workflow.support.steps.input.InputAction inputAction =
                    wfRun.getAction(org.jenkinsci.plugins.workflow.support.steps.input.InputAction.class);
            if (inputAction == null) {
                rsp.setStatus(404);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"No pending input action found on this build.\"}");
                return;
            }

            org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution targetExec = null;
            List<org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution> executions = inputAction.getExecutions();
            if (executions != null) {
                for (org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution ex : executions) {
                    if (ex != null && !ex.isSettled()) {
                        if (inputId == null || inputId.trim().isEmpty() || inputId.trim().equals(ex.getId())) {
                            targetExec = ex;
                            break;
                        }
                    }
                }
            }

            if (targetExec == null) {
                rsp.setStatus(404);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Pending input step is no longer active.\"}");
                return;
            }

            JSONObject paramsObj = (bodyJson != null && bodyJson.has("parameters"))
                    ? bodyJson.optJSONObject("parameters")
                    : null;

            org.jenkinsci.plugins.workflow.support.steps.input.InputStep inputStep = targetExec.getInput();
            List<hudson.model.ParameterDefinition> paramDefs = inputStep != null
                    ? inputStep.getParameters()
                    : Collections.emptyList();

            if (paramDefs == null || paramDefs.isEmpty()) {
                targetExec.proceed(null);
            } else if (paramDefs.size() == 1) {
                hudson.model.ParameterDefinition pd = paramDefs.get(0);
                Object val = extractInputParamValue(pd, paramsObj);
                targetExec.proceed(val);
            } else {
                java.util.Map<String, Object> valueMap = new java.util.LinkedHashMap<>();
                for (hudson.model.ParameterDefinition pd : paramDefs) {
                    valueMap.put(pd.getName(), extractInputParamValue(pd, paramsObj));
                }
                targetExec.proceed(valueMap);
            }

            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Input approved; pipeline execution resumed.");
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    private static Object extractInputParamValue(hudson.model.ParameterDefinition pd, JSONObject paramsObj) {
        String raw = null;
        if (paramsObj != null && paramsObj.has(pd.getName())) {
            raw = paramsObj.optString(pd.getName(), null);
        }
        if (pd instanceof hudson.model.BooleanParameterDefinition) {
            if (raw != null) {
                return Boolean.parseBoolean(raw);
            }
            hudson.model.ParameterValue defVal = pd.getDefaultParameterValue();
            return defVal != null && Boolean.TRUE.equals(defVal.getValue());
        }
        if (pd instanceof hudson.model.StringParameterDefinition
                || pd instanceof hudson.model.TextParameterDefinition
                || pd instanceof hudson.model.ChoiceParameterDefinition) {
            if (raw != null) {
                return raw;
            }
            hudson.model.ParameterValue defVal = pd.getDefaultParameterValue();
            return defVal != null && defVal.getValue() != null ? String.valueOf(defVal.getValue()) : "";
        }
        hudson.model.ParameterValue defVal = pd.getDefaultParameterValue();
        return raw != null ? raw : (defVal != null ? defVal.getValue() : null);
    }

    /**
     * REST API: Aborts/rejects a pending pipeline input step.
     */
    @RequirePOST
    public void doApiInputAbort(StaplerRequest2 req, StaplerResponse2 rsp,
                                @QueryParameter(fixEmpty = true) String inputId) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Only pipeline builds support input steps.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        wfRun.checkPermission(hudson.model.Item.BUILD);

        try {
            if ((inputId == null || inputId.trim().isEmpty())
                    && req.getContentType() != null && req.getContentType().contains("application/json")) {
                try {
                    String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!body.isEmpty()) {
                        JSONObject bodyJson = JSONObject.fromObject(body);
                        if (bodyJson.has("inputId")) {
                            inputId = bodyJson.optString("inputId", null);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            org.jenkinsci.plugins.workflow.support.steps.input.InputAction inputAction =
                    wfRun.getAction(org.jenkinsci.plugins.workflow.support.steps.input.InputAction.class);
            if (inputAction == null) {
                rsp.setStatus(404);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"No pending input action found on this build.\"}");
                return;
            }

            org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution targetExec = null;
            List<org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution> executions = inputAction.getExecutions();
            if (executions != null) {
                for (org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution ex : executions) {
                    if (ex != null && !ex.isSettled()) {
                        if (inputId == null || inputId.trim().isEmpty() || inputId.trim().equals(ex.getId())) {
                            targetExec = ex;
                            break;
                        }
                    }
                }
            }

            if (targetExec == null) {
                rsp.setStatus(404);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Pending input step is no longer active.\"}");
                return;
            }

            targetExec.doAbort();
            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Input rejected; pipeline run aborted.");
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    /**
     * REST API: Restarts a declarative pipeline from a specific stage.
     */
    @RequirePOST
    public void doApiRestartStage(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(fixEmpty = true) String stageName) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Only pipeline builds can be restarted.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        wfRun.getParent().checkPermission(hudson.model.Item.BUILD);

        if (stageName == null || stageName.trim().isEmpty()) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"stageName parameter is required.\"}");
            return;
        }

        try {
            org.jenkinsci.plugins.pipeline.modeldefinition.actions.RestartDeclarativePipelineAction restartAction =
                    wfRun.getAction(org.jenkinsci.plugins.pipeline.modeldefinition.actions.RestartDeclarativePipelineAction.class);
            if (restartAction == null || !restartAction.isRestartEnabled()) {
                rsp.setStatus(400);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Restart from stage is not enabled for this pipeline run.\"}");
                return;
            }

            hudson.model.Queue.Item queueItem = restartAction.run(stageName.trim());
            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Restarted pipeline from stage: " + stageName.trim());
            result.put("queueId", queueItem != null ? queueItem.getId() : -1);
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    /**
     * REST API: Replays this pipeline run with original or modified Jenkinsfile script.
     */
    @RequirePOST
    public void doApiReplayRun(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(fixEmpty = true) String script) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Only pipeline builds can be replayed.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        wfRun.getParent().checkPermission(hudson.model.Item.BUILD);

        try {
            org.jenkinsci.plugins.workflow.cps.replay.ReplayAction replayAction =
                    wfRun.getAction(org.jenkinsci.plugins.workflow.cps.replay.ReplayAction.class);
            if (replayAction == null || !replayAction.isEnabled()) {
                rsp.setStatus(400);
                rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Replay is not enabled for this pipeline run or permission is denied.\"}");
                return;
            }

            if (script == null || script.trim().isEmpty()) {
                if (req.getContentType() != null && req.getContentType().contains("application/json")) {
                    try {
                        String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                        if (!body.isEmpty()) {
                            JSONObject bodyJson = JSONObject.fromObject(body);
                            if (bodyJson.has("script")) {
                                script = bodyJson.optString("script", null);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            String targetScript = (script != null && !script.trim().isEmpty()) ? script : replayAction.getOriginalScript();
            targetScript = EncodingUtils.fixMojibake(targetScript);
            java.util.Map<String, String> loaded = replayAction.getOriginalLoadedScripts();
            if (loaded == null) {
                loaded = java.util.Collections.emptyMap();
            }

            hudson.model.Queue.Item queueItem = replayAction.run2(targetScript, loaded);
            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Pipeline replay scheduled successfully.");
            result.put("queueId", queueItem != null ? queueItem.getId() : -1);
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    /**
     * REST API: Validates Declarative or Scripted pipeline syntax without executing.
     */
    @RequirePOST
    public void doApiValidatePipeline(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter(fixEmpty = true) String script) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        run.getParent().checkPermission(hudson.model.Item.EXTENDED_READ);

        if (script == null || script.trim().isEmpty()) {
            if (req.getContentType() != null && req.getContentType().contains("application/json")) {
                try {
                    String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    if (!body.isEmpty()) {
                        JSONObject bodyJson = JSONObject.fromObject(body);
                        if (bodyJson.has("script")) {
                            script = bodyJson.optString("script", null);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        script = EncodingUtils.fixMojibake(script);

        JSONObject result = new JSONObject();
        if (script == null || script.trim().isEmpty()) {
            result.put("status", "error");
            result.put("valid", false);
            result.put("message", "Pipeline script cannot be empty.");
            result.write(rsp.getWriter());
            return;
        }

        String trimmed = script.trim();
        boolean isDeclarative = trimmed.startsWith("pipeline") || trimmed.contains("pipeline {") || trimmed.contains("pipeline{");

        if (isDeclarative) {
            try {
                org.jenkinsci.plugins.pipeline.modeldefinition.ast.ModelASTPipelineDef def =
                        org.jenkinsci.plugins.pipeline.modeldefinition.parser.Converter.scriptToPipelineDef(script);
                if (def != null) {
                    result.put("status", "ok");
                    result.put("valid", true);
                    result.put("type", "declarative");
                    result.put("message", "Declarative Pipeline syntax is valid.");
                } else {
                    result.put("status", "error");
                    result.put("valid", false);
                    result.put("type", "declarative");
                    result.put("message", "Failed to parse Declarative Pipeline definition.");
                }
            } catch (Throwable t) {
                result.put("status", "error");
                result.put("valid", false);
                result.put("type", "declarative");
                extractCompilationErrorInfo(t, script, result);
            }
        } else {
            try {
                validateGroovySyntaxOnly(script);
                result.put("status", "ok");
                result.put("valid", true);
                result.put("type", "scripted");
                result.put("message", "Scripted Pipeline syntax is valid Groovy.");
            } catch (Throwable t) {
                result.put("status", "error");
                result.put("valid", false);
                result.put("type", "scripted");
                extractCompilationErrorInfo(t, script, result);
            }
        }
        result.write(rsp.getWriter());
    }

    /**
     * Parses Groovy syntax strictly at {@code Phases.PARSING} via {@link org.codehaus.groovy.control.SourceUnit},
     * never running AST transformations ({@code @ASTTest}, {@code @Grab}) or class generation.
     */
    static void validateGroovySyntaxOnly(String script) throws org.codehaus.groovy.control.CompilationFailedException {
        org.codehaus.groovy.control.SourceUnit unit =
                org.codehaus.groovy.control.SourceUnit.create("WorkflowScript", script);
        unit.parse();
        if (unit.getErrorCollector().hasErrors()) {
            throw new org.codehaus.groovy.control.MultipleCompilationErrorsException(unit.getErrorCollector());
        }
    }

    private static final java.util.regex.Pattern LINE_COL_PATTERN = java.util.regex.Pattern.compile(
            "(?:@ line|at line|line:?)\\s*(\\d+)(?:,?\\s*(?:col|column)?:?\\s*(\\d+))?",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    private static final java.util.regex.Pattern WORKFLOW_SCRIPT_PATTERN = java.util.regex.Pattern.compile(
            "WorkflowScript:\\s*(\\d+):",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    static void extractCompilationErrorInfo(Throwable t, String script, JSONObject result) {
        int line = -1;
        int col = -1;
        String cleanMessage = t.getMessage() != null ? t.getMessage() : t.toString();

        Throwable current = t;
        while (current != null) {
            if (current instanceof org.codehaus.groovy.control.MultipleCompilationErrorsException) {
                org.codehaus.groovy.control.MultipleCompilationErrorsException mcee =
                        (org.codehaus.groovy.control.MultipleCompilationErrorsException) current;
                org.codehaus.groovy.control.ErrorCollector collector = mcee.getErrorCollector();
                if (collector != null && collector.getErrorCount() > 0) {
                    org.codehaus.groovy.syntax.SyntaxException se = collector.getSyntaxError(0);
                    if (se != null) {
                        line = se.getLine();
                        col = se.getStartColumn();
                        if (se.getOriginalMessage() != null && !se.getOriginalMessage().isEmpty()) {
                            cleanMessage = se.getOriginalMessage();
                        }
                        break;
                    }
                }
            }
            current = current.getCause();
        }

        if (line <= 0 && cleanMessage != null) {
            java.util.regex.Matcher m = LINE_COL_PATTERN.matcher(cleanMessage);
            if (m.find()) {
                try {
                    String lineGroup = m.group(1);
                    if (lineGroup != null) {
                        line = Integer.parseInt(lineGroup);
                    }
                    String colGroup = m.group(2);
                    if (colGroup != null) {
                        col = Integer.parseInt(colGroup);
                    }
                } catch (NumberFormatException ignored) {
                }
            } else {
                java.util.regex.Matcher m2 = WORKFLOW_SCRIPT_PATTERN.matcher(cleanMessage);
                if (m2.find()) {
                    try {
                        String lineGroup = m2.group(1);
                        if (lineGroup != null) {
                            line = Integer.parseInt(lineGroup);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        if (cleanMessage != null) {
            cleanMessage = cleanMessage.replaceFirst("(?s)^startup failed:\\s*", "").trim();
            cleanMessage = cleanMessage.replaceAll("(?m)^\\d+\\s+errors?\\s*$", "").trim();
        }

        result.put("message", (cleanMessage != null && !cleanMessage.isEmpty()) ? cleanMessage : "Pipeline syntax error.");
        if (line > 0) {
            result.put("line", line);
            if (col > 0) {
                result.put("column", col);
            }
            if (script != null) {
                String[] scriptLines = script.split("\r?\n", -1);
                if (line <= scriptLines.length) {
                    result.put("errorLineText", scriptLines[line - 1]);
                }
            }
        }
    }

    /**
     * REST API: Rebuilds this run with the same parameters.
     */
    @RequirePOST
    public void doApiRebuild(StaplerRequest2 req, StaplerResponse2 rsp) throws IOException {
        rsp.setContentType("application/json;charset=UTF-8");
        if (!(run instanceof WorkflowRun)) {
            rsp.setStatus(400);
            rsp.getWriter().write("{\"status\":\"error\",\"message\":\"Run or parent job not found.\"}");
            return;
        }
        WorkflowRun wfRun = (WorkflowRun) run;
        org.jenkinsci.plugins.workflow.job.WorkflowJob wfJob = wfRun.getParent();
        wfJob.checkPermission(hudson.model.Item.BUILD);

        try {
            java.util.List<hudson.model.Action> actions = new java.util.ArrayList<>();
            hudson.model.ParametersAction paramsAction = run.getAction(hudson.model.ParametersAction.class);
            if (paramsAction != null) {
                actions.add(paramsAction);
            }
            actions.add(new hudson.model.CauseAction(new hudson.model.Cause.UserIdCause()));

            wfJob.scheduleBuild2(0, actions.toArray(new hudson.model.Action[0]));
            JSONObject result = new JSONObject();
            result.put("status", "ok");
            result.put("message", "Build #" + wfJob.getNextBuildNumber() + " scheduled successfully.");
            result.put("queueId", -1);
            result.write(rsp.getWriter());
        } catch (Throwable t) {
            rsp.setStatus(500);
            JSONObject result = new JSONObject();
            result.put("status", "error");
            result.put("message", t.getMessage() != null ? t.getMessage() : t.toString());
            result.write(rsp.getWriter());
        }
    }

    public HorizonUserProperty getUserProperty() {
        hudson.model.User current = hudson.model.User.current();
        if (current != null) {
            HorizonUserProperty prop = current.getProperty(HorizonUserProperty.class);
            if (prop != null) {
                return prop;
            }
        }
        return new HorizonUserProperty();
    }

    private HorizonUserProperty getSavedUserPropertyOrNull() {
        hudson.model.User current = hudson.model.User.current();
        return current != null ? current.getProperty(HorizonUserProperty.class) : null;
    }

    public boolean isShowRunSummaryCard() {
        return HorizonGlobalConfiguration.get().isShowRunSummaryCard();
    }

    public String getEffectiveThemeChoice() {
        HorizonUserProperty prop = getSavedUserPropertyOrNull();
        if (prop != null && !"auto".equals(prop.getThemeChoice())) {
            return prop.getThemeChoice();
        }
        return HorizonGlobalConfiguration.get().getDefaultTheme();
    }

    public String getEffectiveDefaultLayout() {
        HorizonUserProperty prop = getSavedUserPropertyOrNull();
        if (prop != null) {
            return prop.getDefaultLayout();
        }
        return HorizonGlobalConfiguration.get().getDefaultLayout();
    }

    public String getEffectiveDefaultDensity() {
        HorizonUserProperty prop = getSavedUserPropertyOrNull();
        if (prop != null) {
            return prop.getDefaultDensity();
        }
        return HorizonGlobalConfiguration.get().getDefaultDensity();
    }

    public boolean isEffectiveDefaultHideSkipped() {
        HorizonUserProperty prop = getSavedUserPropertyOrNull();
        if (prop != null && prop.isDefaultHideSkipped()) {
            return true;
        }
        return HorizonGlobalConfiguration.get().isDefaultHideSkipped();
    }

    public boolean isEffectiveDefaultHideSynthetic() {
        return HorizonGlobalConfiguration.get().isDefaultHideSynthetic();
    }

    public String getUserPreferencesJson() {
        HorizonUserProperty prop = getUserProperty();
        JSONObject json = new JSONObject();
        json.put("themeChoice", prop.getThemeChoice());
        json.put("defaultLayout", prop.getDefaultLayout());
        json.put("defaultDensity", prop.getDefaultDensity());
        json.put("defaultHideSkipped", prop.isDefaultHideSkipped());
        json.put("autoCopyLineLink", prop.isAutoCopyLineLink());
        return json.toString();
    }

    public String getUserProfileUrl() {
        hudson.model.User current = hudson.model.User.current();
        if (current != null) {
            String absUrl = current.getAbsoluteUrl();
            if (!absUrl.isEmpty()) {
                return absUrl.endsWith("/") ? absUrl + "preferences" : absUrl + "/preferences";
            }
            jenkins.model.Jenkins j = jenkins.model.Jenkins.getInstanceOrNull();
            String root = j != null ? j.getRootUrl() : "/";
            if (root == null) root = "/";
            String userUrl = current.getUrl();
            if (userUrl.startsWith("/")) userUrl = userUrl.substring(1);
            if (!root.endsWith("/")) root += "/";
            return root + userUrl + (userUrl.endsWith("/") ? "preferences" : "/preferences");
        }
        return null;
    }
}
