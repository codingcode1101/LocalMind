package com.hmdp.agent.telemetry;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "localmind.telemetry.otel")
public class AgentTelemetryProperties {
    private boolean enabled = false;
    private String endpoint = "";
    private String langfuseBaseUrl = "https://cloud.langfuse.com";
    private String langfusePublicKey = "";
    private String langfuseSecretKey = "";
    private boolean captureContent = false;
    private int exportTimeoutSeconds = 5;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getLangfuseBaseUrl() {
        return langfuseBaseUrl;
    }

    public void setLangfuseBaseUrl(String langfuseBaseUrl) {
        this.langfuseBaseUrl = langfuseBaseUrl;
    }

    public String getLangfusePublicKey() {
        return langfusePublicKey;
    }

    public void setLangfusePublicKey(String langfusePublicKey) {
        this.langfusePublicKey = langfusePublicKey;
    }

    public String getLangfuseSecretKey() {
        return langfuseSecretKey;
    }

    public void setLangfuseSecretKey(String langfuseSecretKey) {
        this.langfuseSecretKey = langfuseSecretKey;
    }

    public boolean isCaptureContent() {
        return captureContent;
    }

    public void setCaptureContent(boolean captureContent) {
        this.captureContent = captureContent;
    }

    public int getExportTimeoutSeconds() {
        return exportTimeoutSeconds;
    }

    public void setExportTimeoutSeconds(int exportTimeoutSeconds) {
        this.exportTimeoutSeconds = exportTimeoutSeconds;
    }

    public String resolveOtlpTracesEndpoint() {
        if (endpoint != null && !endpoint.isBlank()) {
            return endpoint.strip();
        }
        String base = (langfuseBaseUrl == null || langfuseBaseUrl.isBlank())
                ? "https://cloud.langfuse.com"
                : langfuseBaseUrl.strip();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/api/public/otel/v1/traces";
    }

    public boolean hasLangfuseCredentials() {
        return langfusePublicKey != null && !langfusePublicKey.isBlank()
                && langfuseSecretKey != null && !langfuseSecretKey.isBlank();
    }
}
