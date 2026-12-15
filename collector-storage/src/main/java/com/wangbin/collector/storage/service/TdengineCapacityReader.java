package com.wangbin.collector.storage.service;

import com.wangbin.collector.storage.config.TdengineProperties;
import com.wangbin.collector.storage.repository.DiagnosticCapacityMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Pattern;

/** 独立于读写服务和建表流程。库级 KEEP 不是表级实际覆盖期，更不是节点磁盘额度。 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "telemetry.tdengine", name = "enabled", havingValue = "true")
public final class TdengineCapacityReader {
    /** 只接受历史服务无需替换或添加字符即可使用的库标识；不猜测空值和歧义名称。 */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,63}");
    /** 仅放行单值或分层时长；保留单位和层次原貌，不擅自换算无单位值。 */
    private static final Pattern KEEP = Pattern.compile("(?i)[1-9][0-9]{0,9}[mhd]?(?: *, *[1-9][0-9]{0,9}[mhd]?){0,2}");
    private final TdengineProperties properties;
    private final ObjectProvider<DiagnosticCapacityMapper> mappers;

    public enum State { CONFIRMED, NO_MAPPER, INVALID_TARGET, NOT_VISIBLE, UNRECOGNIZED }
    public record Observation(State state, String keep) { }

    /** 只允许已配置的历史目标。权限和连接异常交由有时限的诊断调用方分类，绝不回显异常。 */
    public Observation observe() {
        String configured = properties.getDatabase();
        if (!properties.isEnabled() || configured == null || !IDENTIFIER.matcher(configured).matches()) {
            return new Observation(State.INVALID_TARGET, null);
        }
        String database = configured.toLowerCase(Locale.ROOT);
        if (!database.equals(configured.toLowerCase(Locale.getDefault()))) {
            return new Observation(State.INVALID_TARGET, null);
        }
        var mapper = mappers.getIfUnique();
        if (mapper == null) return new Observation(State.NO_MAPPER, null);
        var rows = mapper.readPolicy(database);
        if (rows == null || rows.isEmpty()) return new Observation(State.NOT_VISIBLE, null);
        if (rows.size() != 1 || rows.get(0) == null || !database.equals(rows.get(0).name())) {
            return new Observation(State.INVALID_TARGET, null);
        }
        String keep = rows.get(0).retention();
        if (keep == null || keep.length() > 64 || !KEEP.matcher(keep.trim()).matches()) {
            return new Observation(State.UNRECOGNIZED, null);
        }
        return new Observation(State.CONFIRMED, keep.trim());
    }
}
