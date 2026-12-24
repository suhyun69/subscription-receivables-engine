package com.example.subscription.common.security;

import java.util.Objects;
import java.util.Set;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;

/**
 * 처리자.
 *
 * @param customerId 고객이면 본인의 번호, 아니면 {@code null}
 */
public record Actor(String id, Set<Role> roles, CustomerId customerId) {

    public Actor {
        Objects.requireNonNull(id, "id");
        roles = Set.copyOf(roles);
        if (roles.contains(Role.CUSTOMER) && customerId == null) {
            throw new IllegalArgumentException("고객 역할에는 고객 번호가 있어야 한다");
        }
    }

    /** 작업 프로세스의 처리자. 이름은 {@code system:issuance}처럼 남는다. */
    public static Actor system(String job) {
        return new Actor("system:" + job, Set.of(Role.SYSTEM), null);
    }

    public boolean has(Role role) {
        return roles.contains(role);
    }

    /** 역할이 하나라도 있어야 한다. */
    public void requireAny(Role... allowed) {
        for (Role role : allowed) {
            if (has(role)) {
                return;
            }
        }
        throw new BusinessException(ErrorCode.FORBIDDEN, "이 처리를 할 권한이 없다");
    }

    /** 고객이면 본인의 자료만 다룬다. 다른 고객의 자료는 있는지도 알리지 않는다. */
    public void requireAccessTo(CustomerId owner) {
        boolean staff = roles.stream().anyMatch(role -> role != Role.CUSTOMER);
        if (!staff && (customerId == null || !customerId.equals(owner))) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "찾을 수 없다");
        }
    }
}
