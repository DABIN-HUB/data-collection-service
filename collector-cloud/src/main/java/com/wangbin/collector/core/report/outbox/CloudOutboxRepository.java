package com.wangbin.collector.core.report.outbox;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 云端上报发件箱仓储。
 */
public interface CloudOutboxRepository {

    /**
     * 写入或持久化业务数据。
     */
    CloudOutboxMessage saveIfAbsent(CloudOutboxMessage message, long leaseUntil);

    /**
     * 查询并返回业务数据。
     */
    Optional<CloudOutboxMessage> find(String messageId);

    /**
     * 执行当前业务逻辑。
     */
    List<CloudOutboxMessage> claimDue(long now, int limit, long leaseUntil);

    /** 仅当当前状态及修订与预期一致时更新，成功后返回的新快照包含递增修订。 */
    boolean compareAndSet(CloudOutboxMessage expected, CloudOutboxMessage next);

    /** 仅允许提交中的当前版本原子删除数据及全部索引。 */
    default boolean complete(CloudOutboxMessage expected) {
        return complete(expected, Set.of());
    }

    /** 若原先存在其他积压的设备现已只剩本消息，保留待提交，重新执行窗口确认。 */
    boolean complete(CloudOutboxMessage expected, Set<String> deferredDevices);

    /**
     * 记录或统计业务状态。
     */
    long countPending();

    /** 同一时刻的未完成身份集合，不含已隔离终态；没有可信快照时禁止按空集合处理。 */
    default Set<String> activeMessageIds(int limit) {
        throw new UnsupportedOperationException("当前发件箱不支持对账检查点");
    }

    /**
     * 记录或统计业务状态。
     */
    long countIsolated();

    /**
     * 执行当前业务逻辑。
     */
    long oldestCreatedAt();

    /**
     * 执行当前业务逻辑。
     */
    default List<CloudOutboxMessage> list(CloudOutboxStatus status, String localDeviceId, int limit) {
        return List.of();
    }

    boolean hasPendingForDevice(String localDeviceId);

    /** 排除正在提交的消息，隔离消息仍然阻止窗口清理。 */
    boolean hasOtherPendingForDevice(String localDeviceId, String messageId);
}
