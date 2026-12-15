package com.wangbin.collector.core.config.protocol;

import java.util.function.LongFunction;

/**
 * 协议提供的纯地址运算，不接触连接、采集器实例、配置库或编辑器草稿。
 * 占用区间采用半开区间；同一区域必须统一单位，例如 S7 的字节和位都换算成位。
 */
public interface PointAddressPlanner {
    String description();

    /** 将起点转换为按协议步长单位递增的序列，格式或范围不可确认时拒绝。 */
    Sequence sequence(Point point);

    /** 既有地址与规划结果均通过实际解析路径定位，禁止仅比较原始字符串。 */
    Span locate(Point point);

    /** 仅传入解析跨度必需的长度及寻址参数；保留别名交由协议解析器检查冲突。 */
    record Dimensions(String stringLength, String s7StringLength, String arraySize, String s7ArraySize,
                      String topic, String nodeId, String id) {
    }

    record Point(String address, String dataType, String pointCode, String selector,
                 String addressMode, String registerType, String driverDataType, Dimensions dimensions) {
        public Point(String address, String dataType, String pointCode, String selector,
                     String addressMode, String registerType) {
            this(address, dataType, pointCode, selector, addressMode, registerType, null, null);
        }

        public Point at(String value) {
            return new Point(value, dataType, pointCode, selector, addressMode, registerType, driverDataType, dimensions);
        }
    }

    record Sequence(int recommendedStep, LongFunction<String> addressAt) {
    }

    record Span(String area, long start, long end, String selector) {
        public Span(String area, long start, long end) {
            this(area, start, end, null);
        }

        public boolean overlaps(Span other) {
            if (!area.equals(other.area) || start >= other.end || end <= other.start) {
                return false;
            }
            // 只有协议确认了两个不同的显式解析键，才允许在同一位置复用消息。
            return selector == null || other.selector == null || selector.equals(other.selector);
        }
    }
}
