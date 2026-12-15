package com.wangbin.collector.storage.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.common.constant.CommonMapKeys;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.enums.QualityEnum;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Outcome;
import com.wangbin.collector.core.collector.runtime.AcquisitionDiagnostics.Stage;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker;
import com.wangbin.collector.core.collector.runtime.AcquisitionRuntimeTracker.StageObservation;
import com.wangbin.collector.core.collector.runtime.PointRuntimeStateService;
import com.wangbin.collector.core.collector.scheduler.CollectionTaskGuard;
import com.wangbin.collector.core.processor.ProcessResult;
import com.wangbin.collector.core.processor.ProcessResultMetadataKeys;
import com.wangbin.collector.storage.config.TdengineProperties;
import com.wangbin.collector.storage.constant.TelemetryStorageJsonKeys;
import com.wangbin.collector.storage.repository.DataRepository;
import com.wangbin.collector.storage.repository.DeviceRepository;
import com.wangbin.collector.storage.repository.TelemetryInsertRow;
import com.wangbin.collector.storage.repository.TdengineTableRows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 处理当前模块的业务服务。
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "telemetry.tdengine", name = "enabled", havingValue = "true")
public class TimeSeriesService {

    private static final String TELEMETRY_UNIT_COLUMN = "unit";
    private static final String POINT_KEY_COLUMN = "point_key";
    private static final java.util.regex.Pattern POINT_KEY_DECLARATION = java.util.regex.Pattern.compile(
            "[(,] *POINT_KEY +VARCHAR *\\( *128 *\\) +COMPOSITE +KEY\\b");
    private static final String V2_SUFFIX = "_v2";
    private static final int POINT_KEY_MAX_BYTES = 128;
    private static final int OWNER_CACHE_LIMIT = 4096;
    private static final Set<String> INTERNAL_METADATA_KEYS = Set.of(
            ProcessResultMetadataKeys.RAW_VALUE,
            ProcessResultMetadataKeys.PROCESSED_VALUE,
            ProcessResultMetadataKeys.RAW_BYTES,
            ProcessResultMetadataKeys.COLLECT_TIME,
            ProcessResultMetadataKeys.RUNTIME_ID,
            ProcessResultMetadataKeys.SOURCE_GENERATION,
            TelemetryStorageJsonKeys.STORE_DEVICE_ID,
            TelemetryStorageJsonKeys.SOURCE_EVENT_TS,
            TelemetryStorageJsonKeys.RECEIVED_AT,
            TelemetryStorageJsonKeys.COLLECTION_MODE,
            TelemetryStorageJsonKeys.COLLECTION_INTERVAL,
            TelemetryStorageJsonKeys.REQUIRE_STORE_CONFIRMATION,
            TelemetryStorageJsonKeys.SOURCE_INCARNATION,
            TelemetryStorageJsonKeys.SOURCE_REVISION,
            TelemetryStorageJsonKeys.SOURCE_PROTOCOL,
            TelemetryStorageJsonKeys.RAW_JSON,
            TelemetryStorageJsonKeys.PROCESSED_JSON,
            TelemetryStorageJsonKeys.METADATA_JSON
    );

    private final DataRepository dataRepository;
    private final DeviceRepository deviceRepository;
    private final TdengineProperties properties;
    private final ObjectMapper objectMapper;
    private final CollectionTaskGuard taskGuard;
    private final AcquisitionRuntimeTracker tracker;
    private final Map<TdengineWriteMode, TdengineTelemetryWriter> writersByMode;
    private final TdengineWriteMetricRecorder writeMetricRecorder;
    private final AtomicBoolean schemaReady = new AtomicBoolean(false);
    private final Map<String, String> ensuredTables = new ConcurrentHashMap<>();

    @Autowired
    public TimeSeriesService(DataRepository dataRepository,
                             DeviceRepository deviceRepository,
                             TdengineProperties properties,
                             ObjectMapper objectMapper,
                             List<TdengineTelemetryWriter> telemetryWriters,
                             TdengineWriteMetricRecorder writeMetricRecorder,
                             @Nullable CollectionTaskGuard taskGuard,
                             @Nullable AcquisitionRuntimeTracker tracker) {
        this.dataRepository = dataRepository;
        this.deviceRepository = deviceRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.taskGuard = taskGuard;
        this.tracker = tracker;
        this.writersByMode = resolveWriters(telemetryWriters);
        this.writeMetricRecorder = writeMetricRecorder;
    }

    /** 兼容原有独立调用；不读取当前点位状态，也不重构历史样本的运行归属。 */
    public TimeSeriesService(DataRepository dataRepository, DeviceRepository deviceRepository,
                             TdengineProperties properties, ObjectMapper objectMapper,
                             PointRuntimeStateService ignored, List<TdengineTelemetryWriter> telemetryWriters,
                             TdengineWriteMetricRecorder writeMetricRecorder) {
        this(dataRepository, deviceRepository, properties, objectMapper, telemetryWriters, writeMetricRecorder, null, null);
    }

    TimeSeriesService(DataRepository dataRepository,
                      DeviceRepository deviceRepository,
                      TdengineProperties properties,
                      ObjectMapper objectMapper,
                      PointRuntimeStateService pointRuntimeStateService) {
        this(dataRepository,
                deviceRepository,
                properties,
                objectMapper,
                pointRuntimeStateService,
                List.of(new MybatisTdengineTelemetryWriter(dataRepository)),
                new TdengineWriteMetricRecorder());
    }

