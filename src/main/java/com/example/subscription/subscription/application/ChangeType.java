package com.example.subscription.subscription.application;

/** 변경의 종류. 같은 날 겹치면 적은 순서대로 적용하고, 요금제와 기준일은 예약한 순서다(Q16). */
public enum ChangeType { CANCEL, PAUSE, PLAN, ANCHOR_DAY, RESUME }
