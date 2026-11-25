package dev.gamecloud;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableScheduling
@OpenAPIDefinition(info = @Info(title = "GameCloud Local API", version = "1"))
public class GameCloudApplication {
    public static void main(String[] args) {
        SpringApplication.run(GameCloudApplication.class, args);
    }
}
