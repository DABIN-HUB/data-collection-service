import { getPointHistoryPage, type HistoryPageResponse } from "@/api/data.api";
import { ApiRequestError } from "@/api/http";
import { matchesHistoryTarget, storedEventTime, timestampOf, type HistoryRow } from "./history-data-utils";
import type { HistoryQueryContext } from "./history-request-lifecycle";

export const MAX_LOADED_PER_POINT = 4000;
export const MAX_WINDOW_MS = 31 * 86400000;
export const MAX_SERIES = 6;

export interface HistoryCoverage {
  deviceId: string;
  pointId: string;
  startTs: number;
  endTs: number;
  effectiveLimit: number | null;
  firstTs: number | null;
  lastTs: number | null;
  coverage: NonNullable<HistoryPageResponse["coverage"]>;
  hasMore: boolean | null;
  nextBeforeTs: number | null;
  nextBeforePosition?: string | null;
  pages: number;
  hitLimit: boolean;
}

export interface HistorySlice {
  rows: HistoryRow[];
  coverage: HistoryCoverage;
}

// 存储精度可能超过浏览器安全整数范围。固定宽度的时刻降序、键的十六进制文本升序。
const POSITION = /^\d{19}\.(?:[a-f0-9]{2}){1,128}$/u;
const PAGINATION = "EVENT_TICK_KEY_V1";

function validPosition(value: unknown): value is string {
  return typeof value === "string" && value.length <= 276 && POSITION.test(value)
    && value.slice(0, 19) !== "0000000000000000000" && value.slice(0, 19) <= "9223372036854775807";
}

function follows(previous: string, next: string) {
  const tick = previous.slice(0, 19);
  const current = next.slice(0, 19);
  return current < tick || (current === tick && next.slice(20) > previous.slice(20));
}

