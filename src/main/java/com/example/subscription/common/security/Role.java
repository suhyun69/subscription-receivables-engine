package com.example.subscription.common.security;

/** 역할(PRD §2, TD-14). 토큰의 {@code roles} 클레임에 이 이름이 들어온다. */
public enum Role {
    CUSTOMER,
    CATALOG_OPERATOR,
    SUBSCRIPTION_OPERATOR,
    COLLECTION_OPERATOR,
    FINANCE_OPERATOR,
    APPROVER,
    SUPPORT_READONLY,
    /** 작업 프로세스. 토큰으로는 얻을 수 없다. */
    SYSTEM
}
