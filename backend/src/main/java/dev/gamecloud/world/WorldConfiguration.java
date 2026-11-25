package dev.gamecloud.world;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(WorldSettings.class)
class WorldConfiguration {}
