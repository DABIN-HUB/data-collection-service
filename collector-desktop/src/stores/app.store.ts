import { defineStore } from "pinia";

import { configureHttp, DEFAULT_SERVER_URL, isDesktopRuntime, normalizeServerUrl, resolveBrowserServerUrl } from "@/api/http";
import { getSystemCapabilities } from "@/api/system.api";
import { useWebSocketStore } from "@/stores/websocket.store";
import type { SystemCapabilities } from "@/types/system";

interface AppState {
  appName: string;
  appVersion: string;
  serverUrl: string;
  token: string;
  rememberToken: boolean;
  hasCredential: boolean;
  credentialRemembered: boolean;
  credentialStorageAvailable: boolean;
  credentialRememberUnavailable: boolean;
  currentUser: string;
  sessionEpoch: number;
  sessionChanges: number;
  platform: string;
  configPath: string;
  backendManaged: boolean;
  initialized: boolean;
  capabilities: SystemCapabilities | null;
  capabilitiesError: string;
}

const TOKEN_KEY = "collector-desktop-token";
const SERVER_KEY = "collector-desktop-server-url";
let capabilitiesRequest: Promise<SystemCapabilities | null> | null = null;
let capabilitiesEpoch = 0;

function nextCapabilitiesEpoch(): number {
  capabilitiesEpoch += 1;
  capabilitiesRequest = null;
  return capabilitiesEpoch;
}

