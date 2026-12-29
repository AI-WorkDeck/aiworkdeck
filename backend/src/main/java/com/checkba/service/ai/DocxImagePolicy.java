// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.util.SsrfGuard;
import com.vladsch.flexmark.ast.Image;
import com.vladsch.flexmark.ast.ImageRef;
import com.vladsch.flexmark.ast.Reference;
import com.vladsch.flexmark.ast.Text;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.ast.TextCollectingVisitor;
import com.vladsch.flexmark.util.sequence.BasedSequence;
import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Markdown 图片进 docx 之前的唯一一道闸。flexmark 的 docx 渲染器会自己去读 {@code file:} 图片、去请求
 * http(s) 图片，而 Markdown 由模型填写、可能带注入：不拦就能把本机任意图片拷进文档，或让后端去请求内网。
 * 每处 {@code DocxRenderer.render} 之前都必须先调 {@link #apply}。
 *
 * <ul>
 * <li>{@code data:} 放行，像素超限的换成 alt 文字；</li>
 * <li>http(s) 由这里逐跳过 {@link SsrfGuard} 取回、转成 {@code data:} 内嵌，取不到或超出整篇额度（{@link #LIMITS}）换成 alt 文字；</li>
 * <li>{@code file:} 与其它协议一律不取，换成 alt 文字；</li>
 * <li>相对路径不动（渲染器本来就不嵌入）。</li>
 * </ul>
 * 助理对话（{@code getReadableProjects() != null}）更严：不是 {@code data:} 的一律换成 alt 文字（dev-board#2588 B4）。
 * HTML 不用管：现有选项下 {@code <img>} 按源码文字写进正文，不会去取图。
 */
public final class DocxImagePolicy {

    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    private static final int MAX_REDIRECTS = 5;
    private static final long MAX_BYTES = 10L * 1024 * 1024;
    /** 很小的文件也能声明极大的画布，解码前先看尺寸。 */
    private static final long MAX_PIXELS = 50_000_000L;
    private static final long MIN_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** 每张的时限（含 DNS 与全部跳转），以及整篇的总时限、总字节、张数；超出的换成 alt 文字。 */
    record Limits(long imageNanos, long totalNanos, long totalBytes, int images) {}

    static final Limits LIMITS = new Limits(TimeUnit.SECONDS.toNanos(10), TimeUnit.SECONDS.toNanos(30),
            50L * 1024 * 1024, 100);

    /** 不留空闲连接：每一跳钉的地址不同，连接本来就不复用。 */
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS)).build();

    private DocxImagePolicy() {}

    public static void apply(Document document) {
        apply(document, LIMITS);
    }

    static void apply(Document document, Limits limits) {
        Fetcher fetcher = new Fetcher(limits);
        boolean assistantChat = ProjectContextHolder.getReadableProjects() != null;
        List<Node> nodes = new ArrayList<>();
        for (Node node : document.getDescendants()) nodes.add(node);
        for (Node node : nodes) {
            BasedSequence source;
            if (node instanceof Image image) {
                source = image.getUrl();
            } else if (node instanceof ImageRef ref) {
                Reference target = ref.getReferenceNode(document);
                if (target == null) continue;   // 没有定义的引用按原文字写出，不取图
                source = target.getUrl();
            } else {
                continue;
            }
            // 与渲染器同一口径：它也是先 unescape 再看前缀
            String url = source.unescape();
            boolean embedded = url.startsWith("data:");
            if (embedded ? !oversizedDataUrl(url) : !assistantChat && !SCHEME.matcher(url).find()) continue;

            String alt = new TextCollectingVisitor().collectAndGetText(node);
            // ![图][] 的 alt 就是引用名
            if (alt.isBlank() && node instanceof ImageRef ref) alt = ref.getReference().unescape();
            String data = assistantChat || embedded ? null : fetcher.dataUrl(url);
            if (data != null) {
                // 换成新节点而不是改 Reference：同一个引用可能还被普通链接用着
                Image fetched = new Image();
                fetched.setUrl(BasedSequence.of(data));
                if (!alt.isBlank()) fetched.appendChild(new Text(alt));
                node.insertBefore(fetched);
            } else if (!alt.isBlank()) {
                node.insertBefore(new Text(alt));
            }
            node.unlink();
        }
    }

    /** 一次 {@link #apply} 的取图状态：总时限、总字节、张数都按整篇算，同一地址只取一次。 */
    private static final class Fetcher {
        private final Limits limits;
        private final long end;
        private final Map<String, byte[]> cache = new HashMap<>();
        private long bytesLeft;
        private int imagesLeft;

        Fetcher(Limits limits) {
            this.limits = limits;
            this.end = System.nanoTime() + limits.totalNanos();
            this.bytesLeft = limits.totalBytes();
            this.imagesLeft = limits.images();
        }

        /** 协议不对、任何一跳不过闸、超时、超出额度、不是能解码的图片都返回 null。 */
        String dataUrl(String url) {
            HttpUrl first = HttpUrl.parse(url);
            if (first == null || imagesLeft-- <= 0) return null;
            byte[] bytes;
            if (cache.containsKey(url)) {
                bytes = cache.get(url);
                // 重复使用不再请求，但每用一次就往 docx 里多放一份，照样占字节额度
                if (bytes == null || bytes.length > bytesLeft) return null;
                bytesLeft -= bytes.length;
            } else {
                bytes = fetch(first);
                cache.put(url, bytes);
            }
            // 渲染器只认 data:image/<字母数字>;base64, 且按内容识别格式，子类型写什么不影响解码
            return bytes == null ? null : "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
        }

        private byte[] fetch(HttpUrl url) {
            long now = System.nanoTime();
            long deadline = now + Math.min(limits.imageNanos(), end - now);
            HttpUrl current = url;
            for (int hop = 0; hop <= MAX_REDIRECTS && current != null; hop++) {
                long left = deadline - System.nanoTime();
                if (left < MIN_NANOS) return null;
                SsrfGuard.Target target = SsrfGuard.check(SsrfGuard.normalize(current.toString()), left);
                left = deadline - System.nanoTime();
                if (target.refusal() != null || left < MIN_NANOS) return null;
                String host = current.host();
                // 直连时连的就是刚校验过的地址，不再解析第二次；走代理时 OkHttp 问的是代理主机名
                Dns pinned = name -> name.equals(host) ? target.addresses() : Dns.SYSTEM.lookup(name);
                OkHttpClient client = CLIENT.newBuilder().dns(pinned).callTimeout(left, TimeUnit.NANOSECONDS).build();
                Request request = new Request.Builder().url(current).header("Accept", "image/*").build();
                try (Response response = client.newCall(request).execute()) {
                    if (response.isRedirect()) {
                        String location = response.header("Location");
                        current = location == null ? null : current.resolve(location);
                        continue;
                    }
                    ResponseBody body = response.body();
                    if (!response.isSuccessful() || body == null || !maybeImage(body.contentType())) return null;
                    okio.BufferedSource in = body.source();
                    long max = Math.min(MAX_BYTES, bytesLeft);
                    boolean tooBig = in.request(max + 1);
                    bytesLeft -= Math.min(max, in.getBuffer().size());
                    if (tooBig) return null;
                    byte[] bytes = in.readByteArray();
                    return decodable(bytes) ? bytes : null;
                } catch (IOException e) {
                    return null;
                }
            }
            return null;
        }
    }

    /** 有些对象存储不给类型或一律发 octet-stream，这时以能不能解码为准。 */
    private static boolean maybeImage(MediaType type) {
        return type == null || "image".equalsIgnoreCase(type.type()) || "octet-stream".equalsIgnoreCase(type.subtype());
    }

    /** data: 图片只从头部看尺寸；读不出来的照旧交给渲染器（它用的是同一套解码）。 */
    private static boolean oversizedDataUrl(String url) {
        try {
            byte[] bytes = Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1));
            return withReader(bytes, reader -> pixels(reader) > MAX_PIXELS);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean decodable(byte[] bytes) {
        return withReader(bytes, reader -> pixels(reader) <= MAX_PIXELS && reader.read(0) != null);
    }

    private static long pixels(ImageReader reader) throws IOException {
        return (long) reader.getWidth(0) * reader.getHeight(0);
    }

    private interface ReaderTest {
        boolean test(ImageReader reader) throws IOException;
    }

    /** 不是认识的图片、读到一半出错都算 false。 */
    private static boolean withReader(byte[] bytes, ReaderTest test) {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) return false;
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                return test.test(reader);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
