import axios, { AxiosHeaders, type AxiosRequestConfig } from "axios";

import type { ApiResult } from "@/types/api";

export const DEFAULT_SERVER_URL = "http://127.0.0.1:9090/collector";

let currentServerUrl = DEFAULT_SERVER_URL;
let currentToken = "";
let transportEpoch = 0;
const denialListeners = new Set<(status: number) => void>();

/** Web 和桌面代理共用失权通知；不向订阅方传递请求、令牌或响应正文。 */
export function onAccessDenied(listener: (status: number) => void): () => void {
  denialListeners.add(listener);
  return () => { denialListeners.delete(listener); };
}

export function isDesktopRuntime(): boolean {
  return typeof window !== "undefined" && typeof window.collectorDesktop?.request === "function";
}

export class ApiRequestError extends Error {
  httpStatus?: number;
  code?: number;
  machineCode?: string;
  requestId?: string;
  body?: unknown;

  constructor(message: string, options: { httpStatus?: number; code?: number; machineCode?: string; requestId?: string; body?: unknown } = {}) {
    super(message);
    this.name = "ApiRequestError";
    this.httpStatus = options.httpStatus;
    this.code = options.code;
    this.machineCode = options.machineCode;
    this.requestId = options.requestId;
    this.body = options.body;
  }
}

export interface ConnectionTestResult {
  healthOk: boolean;
  authOk: boolean;
  message: string;
}

export type ResponseMode = "apiData" | "raw" | "envelope";

export interface RequestOptions {
  responseMode?: ResponseMode;
}

export function normalizeServerUrl(serverUrl: string): string {
  const trimmed = serverUrl.trim().replace(/\/+$/, "");
  if (!trimmed) {
    return DEFAULT_SERVER_URL;
  }
  try {
    const parsed = new URL(trimmed);
    if (parsed.port === "9090" && (parsed.pathname === "" || parsed.pathname === "/")) {
      parsed.pathname = "/collector";
      return parsed.toString().replace(/\/+$/, "");
    }
  } catch {
    return trimmed;
  }
  return trimmed;
}

export function resolveBrowserServerUrl(locationValue?: string | Pick<Location, "origin" | "pathname" | "protocol">): string {
  const locationLike = locationValue || (typeof window !== "undefined" ? window.location : undefined);
  if (!locationLike) {
    return DEFAULT_SERVER_URL;
  }
  try {
    const parsed = typeof locationLike === "string"
      ? new URL(locationLike)
      : new URL(`${locationLike.origin}${locationLike.pathname}`);
    if (!["http:", "https:"].includes(parsed.protocol)) {
      return DEFAULT_SERVER_URL;
    }
    const marker = "/desktop";
    const markerIndex = parsed.pathname.indexOf(marker);
    if (markerIndex < 0) {
      return DEFAULT_SERVER_URL;
    }
    const nextChar = parsed.pathname[markerIndex + marker.length] || "/";
    if (nextChar !== "/") {
      return DEFAULT_SERVER_URL;
    }
    const contextPath = parsed.pathname.slice(0, markerIndex).replace(/\/+$/, "");
    return `${parsed.origin}${contextPath}`;
  } catch {
    return DEFAULT_SERVER_URL;
  }
}

export function configureHttp(config: { serverUrl?: string; token?: string }): void {
  // 桌面凭据只在主进程保存，即使传入的 token 始终为空也必须换代。
  transportEpoch += 1;
  if (config.serverUrl !== undefined) {
    currentServerUrl = normalizeServerUrl(config.serverUrl);
  }
  if (config.token !== undefined) {
    currentToken = config.token.trim();
  }
}

export function getHttpConfig(): { serverUrl: string; token: string } {
  return {
    serverUrl: currentServerUrl,
    token: currentToken
  };
}

const client = axios.create({
  timeout: 8000
});

export async function request<T>(config: AxiosRequestConfig, options: RequestOptions = {}): Promise<T> {
  const responseMode = options.responseMode ?? "apiData";
  const epoch = transportEpoch;
  const desktopProxy = resolveDesktopProxy();
  try {
    return desktopProxy
      ? await requestThroughDesktopProxy<T>(desktopProxy, config, responseMode)
      : await requestThroughBrowser<T>(config, responseMode);
  } catch (error) {
    if (epoch === transportEpoch && error instanceof ApiRequestError) {
      const status = error.httpStatus === 401 || error.httpStatus === 403 ? error.httpStatus : error.code;
      if (status === 401 || status === 403) denialListeners.forEach(listener => listener(status));
    }
    throw error;
  }
}

async function requestThroughBrowser<T>(config: AxiosRequestConfig, responseMode: ResponseMode): Promise<T> {
  // 在调用栈内同时捕获服务和凭据，避免异步拦截器把旧操作交给新会话。
  const headers = new AxiosHeaders(config.headers as Record<string, string> | undefined);
  if (currentToken) headers.set("x-collector-token", currentToken);
  try {
    const response = await client.request<unknown>({ ...config, baseURL: currentServerUrl, headers });
    return unwrapApiResponse<T>(response.data, responseMode);
  } catch (error) {
    if (axios.isAxiosError(error)) {
      const httpStatus = error.response?.status;
      if (error.response?.data) {
        return unwrapApiResponse<T>(error.response.data, responseMode, httpStatus);
      }
      throw new ApiRequestError(resolveNetworkMessage(error.message), { httpStatus });
    }
    throw error;
  }
}

export function requestApiData<T>(config: AxiosRequestConfig): Promise<T> {
  return request<T>(config, { responseMode: "apiData" });
}

export function requestRaw<T>(config: AxiosRequestConfig): Promise<T> {
  return request<T>(config, { responseMode: "raw" });
}

