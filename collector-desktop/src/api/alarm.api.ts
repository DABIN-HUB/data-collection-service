import { requestApiData } from "./http";
import type {
  AlarmLifecycleQuery, AlarmLifecycleResponse, AlarmMaintenance, AlarmMaintenanceRequest, AlarmNotifications
} from "@/types/alarm";

export function getAlarmLifecycles(params: AlarmLifecycleQuery = {}): Promise<AlarmLifecycleResponse> {
  return requestApiData<AlarmLifecycleResponse>({ url: "/api/alarms", method: "GET", params });
}

export function getAlarmNotifications(deviceId?: string) {
  return requestApiData<AlarmNotifications>({ url: "/api/alarms/notifications", method: "GET", params: { deviceId } });
}

export function updateAlarmMaintenance(data: AlarmMaintenanceRequest) {
  return requestApiData<AlarmMaintenance>({ url: "/api/alarms/maintenance", method: "POST", data });
}
