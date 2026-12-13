package com.wangbin.collector.core.collector.protocol.mc.codec;

/** MC 读取虽成功，但返回的数据段不足以覆盖请求的单元数。 */
public class McPayloadLengthException extends IllegalArgumentException {

    public McPayloadLengthException(String context, int expected, int actual) {
        super("MC " + context + " payload is shorter than expected: expected="
                + expected + ", actual=" + actual);
    }
}
