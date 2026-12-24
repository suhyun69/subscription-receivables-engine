package com.example.subscription.subscription.application;

/**
 * 보여 줄 예상 결과와, 확인했음을 나타내는 값.
 *
 * @param digest 변경을 요청할 때 그대로 보낸다. 그때 계산한 결과와 다르면 거부된다(Q30)
 */
public record ConfirmablePreview(ChangePreview preview, String digest) {
}
