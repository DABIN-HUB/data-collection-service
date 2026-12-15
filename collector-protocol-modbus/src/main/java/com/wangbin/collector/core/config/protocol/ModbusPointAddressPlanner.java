package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.enums.DataType;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddress;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressMode;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressParser;
import com.wangbin.collector.core.collector.protocol.modbus.domain.RegisterType;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只能生成重解析后仍在同一区域且指向预期物理偏移的地址。 */
final class ModbusPointAddressPlanner implements PointAddressPlanner {
    /** 允许省略区域，显式区域使用采集器已有的数字或名称；数值最多五位。 */
    private static final Pattern ADDRESS = Pattern.compile("^(?:([a-zA-Z_]+|[0134])[:xX])?([0-9]{1,5})$");

    @Override
    public String description() {
        return "保留区域与地址基准，步长按位或寄存器计；例如 4:0、4:1。跨区、回绕和变长字符串不规划";
    }

    @Override
    public Sequence sequence(Point point) {
        Span first = locate(point);
        Matcher matcher = match(point.address());
        String prefix = point.address().substring(0, matcher.start(2));
        String digits = matcher.group(2);
        int start = Integer.parseInt(digits);
        return new Sequence(Math.toIntExact(first.end() - first.start()), delta -> {
            long number = start + delta;
            if (number > 65535) {
                throw new IllegalArgumentException("Modbus 地址越界");
            }
            String next = Long.toString(number);
            String address = prefix + "0".repeat(Math.max(0, digits.length() - next.length())) + next;
            Span parsed = locate(point.at(address));
            if (!parsed.area().equals(first.area()) || parsed.start() != first.start() + delta) {
                throw new IllegalArgumentException("Modbus 跨区域或地址基准变化");
            }
            return address;
        });
    }

    @Override
    public Span locate(Point point) {
        Matcher matcher = match(point.address());
        ModbusAddressMode mode = point.addressMode() == null ? ModbusAddressMode.AUTO_COMPAT
                : ModbusAddressMode.valueOf(point.addressMode().toUpperCase(Locale.ROOT));
        RegisterType configured = ModbusAddressParser.resolveRegisterType(point.registerType());
        ModbusAddress parsed = ModbusAddressParser.parse(point.address(), mode, configured);
        RegisterType area = parsed.getRegisterType();
        int number = Integer.parseInt(matcher.group(2));
        // 兼容解析器会对显式大数取模。规划不得把冲突引用（例如 4:30001）悄悄折回本区。
        if ((configured != null && area != configured)
                || (matcher.group(1) != null && number >= 10000 && number / 10000 != area.getCode())) {
            throw new IllegalArgumentException("Modbus 寄存器区域不一致");
        }
        boolean bits = area == RegisterType.COIL || area == RegisterType.DISCRETE_INPUT;
        DataType type = DataType.valueOf(point.dataType().toUpperCase(Locale.ROOT));
        if (type == DataType.STRING || (bits && type != DataType.BOOLEAN)) {
            throw new IllegalArgumentException("位区域要求 BOOLEAN，字符串长度不能由类型推算");
        }
        int width = bits ? 1 : type.getRegisterCount();
        int end = parsed.getAddress() + width;
        if (end > 65536 || (number != parsed.getAddress() && end > 9999)) {
            throw new IllegalArgumentException("Modbus 寄存器跨度越界");
        }
        return new Span(area.name(), parsed.getAddress(), end);
    }

    private Matcher match(String address) {
        Matcher matcher = ADDRESS.matcher(address);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Modbus 地址格式错误");
        }
        return matcher;
    }
}
