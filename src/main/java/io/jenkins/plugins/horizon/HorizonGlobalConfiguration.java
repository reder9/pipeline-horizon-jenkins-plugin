package io.jenkins.plugins.horizon;

import hudson.Extension;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import jenkins.model.GlobalConfiguration;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

/**
 * System-wide administrator configuration for Pipeline Horizon under
 * Manage Jenkins &rarr; System &rarr; Pipeline Horizon (and JCasC {@code unclassified.pipelineHorizon}).
 */
@Extension
@Symbol("pipelineHorizon")
public final class HorizonGlobalConfiguration extends GlobalConfiguration {

    public static final int DEFAULT_MAX_CACHE_ENTRIES = 256;
    public static final int MIN_CACHE_ENTRIES = 16;
    public static final int MAX_CACHE_ENTRIES = 2048;

    private String defaultTheme = "auto";
    private String defaultLayout = "wrap";
    private String defaultDensity = "comfort";
    private boolean defaultHideSkipped = false;
    private boolean defaultHideSynthetic = false;
    private boolean showJobFloatingBox = true;
    private boolean showRunSummaryCard = true;
    private int maxCacheEntries = DEFAULT_MAX_CACHE_ENTRIES;

    public HorizonGlobalConfiguration() {
        load();
    }

    public static HorizonGlobalConfiguration get() {
        if (Jenkins.getInstanceOrNull() != null) {
            HorizonGlobalConfiguration cfg = GlobalConfiguration.all().get(HorizonGlobalConfiguration.class);
            if (cfg != null) {
                return cfg;
            }
        }
        return new HorizonGlobalConfiguration();
    }

    @Override
    public String getDisplayName() {
        return "Pipeline Horizon";
    }

    public String getDefaultTheme() {
        return normalizeTheme(defaultTheme);
    }

    @DataBoundSetter
    public void setDefaultTheme(String defaultTheme) {
        this.defaultTheme = normalizeTheme(defaultTheme);
        saveQuietly();
    }

    public String getDefaultLayout() {
        return normalizeLayout(defaultLayout);
    }

    @DataBoundSetter
    public void setDefaultLayout(String defaultLayout) {
        this.defaultLayout = normalizeLayout(defaultLayout);
        saveQuietly();
    }

    public String getDefaultDensity() {
        return normalizeDensity(defaultDensity);
    }

    @DataBoundSetter
    public void setDefaultDensity(String defaultDensity) {
        this.defaultDensity = normalizeDensity(defaultDensity);
        saveQuietly();
    }

    public boolean isDefaultHideSkipped() {
        return defaultHideSkipped;
    }

    @DataBoundSetter
    public void setDefaultHideSkipped(boolean defaultHideSkipped) {
        this.defaultHideSkipped = defaultHideSkipped;
        saveQuietly();
    }

    public boolean isDefaultHideSynthetic() {
        return defaultHideSynthetic;
    }

    @DataBoundSetter
    public void setDefaultHideSynthetic(boolean defaultHideSynthetic) {
        this.defaultHideSynthetic = defaultHideSynthetic;
        saveQuietly();
    }

    public boolean isShowJobFloatingBox() {
        return showJobFloatingBox;
    }

    @DataBoundSetter
    public void setShowJobFloatingBox(boolean showJobFloatingBox) {
        this.showJobFloatingBox = showJobFloatingBox;
        saveQuietly();
    }

    public boolean isShowRunSummaryCard() {
        return showRunSummaryCard;
    }

    @DataBoundSetter
    public void setShowRunSummaryCard(boolean showRunSummaryCard) {
        this.showRunSummaryCard = showRunSummaryCard;
        saveQuietly();
    }

    public int getMaxCacheEntries() {
        return clampCacheEntries(maxCacheEntries);
    }

    @DataBoundSetter
    public void setMaxCacheEntries(int maxCacheEntries) {
        this.maxCacheEntries = clampCacheEntries(maxCacheEntries);
        saveQuietly();
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        req.bindJSON(this, json);
        this.defaultTheme = normalizeTheme(this.defaultTheme);
        this.defaultLayout = normalizeLayout(this.defaultLayout);
        this.defaultDensity = normalizeDensity(this.defaultDensity);
        this.maxCacheEntries = clampCacheEntries(this.maxCacheEntries);
        save();
        return true;
    }

    private void saveQuietly() {
        if (Jenkins.getInstanceOrNull() != null) {
            save();
        }
    }

    static String normalizeTheme(String val) {
        if ("dark".equalsIgnoreCase(val)) {
            return "dark";
        }
        if ("light".equalsIgnoreCase(val)) {
            return "light";
        }
        return "auto";
    }

    static String normalizeLayout(String val) {
        if ("scroll".equalsIgnoreCase(val)) {
            return "scroll";
        }
        if ("timeline".equalsIgnoreCase(val)) {
            return "timeline";
        }
        return "wrap";
    }

    static String normalizeDensity(String val) {
        if ("compact".equalsIgnoreCase(val)) {
            return "compact";
        }
        return "comfort";
    }

    static int clampCacheEntries(int value) {
        if (value <= 0) {
            return DEFAULT_MAX_CACHE_ENTRIES;
        }
        return Math.max(MIN_CACHE_ENTRIES, Math.min(MAX_CACHE_ENTRIES, value));
    }

    @POST
    public ListBoxModel doFillDefaultThemeItems() {
        ListBoxModel items = new ListBoxModel();
        if (!Jenkins.get().hasPermission(Jenkins.MANAGE)) {
            return items;
        }
        items.add("Auto (Follow Jenkins Theme / System)", "auto");
        items.add("Dark Theme", "dark");
        items.add("Light Theme", "light");
        return items;
    }

    @POST
    public ListBoxModel doFillDefaultLayoutItems() {
        ListBoxModel items = new ListBoxModel();
        if (!Jenkins.get().hasPermission(Jenkins.MANAGE)) {
            return items;
        }
        items.add("Wrap Flow (Multi-Row Auto-Fit)", "wrap");
        items.add("Interactive Canvas Flow (Pan & Zoom)", "scroll");
        items.add("Timeline Gantt (Wall-Clock Waterfall)", "timeline");
        return items;
    }

    @POST
    public ListBoxModel doFillDefaultDensityItems() {
        ListBoxModel items = new ListBoxModel();
        if (!Jenkins.get().hasPermission(Jenkins.MANAGE)) {
            return items;
        }
        items.add("Expanded (Comfort)", "comfort");
        items.add("Compact (High-Density)", "compact");
        return items;
    }

    @POST
    public FormValidation doCheckMaxCacheEntries(@QueryParameter String value) {
        Jenkins.get().checkPermission(Jenkins.MANAGE);
        if (value == null || value.trim().isEmpty()) {
            return FormValidation.error("Cache capacity must be between " + MIN_CACHE_ENTRIES + " and " + MAX_CACHE_ENTRIES + ".");
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < MIN_CACHE_ENTRIES || parsed > MAX_CACHE_ENTRIES) {
                return FormValidation.error("Cache capacity must be between " + MIN_CACHE_ENTRIES + " and " + MAX_CACHE_ENTRIES + ".");
            }
            return FormValidation.ok();
        } catch (NumberFormatException e) {
            return FormValidation.error("Enter a valid integer.");
        }
    }
}
