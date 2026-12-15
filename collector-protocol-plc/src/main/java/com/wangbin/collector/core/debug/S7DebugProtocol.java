package com.wangbin.collector.core.debug;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.common.domain.entity.DeviceConnection;
import com.wangbin.collector.common.domain.enums.ProtocolType;
import com.wangbin.collector.core.collector.protocol.s7.util.S7AddressParser;
import com.wangbin.collector.core.collector.protocol.s7.util.S7PlcTypeResolver;
import com.wangbin.collector.core.connection.adapter.S7ConnectionAdapter;
import org.apache.plc4x.java.api.types.PlcResponseCode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 只按解析后的单个标量标签读取，禁止直接传入 PLC4X 连接串。 */
@Component
public final class S7DebugProtocol implements DebugProtocol {
    @Override
    public String protocol() {
        return ProtocolType.SIEMENS_S7.getCode();
    }

    @Override
    public void configure(URI uri, Map<String, String> options, DeviceConnection config) {
        if (!"s7".equals(uri.getScheme()) || !uri.getRawPath().isEmpty()
                || !options.keySet().equals(Set.of("rack", "slot", "controllerType"))) throw new IllegalArgumentException();
        Map<String, Object> ext = new LinkedHashMap<>(options);
        ext.put("rack", Integer.valueOf(options.get("rack")));
        ext.put("slot", Integer.valueOf(options.get("slot")));
        ext.put("ping", false);
        config.setExtJson(ext);
    }

    @Override
    public void validate(DataPoint point, DeviceConnection config) {
        var address = S7AddressParser.parse(point);
        if (!address.isScalar() || !Set.of("driverDataType").containsAll(point.getAdditionalConfig().keySet())
                || S7PlcTypeResolver.INSTANCE.resolveOrNull(point, address) == null) throw new IllegalArgumentException();
    }

    @Override
    public Session session(Target target) {
        return new FactorySession<S7ConnectionAdapter>(target, S7ConnectionAdapter.class) {
            @Override
            public Stage connect() throws Exception {
                open();
                return Stage.SESSION;
            }

            @Override
            public Sample read(DataPoint point) throws Exception {
                var address = S7AddressParser.parse(point);
                var response = target.await(adapter.getClient().readRequestBuilder()
                        .addTagAddress("sample", address.getPlc4xAddress()).build().execute());
                PlcResponseCode code = response.getResponseCode("sample");
                if (code == null) throw new Failure(Reason.PROTOCOL);
                if (code != PlcResponseCode.OK) throw new Failure(switch (code) {
                    case ACCESS_DENIED -> Reason.AUTH;
                    case REMOTE_BUSY -> Reason.BUSY;
                    case NOT_FOUND, INVALID_ADDRESS, INVALID_DATATYPE -> Reason.ADDRESS;
                    case UNSUPPORTED -> Reason.UNSUPPORTED;
                    default -> Reason.PROTOCOL;
                });
                var value = response.getPlcValue("sample");
                if (value == null || value.isNull()) return Sample.response(null);
                if (value.isList()) {
                    if (value.getLength() != 1) throw new Failure(Reason.PROTOCOL);
                    value = value.getIndex(0);
                }
                var type = S7PlcTypeResolver.INSTANCE.resolveRequired(point, address, "未找到对应的协议类型");
                return Sample.response(type.read(value));
            }
        };
    }
}