    /**
     * 写入或持久化业务数据。
     */
    public void append(String deviceId,
                       String protocolType,
                       DataPoint point,
                       ProcessResult processResult,
                       long eventTs) {
        ensureSchema();
        String database = sanitizeIdentifier(properties.getDatabase());
        String superTable = sanitizeIdentifier(properties.getSuperTable());
        String superTableV2 = resolveV2Name(superTable);
        AppendRequest request = new AppendRequest(deviceId, protocolType, point, processResult, eventTs);
        TdengineWriteTarget target = resolveWriteTarget(database, superTableV2, request);
        TelemetryInsertRow row = buildInsertRow(request);

        StoreSource source = storeSource(request);
        writeConfirmed(source == null ? Set.of() : Set.of(source), 1, () -> activeWriter().writeSingle(target, row));
    }

    /** 批量按实际发出的数据库请求观测，不把未执行的后续子表计为失败或成功。 */
    public void appendBatch(List<AppendRequest> requests) {
        if (requests == null || requests.isEmpty()) return;
        Map<TdengineWriteTarget, WriteGroup> groups = groupRows(requests);
        // 列绑定模式本就逐子表执行；在实际语句处结算，避免把部分写入误判为整批完成。
        if (groups.size() > 1 && properties.getWrite().isMultiTableEnabled()
                && properties.getWrite().getMode() != TdengineWriteMode.WS_STMT) {
            writeMultiTable(groups);
            return;
        }
        groups.forEach((target, group) -> writeConfirmed(group.sources, group.rows.size(),
                () -> activeWriter().writeBatch(target, group.rows)));
    }

    /** 兼容原有跨表入口，是否合并仍由历史写入配置决定。 */
    public void appendMultiTableBatch(List<AppendRequest> requests) {
        appendBatch(requests);
    }

    private void writeMultiTable(Map<TdengineWriteTarget, WriteGroup> groups) {
        List<TdengineTableRows> tables = new ArrayList<>(groups.size());
        Set<StoreSource> sources = new LinkedHashSet<>();
        int rows = 0;
        for (var entry : groups.entrySet()) {
            WriteGroup group = entry.getValue();
            tables.add(new TdengineTableRows(entry.getKey().subTable(), group.rows));
            sources.addAll(group.sources);
            rows += group.rows.size();
        }
        String database = groups.keySet().iterator().next().database();
        writeConfirmed(sources, rows, () -> activeWriter().writeMultiTableBatch(database, tables));
    }

    /**
     * 返回 TDengine 写入请求级指标，用于容量测试区分 rows/s 和 request/s。
     */
    public TdengineWriteMetrics writeMetrics() {
        return writeMetricRecorder.snapshot();
    }

    /**
     * 清理写入路径观测窗口，用于 warmup 之后重新统计 measurement latency。
     */
    public void resetWriteMetrics() {
        writeMetricRecorder.reset();
    }

    /** 同一次写入中，每个采集三元组只计一次；集合随本批释放。 */
    private record StoreSource(String runtimeId, String deviceId, long generation) { }

    private static final class WriteGroup {
        private final List<TelemetryInsertRow> rows = new ArrayList<>();
        private final Set<StoreSource> sources = new LinkedHashSet<>();
    }

    private Map<TdengineWriteTarget, WriteGroup> groupRows(List<AppendRequest> requests) {
        ensureSchema();
        String database = sanitizeIdentifier(properties.getDatabase());
        String superTable = sanitizeIdentifier(properties.getSuperTable());
        String superTableV2 = resolveV2Name(superTable);
        Map<TdengineWriteTarget, WriteGroup> groupedRows = new LinkedHashMap<>();
        for (AppendRequest request : requests) {
            if (request == null) {
                continue;
            }
            TdengineWriteTarget target = resolveWriteTarget(database, superTableV2, request);
            WriteGroup group = groupedRows.computeIfAbsent(target, ignored -> new WriteGroup());
            group.rows.add(buildInsertRow(request));
            StoreSource source = storeSource(request);
            if (source != null) group.sources.add(source);
        }
        return groupedRows;
    }

    static String resolvePointStorageKey(DataPoint point) {
        if (point == null) {
            throw new IllegalArgumentException("TDengine V2 写入缺少点位信息，无法生成稳定 point_key");
        }
        String identity = firstNonBlank(point.getPointId());
        if (identity == null) {
            Long id = point.getId();
            if (id != null) {
                identity = "id:" + id;
            }
        }
        if (identity == null) {
            throw new IllegalArgumentException("TDengine V2 写入缺少 pointId/id，无法生成稳定 point_key");
        }
        int byteLength = identity.getBytes(StandardCharsets.UTF_8).length;
        if (byteLength > POINT_KEY_MAX_BYTES) {
            throw new IllegalArgumentException("TDengine V2 point_key 超过 128 字节，无法无碰撞保存: " + identity);
        }
        return identity;
    }

