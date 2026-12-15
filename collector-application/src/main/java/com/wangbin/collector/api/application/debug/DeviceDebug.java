package com.wangbin.collector.api.application.debug;

import com.wangbin.collector.core.debug.DebugProtocol.Quality;
import com.wangbin.collector.core.debug.DebugProtocol.Source;
import com.wangbin.collector.core.debug.DebugProtocol.Stage;

import java.util.List;
import java.util.Map;

/** 隔离调试契约。无自由报文、凭据、写值、回调地址或由客户端指定的超时。 */
public final class DeviceDebug {
    private DeviceDebug() { }

    public enum Action { CHECK, CONNECT, BROWSE, READ }
    public enum State { VALIDATED, QUEUED, CONNECTING, READING, CLOSING, COMPLETE, PARTIAL, FAILED, CANCELLED, TIMEOUT }
    public enum Status { PENDING, SUCCESS, READ_FAILED, CONVERSION_FAILED, UNEVALUATED, TIMEOUT, NOT_EXECUTED, CANCELLED }
    public enum Cleanup { NOT_OPENED, PENDING, CLOSE_RETURNED, UNCONFIRMED }

    public record Point(String pointId, String address, String dataType, String readWrite, Integer unitId,
                        String unit, Double scalingFactor, Double offset, Integer precision, Map<String, String> options) {
        public Point {
            options = options == null ? Map.of() : Map.copyOf(options);
        }
    }

    public record Request(String deviceId, String draftId, String protocol, String endpoint,
                          Map<String, String> options, Action action, boolean confirmed,
                          String browseRoot, List<Point> points) {
        public Request {
            options = options == null ? Map.of() : Map.copyOf(options);
            points = List.copyOf(points);
        }
    }

    public record Ticket(String taskId, String deviceId, String draftId) { }

    public record Row(String pointId, Status status, String reason, String raw, String engineering,
                      Quality quality, Source source, Long receivedAt, Long sourceAt, long elapsedMs) { }

    /** 仅投影本次实际浏览到并且通过协议校验的授权点，不携带连接参数或写入权限。 */
    public record BrowsePoint(String pointId, String address, String dataType, Map<String, String> options) {
        public BrowsePoint {
            options = Map.copyOf(options);
        }
    }

    public record Snapshot(Ticket ticket, Action action, State state, Stage evidence, String message,
                           int completed, int total, long elapsedMs, Cleanup cleanup,
                           List<Row> rows, List<String> nodes, List<BrowsePoint> browsePoints) { }

    /** 仅接受本模块内的固定提示。 */
    public static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }
}
