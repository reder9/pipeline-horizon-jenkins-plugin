package io.jenkins.plugins.horizon;

import hudson.model.Result;
import io.jenkins.plugins.horizon.analysis.PipelineGraphAnalyzer;
import io.jenkins.plugins.horizon.model.JobSummaryModel;
import io.jenkins.plugins.horizon.model.RunDetailsModel;
import io.jenkins.plugins.horizon.model.StageModel;
import io.jenkins.plugins.horizon.model.StepModel;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@WithJenkins
class HorizonPipelineIntegrationTest {

    @Test
    void testPipelineExecutionAndHorizonGraphAnalysis(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "horizon-integration-pipeline");
        job.setDescription("Integration test job for Pipeline Horizon");

        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Checkout') {\n" +
                "        echo 'Checking out source repository...'\n" +
                "    }\n" +
                "    stage('Compile & Package') {\n" +
                "        echo 'Compiling codebase...'\n" +
                "        writeFile file: 'dist/app.txt', text: 'Pipeline Horizon Artifact Content'\n" +
                "        writeFile file: 'dist/manifest.json', text: '{\"build\": 1, \"status\": \"READY\"}'\n" +
                "        archiveArtifacts artifacts: 'dist/**', fingerprint: true\n" +
                "    }\n" +
                "    stage('Verify') {\n" +
                "        echo 'Verification complete.'\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        // 1. Verify HorizonRunAction is available on build
        HorizonRunAction runAction = build.getAction(HorizonRunAction.class);
        assertNotNull(runAction, "HorizonRunAction should be registered on WorkflowRun");
        assertEquals("horizon", runAction.getUrlName());
        assertEquals("Pipeline Horizon", runAction.getDisplayName());

        // 2. Verify PipelineGraphAnalyzer extracts run details
        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        assertEquals(1, details.getNumber());
        assertEquals("SUCCESS", details.getResult());
        assertFalse(details.isBuilding());
        assertTrue(details.getDuration() >= 0);

