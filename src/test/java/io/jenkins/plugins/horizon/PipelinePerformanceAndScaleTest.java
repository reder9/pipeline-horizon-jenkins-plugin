package io.jenkins.plugins.horizon;

import hudson.model.Result;
import io.jenkins.plugins.horizon.analysis.PipelineGraphAnalyzer;
import io.jenkins.plugins.horizon.model.RunDetailsModel;
import io.jenkins.plugins.horizon.model.StageModel;
import io.jenkins.plugins.horizon.model.StepModel;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Automated scale, concurrency, and latency regression benchmarks for Pipeline Horizon.
 */
@WithJenkins
class PipelinePerformanceAndScaleTest {

    @Test
    void testHighFanout40BranchParallelCompareScopeAndConcurrentColdCacheStampede(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "perf-40-branch-fanout");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Init') { echo 'initializing 40-branch matrix' }\n" +
                "    stage('High Fanout 40') {\n" +
                "        def branches = [:]\n" +
                "        for (int i = 1; i <= 40; i++) {\n" +
                "            def idx = i\n" +
                "            branches[\"Shard-${idx}\"] = {\n" +
                "                echo \"Shard ${idx} step A\"\n" +
                "                echo \"Shard ${idx} step B\"\n" +
                "            }\n" +
                "        }\n" +
                "        parallel branches\n" +
                "    }\n" +
                "    stage('Finalize') {\n" +
                "        writeFile file: 'out.txt', text: 'done'\n" +
                "        archiveArtifacts artifacts: 'out.txt'\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        // 1. Concurrent cold-cache stampede test: 8 threads hitting getOrBuildRunPreview simultaneously
        HorizonRunAction.clearRunDetailsCache();
        int threadCount = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<RunDetailsModel>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threadCount; t++) {
                futures.add(pool.submit((Callable<RunDetailsModel>) () -> {
                    ready.countDown();
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    return HorizonRunAction.getOrBuildRunPreview(build);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            long stampedeStart = System.nanoTime();
            go.countDown();
            for (Future<RunDetailsModel> f : futures) {
                RunDetailsModel preview = f.get(15, TimeUnit.SECONDS);
                assertNotNull(preview);
                assertEquals(3, preview.getStages().size(), "Expected 3 top-level stages in preview");
            }
            long stampedeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stampedeStart);
            assertTrue(stampedeMs < 5000L, "8-thread cold-cache preview stampede took too long: " + stampedeMs + "ms");
        } finally {
            pool.shutdownNow();
        }

        // 2. Compare lightweight COMPARE scope vs CANVAS scope on 40-branch run
        HorizonRunAction.clearRunDetailsCache();
        long canvasStart = System.nanoTime();
        RunDetailsModel canvas = PipelineGraphAnalyzer.buildCanvasDetails(build);
        long canvasMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - canvasStart);
        assertTrue(canvasMs < 3000L, "40-branch buildCanvasDetails exceeded 3s budget: " + canvasMs + "ms");
        assertEquals(3, canvas.getStages().size());
        assertEquals(40, canvas.getStages().get(1).getChildren().size(), "All 40 parallel branches must be preserved");

        long compareStart = System.nanoTime();
        RunDetailsModel compare = PipelineGraphAnalyzer.buildCompareDetails(build);
        long compareMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - compareStart);
        assertTrue(compareMs < 3000L, "40-branch buildCompareDetails exceeded 3s budget: " + compareMs + "ms");
        assertTrue(compare.isTestCasesLoaded(), "COMPARE scope must load test cases for regression diff");
        assertFalse(compare.isArtifactsLoaded(), "COMPARE scope must skip artifact tree loading");
        assertFalse(compare.isReplayScriptLoaded(), "COMPARE scope must skip replay script loading");
        assertFalse(compare.isStageTrendsLoaded(), "COMPARE scope must skip historical trend scans");
        assertNull(compare.getOriginalScript(), "COMPARE scope must not retain Groovy replay script");
    }

    @Test
    void testThirtyStageMarathonPipelineAnalysisLatency(JenkinsRule jenkins) throws Exception {
        StringBuilder script = new StringBuilder("node {\n");
        for (int s = 1; s <= 30; s++) {
            script.append("  stage('Marathon Stage ").append(s).append("') {\n");
            for (int k = 1; k <= 5; k++) {
                script.append("    echo 'Stage ").append(s).append(" step ").append(k).append(" MARATHON_TOKEN'\n");
            }
            script.append("  }\n");
        }
        script.append("}\n");

        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "perf-30-stage-marathon");
        job.setDefinition(new CpsFlowDefinition(script.toString(), true));
        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        HorizonRunAction.clearRunDetailsCache();
        long startNanos = System.nanoTime();
        RunDetailsModel details = PipelineGraphAnalyzer.buildCanvasDetails(build);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(30, details.getStages().size(), "All 30 marathon stages must be preserved");
        assertTrue(elapsedMs < 3000L, "30-stage marathon canvas analysis exceeded 3s budget: " + elapsedMs + "ms");

        JenkinsRule.WebClient wc = jenkins.createWebClient();
        long searchStart = System.nanoTime();
        String searchJson = wc.goTo("job/perf-30-stage-marathon/1/horizon/apiSearchLogs?q=MARATHON_TOKEN&maxMatches=50", "application/json")
                .getWebResponse().getContentAsString();
        long searchMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - searchStart);
        assertTrue(searchJson.contains("\"totalMatches\":50"), "Search must enforce maxMatches=50 cap");
        assertTrue(searchJson.contains("\"truncated\":true"), "Search must flag truncated=true when cap hit");
        assertTrue(searchMs < 3000L, "Streaming log search across 30 stages exceeded 3s budget: " + searchMs + "ms");
    }

    @Test
    void testStreamingLogScannerMultiMegabyteLogThroughputAndCaps() throws Exception {
        // Generate a ~2.2 MB ANSI-decorated log (25,000 lines, 125 target needles)
        StringBuilder sb = new StringBuilder(2_400_000);
        for (int line = 1; line <= 25_000; line++) {
            if (line % 200 == 0) {
                sb.append("\u001B[31m[ERROR]\u001B[0m Line ").append(line)
                  .append(" NEEDLE_PERF_EVENT code=").append(line).append('\n');
            } else {
                sb.append("[INFO] Standard build log line #").append(line)
                  .append(" compiling module com.example.service.Component").append(line % 50)
                  .append(" status=OK\n");
            }
        }
        byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(payload.length > 2_000_000, "Synthetic log should exceed 2 MB");

        StageModel stage = new StageModel("10", "Heavy Log Stage", "FAILED");
        StepModel step = new StepModel("11", "sh", "Run heavy build", "FAILED", 0L, 1000L, true, null);
        JSONArray matches = new JSONArray();

        long startNanos = System.nanoTime();
        HorizonRunAction.LineScanningOutputStream scanner = new HorizonRunAction.LineScanningOutputStream(
                4L * 1024L * 1024L,
                "NEEDLE_PERF_EVENT",
                null,
                true,
                stage,
                "",
                step,
                50,
                matches);
        int chunkSize = 8192;
        for (int off = 0; off < payload.length; off += chunkSize) {
            int len = Math.min(chunkSize, payload.length - off);
            scanner.write(payload, off, len);
        }
        scanner.finish();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals(50, matches.size(), "Scanner must stop at maxMatches=50");
        assertTrue(scanner.isLimitReached(), "limitReached flag must be set");
        assertTrue(elapsedMs < 1500L, "Streaming 2MB log scan exceeded 1.5s budget: " + elapsedMs + "ms");

        JSONObject first = matches.getJSONObject(0);
        assertEquals(200, first.getInt("lineNumber"), "First match must be exact 1-based line 200");
        assertTrue(first.getString("contextBefore").contains("#199"), "Rolling contextBefore must capture line 199");
        assertTrue(first.getString("contextAfter").contains("#201"), "Rolling contextAfter must capture line 201");
        assertFalse(first.getString("lineText").contains("\u001B"), "ANSI escape codes must be stripped");

        // Verify byte cap enforcement stops early on a 64 KB cap
        JSONArray cappedMatches = new JSONArray();
        HorizonRunAction.LineScanningOutputStream byteCapped = new HorizonRunAction.LineScanningOutputStream(
                64L * 1024L,
                "code=\\d+",
                Pattern.compile("code=\\d+"),
                false,
                stage,
                "",
                step,
                200,
                cappedMatches);
        byteCapped.write(payload, 0, payload.length);
        byteCapped.finish();
        assertTrue(byteCapped.getBytesConsumed() <= 64L * 1024L, "Byte cap must never be exceeded");
        assertTrue(cappedMatches.size() < 20, "Byte-capped scan should stop well before all 125 needles");
    }
}
