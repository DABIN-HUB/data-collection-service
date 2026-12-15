package com.wangbin.collector.core.collector.protocol.modbus;

import com.wangbin.collector.common.constant.ProtocolConstant;
import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.enums.DataType;
import com.wangbin.collector.common.enums.Parity;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddress;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressMode;
import com.wangbin.collector.core.collector.protocol.modbus.domain.ModbusAddressParser;
import com.wangbin.collector.core.collector.protocol.modbus.domain.RegisterType;
import com.wangbin.collector.core.collector.protocol.modbus.utils.ModbusUtils;
import com.wangbin.collector.core.connection.adapter.Plc4xModbusTcpConnectionAdapter;
import com.wangbin.collector.core.debug.DebugProtocol;
import org.apache.plc4x.java.api.types.PlcResponseCode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 复用正式 PLC4X 标签、响应提取与字节序；不合并非授权寄存器。 */
@Component
public final class ModbusDebugProtocol implements DebugProtocol {
    @Override
    public String protocol() {
        return ProtocolConstant.PROTOCOL_MODBUS_TCP;
    }

    @Override
    public void configure(URI uri, Map<String, String> options, DeviceConnection config) {
        if (!"modbus-tcp".equals(uri.getScheme()) || !uri.getRawPath().isEmpty()
                || !options.keySet().equals(Set.of("slaveId", "addressMode", "byteOrder"))
                || !Set.of("BIG_ENDIAN", "LITTLE_ENDIAN").contains(options.get("byteOrder"))) {
            throw new IllegalArgumentException();
        }
        int unit = Integer.parseInt(options.get("slaveId"));
        if (unit < 1 || unit > 247) throw new IllegalArgumentException();
        ModbusAddressMode.valueOf(options.get("addressMode"));
        Map<String, Object> ext = new LinkedHashMap<>(options);
        ext.put("slaveId", unit);
        config.setExtJson(ext);
    }

    private static ModbusAddress resolve(DataPoint point, DeviceConnection config) {
        String mode = point.getAdditionalConfig("addressMode", config.getString("addressMode", null));
        return ModbusAddressParser.parse(point.getAddress(), ModbusAddressMode.valueOf(mode),
                ModbusAddressParser.resolveRegisterType(point.getAdditionalConfig("registerType")));
    }

    @Override
    public void validate(DataPoint point, DeviceConnection config) {
        ModbusAddress address = resolve(point, config);
        DataType type = DataType.valueOf(point.getDataType());
        boolean bit = address.getRegisterType() == RegisterType.COIL || address.getRegisterType() == RegisterType.DISCRETE_INPUT;
        if (!Set.of("addressMode", "registerType").containsAll(point.getAdditionalConfig().keySet())
                || point.getUnitId() != null && !point.getUnitId().equals(config.getInt("slaveId", null))
                || address.getAddress() < 0 || address.getAddress() > 65536 - type.getRegisterCount()
                || bit != (type == DataType.BOOLEAN) || type == DataType.STRING) throw new IllegalArgumentException();
    }

    @Override
    public Session session(Target target) {
        return new FactorySession<Plc4xModbusTcpConnectionAdapter>(target, Plc4xModbusTcpConnectionAdapter.class) {
            @Override
            public Stage connect() throws Exception {
                open();
                return Stage.TRANSPORT_ONLY;
            }

            @Override
            public Sample read(DataPoint point) throws Exception {
                DeviceConnection config = target.connection();
                ModbusAddress address = resolve(point, config);
                int count = DataType.valueOf(point.getDataType()).getRegisterCount();
                String tag = Plc4xModbusTagBuilder.build(address.getRegisterType(), address.getAddress(), count,
                        config.getInt("slaveId", null));
                var response = target.await(adapter.getClient().readRequestBuilder()
                        .addTagAddress("sample", tag).build().execute());
                PlcResponseCode code = response.getResponseCode("sample");
                if (code == null) throw new Failure(Reason.PROTOCOL);
                if (code != PlcResponseCode.OK) throw new Failure(switch (code) {
                    case ACCESS_DENIED -> Reason.AUTH;
                    case REMOTE_BUSY -> Reason.BUSY;
                    case NOT_FOUND, INVALID_ADDRESS, INVALID_DATATYPE -> Reason.ADDRESS;
                    case UNSUPPORTED -> Reason.UNSUPPORTED;
                    default -> Reason.PROTOCOL;
                });
                return switch (address.getRegisterType()) {
                    case COIL, DISCRETE_INPUT -> Sample.response(ModbusUtils.parseCoilValue(
                            Plc4xModbusValueExtractor.coilBytes(response, "sample", 1, Parity.none), 0, Parity.none));
                    case HOLDING_REGISTER, INPUT_REGISTER -> {
                        byte[] raw = Plc4xModbusValueExtractor.registerBytes(response, "sample", count);
                        if (raw.length != count * 2) throw new Failure(Reason.PROTOCOL);
                        yield Sample.response(ModbusUtils.parseRegisterValue(raw, point.getDataType(),
                                ModbusUtils.parseByteOrder(config.getString("byteOrder", null))));
                    }
                };
            }
        };
    }
}
