// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.service.CompanyNetworkBlock;
import com.checkba.service.LangText;

/**
 * 出站 HTTP 缝（seam）：把「怎么发请求」从 {@link AccountService} 里剥出来，
 * 单测可以打桩返回任意状态码/报文，不必真的起一个 HTTP 服务或依赖网络。
 *
 * 生产实现 {@link HttpAccountTransport} 用 JDK HttpClient，5 秒超时。
 */
public interface AccountTransport {

    /** 出站响应。status &lt; 0 表示请求根本没发出去（连接失败/超时）。 */
    record Reply(int status, String body, boolean maybeProcessed) {
        /** maybeProcessed：写请求已经交给官网、处理到一半断开（502），或发出去以后没等到回答，不能当成没做（dev-board#3198）。 */
        public Reply(int status, String body) { this(status, body, false); }

        public static final int NETWORK_FAILURE = -1;
        private static final int PROXY_PASSWORD = -2;
        private static final int INSPECTED = -3;

        public boolean networkFailure() {
            return status < 0;
        }

        /** 公司网络挡下的也算没发出去，只是说得出原因。 */
        static int networkStatus(CompanyNetworkBlock block) {
            return block == null ? NETWORK_FAILURE : block == CompanyNetworkBlock.PROXY_PASSWORD ? PROXY_PASSWORD : INSPECTED;
        }

        /** {@link #networkFailure()} 时给用户看的话。不得含「登录」「未授权」「请先」，见 AccountService#requireKey。 */
        AccountException networkError() {
            return new AccountException(AccountException.Kind.NETWORK, switch (status) {
                case PROXY_PASSWORD -> LangText.branded(
                        "无法连接 [[brand]] 服务器：公司网络的代理需要密码，目前不支持这种代理。请让网管放行，或换一个网络后重试",
                        "Could not connect to the [[brand]] server: the company network's proxy asks for a password, which is not supported yet. Ask your IT team to let it through, or retry on another network");
                case INSPECTED -> LangText.branded(
                        "无法连接 [[brand]] 服务器：公司网络在检查加密连接。请让网管把它设为例外，或换一个网络后重试",
                        "Could not connect to the [[brand]] server: the company network is inspecting encrypted connections. Ask your IT team to make it an exception, or retry on another network");
                default -> LangText.branded("无法连接 [[brand]] 服务器，请检查网络后重试",
                        "Could not connect to the [[brand]] server, please check your network and retry");
            });
        }
    }

    /**
     * @param method     GET / POST
     * @param url        绝对地址
     * @param bearerKey  awdk_ 账户 Key，null 表示不带 Authorization
     * @param jsonBody   请求体，null 表示无体
     */
    Reply send(String method, String url, String bearerKey, String jsonBody);

    /** As above, with extra request headers. By default they are dropped: most stubs only care about the four values. */
    default Reply send(String method, String url, String bearerKey, String jsonBody, java.util.Map<String, String> headers) {
        return send(method, url, bearerKey, jsonBody);
    }

    /** multipart 里的那一个文件部件（头像上传只有一个，没必要做成通用多部件）。 */
    record Multipart(String fieldName, String filename, String contentType, byte[] content) {}

    /**
     * multipart/form-data 出站（当前只有头像上传一处）。
     *
     * <p>默认实现直接抛：绝大多数打桩 transport 只关心 JSON 那条路，给个默认值
     * （比如返回 200）会让「桩根本没接这条路」在测试里表现成一次成功的上传。
     */
    default Reply sendMultipart(String method, String url, String bearerKey, Multipart part) {
        throw new UnsupportedOperationException("本 transport 不支持 multipart 出站");
    }
}