        // 3. Verify Stages are parsed
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);
        assertEquals(3, stages.size(), "Should contain Checkout, Compile & Package, and Verify stages");
        assertEquals("Checkout", stages.get(0).getName());
        assertEquals("Compile & Package", stages.get(1).getName());
        assertEquals("Verify", stages.get(2).getName());

        for (StageModel stage : stages) {
            assertEquals("SUCCESS", stage.getStatus());
            assertNotNull(stage.getSteps());
            assertFalse(stage.getSteps().isEmpty(), "Each stage should have recorded steps");
        }

        // 4. Verify Archived Artifacts detection
        assertEquals(2, details.getArtifactCount(), "Should detect 2 archived artifacts");
        assertNotNull(details.getArtifacts());
        assertEquals(2, details.getArtifacts().size());
        assertTrue(details.getTotalArtifactSize() > 0);
        assertNotNull(details.getFormattedTotalArtifactSize());
        assertTrue(details.getFormattedTotalArtifactSize().endsWith("B"));

        // 5. Verify HorizonJobAction is available on job
        HorizonJobAction jobAction = job.getAction(HorizonJobAction.class);
        assertNotNull(jobAction, "HorizonJobAction should be registered on WorkflowJob");
        assertEquals("horizon", jobAction.getUrlName());

        // 6. Verify JobSummaryModel analysis
        JobSummaryModel jobSummary = PipelineGraphAnalyzer.buildJobSummary(job);
        assertNotNull(jobSummary);
        assertEquals("horizon-integration-pipeline", jobSummary.getName());
        assertEquals(1, jobSummary.getLastBuildNumber());
        assertEquals(1, jobSummary.getLastSuccessfulBuildNumber());
        assertNotNull(jobSummary.getRuns());
        assertEquals(1, jobSummary.getRuns().size());
        assertEquals("SUCCESS", jobSummary.getRuns().get(0).getResult());

        // 7. Verify REST API endpoints via WebClient
        JenkinsRule.WebClient wc = jenkins.createWebClient();
        String graphJsonStr = wc.goTo("job/horizon-integration-pipeline/1/horizon/apiGraph", "application/json")
                .getWebResponse().getContentAsString();
        net.sf.json.JSONObject graphJson = net.sf.json.JSONObject.fromObject(graphJsonStr);
        assertEquals(1, graphJson.getInt("number"));
        assertEquals("SUCCESS", graphJson.getString("result"));
        assertEquals(2, graphJson.getInt("artifactCount"));
        assertEquals(3, graphJson.getJSONArray("stages").size());

        String runsJsonStr = wc.goTo("job/horizon-integration-pipeline/horizon/apiRuns", "application/json")
                .getWebResponse().getContentAsString();
        net.sf.json.JSONObject runsJson = net.sf.json.JSONObject.fromObject(runsJsonStr);
        assertEquals("horizon-integration-pipeline", runsJson.getString("name"));
        assertEquals(1, runsJson.getJSONArray("runs").size());
    }

    @Test
    void testParallelPipelineBranchesAnalysis(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "horizon-parallel-pipeline");

        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Prepare') {\n" +
                "        echo 'Pre-flight checks'\n" +
                "    }\n" +
                "    stage('Parallel Testing') {\n" +
                "        parallel(\n" +
                "            'Unit Tests': { stage('Unit Tests') { echo 'Running unit tests' } },\n" +
                "            'Integration Tests': { stage('Integration Tests') { echo 'Running integration tests' } }\n" +
                "        )\n" +
                "    }\n" +
                "    stage('Deploy') {\n" +
                "        echo 'Deploying'\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        assertEquals("SUCCESS", details.getResult());

        List<StageModel> stages = details.getStages();
        assertNotNull(stages);
        assertEquals(3, stages.size());

        StageModel parallelStage = stages.get(1);
        assertEquals("Parallel Testing", parallelStage.getName());
        assertNotNull(parallelStage.getChildren());
        assertEquals(2, parallelStage.getChildren().size(), "Parallel stage should have 2 branch children");
        assertTrue(parallelStage.getChildren().stream().anyMatch(c -> c.getName().contains("Unit Tests")));
        assertTrue(parallelStage.getChildren().stream().anyMatch(c -> c.getName().contains("Integration Tests")));
    }

    @Test
    void testCompletedBuildCacheAndPermissionChecks(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "horizon-cache-test-job");
        job.setDefinition(new CpsFlowDefinition("node { stage('Build') { echo 'cached build' } }", true));
        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);

        HorizonRunAction.clearRunDetailsCache();

        JenkinsRule.WebClient wc = jenkins.createWebClient();
        String json1 = wc.goTo("job/horizon-cache-test-job/1/horizon/apiGraph", "application/json")
                .getWebResponse().getContentAsString();
        assertNotNull(json1);
        assertTrue(json1.contains("\"result\":\"SUCCESS\""));

        // Second call should return identical cached result
        String json2 = wc.goTo("job/horizon-cache-test-job/1/horizon/apiGraph", "application/json")
                .getWebResponse().getContentAsString();
        assertEquals(json1, json2);

        // Verify invalidation works
        HorizonRunAction.invalidateRunDetailsCache(build.getExternalizableId());
        String json3 = wc.goTo("job/horizon-cache-test-job/1/horizon/apiGraph", "application/json")
                .getWebResponse().getContentAsString();
        assertEquals(json1, json3);
    }

    @Test
    void testByteOffsetStreamingAndStageLogsDirectResolution(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "horizon-log-streaming-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Build') {\n" +
                "        echo 'Line 1: Building project Alpha'\n" +
                "        echo 'Line 2: Compiling sources'\n" +
                "    }\n" +
                "}", true));
        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);
        assertFalse(stages.isEmpty());

        StageModel buildStage = stages.get(0);
        assertNotNull(buildStage.getSteps());
        assertFalse(buildStage.getSteps().isEmpty());
        String stepNodeId = buildStage.getSteps().get(0).getId();
        String stageNodeId = buildStage.getId();

        JenkinsRule.WebClient wc = jenkins.createWebClient();

        // 1. Initial Step Log Fetch
        var fullRes = wc.goTo("job/horizon-log-streaming-job/1/horizon/apiLog?nodeId=" + stepNodeId, "text/plain")
                .getWebResponse();
        String fullContent = fullRes.getContentAsString();
        String textSizeHeader = fullRes.getResponseHeaderValue("X-Text-Size");
        assertNotNull(textSizeHeader, "X-Text-Size header must be present");
        long textSize = Long.parseLong(textSizeHeader);
        assertTrue(textSize > 0, "Text size must be > 0");
        assertTrue(fullContent.contains("Line 1: Building project Alpha") || fullContent.contains("Building"));

        // 2. Incremental Step Log Fetch with startOffset == textSize (Should return empty string)
        var emptyRes = wc.goTo("job/horizon-log-streaming-job/1/horizon/apiLog?nodeId=" + stepNodeId + "&startOffset=" + textSize, "text/plain")
                .getWebResponse();
        assertEquals("", emptyRes.getContentAsString(), "No delta bytes should be returned when offset equals total length");

        // 3. Incremental Step Log Fetch with partial offset
        long partialOffset = Math.max(0, textSize / 2);
        var partialRes = wc.goTo("job/horizon-log-streaming-job/1/horizon/apiLog?nodeId=" + stepNodeId + "&startOffset=" + partialOffset, "text/plain")
                .getWebResponse();
        assertTrue(partialRes.getContentAsString().length() <= fullContent.length());

        // 4. Stage-Level Log Fetch (aggregated via direct StageModel resolution)
        var stageRes = wc.goTo("job/horizon-log-streaming-job/1/horizon/apiLog?nodeId=" + stageNodeId, "text/plain")
                .getWebResponse();
        String stageContent = stageRes.getContentAsString();
        assertNotNull(stageRes.getResponseHeaderValue("X-Text-Size"));
        assertTrue(stageContent.contains("Line 1: Building project Alpha") || stageContent.contains("Line 2: Compiling sources"));
    }

    @Test
    void testSequentialNestedStagesAndOuterWrapperNotParallel(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "sequential-nested-test-job");
        job.setDefinition(new CpsFlowDefinition(
                "stage('Pipeline Wrapper') {\n" +
                "    node {\n" +
                "        stage('Checkout') {\n" +
                "            echo 'Checking out code'\n" +
                "        }\n" +
                "        stage('Add Git Tag') {\n" +
                "            stage('Git Tagging Substage') {\n" +
                "                echo 'Tagging git release'\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);

        // Verify sequential stages are not parallel
        for (StageModel s : stages) {
            assertFalse(s.isParallelBranch(), "Stage " + s.getName() + " should not be a parallel branch");
            assertTrue(s.getChildren() == null || s.getChildren().isEmpty(),
                    "Stage " + s.getName() + " should not have parallel children");
        }

        assertEquals(2, stages.size(), "Outer wrapper should flatten cleanly to [Checkout, Add Git Tag] without leaking nested single child");
        assertTrue(stages.stream().anyMatch(s -> s.getName().contains("Checkout")));
        assertTrue(stages.stream().anyMatch(s -> s.getName().contains("Add Git Tag")));
    }

    @Test
    void testLabeledStepsInParallelBranchesAreNotStages(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "labeled-steps-parallel-job");
        String cmdA = hudson.Functions.isWindows()
                ? "bat label: 'Create placeholder HTML report files', script: '@echo off\\necho a'"
                : "sh label: 'Create placeholder HTML report files', script: 'echo a'";
        String cmdB = hudson.Functions.isWindows()
                ? "bat label: 'Create placeholder HTML report files', script: '@echo off\\necho b'"
                : "sh label: 'Create placeholder HTML report files', script: 'echo b'";
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Validation') {\n" +
                "        parallel(\n" +
                "            'Dry Run': { " + cmdA + " },\n" +
                "            'UAT': { " + cmdB + " }\n" +
                "        )\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);

        assertTrue(stages.stream().noneMatch(s -> s.getName().contains("Create placeholder")),
                "Labeled steps must not appear as top-level stages");
        StageModel validation = stages.stream()
                .filter(s -> s.getName().equals("Validation")).findFirst().orElseThrow();
        assertTrue(validation.getChildren().size() == 2, "Two parallel branches expected");
    }

    @Test
    void testClosureStepsHierarchyAndSelfDuration(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "closure-hierarchy-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Build') {\n" +
                "        dir('target-sub') {\n" +
                "            withEnv(['TEST_VAR=horizon']) {\n" +
                "                echo 'Inside nested closure'\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);
        assertEquals(1, stages.size());

        StageModel buildStage = stages.get(0);
        List<StepModel> steps = buildStage.getSteps();
        assertNotNull(steps);
        assertEquals(3, steps.size(), "Should have dir, withEnv, and echo steps");

        StepModel dirStep = steps.get(0);
        StepModel withEnvStep = steps.get(1);
        StepModel echoStep = steps.get(2);

        assertEquals("dir", dirStep.getName());
        assertTrue(dirStep.isBlock());
        assertTrue(dirStep.isClosure());
        assertEquals(0, dirStep.getDepth());
        assertFalse(dirStep.getDisplayName().endsWith(": Start"));

        assertEquals("withEnv", withEnvStep.getName());
        assertTrue(withEnvStep.isBlock());
        assertTrue(withEnvStep.isClosure());
        assertEquals(1, withEnvStep.getDepth());
        assertEquals(dirStep.getId(), withEnvStep.getParentStepId());
        assertFalse(withEnvStep.getDisplayName().endsWith(": Start"));

        assertEquals("echo", echoStep.getName());
        assertFalse(echoStep.isBlock());
        assertFalse(echoStep.isClosure());
        assertEquals(2, echoStep.getDepth());
        assertEquals(withEnvStep.getId(), echoStep.getParentStepId());

        assertTrue(withEnvStep.getSelfDurationMillis() >= 0);
        assertTrue(dirStep.getSelfDurationMillis() >= 0);
    }

    @Test
    void testCanvasScopeAndProgressiveDetailSections(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "progressive-canvas-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Build') {\n" +
                "        writeFile file: 'out/hello.txt', text: 'hello progressive world'\n" +
                "        archiveArtifacts artifacts: 'out/**'\n" +
                "    }\n" +
                "    stage('Verify') {\n" +
                "        echo 'Done'\n" +
                "    }\n" +
                "}", true));

        jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        WorkflowRun build2 = jenkins.buildAndAssertStatus(Result.SUCCESS, job);

        RunDetailsModel canvasDetails = PipelineGraphAnalyzer.buildRunDetails(
                build2, PipelineGraphAnalyzer.AnalysisScope.CANVAS);
        assertNotNull(canvasDetails);
        assertEquals(2, canvasDetails.getStages().size());
        assertFalse(canvasDetails.isTestCasesLoaded());
        assertFalse(canvasDetails.isArtifactsLoaded());
        assertFalse(canvasDetails.isReplayScriptLoaded());
        assertFalse(canvasDetails.isStageTrendsLoaded());

        JenkinsRule.WebClient wc = jenkins.createWebClient();
        String canvasJson = wc.goTo("job/progressive-canvas-job/2/horizon/apiGraph?view=canvas", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(canvasJson.contains("\"artifactsLoaded\":false"));
        assertTrue(canvasJson.contains("\"stageTrendsLoaded\":false"));

        String artifactsJson = wc.goTo("job/progressive-canvas-job/2/horizon/apiDetails?section=artifacts", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(artifactsJson.contains("\"section\":\"artifacts\""));
        assertTrue(artifactsJson.contains("hello.txt"));

        String trendsJson = wc.goTo("job/progressive-canvas-job/2/horizon/apiDetails?section=trends", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(trendsJson.contains("\"section\":\"trends\""));
        assertTrue(trendsJson.contains("\"stageTrends\""));

        String replayJson = wc.goTo("job/progressive-canvas-job/2/horizon/apiDetails?section=replay", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(replayJson.contains("\"section\":\"replay\""));
        assertTrue(replayJson.contains("hello progressive world"));
    }

    @Test
    void testParallelNestedSubStagesAndMatrixMultiStage(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "parallel-nested-substages-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Parallel Multi-Stage') {\n" +
                "        parallel(\n" +
                "            'Matrix - OS = linux, JDK = 21': {\n" +
                "                stage('Compile') { echo 'Compiling linux 21' }\n" +
                "                stage('Test') { echo 'Testing linux 21' }\n" +
                "            },\n" +
                "            'Backend Flow': {\n" +
                "                stage('Migrate') { echo 'Migrating DB' }\n" +
                "                stage('Verify') { echo 'Verifying API' }\n" +
                "            }\n" +
                "        )\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        List<StageModel> stages = details.getStages();
        assertEquals(1, stages.size());

        StageModel parStage = stages.get(0);
        assertTrue(parStage.isMatrix());
        assertEquals(2, parStage.getChildren().size());

        StageModel matrixCell = parStage.getChildren().get(0);
        assertTrue(matrixCell.isMatrix());
        assertEquals("Compile \u2192 Test", matrixCell.getName());
        assertEquals("linux \u00b7 21", matrixCell.getMatrixShortAxes());
        assertEquals("SUCCESS", matrixCell.getStatus());
        assertTrue(matrixCell.getChildren() == null || matrixCell.getChildren().isEmpty(),
                "Parallel branch should absorb sub-stages without nested child cards");

        StageModel backendBranch = parStage.getChildren().get(1);
        assertFalse(backendBranch.isMatrix());
        assertEquals("Migrate \u2192 Verify", backendBranch.getBranchName());
        assertEquals("SUCCESS", backendBranch.getStatus());
    }

    @Test
    void testLightweightPreviewCacheFirstSsrAndAsyncHydration(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "preview-cache-perf-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Prepare') { echo 'step 1'; echo 'step 2' }\n" +
                "    stage('Archive') {\n" +
                "        writeFile file: 'dist/out.txt', text: 'artifact body'\n" +
                "        archiveArtifacts artifacts: 'dist/**'\n" +
                "    }\n" +
                "    stage('Failing Stage') { error('boom') }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.FAILURE, job);
        assertNotNull(build);

        HorizonRunAction.clearRunDetailsCache();
        HorizonJobAction jobAction = job.getAction(HorizonJobAction.class);
        HorizonRunAction runAction = build.getAction(HorizonRunAction.class);
        assertNotNull(jobAction);
        assertNotNull(runAction);

        // 1. Cold cache: cached preview must return null immediately (zero I/O), while fast header is populated
        assertEquals(null, jobAction.getCachedLastRunPreview(),
                "Cold cache must not synchronously scan FlowGraph during SSR");
        RunDetailsModel fastSummary = jobAction.getFastLastRunSummary();
        assertNotNull(fastSummary);
        assertEquals(1, fastSummary.getNumber());
        assertEquals("FAILURE", fastSummary.getResult());

        // 2. Direct lightweight preview builder omits heavy step/trend/script/artifact lists while keeping stages & failure count
        RunDetailsModel builtPreview = PipelineGraphAnalyzer.buildPreviewDetails(build);
        assertNotNull(builtPreview);
        assertEquals(3, builtPreview.getStageCount());
        assertEquals(1, builtPreview.getFailedStageCount(), "Failed stage count must be accurately computed");
        assertEquals(1, builtPreview.getArtifactCount());
        assertTrue(builtPreview.getTotalArtifactSize() > 0);
        assertFalse(builtPreview.isTestCasesLoaded());
        assertFalse(builtPreview.isArtifactsLoaded());
        assertFalse(builtPreview.isReplayScriptLoaded());
        assertFalse(builtPreview.isStageTrendsLoaded());
        assertTrue(builtPreview.getArtifacts().isEmpty(), "Preview must not retain full ArtifactModel list");
        for (StageModel st : builtPreview.getStages()) {
            assertTrue(st.getSteps().isEmpty(), "Preview stages must omit heavy StepModel lists");
        }

        // Clear again and test HTTP SSR -> async endpoint -> warm SSR flow
        HorizonRunAction.clearRunDetailsCache();
        JenkinsRule.WebClient wc = jenkins.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);

        // 3. Cold HTTP GET of job homepage must emit non-blocking pending shell without synchronous stage scan
        String coldHtml = wc.goTo("job/preview-cache-perf-job/").getWebResponse().getContentAsString();
        assertTrue(coldHtml.contains("data-horizon-preview-state=\"pending\""),
                "Cold homepage must render non-blocking pending preview shell");
        assertTrue(coldHtml.contains("horizon-float-stage-skeleton"),
                "Cold homepage must render zero-CLS skeleton loader");
        assertEquals(null, jobAction.getCachedLastRunPreview(),
                "Cold homepage SSR must not synchronously populate preview cache");

        // 4. Async preview endpoint populates preview cache and returns lightweight JSON + Server-Timing
        var apiResp = wc.goTo("job/preview-cache-perf-job/horizon/apiLastRunPreview", "application/json")
                .getWebResponse();
        assertNotNull(apiResp.getResponseHeaderValue("Server-Timing"), "Server-Timing header should be set");
        net.sf.json.JSONObject previewJson = net.sf.json.JSONObject.fromObject(apiResp.getContentAsString());
        assertTrue(previewJson.getBoolean("hasBuild"));
        assertEquals(1, previewJson.getInt("number"));
        assertEquals("FAILURE", previewJson.getString("result"));
        assertEquals(3, previewJson.getInt("stageCount"));
        assertEquals(1, previewJson.getInt("failedStageCount"));
        assertEquals(1, previewJson.getInt("artifactCount"));
        assertEquals(3, previewJson.getJSONArray("stages").size());

        // 5. Subsequent job homepage and run summary requests now hit cache cleanly in full SSR
        assertNotNull(jobAction.getCachedLastRunPreview(),
                "Preview cache must be warm after apiLastRunPreview");
        assertNotNull(runAction.getCachedRunPreview(),
                "Run summary must share the same preview cache entry");

        String warmHtml = wc.goTo("job/preview-cache-perf-job/").getWebResponse().getContentAsString();
        assertTrue(warmHtml.contains("data-horizon-preview-state=\"ready\""),
                "Warm homepage must render full SSR preview without pending state");
        assertTrue(warmHtml.contains("Failing Stage"),
                "Warm homepage must render stage pills directly in SSR HTML");
        assertFalse(warmHtml.contains("horizon-float-stage-skeleton"),
                "Warm homepage must not render loading skeleton");

        // 6. Verify run-level apiRunPreview endpoint
        var runApiResp = wc.goTo("job/preview-cache-perf-job/1/horizon/apiRunPreview", "application/json")
                .getWebResponse();
        net.sf.json.JSONObject runPreviewJson = net.sf.json.JSONObject.fromObject(runApiResp.getContentAsString());
        assertEquals(3, runPreviewJson.getInt("stageCount"));

        // 7. Deleting the build must invalidate preview cache via HorizonCacheListener
        String extId = build.getExternalizableId();
        build.delete();
        assertEquals(null, HorizonRunAction.getCachedRunPreviewIfPresent(build),
                "Deleted run preview cache entry must be invalidated");
        assertNotNull(extId);
    }

    @Test
    void testDeepNestedSequentialAndNestedParallelInParallelPipeline(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "phase1-deep-topology-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Release') {\n" +
                "        stage('Deploy K8s') {\n" +
                "            stage('Canary') {\n" +
                "                echo 'Deploying canary'\n" +
                "            }\n" +
                "            stage('Prod') {\n" +
                "                echo 'Deploying prod'\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "    stage('All Services') {\n" +
                "        parallel(\n" +
                "            'Service A': {\n" +
                "                parallel(\n" +
                "                    'Unit A': { stage('Unit A') { echo 'Running Unit A' } },\n" +
                "                    'Lint A': { stage('Lint A') { echo 'Running Lint A' } }\n" +
                "                )\n" +
                "            },\n" +
                "            'Service B': {\n" +
                "                stage('Build B') { echo 'Building B' }\n" +
                "                stage('Verify B') { echo 'Verifying B' }\n" +
                "            }\n" +
                "        )\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        List<StageModel> stages = details.getStages();
        assertNotNull(stages);
        assertEquals(3, stages.size(), "3-level sequential wrappers should flatten cleanly to [Canary, Prod, All Services]");
        assertEquals("Canary", stages.get(0).getName());
        assertEquals("Prod", stages.get(1).getName());
        assertEquals("All Services", stages.get(2).getName());

        StageModel allServices = stages.get(2);
        assertEquals(2, allServices.getChildren().size(), "All Services should have Service A and Service B branches");

        StageModel serviceA = allServices.getChildren().stream()
                .filter(c -> "Service A".equals(c.getName()))
                .findFirst()
                .orElseThrow();
        assertEquals(2, serviceA.getChildren().size(), "Service A must preserve nested parallel children [Unit A, Lint A]");
        assertTrue(serviceA.getChildren().stream().anyMatch(c -> "Unit A".equals(c.getName())));
        assertTrue(serviceA.getChildren().stream().anyMatch(c -> "Lint A".equals(c.getName())));

        StageModel serviceB = allServices.getChildren().stream()
                .filter(c -> "Service B".equals(c.getName()))
                .findFirst()
                .orElseThrow();
        assertEquals(2, serviceB.getSubStages().size(), "Service B must capture sequential subStages [Build B, Verify B]");
        assertEquals("Build B", serviceB.getSubStages().get(0).getName());
        assertEquals("Verify B", serviceB.getSubStages().get(1).getName());
        assertTrue(serviceB.getSteps().stream().anyMatch(st -> "Build B".equals(st.getSubStageName())),
                "Steps in Build B must carry subStageName metadata");
        assertTrue(serviceB.getSteps().stream().anyMatch(st -> "Verify B".equals(st.getSubStageName())),
                "Steps in Verify B must carry subStageName metadata");
    }

    @Test
    void testRetryTimeoutAndGlobalLogSearchApiEndToEnd(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "phase2-triage-powertools-job");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Flaky Retry Stage') {\n" +
                "        def attempt = 0\n" +
                "        retry(3) {\n" +
                "            attempt++\n" +
                "            echo \"RETRY_MARKER attempt=${attempt} \\u001B[31mERROR_TOKEN\\u001B[0m\"\n" +
                "            if (attempt < 2) {\n" +
                "                error('transient failure on attempt 1')\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "    stage('Timeout Guard Stage') {\n" +
                "        try {\n" +
                "            timeout(time: 1, unit: 'SECONDS') {\n" +
                "                echo 'TIMEOUT_STAGE_MARKER starting wait'\n" +
                "                sleep time: 5, unit: 'SECONDS'\n" +
                "            }\n" +
                "        } catch (err) {\n" +
                "            echo 'CAUGHT_TIMEOUT_MARKER recovered'\n" +
                "        }\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build = jenkins.buildAndAssertStatus(Result.SUCCESS, job);
        assertNotNull(build);

        RunDetailsModel details = PipelineGraphAnalyzer.buildRunDetails(build);
        assertNotNull(details);
        List<StageModel> stages = details.getStages();
        assertEquals(2, stages.size());

        StageModel retryStage = stages.get(0);
        assertEquals("Flaky Retry Stage", retryStage.getName());
        assertEquals(1, retryStage.getRetryCount(), "A retry(3) succeeding on attempt 2 must record retryCount=1");
        assertTrue(retryStage.getSteps().stream().anyMatch(st -> st.getRetryAttempt() == 2 && st.getRetryTotal() == 3),
                "Steps on attempt 2 must report retryAttempt=2 and retryTotal=3");

        StageModel timeoutStage = stages.get(1);
        assertEquals("Timeout Guard Stage", timeoutStage.getName());
        assertTrue(timeoutStage.isTimedOut(), "Stage whose timeout block fired must report timedOut=true");
        assertEquals("1s", timeoutStage.getTimeoutLimit());
        assertTrue(timeoutStage.getSteps().stream().anyMatch(st -> st.isTimedOut() && "1s".equals(st.getTimeoutLimit())),
                "Timed-out step must report timedOut=true and timeoutLimit=1s");

        // Verify global log search endpoint across all stages, ANSI-stripped, regex, and stage-scoped
        JenkinsRule.WebClient wc = jenkins.createWebClient();
        wc.getOptions().setThrowExceptionOnFailingStatusCode(false);

        String allResp = wc.goTo("job/phase2-triage-powertools-job/1/horizon/apiSearchLogs?q=ERROR_TOKEN", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(allResp.contains("\"status\":\"ok\""), "Global search should succeed: " + allResp);
        assertTrue(allResp.contains("\"stageName\":\"Flaky Retry Stage\""), "Should identify matching stage");
        assertTrue(allResp.contains("ERROR_TOKEN"), "ANSI escape sequences should be stripped so ERROR_TOKEN matches cleanly");

        String regexResp = wc.goTo("job/phase2-triage-powertools-job/1/horizon/apiSearchLogs?q=attempt%3D%5B12%5D&regex=true", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(regexResp.contains("\"totalMatches\":2"), "Regex should match both retry attempts: " + regexResp);

        String scopedResp = wc.goTo("job/phase2-triage-powertools-job/1/horizon/apiSearchLogs?q=MARKER&stageId=" + timeoutStage.getId(), "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(scopedResp.contains("TIMEOUT_STAGE_MARKER"), "Stage-scoped search should find markers in timeoutStage");
        assertFalse(scopedResp.contains("RETRY_MARKER"), "Stage-scoped search must exclude other stages");

        int invalidRegexStatus = wc.goTo("job/phase2-triage-powertools-job/1/horizon/apiSearchLogs?q=%5Binvalid&regex=true", "application/json")
                .getWebResponse().getStatusCode();
        assertEquals(400, invalidRegexStatus, "Invalid regular expression must return HTTP 400");

        int emptyQueryStatus = wc.goTo("job/phase2-triage-powertools-job/1/horizon/apiSearchLogs?q=", "application/json")
                .getWebResponse().getStatusCode();
        assertEquals(400, emptyQueryStatus, "Empty query must return HTTP 400");
    }

    @Test
    void testGlobalConfigurationPersistenceAndEffectivePreferences(JenkinsRule jenkins) {
        HorizonGlobalConfiguration cfg = HorizonGlobalConfiguration.get();
        assertNotNull(cfg);
        assertEquals("auto", cfg.getDefaultTheme());
        assertEquals("wrap", cfg.getDefaultLayout());
        assertEquals("comfort", cfg.getDefaultDensity());
        assertTrue(cfg.isShowJobFloatingBox());
        assertTrue(cfg.isShowRunSummaryCard());

        cfg.setDefaultTheme("dark");
        cfg.setDefaultLayout("timeline");
        cfg.setDefaultDensity("compact");
        cfg.setDefaultHideSkipped(true);
        cfg.setDefaultHideSynthetic(true);
        cfg.setShowJobFloatingBox(false);
        cfg.setShowRunSummaryCard(false);
        cfg.setMaxCacheEntries(5); // clamped to 16

        assertEquals("dark", cfg.getDefaultTheme());
        assertEquals("timeline", cfg.getDefaultLayout());
        assertEquals("compact", cfg.getDefaultDensity());
        assertTrue(cfg.isDefaultHideSkipped());
        assertTrue(cfg.isDefaultHideSynthetic());
        assertFalse(cfg.isShowJobFloatingBox());
        assertFalse(cfg.isShowRunSummaryCard());
        assertEquals(HorizonGlobalConfiguration.MIN_CACHE_ENTRIES, cfg.getMaxCacheEntries());

        cfg.setMaxCacheEntries(99999);
        assertEquals(HorizonGlobalConfiguration.MAX_CACHE_ENTRIES, cfg.getMaxCacheEntries());

        // Reset back to defaults so subsequent tests are unaffected
        cfg.setDefaultTheme("auto");
        cfg.setDefaultLayout("wrap");
        cfg.setDefaultDensity("comfort");
        cfg.setDefaultHideSkipped(false);
        cfg.setDefaultHideSynthetic(false);
        cfg.setShowJobFloatingBox(true);
        cfg.setShowRunSummaryCard(true);
        cfg.setMaxCacheEntries(HorizonGlobalConfiguration.DEFAULT_MAX_CACHE_ENTRIES);
    }

    @Test
    void testRunToRunCompareApiStageStatusAndParameterDiffs(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "phase3-compare-job");
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("ENV", "staging", "Target environment")));
        job.setDefinition(new CpsFlowDefinition(
                "node {\n" +
                "    stage('Build') {\n" +
                "        echo \"Building for ${params.ENV}\"\n" +
                "    }\n" +
                "    stage('Test') {\n" +
                "        if (params.ENV == 'prod') {\n" +
                "            error('Prod integration suite failed')\n" +
                "        }\n" +
                "        echo 'Tests passed'\n" +
                "    }\n" +
                "}", true));

        WorkflowRun build1 = jenkins.assertBuildStatus(Result.SUCCESS,
                job.scheduleBuild2(0, new hudson.model.ParametersAction(
                        new hudson.model.StringParameterValue("ENV", "staging"))).get());
        WorkflowRun build2 = jenkins.assertBuildStatus(Result.FAILURE,
                job.scheduleBuild2(0, new hudson.model.ParametersAction(
                        new hudson.model.StringParameterValue("ENV", "prod"))).get());
        assertNotNull(build1);
        assertNotNull(build2);

        JenkinsRule.WebClient wc = jenkins.createWebClient();
        String cmpJson = wc.goTo("job/phase3-compare-job/2/horizon/apiCompare?baseBuild=lastSuccessful", "application/json")
                .getWebResponse().getContentAsString();
        assertTrue(cmpJson.contains("\"status\":\"ok\""), "Compare API should return ok: " + cmpJson);
        assertTrue(cmpJson.contains("\"number\":1"), "Baseline should resolve to last successful build #1");
        assertTrue(cmpJson.contains("\"changeType\":\"STATUS_REGRESSED\""), "Failing Test stage must be flagged as STATUS_REGRESSED");
        assertTrue(cmpJson.contains("\"name\":\"ENV\""), "Parameter diff must include ENV");
        assertTrue(cmpJson.contains("\"baseValue\":\"staging\"") && cmpJson.contains("\"currentValue\":\"prod\""),
                "Parameter diff must show staging -> prod transition");
    }
}

