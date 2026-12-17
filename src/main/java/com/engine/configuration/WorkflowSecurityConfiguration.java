package com.engine.configuration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.Assert;

import static org.springframework.security.config.Customizer.withDefaults;

@Configuration
public class WorkflowSecurityConfiguration {
    @Bean
    UserDetailsService workflowUser(@Value("${workflow.api.username}") String username,
                                    @Value("${workflow.api.password}") String password) {
        Assert.hasText(password, "WORKFLOW_API_PASSWORD must be set");
        var encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();
        var user = User.withUsername(username).password(encoder.encode(password)).roles("WORKFLOW").build();
        return new InMemoryUserDetailsManager(user);
    }

    @Bean
    SecurityFilterChain workflowSecurity(HttpSecurity http) throws Exception {
        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .httpBasic(withDefaults())
                .logout(logout -> logout.disable())
                // Browsers may automatically resend Basic credentials. Keep CSRF checks on browser requests.
                .csrf(csrf -> csrf.ignoringRequestMatchers(request -> request.getHeader("Origin") == null
                        && request.getHeader("Referer") == null && request.getHeader("Sec-Fetch-Site") == null))
                .build();
    }
}
