import net from "node:net";

export function parseModbusTcpRequest(buffer) {
  if (!Buffer.isBuffer(buffer) || buffer.length < 12) {
    return null;
  }
  const transactionId = buffer.readUInt16BE(0);
  const protocolId = buffer.readUInt16BE(2);
  const unitId = buffer.readUInt8(6);
  const functionCode = buffer.readUInt8(7);
  const startAddress = buffer.readUInt16BE(8);
  const quantity = buffer.readUInt16BE(10);
  return { transactionId, protocolId, unitId, functionCode, startAddress, quantity };
}

export function buildReadRegistersResponse(request, registers) {
  const quantity = Math.max(0, Math.min(request.quantity || registers.length, registers.length));
  const byteCount = quantity * 2;
  const length = 3 + byteCount;
  const response = Buffer.alloc(6 + length);
  response.writeUInt16BE(request.transactionId & 0xffff, 0);
  response.writeUInt16BE(0, 2);
  response.writeUInt16BE(length, 4);
  response.writeUInt8(request.unitId & 0xff, 6);
  response.writeUInt8(request.functionCode & 0xff, 7);
  response.writeUInt8(byteCount, 8);
  for (let index = 0; index < quantity; index += 1) {
    response.writeUInt16BE(Number(registers[index] || 0) & 0xffff, 9 + index * 2);
  }
  return response;
}

export function buildExceptionResponse(request, exceptionCode = 1) {
  const response = Buffer.alloc(9);
  response.writeUInt16BE(request.transactionId & 0xffff, 0);
  response.writeUInt16BE(0, 2);
  response.writeUInt16BE(3, 4);
  response.writeUInt8(request.unitId & 0xff, 6);
  response.writeUInt8((request.functionCode | 0x80) & 0xff, 7);
  response.writeUInt8(exceptionCode & 0xff, 8);
  return response;
}

export async function startModbusTcpSimulator(options = {}) {
  const host = options.host || "127.0.0.1";
  const port = options.port ?? 65020;
  if (host !== "127.0.0.1") throw new Error("冒烟模拟器只允许本机回环地址");
  const registerValue = Number.isFinite(Number(options.registerValue)) ? Number(options.registerValue) : 123;
  const requests = [];
  const sockets = new Set();
  const server = net.createServer((socket) => {
    sockets.add(socket);
    socket.on("close", () => sockets.delete(socket));
    socket.on("error", () => socket.destroy());
    socket.setTimeout(15000, () => socket.destroy());
    let pending = Buffer.alloc(0);
    socket.on("data", (chunk) => {
      // 仅支持固定长度的读寄存器请求，按帧处理分片和粘包，限制本轮留存。
      pending = Buffer.concat([pending, chunk]);
      while (pending.length >= 12) {
        if (pending.readUInt16BE(4) !== 6 || requests.length >= 1024) return socket.destroy();
        const request = parseModbusTcpRequest(pending);
        pending = pending.subarray(12);
        if (request.protocolId !== 0 || (request.functionCode !== 3 && request.functionCode !== 4)) {
          socket.write(buildExceptionResponse(request, 1));
          continue;
        }
        if (request.quantity < 1 || request.quantity > 125) {
          socket.write(buildExceptionResponse(request, 3));
          continue;
        }
        requests.push(request);
        const registers = Array.from({ length: request.quantity }, (_unused, index) => registerValue + index);
        socket.write(buildReadRegistersResponse(request, registers));
      }
    });
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, host, () => {
      server.off("error", reject);
      resolve();
    });
  });

  return {
    host,
    port: server.address().port,
    requests,
    close: () => new Promise((resolve, reject) => {
      server.close((error) => error ? reject(error) : resolve());
      for (const socket of sockets) socket.destroy();
    })
  };
}
