package dev.gamecloud.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class LifecycleConfiguration {
    @Bean
    public ThreadPoolTaskExecutor lifecycleExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("gamecloud-lifecycle-");
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(4);
        return executor;
    }
}
