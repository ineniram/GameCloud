package dev.gamecloud.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

@Configuration
public class SecurityConfiguration {
    @Bean
    PasswordEncoder passwords() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    HttpSessionSecurityContextRepository contexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    org.springframework.session.web.http.CookieSerializer sessionCookies(
            @org.springframework.beans.factory.annotation.Value("${server.servlet.session.cookie.secure:false}") boolean secure) {
        var cookies=new org.springframework.session.web.http.DefaultCookieSerializer();
        cookies.setSameSite("Strict");
        cookies.setUseSecureCookie(secure);
        cookies.setUseHttpOnlyCookie(true);
        return cookies;
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, HttpSessionSecurityContextRepository contexts,
            @org.springframework.beans.factory.annotation.Value("${gamecloud.monitor-token:}") String token) throws Exception {
        return http
                .securityContext(context -> context.securityContextRepository(contexts).requireExplicitSave(true))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator","/actuator/**").access((authentication, context) -> {
                            String header=context.getRequest().getHeader("Authorization");
                            boolean allowed=token.length()>=32 && header!=null && java.security.MessageDigest.isEqual(
                                    ("Bearer "+token).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                    header.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            return new org.springframework.security.authorization.AuthorizationDecision(allowed);
                        })
                        .requestMatchers("/api/auth/csrf", "/api/auth/login", "/api/auth/register").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) ->
                                HttpProblems.write(response, 401, "Sign in to use GameCloud."))
                        .accessDeniedHandler((request, response, ex) ->
                                HttpProblems.write(response, 403, "Access denied or invalid CSRF token.")))
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .deleteCookies("JSESSIONID","SESSION")
                        .logoutSuccessHandler((request, response, auth) -> {
                            response.setContentType("application/json");
                            response.getWriter().write("{}");
                        }))
                .build();
    }
}
