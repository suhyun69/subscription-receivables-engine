package com.example.subscription.subscription.application;

/** 예약 변경의 상태. {@code HELD}는 적용하지 못해 담당자를 기다리는 것이다(Q30). */
public enum ChangeStatus { SCHEDULED, HELD, APPLIED, WITHDRAWN }
