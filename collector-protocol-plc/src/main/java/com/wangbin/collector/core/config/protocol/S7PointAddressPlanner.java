package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.collector.protocol.s7.plan.S7ReadPlan;
import com.wangbin.collector.core.collector.protocol.s7.plan.S7ReadPlanBuilder;
import com.wangbin.collector.core.collector.protocol.s7.plan.S7ReadPlanItem;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 以真实读计划的类型宽度、字节与位坐标为准，原始语法只用于保留显示格式。 */
final class S7PointAddressPlanner implements PointAddressPlanner {
    /** 与正式读计划的原生类型字段一致，不能按平台转换后的宽度判断占用。 */
    private static final String DRIVER_TYPE = "driverDataType";
    /** 只对 DB 和 I/Q/M 的已解析位置进行格式化，不递增 DB 编号、类型或数组长度。 */
    private static final Pattern LOCATION = Pattern.compile(
            "^(%?(?:DB[0-9]+(?:[.:]DB[XBWD]|:)|[IQM][BWD]?))[0-9]+(?:\\.[0-9]+)?(:.+)?$",
            Pattern.CASE_INSENSITIVE);
    /** 离线只规划前 64 KiB；实际设备或具体数据块的上限可能更小。 */
    private static final long LIMIT_BITS = 65536L * 8;

    @Override
    public String description() {
        return "DB、I/Q/M 区前 64 KiB；BOOL 步长按位并自动进位，其余按读计划字节宽度。仅规划标量";
    }

    @Override
    public Sequence sequence(Point point) {
        Span first = span(point, true);
        Matcher matcher = LOCATION.matcher(point.address());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("S7 地址不适合递增");
        }
        String prefix = matcher.group(1);
        String suffix = matcher.group(2) == null ? "" : matcher.group(2);
        long bits = first.end() - first.start();
        boolean bit = bits == 1;
        return new Sequence(bit ? 1 : Math.toIntExact(bits / 8), delta -> {
            long start = first.start() + delta * (bit ? 1 : 8);
            if (start + bits > LIMIT_BITS) {
                throw new IllegalArgumentException("S7 地址跨度越界");
            }
            return prefix + (start / 8) + (bit ? "." + (start % 8) : "") + suffix;
        });
    }

    @Override
    public Span locate(Point point) {
        return span(point, false);
    }

    private Span span(Point point, boolean generating) {
        DataPoint source = new DataPoint();
        source.setAddress(point.address());
        source.setDataType(point.dataType());
        Map<String, Object> fields = new HashMap<>();
        if (point.driverDataType() != null) fields.put(DRIVER_TYPE, point.driverDataType());
        Dimensions dimensions = point.dimensions();
        if (dimensions != null) {
            // 与正式读计划共享长度上限、别名冲突和内联类型校验，不把数组误当作单元素。
            addDimension(fields, "stringLength", dimensions.stringLength());
            addDimension(fields, "s7StringLength", dimensions.s7StringLength());
            addDimension(fields, "arraySize", dimensions.arraySize());
            addDimension(fields, "s7ArraySize", dimensions.s7ArraySize());
        }
        source.setAdditionalConfig(fields);
        // 构建器内部调用 S7AddressParser，复用类型冲突、位偏移和字符串长度校验。
        S7ReadPlan plan = new S7ReadPlanBuilder().build(List.of(source), 1).get(0);
        S7ReadPlanItem item = plan.getItems().get(0);
        if (!LOCATION.matcher(point.address()).matches() || (generating && !item.getAddress().isScalar())
                || (plan.getDbNumber() != null && plan.getDbNumber() > 65535)) {
            throw new IllegalArgumentException("仅支持 DB 或 I/Q/M 的有效标量位置");
        }
        long start = item.getByteOffset() * 8L + item.getBitOffset();
        boolean bit = "BOOL".equals(item.getAddress().getBasePlcType());
        if (bit && !item.getAddress().isScalar()) {
            throw new IllegalArgumentException("无法安全判断 BOOL 数组的位跨度，请分开规划");
        }
        long width = bit ? 1L : item.getByteLength() * 8L;
        if (start < 0 || start + width > LIMIT_BITS) {
            throw new IllegalArgumentException("S7 地址跨度越界");
        }
        return new Span(plan.getSegmentKey(), start, start + width);
    }

    private static void addDimension(Map<String, Object> fields, String key, String value) {
        if (value == null) return;
        if (value.length() > 16 || value.isBlank()) {
            throw new IllegalArgumentException("S7 长度参数无效");
        }
        fields.put(key, value);
    }
}
