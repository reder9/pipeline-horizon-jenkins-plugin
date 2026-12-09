package io.jenkins.plugins.horizon.model;

public class SubStageModel {
    private String id;
    private String name;
    private String status;
    private long durationMillis;
    private int stepCount;

    public SubStageModel() {
    }

    public SubStageModel(String id, String name, String status, long durationMillis, int stepCount) {
        this.id = id;
        this.name = name;
        this.status = status;
        this.durationMillis = durationMillis;
        this.stepCount = stepCount;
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

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public void setDurationMillis(long durationMillis) {
        this.durationMillis = durationMillis;
    }

    public int getStepCount() {
        return stepCount;
    }

    public void setStepCount(int stepCount) {
        this.stepCount = stepCount;
    }
}
