package io.jenkins.plugins.horizon;

import hudson.model.Item;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.net.URI;
import java.net.URL;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Jenkins RBAC permission enforcement, HTTP verb (@RequirePOST / @POST) protection,
 * and descriptor authorization across Pipeline Horizon REST endpoints.
 */
@WithJenkins
class HorizonSecurityAndRbacTest {

    @Test
    void enforcesPermissionsAndRequirePostAcrossAllHorizonEndpoints(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "sec-pipe");
        job.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  stage('Build') {\n"
                        + "    echo 'SECURITY_TEST_LINE'\n"
                        + "  }\n"
                        + "}\n",
                true));
        WorkflowRun run1 = j.buildAndAssertSuccess(job);
        WorkflowRun run2 = j.buildAndAssertSuccess(job);

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("eve")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(job).to("alice")
                .grant(Jenkins.READ).everywhere().to("bob")
                .grant(Item.READ, Item.BUILD, Item.CANCEL, Item.EXTENDED_READ).onItems(job).to("bob"));

        String jobBase = "job/sec-pipe/horizon/";
        String runBase = "job/sec-pipe/" + run2.getNumber() + "/horizon/";

        // 1. Unauthorized user without Item.READ (eve) cannot access any job or run API
        try (JenkinsRule.WebClient eve = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            eve.login("eve");
            assertForbiddenOrNotFound(getStatus(j, eve, jobBase + "apiLastRunPreview"), "eve apiLastRunPreview");
            assertForbiddenOrNotFound(getStatus(j, eve, jobBase + "apiRuns"), "eve apiRuns");
            assertForbiddenOrNotFound(getStatus(j, eve, runBase + "apiGraph?view=canvas"), "eve apiGraph");
            assertForbiddenOrNotFound(getStatus(j, eve, runBase + "apiSearchLogs?q=SECURITY_TEST_LINE"), "eve apiSearchLogs");
            assertForbiddenOrNotFound(getStatus(j, eve, runBase + "apiCompare?baseBuild=" + run1.getNumber()), "eve apiCompare");
        }

        // 2. Read-only user (alice) can read APIs, but receives 403 on all mutating endpoints and admin descriptors
        try (JenkinsRule.WebClient alice = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            alice.login("alice");
            assertEquals(200, getStatus(j, alice, jobBase + "apiLastRunPreview"));
            assertEquals(200, getStatus(j, alice, jobBase + "apiRuns"));
            assertEquals(200, getStatus(j, alice, runBase + "apiGraph?view=canvas"));
            assertEquals(200, getStatus(j, alice, runBase + "apiSearchLogs?q=SECURITY_TEST_LINE"));
            assertEquals(200, getStatus(j, alice, runBase + "apiCompare?baseBuild=" + run1.getNumber()));

            assertEquals(403, postStatusWithCrumb(j, alice, jobBase + "apiBuild"), "alice POST apiBuild");
            assertEquals(403, postStatusWithCrumb(j, alice, runBase + "apiRebuild"), "alice POST apiRebuild");
            assertEquals(403, postStatusWithCrumb(j, alice, runBase + "apiAbort"), "alice POST apiAbort");
            assertEquals(403, postStatusWithCrumb(j, alice, runBase + "apiRestartStage?stageName=Build"), "alice POST apiRestartStage");
            assertEquals(403, postStatusWithCrumb(j, alice, runBase + "apiReplayRun"), "alice POST apiReplayRun");
            assertEquals(403, postStatusWithCrumb(j, alice, runBase + "apiValidatePipeline?script=pipeline%20%7B%7D"), "alice POST apiValidatePipeline");

            // Non-admin cannot validate HorizonGlobalConfiguration (403) and gets an empty ListBoxModel from doFill* (hasPermission),
            // while UserProperty doFill* returns populated items for Jenkins.READ users
            assertEquals(403, postStatusWithCrumb(j, alice,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonGlobalConfiguration/checkMaxCacheEntries?value=128"));
            WebResponse aliceGlobalFill = postResponseWithCrumb(j, alice,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonGlobalConfiguration/fillDefaultThemeItems");
            assertEquals(200, aliceGlobalFill.getStatusCode());
            assertTrue(aliceGlobalFill.getContentAsString().contains("\"values\":[]"),
                    "Non-admin doFillDefaultThemeItems must return empty ListBoxModel: " + aliceGlobalFill.getContentAsString());
            assertEquals(200, postStatusWithCrumb(j, alice,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonUserProperty/fillThemeChoiceItems"));
        }

        // 3. Operator (bob) cannot invoke @RequirePOST endpoints via GET (405 Method Not Allowed)
        try (JenkinsRule.WebClient bob = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            bob.login("bob");
            assertEquals(405, getStatus(j, bob, jobBase + "apiBuild"), "bob GET apiBuild");
            assertEquals(405, getStatus(j, bob, runBase + "apiRebuild"), "bob GET apiRebuild");
            assertEquals(405, getStatus(j, bob, runBase + "apiAbort"), "bob GET apiAbort");
            assertEquals(405, getStatus(j, bob, runBase + "apiRestartStage?stageName=Build"), "bob GET apiRestartStage");
            assertEquals(405, getStatus(j, bob, runBase + "apiReplayRun"), "bob GET apiReplayRun");
            assertEquals(405, getStatus(j, bob, runBase + "apiValidatePipeline?script=pipeline%20%7B%7D"), "bob GET apiValidatePipeline");
            int bobUserFillGet = getStatus(j, bob,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonUserProperty/fillThemeChoiceItems");
            assertTrue(bobUserFillGet == 404 || bobUserFillGet == 405,
                    "bob GET @POST fillThemeChoiceItems must be rejected (404/405), got " + bobUserFillGet);
        }

        // 4. Admin can validate and list global configuration items via POST with crumb
        try (JenkinsRule.WebClient admin = j.createWebClient().withThrowExceptionOnFailingStatusCode(false)) {
            admin.login("admin");
            assertEquals(200, postStatusWithCrumb(j, admin,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonGlobalConfiguration/checkMaxCacheEntries?value=512"));
            assertEquals(200, postStatusWithCrumb(j, admin,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonGlobalConfiguration/fillDefaultThemeItems"));
            int adminGlobalFillGet = getStatus(j, admin,
                    "descriptorByName/io.jenkins.plugins.horizon.HorizonGlobalConfiguration/fillDefaultThemeItems");
            assertTrue(adminGlobalFillGet == 404 || adminGlobalFillGet == 405,
                    "admin GET @POST fillDefaultThemeItems must be rejected (404/405), got " + adminGlobalFillGet);
        }
    }

    @Test
    void multiBranchActionFactoryIsOptionalExtension() {
        hudson.Extension ext = HorizonMultiBranchActionFactory.class.getAnnotation(hudson.Extension.class);
        assertTrue(ext != null && ext.optional(),
                "HorizonMultiBranchActionFactory must declare @Extension(optional = true) because workflow-multibranch is optional");
    }

    private static int getStatus(JenkinsRule j, JenkinsRule.WebClient wc, String relPath) throws Exception {
        URL url = URI.create(j.getURL().toString() + relPath).toURL();
        WebResponse rsp = wc.getPage(new WebRequest(url, HttpMethod.GET)).getWebResponse();
        return rsp.getStatusCode();
    }

    private static int postStatusWithCrumb(JenkinsRule j, JenkinsRule.WebClient wc, String relPath) throws Exception {
        return postResponseWithCrumb(j, wc, relPath).getStatusCode();
    }

    private static WebResponse postResponseWithCrumb(JenkinsRule j, JenkinsRule.WebClient wc, String relPath) throws Exception {
        URL url = URI.create(j.getURL().toString() + relPath).toURL();
        WebRequest req = wc.addCrumb(new WebRequest(url, HttpMethod.POST));
        return wc.getPage(req).getWebResponse();
    }

    private static void assertForbiddenOrNotFound(int status, String label) {
        assertTrue(status == 403 || status == 404,
                label + " must return 403 or 404 for user without Item.READ, got " + status);
    }
}
