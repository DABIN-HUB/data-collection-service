package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.collector.protocol.opc.plc4x.domain.Plc4xOpcUaType;
import com.wangbin.collector.core.collector.protocol.opc.plc4x.util.Plc4xOpcUaAddressParser;
import com.wangbin.collector.core.collector.protocol.opc.ua.util.OpcUaAddressParser;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 数字 NodeId 只递增标识符；命名空间与 PLC4X 类型后缀保持不变。 */
record OpcUaPointAddressPlanner(boolean plc4x) implements PointAddressPlanner {
    /** 不猜测字符串、GUID 或二进制标识符中的数字含义。 */
    private static final Pattern NUMERIC = Pattern.compile(
            "^((?:ns=([0-9]{1,5});)?i=|)([0-9]{1,10})(;[A-Za-z_]+)?$");

    @Override
    public String description() {
        return "仅递增数字 NodeId（如 ns=2;i=100）；不推断字符串节点序号，也不保证服务器存在对应节点";
    }

    @Override
    public Sequence sequence(Point point) {
        Matcher matcher = NUMERIC.matcher(point.address());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("OPC UA 规划要求数字 NodeId");
        }
        Span first = locate(point);
        String prefix = matcher.group(1);
        String suffix = matcher.group(4) == null ? "" : matcher.group(4);
        return new Sequence(1, delta -> {
            long id = first.start() + delta;
            if (id > 0xffff_ffffL) {
                throw new IllegalArgumentException("OPC UA 数字标识符越界");
            }
            return prefix + id + suffix;
        });
    }

    @Override
    public Span locate(Point point) {
        // 驱动对显式节点的优先级不同，冲突时不能仅按显示地址放行。
        if (point.dimensions() != null) {
            for (String alias : new String[]{point.dimensions().nodeId(), point.dimensions().id()}) {
                if (alias != null && !alias.isBlank() && !alias.trim().equals(point.address().trim())) {
                    throw new IllegalArgumentException("节点与地址不一致，请先核对");
                }
            }
        }
        Matcher matcher = NUMERIC.matcher(point.address());
        DataPoint source = new DataPoint();
        source.setAddress(point.address());
        source.setDataType(point.dataType());
        if (plc4x) {
            Plc4xOpcUaAddressParser.parse(source);
        } else {
            OpcUaAddressParser.parse(source);
        }
        if (!matcher.matches()) {
            // 已有非数字节点与本次规划的数字节点是不同的标识符类型。
            if (point.address().matches("(?:ns=[0-9]+;)?[sgb]=.+")) {
                return new Span("非数字:" + point.address(), 0, 1);
            }
            throw new IllegalArgumentException("无法定位 OPC UA 节点");
        }
        int namespace = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        long id = Long.parseLong(matcher.group(3));
        String suffix = matcher.group(4);
        if (namespace > 65535 || id > 0xffff_ffffL || (namespace == 0 && id == 0)
                || (suffix != null && (!plc4x || Plc4xOpcUaType.fromDriverTextOrNull(suffix.substring(1)) == null))) {
            throw new IllegalArgumentException("OPC UA 命名空间、节点编号或类型后缀无效");
        }
        return new Span("ns=" + namespace, id, id + 1);
    }
}
