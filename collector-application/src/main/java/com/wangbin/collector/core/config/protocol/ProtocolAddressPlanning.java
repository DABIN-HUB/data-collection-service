package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.core.config.protocol.PointAddressPlanner.Point;
import com.wangbin.collector.core.config.protocol.PointAddressPlanner.Sequence;
import com.wangbin.collector.core.config.protocol.PointAddressPlanner.Span;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 无状态的草稿地址预览；既不读取设备配置，也不追加点位或执行采集。 */
public final class ProtocolAddressPlanning {
    /** 与批量生成入口的单次上限一致。 */
    private static final int MAX_COUNT = 1000;
    /** 限定一次冲突检查的草稿大小，超过时拒绝而不是截断。 */
    private static final int MAX_EXISTING = 10000;
    /** 约束地址和模板长度，避免展开产生无界输出。 */
    private static final int MAX_ADDRESS_LENGTH = 512;

    private ProtocolAddressPlanning() {
    }

    /** 数量与步长须为正整数；未指定步长时按起点跨度递增。编码列表可选，提供时须逐行对应。 */
    public record Request(String address, String dataType, BigDecimal count, BigDecimal step,
                          List<Point> existing, List<String> pointCodes, String selector,
                          String addressMode, String registerType) {
    }

    /** 有冲突的预览仅用于定位，调用方必须阻止追加。 */
    public record Result(List<String> addresses, int recommendedStep, List<String> conflicts) {
    }

    static Result preview(ProtocolDescriptor descriptor, Request input) {
        PointAddressPlanner planner = descriptor.addressPlanner();
        if (planner == null) {
            throw new IllegalArgumentException("当前协议未提供地址规划能力，请逐点填写");
        }
        if (input == null || input.existing() == null || input.existing().size() > MAX_EXISTING) {
            throw new IllegalArgumentException("请提供完整的已有点位列表，最多 " + MAX_EXISTING + " 行");
        }
        int count = positive(input.count(), MAX_COUNT, "生成数量");
        if (input.pointCodes() != null && input.pointCodes().size() != count) {
            throw new IllegalArgumentException("待生成编码数量与生成数量不一致");
        }
        Point start = new Point(input.address(), input.dataType(), null, input.selector(),
                input.addressMode(), input.registerType());
        validate(descriptor, start, "起点");
        Sequence sequence;
        try {
            sequence = planner.sequence(start);
        } catch (IllegalArgumentException | ArithmeticException failure) {
            throw new IllegalArgumentException("起点地址、类型、范围或模板不符合协议规划规则", failure);
        }
        int step = input.step() == null ? sequence.recommendedStep()
                : positive(input.step(), Integer.MAX_VALUE, "步长");
        Occupancy occupied = new Occupancy();
        for (int i = 0; i < input.existing().size(); i++) {
            Point point = input.existing().get(i);
            String row = "已有第 " + (i + 1) + " 行";
            validate(descriptor, point, row);
            if (point.addressMode() == null && input.addressMode() != null) {
                point = new Point(point.address(), point.dataType(), point.pointCode(), point.selector(),
                        input.addressMode(), point.registerType(), point.driverDataType(), point.dimensions());
            }
            occupied.record(locate(planner, point, row), point.pointCode(), row, null);
        }
        List<String> addresses = new ArrayList<>(count);
        List<String> conflicts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String row = "生成第 " + (i + 1) + " 行";
            String address;
            try {
                address = sequence.addressAt().apply((long) i * step);
            } catch (IllegalArgumentException | ArithmeticException failure) {
                throw new IllegalArgumentException(row + "地址越界、跨区或无法递增", failure);
            }
            String code = input.pointCodes() == null ? null : input.pointCodes().get(i);
            if (input.pointCodes() != null && (code == null || code.isBlank() || code.length() > 128)) {
                throw new IllegalArgumentException(row + "点位编码为空或过长");
            }
            Point candidate = start.at(address);
            validate(descriptor, candidate, row);
            occupied.record(locate(planner, candidate, row), code, row, conflicts);
            addresses.add(address);
        }
        return new Result(List.copyOf(addresses), sequence.recommendedStep(), List.copyOf(conflicts));
    }

    private static int positive(BigDecimal number, int maximum, String field) {
        if (number == null || number.signum() <= 0 || number.compareTo(BigDecimal.valueOf(maximum)) > 0
                || number.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException(field + "必须是 1 至 " + maximum + " 的整数");
        }
        return number.intValueExact();
    }

    private static void validate(ProtocolDescriptor descriptor, Point point, String row) {
        if (point == null || point.address() == null || point.address().isBlank()
                || point.address().length() > MAX_ADDRESS_LENGTH
                || point.address().chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(row + "地址缺失、过长或含控制字符");
        }
        if (point.dataType() == null || point.dataType().isBlank() || point.dataType().length() > 64
                || (descriptor.dataTypes().stream().noneMatch(point.dataType()::equalsIgnoreCase)
                && descriptor.driverDataTypes().stream().noneMatch(point.dataType()::equalsIgnoreCase))) {
            throw new IllegalArgumentException(row + "数据类型不在协议声明范围内");
        }
        if (tooLong(point.pointCode(), 128) || tooLong(point.selector(), 128)
                || tooLong(point.addressMode(), 32) || tooLong(point.registerType(), 32) || tooLong(point.driverDataType(), 64)) {
            throw new IllegalArgumentException(row + "编码或协议选项过长");
        }
    }

    private static boolean tooLong(String value, int limit) {
        return value != null && value.length() > limit;
    }

    private static Span locate(PointAddressPlanner planner, Point point, String row) {
        try {
            return planner.locate(point);
        } catch (IllegalArgumentException | ArithmeticException failure) {
            // 不向客户端回显原始解析异常，地址可能来自用户的连接或模板配置。
            throw new IllegalArgumentException(row + "地址、类型或跨度无效，无法安全判断冲突", failure);
        }
    }

    /** 分区记录占用，既有点之间不互相告警；每个候选最多报告一处地址和一处编码冲突。 */
    private static final class Occupancy {
        private final Map<String, List<Occupied>> byArea = new HashMap<>();
        private final Map<String, String> codes = new HashMap<>();

        private void record(Span span, String code, String row, List<String> conflicts) {
            List<Occupied> area = byArea.computeIfAbsent(span.area(), key -> new ArrayList<>());
            if (conflicts != null) {
                for (Occupied previous : area) {
                    if (span.overlaps(previous.span())) {
                        conflicts.add(row + "与" + previous.row() + "地址重叠");
                        break;
                    }
                }
            }
            area.add(new Occupied(span, row));
            if (code != null && !code.isBlank()) {
                String previous = codes.putIfAbsent(code.trim().toUpperCase(Locale.ROOT), row);
                if (previous != null && conflicts != null) {
                    conflicts.add(row + "与" + previous + "点位编码重复");
                }
            }
        }
    }

    private record Occupied(Span span, String row) {
    }
}
