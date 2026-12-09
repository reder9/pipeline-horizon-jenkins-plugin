package io.jenkins.plugins.horizon;

import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.Util;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies real Jenkins Configuration as Code (JCasC) YAML import and export
 * for {@code unclassified.pipelineHorizon}.
 */
@WithJenkinsConfiguredWithCode
class HorizonJCasCTest {

    @Test
    @ConfiguredWithCode("horizon-jcasc.yaml")
    void shouldLoadAndExportPipelineHorizonConfiguration(JenkinsConfiguredWithCodeRule r) throws Exception {
        HorizonGlobalConfiguration cfg = HorizonGlobalConfiguration.get();
        assertNotNull(cfg);
        assertEquals("dark", cfg.getDefaultTheme());
        assertEquals("timeline", cfg.getDefaultLayout());
        assertEquals("compact", cfg.getDefaultDensity());
        assertTrue(cfg.isDefaultHideSkipped());
        assertTrue(cfg.isDefaultHideSynthetic());
        assertFalse(cfg.isShowJobFloatingBox());
        assertFalse(cfg.isShowRunSummaryCard());
        assertEquals(512, cfg.getMaxCacheEntries());

        // Verify JCasC export round-trip contains all configured keys under pipelineHorizon
        ConfiguratorRegistry registry = ConfiguratorRegistry.get();
        ConfigurationContext context = new ConfigurationContext(registry);
        CNode unclassified = Util.getUnclassifiedRoot(context);
        assertNotNull(unclassified);
        CNode horizonNode = unclassified.asMapping().get("pipelineHorizon");
        assertNotNull(horizonNode, "Exported JCasC unclassified root must contain pipelineHorizon");

        String exportedYaml = Util.toYamlString(horizonNode);
        assertTrue(exportedYaml.contains("defaultTheme: \"dark\"") || exportedYaml.contains("defaultTheme: dark"), exportedYaml);
        assertTrue(exportedYaml.contains("defaultLayout: \"timeline\"") || exportedYaml.contains("defaultLayout: timeline"), exportedYaml);
        assertTrue(exportedYaml.contains("defaultDensity: \"compact\"") || exportedYaml.contains("defaultDensity: compact"), exportedYaml);
        assertTrue(exportedYaml.contains("defaultHideSkipped: true"), exportedYaml);
        assertTrue(exportedYaml.contains("defaultHideSynthetic: true"), exportedYaml);
        assertTrue(exportedYaml.contains("showJobFloatingBox: false"), exportedYaml);
        assertTrue(exportedYaml.contains("showRunSummaryCard: false"), exportedYaml);
        assertTrue(exportedYaml.contains("maxCacheEntries: 512"), exportedYaml);
    }
}
