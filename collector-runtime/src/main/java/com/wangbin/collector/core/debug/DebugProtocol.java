package com.wangbin.collector.core.debug;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.entity.DeviceInfo;
import com.wangbin.collector.core.connection.adapter.ConnectionAdapter;
import com.wangbin.collector.core.connection.factory.ConnectionFactory;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 只向诊断执行器暴露独占会话的读能力；实现不得注册到正式连接管理器。 */
public interface DebugProtocol {
    String protocol();

    /** 纯参数核验，不能创建客户端、订阅或执行网络操作。 */
    void configure(URI endpoint, Map<String, String> options, DeviceConnection connection);

    void validate(DataPoint point, DeviceConnection connection);

    /** 仅识别驱动明确给出的原因；不解析异常消息，也不把协议库引入应用层。 */
    default java.util.Optional<Reason> driverReason(Throwable cause) {
        return java.util.Optional.empty();
    }

    default boolean supportsBrowse() {
        return false;
    }

    /** 仅构造本次任务的持有者，实际资源在 connect 内申请。 */
    Session session(Target target);

    record Target(DeviceInfo device, DeviceConnection connection, ConnectionFactory factory, long deadline) {
        public int remaining(int limit) throws TimeoutException {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0 || Thread.currentThread().isInterrupted()) throw new TimeoutException();
            return (int) Math.min(limit, left);
        }

        public <T> T await(CompletableFuture<T> operation) throws Exception {
            try {
                return operation.get(remaining(3000), TimeUnit.MILLISECONDS);
            } finally {
                if (!operation.isDone()) operation.cancel(true);
            }
        }
    }

    /** 没有协议质量时不能推断为正常；仅有接收时间时不得冒充源时间。 */
    enum Quality { GOOD, BAD, UNCERTAIN, UNKNOWN }
    enum Source { RESPONSE, EVENT, RETAINED, JSON_FIELD }
    enum Stage { TRANSPORT_ONLY, SESSION, HTTP_RESPONSE, SUBSCRIBED, READ_RESPONSE }
    enum Reason { AUTH, SECURITY, BUSY, TIMEOUT, ADDRESS, MISSING_FIELD, NO_EVENT, TOO_LARGE, UNSUPPORTED, PROTOCOL }

    record Sample(Object raw, Quality quality, Source source, long receivedAt, Long sourceAt) {
        public static Sample response(Object value) {
            return new Sample(value, Quality.UNKNOWN, Source.RESPONSE, System.currentTimeMillis(), null);
        }
    }

    /** 只传有限原因码，不把驱动异常、报文或连接字符串带到应用层响应。 */
    final class Failure extends Exception {
        private final Reason reason;

        public Failure(Reason reason) {
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    interface Session extends AutoCloseable {
        Stage connect() throws Exception;
        Sample read(DataPoint point) throws Exception;

        default List<String> browse(String node) throws Exception {
            throw new Failure(Reason.UNSUPPORTED);
        }
    }

    /** 先持有再连接，建连异常也由任务 finally 释放同一适配器。 */
    abstract class FactorySession<A extends ConnectionAdapter<?>> implements Session {
        protected final Target target;
        protected A adapter;
        private final Class<A> expected;
        private ConnectionAdapter<?> owned;

        protected FactorySession(Target target, Class<A> expected) {
            this.target = target;
            this.expected = expected;
        }

        protected final void open() throws Exception {
            target.remaining(3000);
            owned = target.factory().createConnection(target.device(), target.connection());
            adapter = expected.cast(owned);
            target.remaining(3000);
            adapter.connect();
            if (!adapter.isConnected()) throw new Failure(Reason.PROTOCOL);
        }

        @Override
        public void close() throws Exception {
            if (owned != null) owned.closeResources();
        }
    }
}