export function requestEnvelope<T>(config: AxiosRequestConfig): Promise<ApiResult<T>> {
  return request<ApiResult<T>>(config, { responseMode: "envelope" });
}

async function requestThroughDesktopProxy<T>(desktopProxy: NonNullable<Window["collectorDesktop"]>["request"], config: AxiosRequestConfig, responseMode: ResponseMode): Promise<T> {
  try {
    const response = await desktopProxy({
      url: String(config.url || ""),
      method: String(config.method || "GET").toUpperCase(),
      params: normalizeProxyParams(config.params),
      data: config.data,
      headers: normalizeProxyRequestHeaders(config.headers),
      timeoutMs: typeof config.timeout === "number" ? config.timeout : Number(client.defaults.timeout) || undefined
    });
    return unwrapProxyResponse<T>(response.body, response.status, responseMode);
  } catch (error) {
    if (error instanceof ApiRequestError) {
      throw error;
    }
    throw new ApiRequestError(resolveNetworkMessage(error instanceof Error ? error.message : String(error || "")));
  }
}

function unwrapProxyResponse<T>(body: unknown, httpStatus: number, responseMode: ResponseMode): T {
  const data = unwrapApiResponse<T>(body, responseMode, httpStatus);
  if (httpStatus < 200 || httpStatus >= 300) {
    throw new ApiRequestError(resolveHttpErrorMessage(body, httpStatus), { httpStatus, body });
  }
  return data;
}

function resolveHttpErrorMessage(body: unknown, httpStatus: number): string {
  if (body && typeof body === "object" && "message" in body) {
    return localizeApiMessage(String((body as { message?: unknown }).message || ""), httpStatus);
  }
  return `HTTP ${httpStatus}`;
}

function resolveDesktopProxy(): NonNullable<Window["collectorDesktop"]>["request"] | null {
  return isDesktopRuntime() ? window.collectorDesktop?.request || null : null;
}

function normalizeProxyParams(params: unknown): Record<string, unknown> | undefined {
  if (!params || typeof params !== "object" || Array.isArray(params)) {
    return undefined;
  }
  return params as Record<string, unknown>;
}

function normalizeProxyRequestHeaders(headers: AxiosRequestConfig["headers"]): Record<string, string> {
  const normalized = AxiosHeaders.from(headers as Record<string, string> | undefined).toJSON();
  return Object.fromEntries(Object.entries(normalized).map(([key, value]) => [key, String(value)]));
}

export function unwrapApiResponse<T>(body: unknown, httpStatus?: number): T;
export function unwrapApiResponse<T>(body: unknown, responseMode: ResponseMode, httpStatus?: number): T;
export function unwrapApiResponse<T>(body: unknown, responseModeOrHttpStatus: ResponseMode | number = "apiData", maybeHttpStatus?: number): T {
  const responseMode = typeof responseModeOrHttpStatus === "string" ? responseModeOrHttpStatus : "apiData";
  const httpStatus = typeof responseModeOrHttpStatus === "number" ? responseModeOrHttpStatus : maybeHttpStatus;
  assertSuccessfulResponseBody(body, httpStatus);
  if (responseMode === "raw" || responseMode === "envelope") {
    return body as T;
  }
  if (body && typeof body === "object") {
    const apiBody = body as ApiResult<T>;
    if (Object.prototype.hasOwnProperty.call(apiBody, "data")) {
      return apiBody.data as T;
    }
  }
  return body as T;
}

function assertSuccessfulResponseBody(body: unknown, httpStatus?: number): void {
  if (body && typeof body === "object") {
    const apiBody = body as ApiResult<unknown>;
    const status = String(apiBody.status || "").toLowerCase();
    const code = typeof apiBody.code === "number" ? apiBody.code : undefined;
    if (status === "error" || (code !== undefined && code !== 200 && code !== 0)) {
      const machineCode = typeof apiBody.machineCode === "string" ? apiBody.machineCode : undefined;
      const requestId = apiBody.extra && typeof apiBody.extra === "object"
        && typeof apiBody.extra.requestId === "string" ? apiBody.extra.requestId : undefined;
      throw new ApiRequestError(localizeApiMessage(apiBody.message, httpStatus ?? code), {
        httpStatus,
        code,
        machineCode,
        requestId,
        body
      });
    }
  }
  if (httpStatus !== undefined && (httpStatus < 200 || httpStatus >= 300)) {
    throw new ApiRequestError(resolveHttpErrorMessage(body, httpStatus), { httpStatus, body });
  }
}

export async function testServerConnection(): Promise<ConnectionTestResult> {
  const health = await requestRaw<unknown>({ url: "/health", method: "GET" });
  if (!currentToken && !isDesktopRuntime()) {
    return {
      healthOk: Boolean(health),
      authOk: false,
      message: "服务可访问，但管理接口令牌未填写"
    };
  }
  await request<unknown>({ url: "/api/protocols", method: "GET" });
  return {
    healthOk: true,
    authOk: true,
    message: "服务连接和接口鉴权成功"
  };
}

function localizeApiMessage(message?: string, status?: number): string {
  const normalized = String(message || "").trim();
  if (normalized === "missing credential" || normalized === "invalid ops token" || status === 401) {
    return "接口访问令牌缺失或无效";
  }
  if (status === 403) {
    return normalized || "权限不足";
  }
  return normalized || "请求失败";
}

function resolveNetworkMessage(message: string): string {
  if (/network error/i.test(message) || /connection refused/i.test(message)) {
    return "无法连接采集服务，请检查服务地址和后端是否已启动";
  }
  if (/timeout/i.test(message)) {
    return "请求采集服务超时";
  }
  return message || "请求失败";
}
