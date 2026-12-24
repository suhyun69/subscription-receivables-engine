package com.example.subscription.common.security;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

/** 로그인한 사람을 {@link Actor}로 바꾼다. 컨트롤러는 요청 본문이 아니라 여기서 처리자를 얻는다. */
@Component
public class CurrentActor {

    public Actor get() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            throw new AccessDeniedException("로그인이 필요하다");
        }
        try {
            return toActor(jwt);
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("토큰의 클레임이 올바르지 않다", e);
        }
    }

    private static Actor toActor(Jwt jwt) {
        // "system:"은 작업 프로세스의 이름이다. 토큰으로 흉내 내지 못하게 한다.
        String subject = jwt.getSubject();
        if (subject == null || subject.isBlank() || subject.startsWith("system:")) {
            throw new IllegalArgumentException("sub");
        }
        Set<Role> roles = EnumSet.noneOf(Role.class);
        List<String> names = jwt.getClaimAsStringList("roles");
        for (String name : names == null ? List.<String>of() : names) {
            Role role = Role.valueOf(name);
            if (role == Role.SYSTEM) {
                throw new IllegalArgumentException("roles");
            }
            roles.add(role);
        }
        String customer = jwt.getClaimAsString("customer_id");
        return new Actor(subject, roles, customer == null ? null : new CustomerId(UUID.fromString(customer)));
    }
}