/** 只拼接同一已提交窗口的连续页；不靠数组长度推断老服务是否还有记录。 */
export async function readHistorySlice(query: HistoryQueryContext, key: string, previous?: HistorySlice): Promise<HistorySlice> {
  const { deviceId, startTs, endTs } = query;
  const beforeTs = previous?.coverage.nextBeforeTs ?? undefined;
  const beforePosition = previous?.coverage.nextBeforePosition ?? undefined;
  const prior = previous?.rows ?? [];
  const limit = Math.min(query.limit, MAX_LOADED_PER_POINT - prior.length);
  if (!startTs || !endTs || !timestampOf(startTs) || !timestampOf(endTs) || startTs > endTs || endTs - startTs > MAX_WINDOW_MS
    || !Number.isSafeInteger(limit) || limit <= 0 || !deviceId || !key || (key !== query.pointRef && !query.comparePointRefs.includes(key))) {
    throw new Error("请核对历史查询点位、时间窗和条数");
  }
  const priorPage = previous?.coverage;
  if (priorPage && (!beforeTs || beforeTs !== priorPage.firstTs || beforeTs < startTs || beforeTs > endTs
    || !validPosition(beforePosition) || beforePosition !== prior[prior.length - 1]?.historyPosition
    || storedEventTime(prior[prior.length - 1]) !== beforeTs
    || priorPage.hasMore === false || priorPage.deviceId !== deviceId || priorPage.pointId !== key
    || priorPage.startTs !== startTs || priorPage.endTs !== endTs)) {
    throw new Error("历史续读条件失效，请重新查询");
  }
  let page: HistoryPageResponse;
  try {
    page = await getPointHistoryPage(deviceId, key, { startTs, endTs, limit, beforeTs, beforePosition });
  } catch (error) {
    if (error instanceof ApiRequestError) {
      // 统一请求层会先抛出 HTTP 成功但业务失败的响应，不将其误报为网络故障。
      if (error.httpStatus === 200 && error.code !== 401 && error.code !== 403) {
        throw new Error("历史记录读取失败，请核对时间窗后重试");
      }
      throw new ApiRequestError("无法读取历史记录，请检查服务连接和访问权限。", { httpStatus: error.httpStatus, code: error.code });
    }
    throw new Error("无法读取历史记录，请检查服务连接。");
  }
  if (!page || typeof page.status !== "string") throw new Error("历史服务未返回有效状态");
  if (page.status?.toLowerCase() === "disabled") throw new Error("当前服务未启用历史存储");
  if (page.status?.toLowerCase() === "error") throw new Error("历史记录读取失败，请核对时间窗后重试");
  const rows = page.data;
  if (page.status?.toLowerCase() !== "success" || !Array.isArray(rows) || rows.length !== page.count
    || rows.length > limit || page.deviceId !== deviceId || page.pointId !== key
    || page.startTs !== startTs || page.endTs !== endTs || (page.beforeTs ?? undefined) !== beforeTs
    || (page.beforePosition ?? undefined) !== beforePosition) {
    throw new Error("历史返回与请求、记录数或续读位置不符");
  }
  const times: number[] = [];
  const composite = page.pagination === PAGINATION;
  let previousTime = beforeTs;
  let previousPosition = beforePosition;
  for (const row of rows) {
    if (!row || typeof row !== "object" || Array.isArray(row)
      || !matchesHistoryTarget(row, deviceId, key)) throw new Error("历史记录归属不符");
    const time = storedEventTime(row);
    if (composite) {
      const position = row.historyPosition;
      if (!validPosition(position) || time === null || (row.device_id ?? row.deviceId) !== deviceId
        || (row.point_id ?? row.pointId) !== key || (previousTime !== undefined && (time > previousTime
        || (time === previousTime && (!previousPosition || !follows(previousPosition, position)))))) {
        throw new Error("同刻记录的归属、行位置或排序不符，请重新查询");
      }
      previousTime = time;
      previousPosition = position;
    }
    if (time === null) continue;
    if (time < startTs || time > endTs) throw new Error("历史记录不在提交窗口内");
    times.push(time);
  }
  const first = times.length ? Math.min(...times) : null;
  const last = times.length ? Math.max(...times) : null;
  const size = page.effectiveLimit;
  // 旧列表可以展示，但来源时间、回填时间或重复行均不能充当独占续读边界。
  const validLimit = typeof size === "number" && Number.isInteger(size) && size >= 1 && size <= limit && rows.length <= size;
  const verified = composite && validLimit && first === (page.firstTs ?? null) && last === (page.lastTs ?? null)
    && times.length === rows.length;
  const next = verified && first !== null && first >= startTs && page.nextBeforeTs === first
    && previousPosition != null && page.nextBeforePosition === previousPosition ? first : null;
  const truncated = page.coverage === "TRUNCATED" && page.hasMore === true && next !== null && rows.length === size;
  const exhausted = verified && page.hasMore === false && page.nextBeforeTs == null && page.nextBeforePosition == null
    && page.coverage === (rows.length ? "EXHAUSTED" : "EMPTY");
  if (previous && ((!truncated && !exhausted) || (!rows.length && previous.coverage.hasMore === true))) {
    throw new Error("续读证据不一致，请重新查询");
  }
  return {
    rows: [...prior, ...rows],
    coverage: {
      deviceId, pointId: key, startTs, endTs, pages: (previous?.coverage.pages ?? 0) + 1,
      effectiveLimit: validLimit ? size : null,
      firstTs: first ?? previous?.coverage.firstTs ?? null,
      lastTs: previous?.coverage.lastTs ?? last,
      coverage: truncated ? "TRUNCATED" : exhausted ? (prior.length || rows.length ? "EXHAUSTED" : "EMPTY") : "UNKNOWN",
      nextBeforeTs: truncated ? next : null,
      nextBeforePosition: truncated ? previousPosition : null,
      hasMore: truncated ? true : exhausted ? false : null,
      hitLimit: rows.length === (validLimit ? size : limit)
    }
  };
}

export function coverageLabel(info: HistoryCoverage): string {
  const status = { UNKNOWN: "覆盖证据不足", TRUNCATED: "已截断，仍有未读记录", EMPTY: "查询成功，未查到记录", EXHAUSTED: "窗口内已存记录已读完" };
  const limit = info.effectiveLimit === null ? "达到请求条数" : "本页达到上限";
  return `${info.hitLimit ? `${limit} · ` : ""}${status[info.coverage]}`;
}
