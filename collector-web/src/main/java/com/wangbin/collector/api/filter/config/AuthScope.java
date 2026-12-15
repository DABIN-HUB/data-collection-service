package com.wangbin.collector.api.filter.config;

/**
 * 管理接口权限范围。
 */
public enum AuthScope {
    VIEW,
    DEVICE_CONTROL,
    CONFIG_MANAGE,
    SECURITY_MANAGE,
    EDGE_INGEST,
    CLOUD_OPERATE,
    /** 实际设备单写、批写和协议命令，不由启停权限推导。 */
    DEVICE_WRITE,
    /** 隔离的通信调试和试读，不包含实际写入。 */
    DEVICE_DEBUG,
    /** 受控备份恢复，与普通配置编辑隔离。 */
    CONFIG_RESTORE,
    /** 告警确认，不包含设备操作。 */
    ALARM_ACK,
    /** 受保护审计记录的读取。 */
    AUDIT_VIEW;

    /** 仅旧范围可来自默认授权或弱身份；新增范围默认要求明确授权。 */
    public boolean permitsImplicitGrant() {
        return switch (this) {
            case VIEW, DEVICE_CONTROL, CONFIG_MANAGE, SECURITY_MANAGE, EDGE_INGEST, CLOUD_OPERATE -> true;
            default -> false;
        };
    }
}
