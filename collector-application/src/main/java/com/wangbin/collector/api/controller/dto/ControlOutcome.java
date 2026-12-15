package com.wangbin.collector.api.controller.dto;

/** 设备控制业务结果。协议回执不证明现场动作生效，读回一致也仅表示本次观测值相同。 */
public enum ControlOutcome {
    REJECTED, FAILED, UNKNOWN, ACKNOWLEDGED, MATCHED, MISMATCH, READBACK_UNKNOWN, PARTIAL, COMPLETED
}
