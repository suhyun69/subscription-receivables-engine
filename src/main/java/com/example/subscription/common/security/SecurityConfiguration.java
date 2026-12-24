package com.example.subscription.common.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/** 로그인은 외부 인증이 발급한 JWT로 확인한다(A08). 역할은 각 처리에서 {@link Actor}로 검사한다. */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
class SecurityConfiguration {

    @Bean
    SecurityFilterChain api(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health/**").permitAll()
                        // 웹훅은 토큰이 아니라 서명으로 확인한다. 서명 검사는 integration이 한다.
                        .requestMatchers("/webhooks/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 쿠키로 인증하지 않으므로 CSRF 토큰이 필요 없다.
                .csrf(csrf -> csrf.disable())
                .build();
    }
}
