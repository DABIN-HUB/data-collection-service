package com.wangbin.collector.core.collector.protocol.modbus.domain;

import java.util.Locale;

/** 供采集与离线规划共用的寄存器区域、引用地址及零基偏移换算。 */
public final class ModbusAddressParser {
    private ModbusAddressParser() {
    }

    private static RegisterType parseRegisterTypeToken(String token) {
        String normalized = token == null ? "" : token.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "0", "COIL" -> RegisterType.COIL;
            case "1", "DISCRETE_INPUT" -> RegisterType.DISCRETE_INPUT;
            case "3", "INPUT_REGISTER" -> RegisterType.INPUT_REGISTER;
            case "4", "HOLDING_REGISTER" -> RegisterType.HOLDING_REGISTER;
            default -> throw new IllegalArgumentException("Unsupported Modbus register type: " + token);
        };
    }

    public static RegisterType resolveRegisterType(Object value) {
        return value == null ? null : parseRegisterTypeToken(value.toString());
    }

    public static ModbusAddress parse(String address, ModbusAddressMode mode, RegisterType configuredType) {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("Modbus address cannot be empty");
        }
        String text = address.trim();
        boolean typed = text.contains("x") || text.contains("X") || text.contains(":");
        if (typed) {
            String[] parts = text.split("[xX:]");
            if (parts.length != 2) throw new IllegalArgumentException("Invalid Modbus address: " + address);
            RegisterType type = parseRegisterTypeToken(parts[0]);
            int value = parseAddressNumber(parts[1], address);
            // 0x00001 的前导零也属于五位引用地址，不能按整数 1 当作原始偏移。
            boolean reference = parts[1].length() == 5
                    && parts[1].charAt(0) == parts[0].charAt(0)
                    && Character.isDigit(parts[1].charAt(0));
            int offset = reference || value >= 10000 ? value % 10000 - 1 : value;
            return new ModbusAddress(type, validateOffset(offset, address));
        }
        int value = parseAddressNumber(text, address);
        if (mode == ModbusAddressMode.RAW_OFFSET || (mode == ModbusAddressMode.AUTO_COMPAT && value < 10000)) {
            RegisterType type = configuredType != null ? configuredType : RegisterType.HOLDING_REGISTER;
            return new ModbusAddress(type, validateOffset(value, address));
        }
        return parseReferenceAddress(value, address);
    }

    private static int parseAddressNumber(String value, String address) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Invalid Modbus address: " + address);
        }
    }

    private static int validateOffset(int offset, String address) {
        if (offset < 0 || offset > 65535) {
            throw new IllegalArgumentException("Modbus address out of range: " + address);
        }
        return offset;
    }

    private static ModbusAddress parseReferenceAddress(int reference, String address) {
        RegisterType type = parseRegisterTypeToken(String.valueOf(reference / 10000));
        return new ModbusAddress(type, validateOffset(reference % 10000 - 1, address));
    }
}
