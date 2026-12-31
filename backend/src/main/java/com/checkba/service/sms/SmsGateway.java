// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import java.util.function.BooleanSupplier;

/**
 * 短信通道。按号码归属地分流：大陆走阿里云（{@link SmsService}），
 * 境外走国际通道（{@link TwilioSmsGateway}）。两条路各自独立开关，互不影响——
 * 只配了国内的部署照常只服务大陆号，境外号会被判为「暂不支持」而不是发失败。
 */
public interface SmsGateway {

    /** 配置齐全且开关打开。 */
    boolean enabled();

    /** 该通道是否负责这个号码（入参是 {@code SmsAuthService} 规范化后的号码）。 */
    boolean supports(String phone);

    /** 发送验证码；失败抛 {@link IllegalArgumentException}（文案不得含「登录/未授权/请先」）。 */
    void sendVerificationCode(String phone, String code);

    /**
     * 同上；有备用线路的通道会在没送达时用同一个码补发。每次补发前调一次 {@code claimResend}：
     * 码还等着用户输入、当日条数也没满才返回 true，并占掉一个名额。没有备用线路的通道忽略它。
     */
    default void sendVerificationCode(String phone, String code, BooleanSupplier claimResend) {
        sendVerificationCode(phone, code);
    }
}
