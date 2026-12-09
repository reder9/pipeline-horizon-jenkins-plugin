package io.jenkins.plugins.horizon.model;

public class StepModel {
    private String id;
    private String name;
    private String displayName;
    private String status;
    private long startTimeMillis;
    private long durationMillis;
    private boolean hasLogs;
    private String error;
    private boolean optional;
    private String arguments;
    private boolean isBlock;
    private long selfDurationMillis;
    private int depth;
    private String parentStepId;
    private int childStepsCount;
    private String subStageId;
    private String subStageName;
    private int retryAttempt;
    private int retryTotal;
    private boolean timedOut;
    private String timeoutLimit;
    private DownstreamBuildModel downstreamBuild;

    public StepModel() {
    }

    public StepModel(String id, String name, String displayName, String status, long startTimeMillis, long durationMillis, boolean hasLogs, String error) {
        this.id = id;
        this.name = name;
        this.displayName = displayName;
        this.status = status;
        this.startTimeMillis = startTimeMillis;
        this.durationMillis = durationMillis;
        this.selfDurationMillis = durationMillis;
        this.hasLogs = hasLogs;
        this.error = error;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public long getStartTimeMillis() {
        return startTimeMillis;
    }

    public void setStartTimeMillis(long startTimeMillis) {
        this.startTimeMillis = startTimeMillis;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public void setDurationMillis(long durationMillis) {
        this.durationMillis = durationMillis;
    }

    public boolean isHasLogs() {
        return hasLogs;
    }

    public void setHasLogs(boolean hasLogs) {
        this.hasLogs = hasLogs;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public boolean isOptional() {
        return optional;
    }

    public void setOptional(boolean optional) {
        this.optional = optional;
    }

    public String getArguments() {
        return arguments;
    }

    public void setArguments(String arguments) {
        this.arguments = arguments;
    }

    public boolean isBlock() {
        return isBlock;
    }

    public void setBlock(boolean block) {
        this.isBlock = block;
    }

    public boolean isClosure() {
        return isBlock;
    }

    public void setClosure(boolean closure) {
        this.isBlock = closure;
    }

    public long getSelfDurationMillis() {
        return selfDurationMillis;
    }

    public void setSelfDurationMillis(long selfDurationMillis) {
        this.selfDurationMillis = selfDurationMillis;
    }

    public int getDepth() {
        return depth;
    }

    public void setDepth(int depth) {
        this.depth = depth;
    }

    public String getParentStepId() {
        return parentStepId;
    }

    public void setParentStepId(String parentStepId) {
        this.parentStepId = parentStepId;
    }

    public int getChildStepsCount() {
        return childStepsCount;
    }

    public void setChildStepsCount(int childStepsCount) {
        this.childStepsCount = childStepsCount;
    }

    public String getSubStageId() {
        return subStageId;
    }

    public void setSubStageId(String subStageId) {
        this.subStageId = subStageId;
    }

    public String getSubStageName() {
        return subStageName;
    }

    public void setSubStageName(String subStageName) {
        this.subStageName = subStageName;
    }

    public int getRetryAttempt() {
        return retryAttempt;
    }

    public void setRetryAttempt(int retryAttempt) {
        this.retryAttempt = retryAttempt;
    }

    public int getRetryTotal() {
        return retryTotal;
    }

    public void setRetryTotal(int retryTotal) {
        this.retryTotal = retryTotal;
    }

    public boolean isTimedOut() {
        return timedOut;
    }

    public void setTimedOut(boolean timedOut) {
        this.timedOut = timedOut;
    }

    public String getTimeoutLimit() {
        return timeoutLimit;
    }

    public void setTimeoutLimit(String timeoutLimit) {
        this.timeoutLimit = timeoutLimit;
    }

    public DownstreamBuildModel getDownstreamBuild() {
        return downstreamBuild;
    }

    public void setDownstreamBuild(DownstreamBuildModel downstreamBuild) {
        this.downstreamBuild = downstreamBuild;
    }
}
