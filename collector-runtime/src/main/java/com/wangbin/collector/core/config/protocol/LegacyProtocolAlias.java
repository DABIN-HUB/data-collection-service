package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.domain.enums.ProtocolType;

/**
 * 描述符 Provider 与无容器校验入口共用的历史配置拼写。仅 Provider 注册后才对外提供协议；
 * 此处不声明连接类型、默认值或能力，也不作为注册表查询失败时的后备索引。
 */
public enum LegacyProtocolAlias {
    /** 旧 MQTT 安全连接名称，仍由 MQTT Provider 应用安全默认值。 */
    MQTT_SSL(ProtocolType.MQTT_SSL.getCode(), ProtocolType.MQTT.getCode()),
    /** 旧 OPC UA 默认协议名称，不等同于 Milo 独立协议编码。 */
    OPCUA("OPCUA", ProtocolType.OPC_UA.getCode()),
    /** 旧 Milo 独立协议名称。 */
    OPCUA_MILO("OPCUA_MILO", "OPC_UA_MILO"),
    /** 旧 PLC4X 独立协议名称。 */
    OPCUA_PLC4X("OPCUA_PLC4X", ProtocolType.OPC_UA_PLC4X.getCode());

    private final String alias;
    private final String primaryCode;

    LegacyProtocolAlias(String alias, String primaryCode) {
        this.alias = alias;
        this.primaryCode = primaryCode;
    }

    public String alias() {
        return alias;
    }

    public String primaryCode() {
        return primaryCode;
    }
}
