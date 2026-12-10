package com.wangbin.collector.core.report.shadow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.report.config.ReportProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 隔离 Redis I/O，使用真实管理器验证恢复、提交顺序及 CAS 边界。 */
class ReliableShadowCommitTest {
    private static final String ID = "device";
    private static final String KEY = "collector:shadow:" + ID;
    private final Store store = new Store();
    private final ShadowManager manager = store.manager();

    @Test
    void lateCommitOnlyUpdatesFieldsNotCoveredByNewerSnapshot() {
        sample(manager, "temperature", 20);
        sample(manager, "pressure", 100);
        DeviceShadow a = manager.getShadow(ID);
        long oldVersion = a.currentVersion();
        sample(manager, "temperature", 21);
        DeviceShadow b = manager.getShadow(ID);
        long newVersion = b.currentVersion();
        commit(manager, "B", b.getCreatedAt(), newVersion, Map.of("temperature", 21), 200, false);

        ShadowManager restored = store.manager();
        commit(restored, "A", a.getCreatedAt(), oldVersion, Map.of("temperature", 20, "pressure", 100), 100, true);
        assertEquals(Map.of("temperature", 21, "pressure", 100), restored.getShadow(ID).snapshotLastReportedValues());
        commit(restored, "B", b.getCreatedAt(), newVersion, Map.of(), 200, true);
        Map<String, Object> completed = restored.getShadowDocument(ID);
        assertEquals(200L, completed.get("lastWindowEnd"));
        assertFalse(restored.getDirtyDevices().contains(ID));

        ShadowManager restarted = store.manager();
        commit(restarted, "B", b.getCreatedAt(), newVersion, Map.of("temperature", 21), 200, true);
        commit(restarted, "A", a.getCreatedAt(), oldVersion, Map.of("temperature", 20, "pressure", 100), 100, true);
        assertEquals(completed, restarted.getShadowDocument(ID));
        assertFalse(restarted.getDirtyDevices().contains(ID));
    }

    @Test
    void sameVersionChunksCoverDifferentFieldsButSameValueNewSampleNeedsNewCommit() {
        sample(manager, "temperature", 20);
        sample(manager, "pressure", 100);
        DeviceShadow before = manager.getShadow(ID);
        long version = before.currentVersion();
        long generation = before.getCreatedAt();
        commit(manager, "chunk1", generation, version, Map.of("temperature", 20), 100, false);
        sample(manager, "temperature", 20);
        ShadowManager restarted = store.manager();
        commit(restarted, "chunk2", generation, version, Map.of("pressure", 100), 100, true);
        assertEquals(Map.of("temperature", 20, "pressure", 100), restarted.getShadow(ID).snapshotLastReportedValues());
        assertTrue(restarted.getDirtyDevices().contains(ID));
        assertEquals(0L, restarted.getShadow(ID).getLastWindowEnd());
        long fresh = restarted.getShadow(ID).currentVersion();
        commit(restarted, "fresh", generation, fresh, Map.of("temperature", 20), 200, true);
        assertFalse(restarted.getDirtyDevices().contains(ID));
    }

    @Test
    void expiredAndRecreatedShadowNeverAcceptsOldCommit() {
        sample(manager, "temperature", 20);
        DeviceShadow original = manager.getShadow(ID);
        long oldVersion = original.currentVersion();
        long oldGeneration = original.getCreatedAt();
        store.documents.remove(KEY); // 模拟 TTL 到期，不依赖真实 Redis 或时钟等待
        commit(manager, "old", oldGeneration, oldVersion, Map.of("temperature", 20), 100, true);
        assertFalse(store.documents.containsKey(KEY));
        sample(manager, "temperature", 21);
        DeviceShadow replacement = manager.getShadow(ID);
        assertNotEquals(oldGeneration, replacement.getCreatedAt());
        assertEquals(oldVersion, replacement.currentVersion());
        Map<String, Object> before = manager.getShadowDocument(ID);
        commit(manager, "old", oldGeneration, oldVersion, Map.of("temperature", 20), 100, true);
        assertEquals(before, manager.getShadowDocument(ID));
        assertTrue(manager.getDirtyDevices().contains(ID));
        manager.removeShadow(ID);
        commit(manager, "old", oldGeneration, oldVersion, Map.of("temperature", 20), 100, true);
        assertFalse(store.documents.containsKey(KEY));
    }

