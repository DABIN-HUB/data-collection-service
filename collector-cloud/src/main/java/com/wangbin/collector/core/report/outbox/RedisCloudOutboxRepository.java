package com.wangbin.collector.core.report.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.core.report.config.ReportProperties;
import com.wangbin.collector.core.report.config.CloudOutboxRedisKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 基于Redis哈希和有序集合实现的版本化云端上报发件箱。
 */
@Slf4j
@Repository
public class RedisCloudOutboxRepository implements CloudOutboxRepository {

    private static final String DATA_SUFFIX = "data";
    private static final String DUE_SUFFIX = "due";
    private static final String CREATED_SUFFIX = "created";
    private static final String ISOLATED_SUFFIX = "isolated";

    // Lua 只检查 JSON 状态，不重新编码报文，避免 Lua 数值精度损失。
    // Redis Lua 不会回滚运行时命令错误，先确认所有索引类型再执行第一条写命令。
    private static final String TYPE_GUARD = "local function checkType(key,want) "
            + "local actual=redis.call('TYPE',key).ok; return actual=='none' or actual==want end;";
    private static final String LIFECYCLE_TYPES = TYPE_GUARD + """
            if not checkType(KEYS[1],'hash') or not checkType(KEYS[2],'zset')
                 or not checkType(KEYS[3],'zset') or not checkType(KEYS[4],'set') then
                return redis.error_reply('outbox key type mismatch'); end;
            for i=5,#KEYS do if not checkType(KEYS[i],'set') then
                return redis.error_reply('outbox device index type mismatch'); end; end;
            """;
    private static final String TRANSITION_TYPES = TYPE_GUARD + """
            if not checkType(KEYS[1],'hash') or not checkType(KEYS[2],'zset')
                 or not checkType(KEYS[3],'set') then
                return redis.error_reply('outbox key type mismatch'); end;
            """;
    private static final String CHECK_CURRENT = "local raw=redis.call('HGET',KEYS[1],ARGV[1]);"
            + "if not raw then return 0 end;"
            + "local current=cjson.decode(raw);"
            + "if current.status~=ARGV[2] or (current.revision or 0)~=tonumber(ARGV[3]) then return 0 end;";
    // 单次只读核对活动索引、正文与隔离集合，禁止从分页监控列表反推期末集合。
    private static final DefaultRedisScript<String> ACTIVE_IDS = new DefaultRedisScript<>(LIFECYCLE_TYPES + """
            local n=redis.call('ZCARD',KEYS[2]); local total=redis.call('HLEN',KEYS[1]);
            if n>tonumber(ARGV[1]) or total~=redis.call('ZCARD',KEYS[3])
               or total~=n+redis.call('SCARD',KEYS[4]) then return nil end;
            if n==0 then return '[]' end;
            local ids=redis.call('ZRANGE',KEYS[2],0,n-1);
            for _,id in ipairs(ids) do
                if string.len(id)>128 or redis.call('HEXISTS',KEYS[1],id)==0
                   or not redis.call('ZSCORE',KEYS[3],id) or redis.call('SISMEMBER',KEYS[4],id)==1 then
                    return nil end;
            end;
            return cjson.encode(ids);
            """, String.class);
    private static final DefaultRedisScript<String> SAVE_SCRIPT = new DefaultRedisScript<>(LIFECYCLE_TYPES + """
            local raw=redis.call('HGET',KEYS[1],ARGV[1]);
            if raw then return raw end;
            redis.call('HSET',KEYS[1],ARGV[1],ARGV[2]);
            redis.call('ZADD',KEYS[3],ARGV[4],ARGV[1]);
            if ARGV[5]=='ISOLATED' then redis.call('SADD',KEYS[4],ARGV[1]);
            else redis.call('ZADD',KEYS[2],ARGV[3],ARGV[1]); end;
            for i=5,#KEYS do redis.call('SADD',KEYS[i],ARGV[1]); end;
            return ARGV[2];
            """, String.class);
    private static final DefaultRedisScript<Long> TRANSITION_SCRIPT = new DefaultRedisScript<>(TRANSITION_TYPES + CHECK_CURRENT + """
            if ARGV[7]~='' then
                local score=redis.call('ZSCORE',KEYS[2],ARGV[1]);
                if not score or tonumber(score)>tonumber(ARGV[7]) then return 0 end;
            end;
            redis.call('HSET',KEYS[1],ARGV[1],ARGV[4]);
            if ARGV[6]=='ISOLATED' then
                redis.call('ZREM',KEYS[2],ARGV[1]); redis.call('SADD',KEYS[3],ARGV[1]);
            else
                redis.call('SREM',KEYS[3],ARGV[1]); redis.call('ZADD',KEYS[2],ARGV[5],ARGV[1]);
            end;
            return 1;
            """, Long.class);
    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = new DefaultRedisScript<>(LIFECYCLE_TYPES + CHECK_CURRENT + """
            for i=5,#KEYS do
                if ARGV[i-1]=='1' and redis.call('SISMEMBER',KEYS[i],ARGV[1])==1
                     and redis.call('SCARD',KEYS[i])==1 then return 0 end;
            end;
            redis.call('HDEL',KEYS[1],ARGV[1]);
            redis.call('ZREM',KEYS[2],ARGV[1]); redis.call('ZREM',KEYS[3],ARGV[1]);
            redis.call('SREM',KEYS[4],ARGV[1]);
            for i=5,#KEYS do redis.call('SREM',KEYS[i],ARGV[1]); end;
            return 1;
            """, Long.class);
    // 仅修复本轮到期窗口中的残留索引；原子重查主体，避免删除并发创建或重放的消息索引。
    private static final DefaultRedisScript<Long> REPAIR_DUE_SCRIPT = new DefaultRedisScript<>(LIFECYCLE_TYPES + """
            local raw=redis.call('HGET',KEYS[1],ARGV[1]);
            if not raw then
                redis.call('ZREM',KEYS[3],ARGV[1]);
                redis.call('SREM',KEYS[4],ARGV[1]);
                return redis.call('ZREM',KEYS[2],ARGV[1]);
            end;
            if cjson.decode(raw).status=='ISOLATED' then
                return redis.call('ZREM',KEYS[2],ARGV[1]);
            end;
            return 0;
            """, Long.class);
    private static final DefaultRedisScript<Long> HAS_OTHER_PENDING_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('SISMEMBER',KEYS[1],ARGV[1])==0 then return -1 end;
            return redis.call('SCARD',KEYS[1])-1;
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ReportProperties reportProperties;

