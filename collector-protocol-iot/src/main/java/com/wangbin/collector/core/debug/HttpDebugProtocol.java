package com.wangbin.collector.core.debug;

import com.fasterxml.jackson.databind.JsonNode;
import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;

/** 生产适配器支持代理和多种方法；预览固定直连 GET，一批只取一份有界响应。 */
@Component
public final class HttpDebugProtocol implements DebugProtocol {
    private final Executor executor;

    public HttpDebugProtocol(@Qualifier("ioIntensiveExecutor") Executor executor) {
        this.executor = executor;
    }

    @Override
    public String protocol() {
        return ProtocolConstant.PROTOCOL_HTTP;
    }

    @Override
    public void configure(URI uri, Map<String, String> options, DeviceConnection config) {
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                || !options.equals(Map.of("method", "GET", "requestMode", "DIRECT"))) throw new IllegalArgumentException();
        config.setUrl(uri.toASCIIString());
        config.setExtJson(new LinkedHashMap<>(options));
    }

    @Override
    public void validate(DataPoint point, DeviceConnection config) {
        if (!point.getAdditionalConfig().isEmpty()) throw new IllegalArgumentException();
        DebugScalar.validate(point.getAddress());
    }

    @Override
    public Session session(Target target) {
        return new Session() {
            private JsonNode document;
            private long received;
            private LimitedBody body;

            @Override
            public Stage connect() throws Exception {
                HttpClient client = HttpClient.newBuilder().executor(executor).proxy(HttpClient.Builder.NO_PROXY)
                        .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofMillis(target.remaining(3000))).build();
                HttpRequest request = HttpRequest.newBuilder(URI.create(target.connection().getUrl()))
                        .timeout(Duration.ofMillis(target.remaining(3000))).header("Accept", "application/json").GET().build();
                body = new LimitedBody();
                HttpResponse<byte[]> response = target.await(client.sendAsync(request, info -> body));
                received = System.currentTimeMillis();
                int code = response.statusCode();
                if (code == 401 || code == 403) throw new Failure(Reason.AUTH);
                if (code == 429 || code == 503) throw new Failure(Reason.BUSY);
                if (code != 200) throw new Failure(Reason.PROTOCOL);
                document = DebugScalar.parse(response.body());
                return Stage.HTTP_RESPONSE;
            }

            @Override
            public Sample read(DataPoint point) throws Exception {
                return new Sample(DebugScalar.select(document, point.getAddress()), Quality.UNKNOWN,
                        Source.JSON_FIELD, received, null);
            }

            @Override
            public void close() {
                if (body != null) body.cancel();
                document = null;
            }
        };
    }

    /** 分块到达时累计字节，不能依赖可能不存在或错误的 Content-Length。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private volatile Flow.Subscription subscription;

        @Override
        public CompletableFuture<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription next) {
            subscription = next;
            if (result.isDone()) next.cancel();
            else next.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > DebugScalar.MAX_BYTES - bytes.size()) {
                    result.completeExceptionally(new Failure(Reason.TOO_LARGE));
                    subscription.cancel();
                    return;
                }
                while (buffer.hasRemaining()) bytes.write(buffer.get());
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }

        void cancel() {
            if (result.cancel(false) && subscription != null) subscription.cancel();
        }
    }
}