    @Test
    void readOrWriteFailureDoesNotPublishUncommittedLocalStateOrClearDirty() {
        sample(manager, "temperature", 20);
        DeviceShadow original = manager.getShadow(ID);
        Map<String, Object> before = manager.getShadowDocument(ID);
        store.failRead = true;
        assertThrows(IllegalStateException.class, () -> commit(manager, "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true));
        store.failRead = false;
        store.failWrite = true;
        assertThrows(IllegalStateException.class, () -> commit(manager, "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true));
        assertEquals(before, manager.getShadowDocument(ID));
        assertTrue(manager.getDirtyDevices().contains(ID));
        store.failWrite = false;
        commit(manager, "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true);
        assertFalse(manager.getDirtyDevices().contains(ID));
    }

    @Test
    void casConflictWithNewSampleCannotClearNewDirtyState() {
        sample(manager, "temperature", 20);
        DeviceShadow original = manager.getShadow(ID);
        ShadowManager concurrent = store.manager();
        store.beforeCas = () -> sample(concurrent, "temperature", 20);
        commit(manager, "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true);
        ShadowManager restored = store.manager();
        assertTrue(restored.getDirtyDevices().contains(ID));
        assertEquals(0L, restored.getShadow(ID).getLastWindowEnd());
        assertEquals(20, restored.getShadow(ID).getLastReportedValue("temperature"));
    }

    @Test
    void unavailableReliableCommitFailsClosed() {
        ShadowManager memoryOnly = new ShadowManager(new ReportProperties(), null, null, null);
        assertFalse(memoryOnly.isReliableCommitAvailable());
        assertThrows(IllegalStateException.class, () -> commit(memoryOnly, "A", 1, 1, Map.of("temperature", 20), 100, true));
        assertNull(memoryOnly.getShadow(ID));
    }

    @Test
    void legacyDocumentDoesNotInventConfirmationVersions() throws Exception {
        sample(manager, "temperature", 20);
        manager.markReportedValuesChunk(ID, Map.of("temperature", 20));
        var legacy = store.mapper.readTree(store.documents.get(KEY));
        ((com.fasterxml.jackson.databind.node.ObjectNode) legacy).remove(List.of(
                ShadowDocumentKeys.LATEST_SAMPLE_VERSIONS, ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS));
        store.documents.put(KEY, store.mapper.writeValueAsString(legacy));
        ShadowManager restarted = store.manager();
        DeviceShadow original = restarted.getShadow(ID);
        long version = original.currentVersion();
        long generation = original.getCreatedAt();
        Map<String, Object> before = restarted.getShadowDocument(ID);
        restarted.commitOutbox("legacy-old", generation - 1, ID, 0, version,
                Map.of("temperature", 20), 90, 100, true);
        restarted.commitOutbox("legacy-empty", generation + 1, ID, 0, version,
                Map.of(), 90, 100, true);
        assertEquals(before, restarted.getShadowDocument(ID));
        assertTrue(restarted.getDirtyDevices().contains(ID));
        restarted.commitOutbox("legacy-valid", generation + 1, ID, 0, version,
                Map.of("temperature", 20), 90, 100, true);
        assertFalse(restarted.getDirtyDevices().contains(ID));
        assertFalse(restarted.getShadowDocument(ID).containsKey(ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS));
        assertTrue(store.mapper.readTree(store.documents.get(KEY)).has(ShadowDocumentKeys.COMMITTED_SAMPLE_VERSIONS));
    }

    @Test
    void corruptDocumentAndCasNoResponseAreNotSuccessfulMissingCommits() {
        sample(manager, "temperature", 20);
        DeviceShadow original = manager.getShadow(ID);
        String raw = store.documents.get(KEY);
        store.documents.put(KEY, "invalid JSON");
        assertThrows(IllegalStateException.class, () -> commit(manager, "A", original.getCreatedAt(),
                original.currentVersion(), Map.of("temperature", 20), 100, true));
        assertEquals("invalid JSON", store.documents.get(KEY));
        store.documents.put(KEY, raw);
        store.noCasResponse = true;
        assertThrows(IllegalStateException.class, () -> commit(manager, "A", original.getCreatedAt(),
                original.currentVersion(), Map.of("temperature", 20), 100, true));
        assertEquals(raw, store.documents.get(KEY));
        assertTrue(manager.getDirtyDevices().contains(ID));
    }

    @Test
    void duplicateDoesNotRewriteDocumentOrRefreshTtl() {
        sample(manager, "temperature", 20);
        DeviceShadow original = manager.getShadow(ID);
        commit(manager, "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true);
        int writes = store.writes;
        String persisted = store.documents.get(KEY);
        assertEquals(86_400_000L, store.lastTtl);
        commit(store.manager(), "A", original.getCreatedAt(), original.currentVersion(), Map.of("temperature", 20), 100, true);
        assertEquals(persisted, store.documents.get(KEY));
        assertEquals(writes, store.writes);
    }

    @Test
    void cleanupOfMissingDirtyMemberCannotEraseConcurrentSample() {
        store.dirty.add(ID);
        ShadowManager concurrent = store.manager();
        store.beforeCas = () -> sample(concurrent, "temperature", 20);
        manager.clearDirty(ID);
        assertTrue(store.documents.containsKey(KEY));
        assertTrue(manager.getDirtyDevices().contains(ID));
        manager.clearDirty(ID);
        assertTrue(manager.getDirtyDevices().contains(ID));
    }

    private static void sample(ShadowManager manager, String field, int value) {
        DataPoint point = new DataPoint();
        point.setDeviceId(ID);
        point.setPointId(field);
        point.setPointCode(field);
        point.setAdditionalConfig(new HashMap<>(Map.of("reportEnabled", true, "reportField", field)));
        ProcessResult result = new ProcessResult();
        result.setSuccess(true);
        result.setQuality(QualityEnum.GOOD.getCode());
        result.setProcessedValue(value);
        manager.apply(ID, point, result);
    }

    private static void commit(ShadowManager manager, String messageId, long generation, long version,
                               Map<String, Object> fields, long end, boolean allowWindowCommit) {
        manager.commitOutbox(messageId, Math.max(System.currentTimeMillis(), generation), ID, generation,
                version, fields, end - 10, end, allowWindowCommit);
    }

    /** 只模拟 Redis 命令的可观察效果，CAS 比较由独立的原始文档夹具控制。 */
    private static class Store {
        final Map<String, String> documents = new HashMap<>();
        final Set<String> dirty = new HashSet<>();
        final ObjectMapper mapper = new ObjectMapper();
        boolean failRead;
        boolean failWrite;
        boolean noCasResponse;
        int writes;
        long lastTtl;
        Runnable beforeCas;

        @SuppressWarnings("unchecked")
        ShadowManager manager() {
            StringRedisTemplate template = mock(StringRedisTemplate.class);
            ValueOperations<String, String> values = mock(ValueOperations.class);
            SetOperations<String, String> sets = mock(SetOperations.class);
            RedisConnection connection = mock(RedisConnection.class);
            when(template.opsForValue()).thenReturn(values);
            when(template.opsForSet()).thenReturn(sets);
            when(values.get(anyString())).thenAnswer(invocation -> {
                if (failRead) throw new IllegalStateException("read failed");
                return documents.get(invocation.getArgument(0));
            });
            when(sets.members(anyString())).thenAnswer(invocation -> Set.copyOf(dirty));
            when(template.execute(org.mockito.ArgumentMatchers.<RedisCallback<Object>>any())).thenAnswer(invocation -> {
                if (failWrite) throw new IllegalStateException("write failed");
                if (noCasResponse) return null;
                return invocation.<RedisCallback<Object>>getArgument(0).doInRedis(connection);
            });
            // RedisConnection.eval 的 varargs 按独立参数展开；约定见生产脚本的输入参数。
            when(connection.eval(any(byte[].class), any(), eq(2), any(byte[][].class))).thenAnswer(invocation -> {
                byte[][] args = invocation.getRawArguments().length == 4
                        ? (byte[][]) invocation.getRawArguments()[3] : null;
                assertNotNull(args);
                assertEquals(9, args.length);
                String key = text(args[0]);
                assertEquals("collector:shadow:dirty", text(args[1]));
                String expected = "1".equals(text(args[2])) ? text(args[3]) : null;
                Runnable racingWrite = beforeCas;
                beforeCas = null;
                if (racingWrite != null) racingWrite.run();
                if (!java.util.Objects.equals(expected, documents.get(key))) return List.of(0L, -1L);
                String operation = text(args[4]);
                if ("write".equals(operation)) {
                    documents.put(key, text(args[6]));
                    writes++;
                    lastTtl = Long.parseLong(text(args[5]));
                }
                if ("delete".equals(operation)) documents.remove(key);
                String dirtyOperation = text(args[7]);
                if ("add".equals(dirtyOperation)) dirty.add(text(args[8]));
                if ("remove".equals(dirtyOperation)) dirty.remove(text(args[8]));
                return List.of(1L, 0L);
            });
            ReportProperties properties = new ReportProperties();
            properties.getShadow().setHistoryEnabled(false);
            return new ShadowManager(properties, null, template, mapper);
        }

        private static String text(byte[] value) {
            return new String(value, StandardCharsets.UTF_8);
        }
    }
}
