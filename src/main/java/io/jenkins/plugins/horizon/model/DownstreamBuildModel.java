package io.jenkins.plugins.horizon.model;

/**
 * Represents a downstream build triggered from a pipeline {@code build job: ...} step.
 */
public class DownstreamBuildModel {
    private String flowNodeId;
    private String jobFullName;
    private String displayName;
    private int buildNumber;
    private String status;
    private String url;
    private String horizonUrl;
    private long durationMillis;

    public DownstreamBuildModel() {
    }

    public DownstreamBuildModel(String flowNodeId, String jobFullName, String displayName,
                                int buildNumber, String status, String url,
                                String horizonUrl, long durationMillis) {
        this.flowNodeId = flowNodeId;
        this.jobFullName = jobFullName;
        this.displayName = displayName;
        this.buildNumber = buildNumber;
        this.status = status;
        this.url = url;
        this.horizonUrl = horizonUrl;
        this.durationMillis = durationMillis;
    }

    public String getFlowNodeId() {
        return flowNodeId;
    }

    public void setFlowNodeId(String flowNodeId) {
        this.flowNodeId = flowNodeId;
    }

    public String getJobFullName() {
        return jobFullName;
    }

    public void setJobFullName(String jobFullName) {
        this.jobFullName = jobFullName;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public int getBuildNumber() {
        return buildNumber;
    }

    public void setBuildNumber(int buildNumber) {
        this.buildNumber = buildNumber;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getHorizonUrl() {
        return horizonUrl;
    }

    public void setHorizonUrl(String horizonUrl) {
        this.horizonUrl = horizonUrl;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public void setDurationMillis(long durationMillis) {
        this.durationMillis = durationMillis;
    }
}
