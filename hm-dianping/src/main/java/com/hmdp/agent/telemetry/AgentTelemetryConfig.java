package com.hmdp.agent.telemetry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AgentTelemetryProperties.class)
public class AgentTelemetryConfig {
    @Bean(destroyMethod = "close")
    public AgentTelemetry agentTelemetry(
            AgentTelemetryProperties properties,
            @Value("${spring.application.name:localmind}") String serviceName,
            @Value("${spring.ai.openai.chat.options.model:unknown}") String modelName) {
        return AgentTelemetry.fromProperties(properties, serviceName, modelName);
    }
}
