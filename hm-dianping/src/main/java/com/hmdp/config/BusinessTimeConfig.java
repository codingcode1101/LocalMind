package com.hmdp.config;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class BusinessTimeConfig {
    @Bean
    Clock businessClock(@Value("${localmind.business-zone}") String zone) {
        return Clock.system(ZoneId.of(zone));
    }
}