export const useAppStore = defineStore("app", {
  state: (): AppState => ({
    appName: "数据采集工作台",
    appVersion: "0.1.0",
    serverUrl: DEFAULT_SERVER_URL,
    token: "",
    rememberToken: false,
    hasCredential: false,
    credentialRemembered: false,
    credentialStorageAvailable: false,
    credentialRememberUnavailable: false,
    currentUser: "",
    sessionEpoch: 0,
    sessionChanges: 0,
    platform: "browser",
    configPath: "",
    backendManaged: false,
    initialized: false,
    capabilities: null,
    capabilitiesError: ""
  }),
  actions: {
    invalidateCapabilities() {
      this.sessionEpoch += 1;
      this.currentUser = "";
      nextCapabilitiesEpoch();
      this.capabilities = null;
      this.capabilitiesError = "";
      const websocketStore = useWebSocketStore();
      websocketStore.setSupported(false);
      websocketStore.disableRealtime();
    },
    async initialize() {
      if (this.initialized) {
        return;
      }
      const savedToken = localStorage.getItem(TOKEN_KEY);
      if (isDesktopRuntime() && window.collectorDesktop) {
        const [appInfo, serverConfig, credentialStatus] = await Promise.all([
          window.collectorDesktop.getAppInfo(),
          window.collectorDesktop.getServerConfig(),
          window.collectorDesktop.getCredentialStatus()
        ]);
        this.appName = appInfo.name || this.appName;
        this.appVersion = appInfo.version || this.appVersion;
        this.platform = appInfo.platform || this.platform;
        this.configPath = appInfo.configPath || "";
        this.backendManaged = Boolean(appInfo.backendManaged);
        this.serverUrl = normalizeServerUrl(serverConfig.serverUrl || this.serverUrl);
        this.applyCredentialStatus(credentialStatus);
        if (savedToken) {
          if (credentialStatus.hasCredential) {
            localStorage.removeItem(TOKEN_KEY);
          } else {
            const migrated = await window.collectorDesktop.setCredential({ token: savedToken, remember: true });
            this.applyCredentialStatus(migrated);
            if (migrated.hasCredential) {
              localStorage.removeItem(TOKEN_KEY);
            }
          }
        }
        this.token = "";
        this.rememberToken = this.credentialRemembered;
      } else {
        const savedServerUrl = localStorage.getItem(SERVER_KEY);
        this.serverUrl = normalizeServerUrl(savedServerUrl || resolveBrowserServerUrl() || this.serverUrl);
        if (savedToken) {
          this.token = savedToken;
          this.rememberToken = true;
          this.hasCredential = true;
          this.credentialRemembered = true;
        }
      }
      configureHttp({ serverUrl: this.serverUrl, token: this.token });
      this.initialized = true;
      if (this.hasCredential) {
        void this.refreshCapabilities();
      }
    },
    async refreshCapabilities(): Promise<SystemCapabilities | null> {
      if (capabilitiesRequest) {
        return capabilitiesRequest;
      }
      const requestEpoch = capabilitiesEpoch;
      const requestServerUrl = this.serverUrl;
      const request = getSystemCapabilities()
        .then((capabilities) => {
          if (requestEpoch !== capabilitiesEpoch || requestServerUrl !== this.serverUrl) return null;
          this.capabilities = capabilities;
          this.capabilitiesError = "";
          useWebSocketStore().setSupported(Boolean(capabilities.realtime.websocketAvailable));
          return capabilities;
        })
        .catch((error: unknown) => {
          if (requestEpoch !== capabilitiesEpoch || requestServerUrl !== this.serverUrl) return null;
          this.capabilities = null;
          this.capabilitiesError = error instanceof Error ? error.message : "系统能力读取失败";
          useWebSocketStore().setSupported(false);
          return null;
        })
        .finally(() => {
          if (capabilitiesRequest === request) capabilitiesRequest = null;
        });
      capabilitiesRequest = request;
      return request;
    },
    async updateServerUrl(serverUrl: string) {
      const candidate = normalizeServerUrl(serverUrl);
      const target = new URL(candidate);
      if (!["http:", "https:"].includes(target.protocol) || target.username || target.password || target.search || target.hash) {
        throw new Error("服务地址只允许不含凭据、查询参数和片段的 HTTP 或 HTTPS 地址");
      }
      this.sessionChanges += 1;
      try {
        this.invalidateCapabilities();
        const previous = this.serverUrl;
        const persisted = isDesktopRuntime() && window.collectorDesktop
          ? await window.collectorDesktop.setServerConfig({ serverUrl: candidate })
          : { serverUrl: candidate };
        const next = normalizeServerUrl(persisted.serverUrl || previous);
        if (next !== previous && this.hasCredential) await this.logout();
        this.serverUrl = next;
        localStorage.setItem(SERVER_KEY, next);
        configureHttp({ serverUrl: next });
      } finally {
        this.sessionChanges -= 1;
      }
      if (this.hasCredential) {
        await this.refreshCapabilities();
      }
    },
    async setToken(token: string, remember: boolean) {
      const normalizedToken = token.trim();
      if (isDesktopRuntime() && window.collectorDesktop) {
        this.sessionChanges += 1;
        try {
          this.invalidateCapabilities();
          const status = await window.collectorDesktop.setCredential({ token: normalizedToken, remember });
          this.applyCredentialStatus(status);
          this.token = "";
          this.rememberToken = status.remembered;
          configureHttp({ token: "" });
          if (status.hasCredential) localStorage.removeItem(TOKEN_KEY);
        } finally {
          this.sessionChanges -= 1;
        }
        return;
      }
      this.invalidateCapabilities();
      configureHttp({ token: normalizedToken });
      this.token = normalizedToken;
      this.rememberToken = remember;
      this.hasCredential = Boolean(this.token);
      this.credentialRemembered = Boolean(remember && this.token);
      if (remember && this.token) {
        localStorage.setItem(TOKEN_KEY, this.token);
      } else {
        localStorage.removeItem(TOKEN_KEY);
      }
    },
    async login(token: string, remember: boolean) {
      await this.setToken(token, remember);
      await this.refreshCapabilities();
    },
    async logout() {
      if (isDesktopRuntime() && window.collectorDesktop) {
        this.sessionChanges += 1;
        try {
          this.invalidateCapabilities();
          const status = await window.collectorDesktop.clearCredential();
          this.applyCredentialStatus(status);
          this.token = "";
          this.rememberToken = false;
          configureHttp({ token: "" });
          localStorage.removeItem(TOKEN_KEY);
        } finally {
          this.sessionChanges -= 1;
        }
        return;
      }
      await this.setToken("", false);
    },
    applyCredentialStatus(status: { hasCredential: boolean; remembered: boolean; storageAvailable: boolean; rememberUnavailable: boolean }) {
      this.hasCredential = Boolean(status.hasCredential);
      this.credentialRemembered = Boolean(status.remembered);
      this.credentialStorageAvailable = Boolean(status.storageAvailable);
      this.credentialRememberUnavailable = Boolean(status.rememberUnavailable);
    }
  }
});
