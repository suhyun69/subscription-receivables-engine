package com.example.subscription.integration.inbox;

public enum InboxStatus {
    /** 아직 처리하지 않았거나 다시 처리할 차례를 기다린다. */
    RECEIVED,
    PROCESSED,
    /** 사람이 봐야 한다. 저절로 다시 처리하지 않는다. */
    NEEDS_REVIEW
}
