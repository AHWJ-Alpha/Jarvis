/**
 * Monotonic SSE Event Bus with bounded ring-buffer replay (`Last-Event-ID`).
 */
export class SseEventBus {
  constructor({ capacity = 200, heartbeatMs = 15_000 } = {}) {
    this.capacity = Math.max(1, Number(capacity) || 200);
    this.heartbeatMs = Math.max(0, Number(heartbeatMs) || 0);
    this.nextId = 1;
    this.buffer = [];
    this.clients = new Set();
  }

  get latestEventId() {
    return this.nextId - 1;
  }

  get clientCount() {
    return this.clients.size;
  }

  publish(type, data = {}, sessionId = null) {
    const event = {
      id: this.nextId++,
      type: String(type || "message"),
      sessionId: sessionId ? String(sessionId) : null,
      ts: Date.now(),
      data: data ?? {}
    };
    this.buffer.push(event);
    if (this.buffer.length > this.capacity) {
      this.buffer.splice(0, this.buffer.length - this.capacity);
    }

    const frame = formatSseFrame(event.type, event, event.id);
    for (const client of this.clients) {
      if (client.sessionId && event.sessionId && client.sessionId !== event.sessionId) {
        continue;
      }
      this.#safeWrite(client, frame);
    }
    return event;
  }

  replaySince(lastEventId, sessionId = null) {
    const parsed = lastEventId === null || lastEventId === undefined || lastEventId === ""
      ? null
      : Number(lastEventId);

    if (parsed === null || Number.isNaN(parsed) || parsed <= 0) {
      return { resyncRequired: false, events: [] };
    }
    if (this.buffer.length > 0 && parsed < this.buffer[0].id - 1) {
      return {
        resyncRequired: true,
        events: [],
        oldestId: this.buffer[0].id,
        latestId: this.latestEventId
      };
    }
    if (this.buffer.length === 0 && parsed < this.latestEventId) {
      return {
        resyncRequired: true,
        events: [],
        oldestId: null,
        latestId: this.latestEventId
      };
    }
    const events = this.buffer.filter(
      (evt) => evt.id > parsed && (!sessionId || !evt.sessionId || evt.sessionId === sessionId)
    );
    return { resyncRequired: false, events };
  }

  subscribe(res, { sessionId = null, lastEventId = null } = {}) {
    const normSession = sessionId ? String(sessionId) : null;
    const client = { res, sessionId: normSession, timer: null };
    this.clients.add(client);

    const cleanup = () => {
      if (client.timer) {
        clearInterval(client.timer);
        client.timer = null;
      }
      this.clients.delete(client);
    };
    res.on("close", cleanup);
    res.on("error", cleanup);

    const parsedLastId = lastEventId === null || lastEventId === undefined || lastEventId === ""
      ? null
      : Number(lastEventId);
    const replay = this.replaySince(lastEventId, normSession);

    if (replay.resyncRequired) {
      this.#safeWrite(
        client,
        formatSseFrame("resync_required", {
          type: "resync_required",
          oldestId: replay.oldestId,
          latestId: replay.latestId,
          ts: Date.now()
        })
      );
    } else if (parsedLastId !== null && !Number.isNaN(parsedLastId) && parsedLastId > 0) {
      for (const evt of replay.events) {
        this.#safeWrite(client, formatSseFrame(evt.type, evt, evt.id));
      }
    } else {
      this.#safeWrite(
        client,
        formatSseFrame("connected", {
          id: this.latestEventId,
          type: "connected",
          sessionId: normSession,
          ts: Date.now(),
          data: { latestEventId: this.latestEventId }
        })
      );
    }

    if (this.heartbeatMs > 0) {
      client.timer = setInterval(() => {
        this.#safeWrite(client, ": ping\n\n");
      }, this.heartbeatMs);
      client.timer.unref?.();
    }

    return () => {
      cleanup();
      if (!res.destroyed && !res.writableEnded) {
        try { res.end(); } catch {}
      }
    };
  }

  closeAll() {
    for (const client of Array.from(this.clients)) {
      if (client.timer) {
        clearInterval(client.timer);
        client.timer = null;
      }
      this.clients.delete(client);
      if (!client.res.destroyed && !client.res.writableEnded) {
        try { client.res.end(); } catch {}
      }
    }
  }

  #safeWrite(client, chunk) {
    if (client.res.destroyed || client.res.writableEnded) {
      if (client.timer) clearInterval(client.timer);
      this.clients.delete(client);
      return;
    }
    try {
      client.res.write(chunk);
    } catch {
      if (client.timer) clearInterval(client.timer);
      this.clients.delete(client);
    }
  }
}

export function formatSseFrame(type, payload, id = null) {
  const lines = [];
  if (id !== null && id !== undefined) lines.push(`id: ${id}`);
  if (type) lines.push(`event: ${type}`);
  lines.push(`data: ${JSON.stringify(payload)}`);
  return `${lines.join("\n")}\n\n`;
}