    private TdengineWriteTarget resolveWriteTarget(String database, String superTableV2, AppendRequest request) {
        String id = request.deviceId();
        if (id == null || id.isBlank() || request.point() == null
                || (request.point().getDeviceId() != null && !id.equals(request.point().getDeviceId()))) {
            throw new IllegalArgumentException("历史写入设备或点位归属不符");
        }
        // 旧队列仍按原位置重放。新样本统一使用摘要子表，避免旧的 A-B 抢占新设备 a_b 的表名。
        String child = metadataOf(request.processResult()).containsKey(TelemetryStorageJsonKeys.SAMPLE_ID)
                ? distinctChild(id) : resolveV2Name(resolveSubTableName(id));
        ensureSubTable(database, superTableV2, child, id, historyProtocol(request));
        return new TdengineWriteTarget(database, child);
    }

    private String distinctChild(String deviceId) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            String digest = java.util.HexFormat.of().formatHex(hash.digest(deviceId.getBytes(StandardCharsets.UTF_8)));
            return sanitizeIdentifier(properties.getSubTablePrefix()) + "h_" + digest + "_samples";
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("设备身份摘要不可用", unavailable);
        }
    }

    /** 同批不同采样即使事件毫秒相同也不能共用物理键；重放仅复用冻结键。 */
    private String sampleKey(DataPoint point, ProcessResult result) {
        String original = resolvePointStorageKey(point);
        Object sample = metadataOf(result).get(TelemetryStorageJsonKeys.SAMPLE_ID);
        if (sample == null) return original;
        if (!(sample instanceof String id) || id.length() != 36 || !java.util.UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException("历史样本标识无效");
        }
        return "s:" + id;
    }

    /** 迟到补写不能用执行时的协议覆盖采集来源，旧数据维持原有写入契约。 */
    private String historyProtocol(AppendRequest request) {
        Object original = metadataOf(request.processResult()).get(TelemetryStorageJsonKeys.SOURCE_PROTOCOL);
        return original instanceof String protocol && !protocol.isBlank() ? protocol : request.protocolType();
    }

    private TelemetryInsertRow buildInsertRow(AppendRequest request) {
        DataPoint point = request.point();
        ProcessResult processResult = request.processResult();
        long eventTs = request.eventTs();
        Object finalValue = processResult != null ? processResult.getFinalValue() : null;
        TelemetryPayload payload = buildPayload(
                request.deviceId(), historyProtocol(request), point, processResult, finalValue, eventTs);
        return new TelemetryInsertRow(
                eventTs,
                sampleKey(point, processResult),
                point != null ? point.getPointId() : null,
                point != null ? point.getPointCode() : null,
                point != null ? point.getPointName() : null,
                finalValue != null ? String.valueOf(finalValue) : null,
                point != null ? point.getUnit() : null,
                processResult != null ? processResult.getQuality() : null,
                processResult != null ? processResult.isSuccess() : null,
                processResult != null ? processResult.getMessage() : null,
                payload.rawJson(),
                payload.processedJson(),
                payload.metadataJson()
        );
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    /**
     * 查询并返回业务数据。
     */
    public List<Map<String, Object>> query(String deviceId,
                                           String pointId,
                                           Long startTs,
                                           Long endTs,
                                           Integer limit) {
        int requested = limit == null || limit <= 0 ? properties.getQueryDefaultLimit() : limit;
        int size = Math.max(1, Math.min(requested, properties.getQueryMaxLimit()));
        return readWindow(deviceId, pointId, startTs, endTs, size, null, false).rows().stream()
                .limit(size).map(row -> row.position().project(row.data(), false)).toList();
    }

    /** 兼容仍使用事件上界的调用方；新版覆盖证据要求同时回传行位置。 */
    public static final String HISTORY_PAGINATION = "EVENT_TICK_KEY_V1";

    /** 带覆盖证据的单点查询每表最多多读一行，独立于原列表接口。 */
    private static final int PAGE_LIMIT = 2000;
    /** 单次时间窗最多 31 天，长窗口可拆分查询。 */
    private static final long MAX_WINDOW_MS = java.time.Duration.ofDays(31).toMillis();

    /** 仅描述本次持久记录读取，不证明采集连续或缓冲已落库。 */
    public enum Coverage { EMPTY, EXHAUSTED, TRUNCATED, UNKNOWN }

    /** 按事件毫秒倒序，首末时间分别为最早和最晚。证据不足时不推断是否还有记录。 */
    public record HistoryPage(List<Map<String, Object>> data, int effectiveLimit, Long firstTs, Long lastTs,
                              Coverage coverage, Boolean hasMore, Long nextBeforeTs, String nextBeforePosition) {
    }

    /** 兼容原事件毫秒独占上界，不将没有行位置的请求解释成同刻续读。 */
    public HistoryPage queryHistoryPage(String deviceId, String pointId, long startTs, long endTs,
                                         Integer limit, Long beforeTs) {
        return queryHistoryPage(deviceId, pointId, startTs, endTs, limit, beforeTs, null);
    }

    /** 每表多取一行。按原始键续读，不按偏移量或前端重建的时间戳续读。 */
    public HistoryPage queryHistoryPage(String deviceId, String pointId, long startTs, long endTs,
                                         Integer limit, Long beforeTs, String beforePosition) {
        HistoryPosition cursor = HistoryPosition.parse(beforeTs, beforePosition);
        if (deviceId == null || deviceId.isBlank() || pointId == null || pointId.isBlank()
                || startTs <= 0 || endTs < startTs || endTs - startTs > MAX_WINDOW_MS
                || (beforeTs != null && (beforeTs < startTs || beforeTs > endTs
                || (beforeTs == startTs && cursor == null)))) {
            throw new IllegalArgumentException("请核对设备、点位、续读边界及不超过 31 天的时间范围");
        }
        int requested = limit == null || limit <= 0 ? properties.getQueryDefaultLimit() : limit;
        int size = Math.max(1, Math.min(PAGE_LIMIT, Math.min(requested, properties.getQueryMaxLimit())));
        // 兼容旧毫秒独占上界；缺少行位置时不签发全窗读完或下一页证据。
        boolean legacyBound = beforeTs != null && cursor == null;
        long through = beforeTs == null ? endTs : legacyBound ? beforeTs - 1 : beforeTs;
        HistoryWindow window = readWindow(deviceId, pointId, startTs, through, size + 1, cursor, true);
        if (window.rows().isEmpty()) {
            boolean known = window.present() && !legacyBound;
            return new HistoryPage(List.of(), size, null, null, known ? Coverage.EMPTY : Coverage.UNKNOWN,
                    known ? Boolean.FALSE : null, null, null);
        }
        List<HistoryRow> selected = window.rows().stream().limit(size).toList();
        HistoryPosition boundary = selected.get(selected.size() - 1).position();
        boolean more = !legacyBound && window.rows().size() > selected.size();
        Coverage coverage = legacyBound ? Coverage.UNKNOWN : more ? Coverage.TRUNCATED : Coverage.EXHAUSTED;
        return new HistoryPage(selected.stream().map(row -> row.position().project(row.data(), true)).toList(),
                size, boundary.event(), selected.get(0).position().event(),
                coverage, legacyBound ? null : more,
                more ? boundary.event() : null, more ? boundary.token() : null);
    }

    private record HistoryRow(String point, HistoryPosition position, Map<String, Object> data) { }
    private record HistoryIdentity(String point, HistoryPosition position) { }
    private record HistoryWindow(List<HistoryRow> rows, boolean present) { }

    /** 旧表和新表都保留稳定点位身份，只有完整位置一致时才允许新表覆盖旧表。 */
    private HistoryWindow readWindow(String deviceId, String pointId, Long start, Long end, int probe,
                                     HistoryPosition cursor, boolean strict) {
        if (deviceId == null || deviceId.isBlank()) throw new IllegalArgumentException("缺少历史设备身份");
        String database = sanitizeIdentifier(properties.getDatabase());
        String stable = sanitizeIdentifier(properties.getSuperTable());
        String child = resolveSubTableName(deviceId);
        Map<HistoryIdentity, HistoryRow> merged = new LinkedHashMap<>();
        boolean present = false;
        for (boolean v2 : new boolean[]{true, false}) {
            String family = v2 ? resolveV2Name(stable) : stable;
            Long count = dataRepository.countStable(database, family);
            if (count == null || count < 0 || count > 1) throw new IllegalStateException("历史表族状态未知");
            if (count == 0) continue;
            List<Map<String, Object>> rows = dataRepository.readHistory(database, family, deviceId, pointId,
                    start, end, probe, v2, cursor == null ? null : cursor.tick(), cursor == null ? null : cursor.key(),
                    cursor != null && cursor.includesOldPointKey(pointId), v2 ? resolveV2Name(child) : child,
                    distinctChild(deviceId));
            present = true;
            HistoryPosition previous = cursor;
            for (Map<String, Object> row : rows) {
                String owner = HistoryPosition.text(row, "device_id", CommonMapKeys.DEVICE_ID);
                String point = HistoryPosition.text(row, "point_id", CommonMapKeys.POINT_ID);
                HistoryPosition position = HistoryPosition.from(row, v2);
                if (!deviceId.equals(owner) || (pointId != null && !pointId.isBlank() && !pointId.equals(point))
                        || (start != null && start > 0 && position.event() < start)
                        || (end != null && end > 0 && position.event() > end)
                        || (strict && previous != null && previous.compareTo(position) >= 0)) {
                    throw new IllegalStateException("历史记录的设备、点位、边界或排序不符");
                }
                checkStoredOwner(row, owner, point, v2 ? position.key() : null);
                previous = position;
                merged.putIfAbsent(new HistoryIdentity(point, position), new HistoryRow(point, position, row));
            }
        }
        return new HistoryWindow(merged.values().stream().sorted(java.util.Comparator
                .comparing(HistoryRow::position).thenComparing(HistoryRow::point)).toList(), present);
    }

    /** 兼容旧记录没有元数据的情况，拒绝已知的异设备污染；不得泄露冲突行或原始载荷。 */
    private void checkStoredOwner(Map<String, Object> row, String device, String point, String physicalKey) {
        String json = HistoryPosition.text(row, "metadata_json", "metadataJson");
        if (json.isBlank()) return;
        try {
            var metadata = objectMapper.readTree(json);
            var sample = metadata.path(TelemetryStorageJsonKeys.SAMPLE_ID);
            if (!metadata.isObject()
                    || (!sample.isMissingNode() && (!sample.isTextual() || !("s:" + sample.textValue()).equals(physicalKey)))
                    || (metadata.hasNonNull(CommonMapKeys.DEVICE_ID) && !device.equals(metadata.path(CommonMapKeys.DEVICE_ID).textValue()))
                    || (metadata.hasNonNull(CommonMapKeys.POINT_ID) && !point.equals(metadata.path(CommonMapKeys.POINT_ID).textValue()))) {
                throw new IllegalStateException("历史记录归属冲突");
            }
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("历史记录归属无法核对");
        }
    }

    private void ensureSchema() {
        if (schemaReady.get() || !properties.isAutoCreate()) {
            return;
        }
        synchronized (schemaReady) {
            if (schemaReady.get()) {
                return;
            }
            String database = sanitizeIdentifier(properties.getDatabase());
            String superTable = sanitizeIdentifier(properties.getSuperTable());
            String superTableV2 = resolveV2Name(superTable);
            dataRepository.createDatabase(database, properties.getKeepDays());
            dataRepository.createStable(database, superTable);
            dataRepository.createStableV2(database, superTableV2);
            ensureTelemetryUnitColumn(database, superTable);
            validateV2StableSchema(database, superTableV2);
            schemaReady.set(true);
        }
    }

    /**
     * 校验业务条件和参数边界。
     */
    private void ensureTelemetryUnitColumn(String database, String superTable) {
        Long count = dataRepository.countColumn(database, superTable, TELEMETRY_UNIT_COLUMN);
        if (count != null && count > 0) {
            return;
        }
        dataRepository.addTelemetryUnitColumn(database, superTable);
        log.info("TDengine 遥测 超级表 已升级 with 字段 {}:{}.{}",
                TELEMETRY_UNIT_COLUMN, database, superTable);
    }

    /**
     * 校验业务条件和参数边界。
     */
    private static String textValue(Object value) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    void validateV2StableSchema(String database, String superTable) {
        validateV2StableSchema(database, superTable, dataRepository.showCreateStable(database, superTable));
    }

    static void validateV2StableSchema(String database,
                                       String superTable,
                                       List<Map<String, Object>> createRows) {
        String createSql = createRows == null ? "" : createRows.stream()
                .flatMap(row -> row.values().stream())
                .filter(value -> value != null)
                .map(TimeSeriesService::textValue)
                .reduce("", (left, right) -> left + " " + right);
        String normalized = createSql.toUpperCase(Locale.ROOT).replace("`", "").replaceAll("\\s+", " ");
        if (!normalized.contains(POINT_KEY_COLUMN.toUpperCase(Locale.ROOT))) {
            throw new IllegalStateException("TDengine V2 超级表缺少 point_key 复合主键列: " + database + "." + superTable);
        }
        // 必须由 point_key 本列组成复合主键，不能只在整段建表语句中分别找到三个词。
        if (!POINT_KEY_DECLARATION.matcher(normalized).find()) {
            throw new IllegalStateException("TDengine V2 超级表 point_key 不是 VARCHAR COMPOSITE KEY: "
                    + database + "." + superTable);
        }
    }

    private void ensureSubTable(String database,
                                String superTable,
                                String subTable,
                                String deviceTag,
                                String protocolTag) {
        writeMetricRecorder.recordEnsureSubTableCall();
        if (deviceTag.equals(ensuredTables.get(subTable))) {
            writeMetricRecorder.recordEnsureSubTableCacheHit();
            return;
        }
        synchronized (ensuredTables) {
            String owner = ensuredTables.get(subTable);
            if (owner != null) {
                if (!deviceTag.equals(owner)) throw new IllegalStateException("历史子表已属于其他设备");
                writeMetricRecorder.recordEnsureSubTableCacheHit();
                return;
            }
            writeMetricRecorder.recordEnsureSubTableCacheMiss();
            deviceRepository.createChildTable(database, subTable, superTable, escapeTag(deviceTag),
                    escapeTag(protocolTag != null ? protocolTag : "UNKNOWN"));
            // IF NOT EXISTS 返回不代表已有子表归本设备；校验失败要交还原补偿路径。
            if (!deviceTag.equals(dataRepository.historyOwner(database, superTable, subTable))) {
                throw new IllegalStateException("无法确认历史子表的设备标签");
            }
            if (ensuredTables.size() >= OWNER_CACHE_LIMIT) ensuredTables.clear();
            ensuredTables.put(subTable, deviceTag);
        }
    }

    /**
     * 创建并返回业务对象。
     */
    private TelemetryPayload buildPayload(String deviceId,
                                          String protocolType,
                                          DataPoint point,
                                          ProcessResult processResult,
                                          Object finalValue,
                                          long eventTs) {
        Map<String, Object> metadata = metadataOf(processResult);
        return new TelemetryPayload(
                toJson(buildRawJson(protocolType, point, processResult, metadata)),
                toJson(buildProcessedJson(point, processResult, finalValue, metadata, eventTs)),
                toJson(buildMetadataJson(deviceId, protocolType, point, processResult, metadata))
        );
    }

    /**
     * 创建并返回业务对象。
     */
    private Map<String, Object> buildRawJson(String protocolType,
                                             DataPoint point,
                                             ProcessResult processResult,
                                             Map<String, Object> metadata) {
        Map<String, Object> raw = new LinkedHashMap<>();
        mergeMap(raw, metadata.get(TelemetryStorageJsonKeys.RAW_JSON));
        putIfAbsent(raw, CommonMapKeys.ADDRESS, point != null ? point.getAddress() : null);
        putIfAbsent(raw, TelemetryStorageJsonKeys.DATA_TYPE, point != null ? point.getDataType() : null);
        putIfAbsent(raw, TelemetryStorageJsonKeys.RAW_VALUE, firstNonNull(metadata.get(ProcessResultMetadataKeys.RAW_VALUE),
                processResult != null ? processResult.getRawValue() : null));
        putIfAbsent(raw, TelemetryStorageJsonKeys.RAW_BYTES, metadata.get(ProcessResultMetadataKeys.RAW_BYTES));
        putIfAbsent(raw, CommonMapKeys.PROTOCOL, protocolType != null ? protocolType : "UNKNOWN");
        putIfAbsent(raw, TelemetryStorageJsonKeys.UNIT_ID, point != null ? point.getUnitId() : null);
        // 没有采集时刻时保留缺失，不能把接收或补写时刻回填成源采样。
        putIfAbsent(raw, TelemetryStorageJsonKeys.COLLECT_TIME, resolveCollectTime(metadata));
        return raw;
    }

    /**
     * 创建并返回业务对象。
     */
    private Map<String, Object> buildProcessedJson(DataPoint point,
                                                   ProcessResult processResult,
                                                   Object finalValue,
                                                   Map<String, Object> metadata,
                                                   long eventTs) {
        Map<String, Object> processed = new LinkedHashMap<>();
        mergeMap(processed, metadata.get(TelemetryStorageJsonKeys.PROCESSED_JSON));
        putIfAbsent(processed, CommonMapKeys.POINT_CODE, point != null ? point.getPointCode() : null);
        putIfAbsent(processed, CommonMapKeys.POINT_NAME, point != null ? point.getPointName() : null);
        putIfAbsent(processed, CommonMapKeys.VALUE, firstNonNull(metadata.get(ProcessResultMetadataKeys.PROCESSED_VALUE), finalValue));
        putIfAbsent(processed, TelemetryStorageJsonKeys.DATA_TYPE, resolveProcessedDataType(point, finalValue));
        putIfAbsent(processed, CommonMapKeys.QUALITY, resolveQualityText(processResult));
        putIfAbsent(processed, CommonMapKeys.TIMESTAMP, eventTs);
        return processed;
    }

    /**
     * 创建并返回业务对象。
     */
    private Map<String, Object> buildMetadataJson(String deviceId,
                                                  String protocolType,
                                                  DataPoint point,
                                                  ProcessResult processResult,
                                                  Map<String, Object> metadata) {
        Map<String, Object> result = new LinkedHashMap<>();
        mergeMap(result, metadata.get(TelemetryStorageJsonKeys.METADATA_JSON));
        // 业务扩展不能覆盖或拼出一对来源证据；直接写与补写反序列化的整数宽度可能不同。
        result.remove(TelemetryStorageJsonKeys.SOURCE_INCARNATION);
        result.remove(TelemetryStorageJsonKeys.SOURCE_REVISION);
        result.remove(TelemetryStorageJsonKeys.SOURCE_PROTOCOL);
        result.remove(ProcessResultMetadataKeys.RUNTIME_ID);
        result.remove(ProcessResultMetadataKeys.SOURCE_GENERATION);
        result.remove(TelemetryStorageJsonKeys.STORE_DEVICE_ID);
        result.remove(TelemetryStorageJsonKeys.SOURCE_EVENT_TS);
        result.remove(TelemetryStorageJsonKeys.REQUIRE_STORE_CONFIRMATION);
        result.remove(TelemetryStorageJsonKeys.EVENT_TIME_FALLBACK);
        result.remove(TelemetryStorageJsonKeys.SAMPLE_ID);
        result.remove(TelemetryStorageJsonKeys.RECEIVED_AT);
        result.remove(TelemetryStorageJsonKeys.COLLECTION_INTERVAL);
        result.remove(TelemetryStorageJsonKeys.COLLECTION_MODE);
        result.remove(CommonMapKeys.DEVICE_ID);
        result.remove(CommonMapKeys.POINT_ID);
        result.remove(CommonMapKeys.SOURCE);
        result.remove(ProcessResultMetadataKeys.COLLECT_TIME_SOURCE);
        result.remove(TelemetryStorageJsonKeys.COLLECT_TIME);
        Object instance = metadata.get(TelemetryStorageJsonKeys.SOURCE_INCARNATION);
        Object revision = metadata.get(TelemetryStorageJsonKeys.SOURCE_REVISION);
        if (instance instanceof String incarnation && !incarnation.isBlank()
                && (revision instanceof Long || revision instanceof Integer) && ((Number) revision).longValue() > 0
                && protocolType != null && protocolType.equals(metadata.get(TelemetryStorageJsonKeys.SOURCE_PROTOCOL))) {
            result.put(TelemetryStorageJsonKeys.SOURCE_INCARNATION, incarnation);
            result.put(TelemetryStorageJsonKeys.SOURCE_REVISION, revision);
        }
        putIfAbsent(result, CommonMapKeys.DEVICE_ID, firstNonNull(deviceId, point != null ? point.getDeviceId() : null));
        putIfAbsent(result, CommonMapKeys.DEVICE_NAME, firstNonNull(point != null ? point.getDeviceName() : null, metadata.get(CommonMapKeys.DEVICE_NAME)));
        putIfAbsent(result, CommonMapKeys.POINT_ID, point != null ? point.getPointId() : null);
        putIfAbsent(result, TelemetryStorageJsonKeys.PROTOCOL_TYPE, protocolType != null ? protocolType : "UNKNOWN");
        putIfAbsent(result, CommonMapKeys.COLLECTOR_ID, firstNonNull(metadata.get(ProcessResultMetadataKeys.COLLECTOR_ID), additionalConfig(point, CommonMapKeys.COLLECTOR_ID)));
        putIfAbsent(result, CommonMapKeys.BATCH_ID, firstNonNull(metadata.get(ProcessResultMetadataKeys.BATCH_ID), additionalConfig(point, CommonMapKeys.BATCH_ID)));
        putIfAbsent(result, CommonMapKeys.GROUP_ID, firstNonNull(point != null ? point.getGroupId() : null, metadata.get(ProcessResultMetadataKeys.GROUP_ID)));
        putIfAbsent(result, CommonMapKeys.SOURCE, firstNonNull(metadata.get(ProcessResultMetadataKeys.SOURCE), "UNKNOWN"));
        if (metadata.containsKey(TelemetryStorageJsonKeys.SAMPLE_ID)) {
            putIfAbsent(result, TelemetryStorageJsonKeys.COLLECTION_MODE, metadata.get(TelemetryStorageJsonKeys.COLLECTION_MODE));
            putIfAbsent(result, TelemetryStorageJsonKeys.COLLECTION_INTERVAL, metadata.get(TelemetryStorageJsonKeys.COLLECTION_INTERVAL));
        } else {
            putIfAbsent(result, TelemetryStorageJsonKeys.COLLECTION_INTERVAL, resolveCollectionInterval(point));
        }
        putIfAbsent(result, CommonMapKeys.PROCESSING_VERSION, firstNonNull(metadata.get(ProcessResultMetadataKeys.PROCESSING_VERSION), additionalConfig(point, CommonMapKeys.PROCESSING_VERSION)));
        putIfAbsent(result, TelemetryStorageJsonKeys.REPORT_ENABLED, point != null ? point.isReportEnabled() : null);
        putIfAbsent(result, TelemetryStorageJsonKeys.ALARM_ENABLED, point != null && point.getAlarmEnabled() != null ? point.getAlarmEnabled() == 1 : null);
        copyCustomMetadata(result, metadata);
        if (processResult != null && processResult.getProcessorName() != null) {
            putIfAbsent(result, TelemetryStorageJsonKeys.PROCESSOR_NAME, processResult.getProcessorName());
        }
        return result;
    }

    /**
     * 执行当前业务逻辑。
     */
    private Map<String, Object> metadataOf(ProcessResult processResult) {
        if (processResult == null || processResult.getMetadata() == null) {
            return Map.of();
        }
        return processResult.getMetadata();
    }

    /**
     * 执行当前业务逻辑。
     */
    private void copyCustomMetadata(Map<String, Object> target, Map<String, Object> metadata) {
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || INTERNAL_METADATA_KEYS.contains(entry.getKey())) {
                continue;
            }
            target.putIfAbsent(entry.getKey(), entry.getValue());
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private void mergeMap(Map<String, Object> target, Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            target.putIfAbsent(String.valueOf(entry.getKey()), entry.getValue());
        }
    }

    /**
     * 执行当前业务逻辑。
     */
    private Object additionalConfig(DataPoint point, String key) {
        if (point == null || key == null) {
            return null;
        }
        try {
            return point.getAdditionalConfig(key);
        } catch (Exception e) {
            return null;
        }
    }

    /** 补写只使用随样本保存的周期；相同点位在新代次可能已经更换配置。 */
    private Long resolveCollectionInterval(DataPoint point) {
        if (point == null) return null;
        long interval = point.getCurrentCollectionInterval();
        if (interval > 0) return interval;
        Long base = point.getBaseCollectionInterval();
        return base != null && base > 0 ? base : null;
    }

    /**
     * 解析或转换业务数据。
     */
    static Long resolveCollectTime(Map<String, Object> metadata) {
        Object value = metadata.get(ProcessResultMetadataKeys.COLLECT_TIME);
        if (value instanceof Long || value instanceof Integer) {
            long time = ((Number) value).longValue();
            return time > 0 ? time : null;
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                long time = Long.parseLong(text.trim());
                return time > 0 ? time : null;
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
        return null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveProcessedDataType(DataPoint point, Object finalValue) {
        if (finalValue instanceof Double || finalValue instanceof Float) {
            return "double";
        }
        if (finalValue instanceof Number) {
            return "long";
        }
        if (finalValue instanceof Boolean) {
            return "boolean";
        }
        if (finalValue instanceof CharSequence) {
            return "string";
        }
        String dataType = point != null ? point.getDataType() : null;
        return dataType != null ? dataType.toLowerCase(Locale.ROOT) : null;
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveQualityText(ProcessResult processResult) {
        if (processResult == null) {
            return null;
        }
        return QualityEnum.fromCode(processResult.getQuality()).getText();
    }

    /**
     * 执行当前业务逻辑。
     */
    private Object firstNonNull(Object first, Object second) {
        return first != null ? first : second;
    }

    /**
     * 执行当前业务逻辑。
     */
    private void putIfAbsent(Map<String, Object> target, String key, Object value) {
        if (value != null && !target.containsKey(key)) {
            target.put(key, value);
        }
    }

    /**
     * 解析或转换业务数据。
     */
    private String resolveSubTableName(String deviceId) {
        String prefix = sanitizeIdentifier(properties.getSubTablePrefix());
        return prefix + sanitizeIdentifier(deviceId);
    }

    /**
     * 执行当前业务逻辑。
     */
    static String resolveV2Name(String name) {
        return name + V2_SUFFIX;
    }

    private String sanitizeIdentifier(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String value = raw.replaceAll("[^a-zA-Z0-9_]", "_");
        if (!Character.isLetter(value.charAt(0)) && value.charAt(0) != '_') {
            value = "_" + value;
        }
        return value.toLowerCase(Locale.ROOT);
    }

    /**
     * 执行当前业务逻辑。
     */
    private String escapeTag(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    /**
     * 解析或转换业务数据。
     */
    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            // 非 JSON 字符串会污染同点整页的归属校验；交还原失败路径，不落原始对象文本。
            throw new IllegalStateException("历史载荷无法序列化");
        }
    }

    /** 只识别历史副本冻结的归属。补偿解码可能将小代次还原成 Integer，不接受浮点或文本转换。 */
    private StoreSource storeSource(AppendRequest request) {
        if (tracker == null || taskGuard == null) return null;
        var metadata = metadataOf(request.processResult());
        String id = request.deviceId();
        Object runtime = metadata.get(ProcessResultMetadataKeys.RUNTIME_ID);
        Object generation = metadata.get(ProcessResultMetadataKeys.SOURCE_GENERATION);
        if (id == null || id.isBlank() || request.point() == null || !id.equals(request.point().getDeviceId())
                || !id.equals(metadata.get(TelemetryStorageJsonKeys.STORE_DEVICE_ID))
                || !(runtime instanceof String owner) || owner.isBlank()
                || !(generation instanceof Long || generation instanceof Integer)) return null;
        long value = ((Number) generation).longValue();
        return value > 0 ? new StoreSource(owner, id, value) : null;
    }

    /** 写库前才打开原代次的窗口，失败或关闭监控不影响历史写入。 */
    private List<StageObservation> beginStore(Set<StoreSource> sources) {
        if (sources.isEmpty()) return List.of();
        List<StageObservation> observations = new ArrayList<>(sources.size());
        for (StoreSource source : sources) {
            try {
                if (!source.runtimeId().equals(taskGuard.runtimeId())) continue;
                StageObservation observation = tracker.beginStage(source.deviceId(), source.generation(), Stage.STORE);
                if (observation != null) observations.add(observation);
            } catch (RuntimeException unavailable) {
                log.debug("历史写入观测不可用，设备={}", source.deviceId());
            }
        }
        return observations;
    }

    /** 回执不完整时不能分摊成功行，交回原有补偿路径；数据库确认与后续移除队首分别计量。 */
    private void writeConfirmed(Set<StoreSource> sources, int expectedRows, Supplier<TdengineWriteOutcome> write) {
        List<StageObservation> observations = beginStore(sources);
        long start = System.nanoTime();
        boolean confirmed = false;
        TdengineWriteOutcome outcome = null;
        try {
            outcome = write.get();
            if (outcome == null || expectedRows <= 0 || outcome.rows() != expectedRows) {
                throw new TdengineWriteException("TDengine 写入行数未完整确认，预期行数=" + expectedRows,
                        null, outcome);
            }
            confirmed = true;
        } catch (TdengineWriteException failure) {
            outcome = failure.outcome();
            throw failure;
        } finally {
            long elapsed = System.nanoTime() - start;
            for (StageObservation observation : observations) {
                try {
                    observation.finish(confirmed ? Outcome.COMPLETED : Outcome.FAILED, elapsed, -1L);
                } catch (RuntimeException unavailable) {
                    log.debug("历史写入观测结算不可用");
                }
            }
            try {
                if (confirmed) writeMetricRecorder.recordSuccess(outcome);
                else writeMetricRecorder.recordFailure(outcome);
            } catch (RuntimeException unavailable) {
                log.debug("历史写入指标不可用");
            }
        }
    }

    private TdengineTelemetryWriter activeWriter() {
        TdengineWriteMode mode = properties.getWrite().getMode();
        TdengineTelemetryWriter writer = writersByMode.get(mode);
        if (writer == null) {
            throw new IllegalStateException("TDengine 写入模式未装配: " + mode);
        }
        return writer;
    }

    private Map<TdengineWriteMode, TdengineTelemetryWriter> resolveWriters(List<TdengineTelemetryWriter> telemetryWriters) {
        Map<TdengineWriteMode, TdengineTelemetryWriter> result = new EnumMap<>(TdengineWriteMode.class);
        if (telemetryWriters != null) {
            for (TdengineTelemetryWriter writer : telemetryWriters) {
                if (writer != null) {
                    result.put(writer.mode(), writer);
                }
            }
        }
        return Map.copyOf(result);
    }

    public record AppendRequest(String deviceId,
                                String protocolType,
                                DataPoint point,
                                ProcessResult processResult,
                                long eventTs) {
    }

    private record TelemetryPayload(String rawJson, String processedJson, String metadataJson) {
    }
}
