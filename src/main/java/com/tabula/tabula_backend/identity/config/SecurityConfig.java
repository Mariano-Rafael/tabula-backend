package com.tabula.tabula_backend.identity.config;

import com.tabula.tabula_backend.identity.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.*;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
public class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityContextRepository contexts,
                                            UserRepository users,
                                            @Value("${management.server.port:8081}") int managementPort) throws Exception {
        RequestMatcher managementActuatorMatcher = request -> {
            if (!"GET".equalsIgnoreCase(request.getMethod())) return false;
            if (managementPort > 0 && request.getLocalPort() != managementPort) return false;
            String uri = request.getRequestURI();
            return "/actuator/health".equals(uri)
                    || uri.startsWith("/actuator/health/")
                    || "/actuator/prometheus".equals(uri)
                    || "/actuator/info".equals(uri);
        };
        http.formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/v1/public/**"))
                .securityContext(context -> context.securityContextRepository(contexts))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/api/v1/public/**").permitAll()
                        .requestMatchers("/api/v1/public/chat/**").permitAll()
                        .requestMatchers(managementActuatorMatcher).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf", "/api/v1/auth/config").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/v1/auth/login",
                                "/api/v1/auth/google",
                                "/api/v1/auth/register/request",
                                "/api/v1/auth/register/verify",
                                "/api/v1/auth/password-reset/request",
                                "/api/v1/auth/password-reset/confirm").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) -> SecurityResponses.write(response, 401,
                                "AUTHENTICATION_REQUIRED", "Autenticação necessária."))
                        .accessDeniedHandler((request, response, ex) -> SecurityResponses.write(response, 403,
                                "ACCESS_DENIED", "Permissão insuficiente ou token CSRF inválido.")))
                .logout(logout -> logout.logoutUrl("/api/v1/auth/logout")
                        .deleteCookies("JSESSIONID")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .addFilterBefore(new SessionAccountFilter(users), AuthorizationFilter.class);
        // CSRF remains enabled, including login and logout. Token is exposed by GET /auth/csrf.
        return http.build();
    }
}
