import { beforeEach, describe, expect, expectTypeOf, it, vi } from "vitest";

import type {
  BatchPointWriteResponse,
  DeviceCommandRequest,
  DeviceCommandResponse,
  PointWriteRequest,
  PointWriteResultResponse
} from "@/types/control";

const httpMocks = vi.hoisted(() => ({
  request: vi.fn(),
  requestApiData: vi.fn(),
  requestEnvelope: vi.fn(),
  requestRaw: vi.fn()
}));

vi.mock("./http", async (importOriginal) => ({
  ...await importOriginal<typeof import("./http")>(),
  request: httpMocks.request,
  requestApiData: httpMocks.requestApiData,
  requestEnvelope: httpMocks.requestEnvelope,
  requestRaw: httpMocks.requestRaw
}));

import { executeDeviceCommand, writeDevicePoint, writeDevicePoints } from "./control.api";
import { ApiRequestError } from "./http";

beforeEach(() => {
  httpMocks.request.mockReset();
  httpMocks.requestApiData.mockReset();
  httpMocks.requestEnvelope.mockReset();
  httpMocks.requestRaw.mockReset();
});

describe("control.api", () => {
  it("writeDevicePoint 走 requestEnvelope 并保持单点 value 动态", async () => {
    const confirmation = "confirm-temperature";
    const payload: PointWriteRequest = { value: 42 };
    const response: PointWriteResultResponse = {
      operationId: "op-temperature",
      outcome: "ACKNOWLEDGED",
      pointId: "point-1",
      pointCode: "temp",
      pointName: "温度",
      value: 42,
      success: true
    };
    httpMocks.requestEnvelope.mockResolvedValue({
      code: 200, success: true, machineCode: "CONTROL_ACKNOWLEDGED", data: response
    });

    const result = await writeDevicePoint("device-1", "point-1", payload, confirmation);

    expect(result).toEqual(response);
    expectTypeOf(result).toEqualTypeOf<PointWriteResultResponse>();
    expectTypeOf(result.value).toBeUnknown();
    expect(httpMocks.requestEnvelope).toHaveBeenCalledWith({
      url: "/api/control/device/device-1/point/point-1",
      method: "POST",
      data: { value: 42, confirmation }
    });
    expect(httpMocks.request).not.toHaveBeenCalled();
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
    expect(httpMocks.requestRaw).not.toHaveBeenCalled();
  });

  it("writeDevicePoint 不把非 number 的动态值错误收窄", async () => {
    const confirmation = "confirm-switch";
    const payload: PointWriteRequest = { value: true };
    const response: PointWriteResultResponse = {
      operationId: "op-switch",
      outcome: "ACKNOWLEDGED",
      pointId: "switch",
      pointCode: "switch",
      pointName: "开关",
      value: true,
      success: true
    };
    httpMocks.requestEnvelope.mockResolvedValue({
      code: 200, success: true, machineCode: "CONTROL_ACKNOWLEDGED", data: response
    });

    const result = await writeDevicePoint("device-1", "switch", payload, confirmation);

    expect(result.value).toBe(true);
    expect(httpMocks.requestEnvelope).toHaveBeenCalledWith({
      url: "/api/control/device/device-1/point/switch",
      method: "POST",
      data: { value: true, confirmation }
    });
  });

  it("writeDevicePoints 透传 values 并从部分失败回执保留逐项结果", async () => {
    const confirmation = "confirm-batch";
    const payload: PointWriteRequest = {
      values: {
        pointRefA: 1,
        pointRefB: true
      }
    };
    const response: BatchPointWriteResponse = {
      operationId: "op-batch",
      outcome: "PARTIAL",
      deviceId: "device-1",
      total: 2,
      mapped: 2,
      success: 1,
      fields: {
        pointRefA: {
          outcome: "ACKNOWLEDGED",
          mapped: true,
          success: true,
          pointId: "pointRefA",
          pointCode: "temp",
          value: 1
        },
        pointRefB: {
          outcome: "FAILED",
          mapped: true,
          success: false,
          pointId: "pointRefB",
          pointCode: "switch",
          value: true,
          error: "协议写入返回失败"
        }
      }
    };
    const body = { code: 1004, success: false, machineCode: "CONTROL_PARTIAL", data: response };
    httpMocks.requestEnvelope.mockRejectedValue(new ApiRequestError("批量写入部分失败", {
      httpStatus: 200, code: body.code, machineCode: body.machineCode, body
    }));

    const result = await writeDevicePoints("device-1", payload, confirmation);

    expect(result).toEqual(response);
    expectTypeOf(result).toEqualTypeOf<BatchPointWriteResponse>();
    expectTypeOf(result.fields?.pointRefA.value).toBeUnknown();
    expect(httpMocks.requestEnvelope).toHaveBeenCalledWith({
      url: "/api/control/device/device-1/points",
      method: "POST",
      data: { values: payload.values, confirmation }
    });
    expect(httpMocks.request).not.toHaveBeenCalled();
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
    expect(httpMocks.requestRaw).not.toHaveBeenCalled();
  });

  it("executeDeviceCommand 走 requestEnvelope 并保持 params/result 动态", async () => {
    const confirmation = "confirm-command";
    const payload: DeviceCommandRequest = {
      command: "custom-reset",
      params: {
        mode: "soft",
        delayMs: 500
      }
    };
    const response: DeviceCommandResponse = {
      operationId: "op-command",
      outcome: "COMPLETED",
      deviceId: "device-1",
      command: "custom-reset",
      params: {
        mode: "soft",
        delayMs: 500
      },
      result: {
        accepted: true,
        code: 200
      }
    };
    httpMocks.requestEnvelope.mockResolvedValue({
      code: 200, success: true, machineCode: "CONTROL_COMPLETED", data: response
    });

    const result = await executeDeviceCommand("device-1", payload, confirmation);

    expect(result).toEqual(response);
    expectTypeOf(result).toEqualTypeOf<DeviceCommandResponse>();
    expectTypeOf(result.params).toEqualTypeOf<Record<string, unknown> | undefined>();
    expectTypeOf(result.result).toBeUnknown();
    expect(httpMocks.requestEnvelope).toHaveBeenCalledWith({
      url: "/api/control/device/device-1/command",
      method: "POST",
      data: { ...payload, confirmation }
    });
    expect(httpMocks.request).not.toHaveBeenCalled();
    expect(httpMocks.requestApiData).not.toHaveBeenCalled();
    expect(httpMocks.requestRaw).not.toHaveBeenCalled();
  });
});
