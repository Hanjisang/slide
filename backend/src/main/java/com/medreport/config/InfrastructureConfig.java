package com.medreport.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class InfrastructureConfig {
    @Bean
    RestClient.Builder restClientBuilder() {
        // Uvicorn's h11 server expects HTTP/1.1; the simple factory avoids h2c upgrade probes.
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory());
    }
}