    /**
     * 创建当前组件实例。
     */
    public RedisCloudOutboxRepository(StringRedisTemplate redisTemplate,
                                      ObjectMapper objectMapper,
                                      ReportProperties reportProperties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.reportProperties = reportProperties;
    }

    /**
     * 写入或持久化业务数据。
     */
    @Override
    public CloudOutboxMessage saveIfAbsent(CloudOutboxMessage message, long leaseUntil) {
        validateMessage(message);
        CloudOutboxMessage stored = message.copyState();
        stored.setNextAttemptAt(leaseUntil);
        String json = redisTemplate.execute(SAVE_SCRIPT, lifecycleKeys(stored), stored.getMessageId(),
                serialize(stored), Long.toString(leaseUntil), Long.toString(stored.getCreatedAt()),
                stored.getStatus().name());
        if (json == null) {
            throw new IllegalStateException("发件箱原子创建未返回持久化消息");
        }
        return deserialize(json);
    }

    /**
     * 查询并返回业务数据。
     */
    @Override
    public Optional<CloudOutboxMessage> find(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return Optional.empty();
        }
        Object json = redisTemplate.opsForHash().get(dataKey(), messageId);
        return json == null ? Optional.empty() : Optional.of(deserialize(String.valueOf(json)));
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public List<CloudOutboxMessage> claimDue(long now, int limit, long leaseUntil) {
        if (limit <= 0) {
            return Collections.emptyList();
        }
        // 每条领取原子检查当前修订及到期分数，并同时保存新的租约快照。
        Set<String> ids = redisTemplate.opsForZSet().rangeByScore(dueKey(), Double.NEGATIVE_INFINITY, now, 0, limit);
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }
        List<CloudOutboxMessage> messages = new ArrayList<>(ids.size());
        for (String id : ids) {
            CloudOutboxMessage current = find(id).orElse(null);
            if (current == null || current.getStatus() == CloudOutboxStatus.ISOLATED) {
                Long repaired = redisTemplate.execute(REPAIR_DUE_SCRIPT,
                        List.of(dataKey(), dueKey(), createdKey(), isolatedKey()), id);
                if (repaired == null) throw new IllegalStateException("到期索引修复未返回结果");
                if (repaired > 0) log.warn("已修复发件箱残留到期索引，消息={}", id);
                continue;
            }
            CloudOutboxMessage claimed = current.copyState();
            claimed.setNextAttemptAt(leaseUntil);
            if (transition(current, claimed, Long.toString(now))) {
                messages.add(claimed);
            }
        }
        return messages;
    }

    @Override
    public boolean compareAndSet(CloudOutboxMessage expected, CloudOutboxMessage next) {
        return transition(expected, next, "");
    }

    private boolean transition(CloudOutboxMessage expected, CloudOutboxMessage next, String dueBefore) {
        validateMessage(expected);
        validateMessage(next);
        if (!expected.getMessageId().equals(next.getMessageId())) {
            throw new IllegalArgumentException("发件箱状态转换不得改变消息身份");
        }
        CloudOutboxMessage updated = next.copyState();
        updated.setRevision(Math.addExact(expected.getRevision(), 1L));
        Long changed = redisTemplate.execute(TRANSITION_SCRIPT, List.of(dataKey(), dueKey(), isolatedKey()),
                expected.getMessageId(), expected.getStatus().name(), Long.toString(expected.getRevision()),
                serialize(updated), Long.toString(updated.getNextAttemptAt()), updated.getStatus().name(), dueBefore);
        if (changed == null) throw new IllegalStateException("发件箱状态转换未返回结果");
        if (Long.valueOf(1L).equals(changed)) {
            next.setRevision(updated.getRevision());
            return true;
        }
        return false;
    }

    @Override
    public boolean complete(CloudOutboxMessage expected, Set<String> deferredDevices) {
        validateMessage(expected);
        if (expected.getStatus() != CloudOutboxStatus.COMMITTING) {
            return false;
        }
        List<String> args = new ArrayList<>(List.of(expected.getMessageId(),
                expected.getStatus().name(), Long.toString(expected.getRevision())));
        expected.resolveCommits().stream().map(CloudOutboxMessage.CloudOutboxCommit::getLocalDeviceId).distinct()
                .forEach(device -> args.add(deferredDevices.contains(device) ? "1" : "0"));
        Long removed = redisTemplate.execute(COMPLETE_SCRIPT, lifecycleKeys(expected), args.toArray());
        if (removed == null) throw new IllegalStateException("发件箱完成删除未返回结果");
        return Long.valueOf(1L).equals(removed);
    }

    private List<String> lifecycleKeys(CloudOutboxMessage message) {
        List<String> keys = new ArrayList<>(List.of(dataKey(), dueKey(), createdKey(), isolatedKey()));
        message.resolveCommits().stream().map(commit -> deviceKey(commit.getLocalDeviceId())).distinct()
                .forEach(keys::add);
        return keys;
    }

    /**
     * 记录或统计业务状态。
     */
    @Override
    public long countPending() {
        Long count = redisTemplate.opsForZSet().zCard(dueKey());
        return count == null ? 0L : count;
    }

    /**
     * 记录或统计业务状态。
     */
    @Override
    public long countIsolated() {
        Long count = redisTemplate.opsForSet().size(isolatedKey());
        return count == null ? 0L : count;
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public long oldestCreatedAt() {
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> values =
                redisTemplate.opsForZSet().rangeWithScores(createdKey(), 0, 0);
        if (values == null || values.isEmpty()) {
            return 0L;
        }
        Double score = values.iterator().next().getScore();
        return score == null ? 0L : score.longValue();
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public boolean hasPendingForDevice(String localDeviceId) {
        Long size = redisTemplate.opsForSet().size(deviceKey(localDeviceId));
        return size != null && size > 0;
    }

    @Override
    public boolean hasOtherPendingForDevice(String localDeviceId, String messageId) {
        Long count = redisTemplate.execute(HAS_OTHER_PENDING_SCRIPT, List.of(deviceKey(localDeviceId)), messageId);
        if (count == null) {
            throw new IllegalStateException("无法确认设备其他待提交消息");
        }
        // 旧消息若缺少自身设备索引，无法证明没有其他积压；保守保留窗口脏数据。
        return count != 0;
    }

    /**
     * 执行当前业务逻辑。
     */
    @Override
    public List<CloudOutboxMessage> list(CloudOutboxStatus status, String localDeviceId, int limit) {
        int boundedLimit = Math.max(1, Math.min(200, limit));
        List<CloudOutboxMessage> result = new ArrayList<>();
        long offset = 0L;
        while (result.size() < boundedLimit) {
            Set<String> ids = redisTemplate.opsForZSet().reverseRange(createdKey(), offset, offset + 199L);
            if (ids == null || ids.isEmpty()) break;
            for (String id : ids) {
                Optional<CloudOutboxMessage> message = find(id);
                if (message.isEmpty()) continue;
                CloudOutboxMessage value = message.get();
                if (status != null && value.getStatus() != status) continue;
                if (localDeviceId != null && !localDeviceId.isBlank()
                        && !value.containsLocalDevice(localDeviceId)) continue;
                result.add(value);
                if (result.size() >= boundedLimit) break;
            }
            if (ids.size() < 200) break;
            offset += ids.size();
        }
        return result;
    }

    @Override
    public Set<String> activeMessageIds(int limit) {
        String result = redisTemplate.execute(ACTIVE_IDS, List.of(dataKey(), dueKey(), createdKey(), isolatedKey()),
                Integer.toString(Math.min(512, Math.max(1, limit))));
        if (result == null) throw new IllegalStateException("发件箱检查点超限或索引不一致");
        try {
            return Set.of(objectMapper.readValue(result, String[].class));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("发件箱检查点不可读");
        }
    }

    private String dataKey() {
        return keyPrefix() + DATA_SUFFIX;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String dueKey() {
        return keyPrefix() + DUE_SUFFIX;
    }

    /**
     * 创建并返回业务对象。
     */
    private String createdKey() {
        return keyPrefix() + CREATED_SUFFIX;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String isolatedKey() {
        return keyPrefix() + ISOLATED_SUFFIX;
    }

    /**
     * 执行当前业务逻辑。
     */
    private String deviceKey(String localDeviceId) {
        return CloudOutboxRedisKeys.device(reportProperties, localDeviceId);
    }

    /**
     * 执行当前业务逻辑。
     */
    private String keyPrefix() {
        return CloudOutboxRedisKeys.prefix(reportProperties);
    }

    /**
     * 执行当前业务逻辑。
     */
    private String serialize(CloudOutboxMessage message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("序列化云端上报发件箱消息失败", exception);
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private CloudOutboxMessage deserialize(String json) {
        try {
            return objectMapper.readValue(json, CloudOutboxMessage.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("反序列化云端上报发件箱消息失败", exception);
        }
    }

    /**
     * 校验业务条件和参数边界。
     */
    private void validateMessage(CloudOutboxMessage message) {
        if (message == null || message.getMessageId() == null || message.getMessageId().isBlank()
                || message.getLocalDeviceId() == null || message.getLocalDeviceId().isBlank()) {
            throw new IllegalArgumentException("发件箱消息标识和本地设备ID不能为空");
        }
    }
}
