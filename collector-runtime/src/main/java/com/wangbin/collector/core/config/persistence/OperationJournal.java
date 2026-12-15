package com.wangbin.collector.core.config.persistence;

import java.util.List;
import java.util.UUID;

/** 管理操作只存主体和操作类别；请求、响应、凭据及遥测载荷均不属于本契约。 */
public interface OperationJournal {
    int RETAINED_EVENTS = 50000;
    int PAGE_SIZE = 100;

    enum Result { ATTEMPT, REJECTED, FAILED, UNKNOWN, ACCEPTED, COMPLETED, COMMITTED }

    record Event(long sequence, String requestId, String actor, String source, String deviceId,
                 String action, Result result, long occurredMs, Long revision) { }
    record Query(String actor, String deviceId, String source, String action, Result result,
                 Long fromMs, Long toMs, Long before) {
        public Query {
            actor = field(actor, 160);
            deviceId = field(deviceId, 256);
            source = field(source, 32);
            action = field(action, 128);
            if ((fromMs != null && fromMs < 0) || (toMs != null && toMs < 0)
                    || (fromMs != null && toMs != null && fromMs > toMs) || (before != null && before < 1)) {
                throw new IllegalArgumentException("审计时间区间或游标无效");
            }
        }
        private static String field(String value, int size) {
            if (value == null || value.isBlank()) return null;
            if (value.length() > size || value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("审计筛选字段无效");
            }
            return value;
        }
    }
    record Page(List<Event> events, Long before, int retention, boolean earlierRemoved) { }
    record Identity(String requestId, String actor, String source) {
        public Identity {
            if (requestId == null || !requestId.matches("[0-9a-f-]{36}") || actor == null || actor.isBlank()
                    || actor.length() > 160 || actor.chars().anyMatch(Character::isISOControl)
                    || source == null || !source.matches("[A-Z_]{1,32}")) {
                throw new IllegalArgumentException("审计身份不合法");
            }
        }
        public static Identity system() { return new Identity(UUID.randomUUID().toString(), "SYSTEM", "INTERNAL"); }
    }

    /** 同步请求范围，在拦截器完成或让出线程时清空。异步任务不能继承后续请求身份。 */
    final class Context {
        private static final ThreadLocal<Identity> CURRENT = new ThreadLocal<>();
        private Context() { }
        public static void attach(Identity identity) { CURRENT.set(identity); }
        public static void detach() { CURRENT.remove(); }
        public static Identity current() {
            Identity identity = CURRENT.get();
            return identity == null ? Identity.system() : identity;
        }
    }

    void recordOperation(Identity identity, String deviceId, String action, Result result);
    Page operations(Query query);
}
