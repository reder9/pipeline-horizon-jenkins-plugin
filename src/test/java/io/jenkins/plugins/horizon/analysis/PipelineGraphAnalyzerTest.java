package io.jenkins.plugins.horizon.analysis;

import io.jenkins.plugins.horizon.model.StageModel;
import io.jenkins.plugins.horizon.model.StageTrendModel;
import io.jenkins.plugins.horizon.model.StepModel;
import io.jenkins.plugins.horizon.model.SubStageModel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PipelineGraphAnalyzerTest {

    @Test
    void testFormatBytesZeroAndNegative() {
        assertEquals("0 B", PipelineGraphAnalyzer.formatBytes(0));
        assertEquals("0 B", PipelineGraphAnalyzer.formatBytes(-1));
        assertEquals("0 B", PipelineGraphAnalyzer.formatBytes(-1024));
    }

    @Test
    void testFormatBytesSubKilobyte() {
        assertEquals("1 B", PipelineGraphAnalyzer.formatBytes(1));
        assertEquals("122 B", PipelineGraphAnalyzer.formatBytes(122));
        assertEquals("512 B", PipelineGraphAnalyzer.formatBytes(512));
        assertEquals("1023 B", PipelineGraphAnalyzer.formatBytes(1023));
    }

    @Test
    void testFormatBytesKilobytes() {
        assertEquals("1.0 KB", PipelineGraphAnalyzer.formatBytes(1024));
        assertEquals("1.5 KB", PipelineGraphAnalyzer.formatBytes(1536));
        assertEquals("10.0 KB", PipelineGraphAnalyzer.formatBytes(10240));
        assertEquals("512.0 KB", PipelineGraphAnalyzer.formatBytes(524288));
    }

    @Test
    void testFormatBytesMegabytes() {
        assertEquals("1.0 MB", PipelineGraphAnalyzer.formatBytes(1048576));
        assertEquals("14.2 MB", PipelineGraphAnalyzer.formatBytes(14889984L));
        assertEquals("100.0 MB", PipelineGraphAnalyzer.formatBytes(104857600L));
    }

    @Test
    void testFormatBytesGigabytes() {
        assertEquals("1.0 GB", PipelineGraphAnalyzer.formatBytes(1073741824L));
        assertEquals("4.5 GB", PipelineGraphAnalyzer.formatBytes(4831838208L));
    }

    @Test
    void testMatchesAntPattern() {
        org.junit.jupiter.api.Assertions.assertTrue(PipelineGraphAnalyzer.matchesAntPattern("dist/**", "dist/binaries/app.bin"));
        org.junit.jupiter.api.Assertions.assertTrue(PipelineGraphAnalyzer.matchesAntPattern("dist/**", "dist/manifest.json"));
        org.junit.jupiter.api.Assertions.assertTrue(PipelineGraphAnalyzer.matchesAntPattern("*.xml", "test.xml"));
        org.junit.jupiter.api.Assertions.assertTrue(PipelineGraphAnalyzer.matchesAntPattern("target/*.hpi", "target/pipeline-horizon.hpi"));
        org.junit.jupiter.api.Assertions.assertFalse(PipelineGraphAnalyzer.matchesAntPattern("target/*.hpi", "src/Main.java"));
        org.junit.jupiter.api.Assertions.assertTrue(PipelineGraphAnalyzer.matchesAntPattern("**", "any/file/at/all.txt"));
    }

    @Test
    void testPendingInputModelAndTestCaseModel() {
        io.jenkins.plugins.horizon.model.PendingInputModel input = new io.jenkins.plugins.horizon.model.PendingInputModel();
        input.setId("DeployApproval");
        input.setMessage("Deploy to production?");
        input.setOk("Deploy Now");
        input.setSubmitter("ops-team");
        input.setStepId("42");

        assertEquals("DeployApproval", input.getId());
        assertEquals("Deploy to production?", input.getMessage());
        assertEquals("Deploy Now", input.getOk());
        assertEquals("Deploy Now", input.getOkLabel());
        assertEquals("ops-team", input.getSubmitter());
        assertEquals("42", input.getStepId());

        io.jenkins.plugins.horizon.model.TestCaseModel tc = new io.jenkins.plugins.horizon.model.TestCaseModel();
        tc.setName("shouldCalculateTotal");
        tc.setClassName("com.example.CartTest");
        tc.setSuiteName("CartSuite");
        tc.setStatus("FAILED");
        tc.setDurationSeconds(0.125);
        tc.setErrorDetails("Expected 100 but was 99");
        tc.setErrorStackTrace("java.lang.AssertionError: Expected 100 but was 99");
        tc.setAge(3);

        assertEquals("shouldCalculateTotal", tc.getName());
        assertEquals("com.example.CartTest", tc.getClassName());
        assertEquals("CartSuite", tc.getSuiteName());
        assertEquals("FAILED", tc.getStatus());
        assertEquals(0.125, tc.getDurationSeconds());
        assertEquals("Expected 100 but was 99", tc.getErrorDetails());
        assertEquals(3, tc.getAge());
    }

    @Test
    void testFormatMatrixAxes() {
        assertEquals("", PipelineGraphAnalyzer.formatMatrixAxes(null, true));
        assertEquals("", PipelineGraphAnalyzer.formatMatrixAxes("", false));

        String raw = "PLATFORM = 'linux', BROWSER = 'chrome'";
        assertEquals("linux · chrome", PipelineGraphAnalyzer.formatMatrixAxes(raw, true));
        assertEquals("PLATFORM: linux · BROWSER: chrome", PipelineGraphAnalyzer.formatMatrixAxes(raw, false));

        String rawUnquoted = "OS = windows, JDK = 21";
        assertEquals("windows · 21", PipelineGraphAnalyzer.formatMatrixAxes(rawUnquoted, true));
        assertEquals("OS: windows · JDK: 21", PipelineGraphAnalyzer.formatMatrixAxes(rawUnquoted, false));

        String single = "ARCH = arm64";
        assertEquals("arm64", PipelineGraphAnalyzer.formatMatrixAxes(single, true));
        assertEquals("ARCH: arm64", PipelineGraphAnalyzer.formatMatrixAxes(single, false));
    }

    @Test
    void testConsolidateThreeAndFourLevelSequentialWrappers() {
        // 4-level shared-library wrapper: Pipeline -> Release -> Deploy K8s -> [Canary, Prod]
        StageModel pipeline = new StageModel("1", "Pipeline", "SUCCESS");
        StageModel release = new StageModel("2", "Release", "SUCCESS");
        StageModel deployK8s = new StageModel("3", "Deploy K8s", "SUCCESS");
        StageModel canary = new StageModel("4", "Canary", "SUCCESS");
        canary.addStep(new StepModel("40", "sh", "kubectl canary", "SUCCESS", 100L, 500L, true, null));
        StageModel prod = new StageModel("5", "Prod", "SUCCESS");
        prod.addStep(new StepModel("50", "sh", "kubectl prod", "SUCCESS", 600L, 900L, true, null));

        // 3-level single-child wrapper: Verify -> Smoke -> HealthCheck
        StageModel verify = new StageModel("6", "Verify", "SUCCESS");
        StageModel smoke = new StageModel("7", "Smoke", "SUCCESS");
        StageModel health = new StageModel("8", "HealthCheck", "SUCCESS");
        health.setDurationMillis(750L);
        health.addStep(new StepModel("80", "sh", "curl /health", "SUCCESS", 1500L, 750L, true, null));

        Map<String, String> parentById = new HashMap<>();
        parentById.put("2", "1");
        parentById.put("3", "2");
        parentById.put("4", "3");
        parentById.put("5", "3");
        parentById.put("7", "6");
        parentById.put("8", "7");

        List<StageModel> consolidated = PipelineGraphAnalyzer.consolidateStageHierarchy(
                Arrays.asList(pipeline, release, deployK8s, canary, prod, verify, smoke, health),
                parentById,
                Collections.emptySet());

        assertEquals(3, consolidated.size(), "Multi-level wrappers must flatten cleanly to [Canary, Prod, Verify]");
        assertEquals("Canary", consolidated.get(0).getName());
        assertEquals("Prod", consolidated.get(1).getName());
        assertEquals("Verify", consolidated.get(2).getName());
        assertEquals("Smoke \u2192 HealthCheck", consolidated.get(2).getBranchName());
        assertEquals(750L, consolidated.get(2).getDurationMillis());
        assertEquals(1, consolidated.get(2).getSteps().size());
        assertEquals("80", consolidated.get(2).getSteps().get(0).getId());
    }

    @Test
    void testConsolidateNestedParallelInParallel() {
        StageModel allServices = new StageModel("10", "All Services", "SUCCESS");
        StageModel svcA = new StageModel("11", "Service A", "SUCCESS");
        StageModel unitA = new StageModel("12", "Unit A", "SUCCESS");
        unitA.setDurationMillis(1200L);
        StageModel lintA = new StageModel("13", "Lint A", "FAILED");
        lintA.setDurationMillis(800L);
        StageModel svcB = new StageModel("14", "Service B", "SUCCESS");
        svcB.setDurationMillis(600L);

        Map<String, String> parentById = new HashMap<>();
        parentById.put("11", "10");
        parentById.put("12", "11");
        parentById.put("13", "11");
        parentById.put("14", "10");
        Set<String> parallelIds = new HashSet<>(Arrays.asList("11", "12", "13", "14"));

        List<StageModel> consolidated = PipelineGraphAnalyzer.consolidateStageHierarchy(
                Arrays.asList(allServices, svcA, unitA, lintA, svcB),
                parentById,
                parallelIds);

        assertEquals(1, consolidated.size());
        StageModel root = consolidated.get(0);
        assertEquals("All Services", root.getName());
        assertEquals("FAILED", root.getStatus(), "Nested parallel failure must propagate to outer parallel container");
        assertEquals(2, root.getChildren().size());

        StageModel resolvedA = root.getChildren().get(0);
        assertEquals("Service A", resolvedA.getName());
        assertEquals("FAILED", resolvedA.getStatus(), "Service A must inherit FAILED from nested Lint A");
        assertEquals(2, resolvedA.getChildren().size(), "Service A must retain nested parallel children [Unit A, Lint A]");
        assertEquals("Unit A", resolvedA.getChildren().get(0).getName());
        assertEquals("Lint A", resolvedA.getChildren().get(1).getName());

        StageModel resolvedB = root.getChildren().get(1);
        assertEquals("Service B", resolvedB.getName());
        assertTrue(resolvedB.getChildren().isEmpty());
    }

    @Test
    void testConsolidateParallelBranchWithMultipleSequentialSubStages() {
        StageModel parRoot = new StageModel("1", "Platforms", "SUCCESS");
        StageModel linux = new StageModel("2", "Linux", "SUCCESS");
        // Simulate enclosingStages pre-populating outer branch with steps from sub-stages
        linux.addStep(new StepModel("21", "sh", "compile", "SUCCESS", 10L, 400L, true, null));
        linux.addStep(new StepModel("22", "sh", "migrate", "SUCCESS", 410L, 300L, true, null));
        linux.addStep(new StepModel("23", "sh", "unit", "SUCCESS", 710L, 500L, true, null));
        linux.addStep(new StepModel("24", "sh", "publish", "SUCCESS", 1210L, 200L, true, null));

        StageModel s1 = new StageModel("3", "Compile", "SUCCESS");
        s1.setDurationMillis(400L);
        s1.addStep(new StepModel("21", "sh", "compile", "SUCCESS", 10L, 400L, true, null));

        StageModel s2 = new StageModel("4", "Migrate", "SUCCESS");
        s2.setDurationMillis(300L);
        s2.addStep(new StepModel("22", "sh", "migrate", "SUCCESS", 410L, 300L, true, null));

        StageModel s3 = new StageModel("5", "Unit", "UNSTABLE");
        s3.setDurationMillis(500L);
        s3.addStep(new StepModel("23", "sh", "unit", "UNSTABLE", 710L, 500L, true, null));

        StageModel s4 = new StageModel("6", "Publish", "SUCCESS");
        s4.setDurationMillis(200L);
        s4.addStep(new StepModel("24", "sh", "publish", "SUCCESS", 1210L, 200L, true, null));

        Map<String, String> parentById = new HashMap<>();
        parentById.put("2", "1");
        parentById.put("3", "2");
        parentById.put("4", "2");
        parentById.put("5", "2");
        parentById.put("6", "2");
        Set<String> parallelIds = Collections.singleton("2");

        List<StageModel> consolidated = PipelineGraphAnalyzer.consolidateStageHierarchy(
                Arrays.asList(parRoot, linux, s1, s2, s3, s4),
                parentById,
                parallelIds);

        assertEquals(1, consolidated.size());
        StageModel branch = consolidated.get(0).getChildren().get(0);
        assertEquals("UNSTABLE", branch.getStatus());
        assertEquals("Compile \u2192 \u2026 \u2192 Publish (4 stages)", branch.getBranchName(),
                "4+ sub-stages should use compact card summary");

        List<SubStageModel> subStages = branch.getSubStages();
        assertNotNull(subStages);
        assertEquals(4, subStages.size());
        assertEquals("Compile", subStages.get(0).getName());
        assertEquals("UNSTABLE", subStages.get(2).getStatus());
        assertEquals("Publish", subStages.get(3).getName());

        // Existing steps on branch must have subStageId and subStageName tagged!
        assertEquals(4, branch.getSteps().size());
        assertEquals("3", branch.getSteps().get(0).getSubStageId());
        assertEquals("Compile", branch.getSteps().get(0).getSubStageName());
        assertEquals("5", branch.getSteps().get(2).getSubStageId());
        assertEquals("Unit", branch.getSteps().get(2).getSubStageName());
        assertEquals("6", branch.getSteps().get(3).getSubStageId());
        assertEquals("Publish", branch.getSteps().get(3).getSubStageName());
    }

    @Test
    void testDuplicateStageNameTrendDisambiguation() {
        // Prior run has two "Smoke Test" stages: Dev (2s) and Prod (30s), plus a skipped stage
        StageModel prevDev = new StageModel("1", "Smoke Test", "SUCCESS");
        prevDev.setDurationMillis(2_000L);
        StageModel prevProd = new StageModel("2", "Smoke Test", "SUCCESS");
        prevProd.setDurationMillis(30_000L);
        StageModel prevSkipped = new StageModel("3", "Optional Canary", "SKIPPED_CONDITIONAL");
        prevSkipped.setDurationMillis(15L);

        Map<String, List<Long>> history = PipelineGraphAnalyzer.extractStageDurationsFromStages(
                Arrays.asList(prevDev, prevProd, prevSkipped));

        assertTrue(history.containsKey(PipelineGraphAnalyzer.buildStageTrendKey("", "Smoke Test", 1)));
        assertTrue(history.containsKey(PipelineGraphAnalyzer.buildStageTrendKey("", "Smoke Test", 2)));
        assertFalse(history.containsKey("Smoke Test"), "Duplicate stage names must not share ambiguous plain key");
        assertFalse(history.containsKey("Optional Canary"), "Skipped stages must not pollute historical averages");

        // Current run: Dev is still 2s (no variance), Prod spiked to 60s (+100% SPIKE!)
        StageModel curDev = new StageModel("101", "Smoke Test", "SUCCESS");
        curDev.setDurationMillis(2_000L);
        StageModel curProd = new StageModel("102", "Smoke Test", "SUCCESS");
        curProd.setDurationMillis(60_000L);

        List<StageTrendModel> trends = new ArrayList<>();
        PipelineGraphAnalyzer.collectStageTrends(Arrays.asList(curDev, curProd), history, trends);

        assertEquals(2, trends.size());
        StageTrendModel devTrend = trends.get(0);
        StageTrendModel prodTrend = trends.get(1);

        assertEquals("101", devTrend.getStageId());
        assertEquals(2_000L, devTrend.getAvgDurationMillis());
        assertFalse(devTrend.isSpike());
        assertFalse(devTrend.isFaster());

        assertEquals("102", prodTrend.getStageId());
        assertEquals(30_000L, prodTrend.getAvgDurationMillis());
        assertTrue(prodTrend.isSpike(), "Prod Smoke Test doubling from 30s to 60s must be flagged as a spike");
        assertEquals("+100%", prodTrend.getFormattedVariance());
    }

    @Test
    void testDetectSyntheticStageTypeForPreAndPostStages() {
        org.jenkinsci.plugins.workflow.actions.TagsAction preTags = new org.jenkinsci.plugins.workflow.actions.TagsAction();
        preTags.addTag("STAGE_CONTEXT", "PRE");
        assertEquals("PRE", PipelineGraphAnalyzer.detectSyntheticStageType(preTags, "Checkout"));

        org.jenkinsci.plugins.workflow.actions.TagsAction postTags = new org.jenkinsci.plugins.workflow.actions.TagsAction();
        postTags.addTag("STAGE_CONTEXT", "POST");
        assertEquals("POST", PipelineGraphAnalyzer.detectSyntheticStageType(postTags, "Cleanup"));

        assertEquals("PRE", PipelineGraphAnalyzer.detectSyntheticStageType(null, "Declarative: Checkout SCM"));
        assertEquals("PRE", PipelineGraphAnalyzer.detectSyntheticStageType(null, "Declarative: Tool Install"));
        assertEquals("POST", PipelineGraphAnalyzer.detectSyntheticStageType(null, "Declarative: Post Actions"));
        assertEquals(null, PipelineGraphAnalyzer.detectSyntheticStageType(null, "Build & Test"));
    }

    @Test
    void testFormatTimeoutLimitAndTimeoutThrowableDetection() {
        assertEquals("30s", PipelineGraphAnalyzer.formatTimeoutLimit(30, "SECONDS"));
        assertEquals("5m", PipelineGraphAnalyzer.formatTimeoutLimit(5, "MINUTES"));
        assertEquals("2h", PipelineGraphAnalyzer.formatTimeoutLimit(2, "HOURS"));
        assertEquals("500ms", PipelineGraphAnalyzer.formatTimeoutLimit(500, "MILLISECONDS"));
        assertEquals("10m", PipelineGraphAnalyzer.formatTimeoutLimit(10, null));

        class ExceededTimeoutTestCause extends jenkins.model.CauseOfInterruption {
            private static final long serialVersionUID = 1L;
            @Override
            public String getShortDescription() {
                return "Timeout has been exceeded";
            }
        }
        org.jenkinsci.plugins.workflow.steps.FlowInterruptedException fie =
                new org.jenkinsci.plugins.workflow.steps.FlowInterruptedException(
                        hudson.model.Result.ABORTED, new ExceededTimeoutTestCause());
        assertTrue(PipelineGraphAnalyzer.isTimeoutThrowable(fie),
                "FlowInterruptedException with ExceededTimeout cause must be recognized as timeout");
        assertTrue(PipelineGraphAnalyzer.isTimeoutThrowable(new RuntimeException("Step timed out waiting for response")));
        assertFalse(PipelineGraphAnalyzer.isTimeoutThrowable(new RuntimeException("Assertion failed: expected 200")));
    }

    public static final class FakeDownstreamEntry {
        public String getFlowNodeId() { return "42"; }
        public String getJobFullName() { return "platform/deploy-prod"; }
        public int getBuildNumber() { return 17; }
        public Object getBuild() { return null; }
    }

    @Test
    void testExtractDownstreamBuildEntryViaReflection() {
        io.jenkins.plugins.horizon.model.DownstreamBuildModel model =
                PipelineGraphAnalyzer.extractDownstreamBuildEntry(new FakeDownstreamEntry(), "fallback");
        assertTrue(model != null);
        assertEquals("42", model.getFlowNodeId());
        assertEquals("platform/deploy-prod", model.getJobFullName());
        assertEquals(17, model.getBuildNumber());
        assertEquals("platform/deploy-prod #17", model.getDisplayName());
    }
}

