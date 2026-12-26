import { runModbusSmoke } from "./extended-smoke.mjs";

// 只进行本轮回环模拟采集，不调用扩展入口的告警、影子和网络操作。
await runModbusSmoke(false);