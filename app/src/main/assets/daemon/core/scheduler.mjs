import crypto from "node:crypto";
import path from "node:path";
import { ensureDir, readJson, writeJsonAtomic } from "./storage.mjs";

export const MIN_REPEAT_MS = 60_000;
const MAX_SLEEP_SLICE_MS = 6 * 3600_000;

export function createScheduler(dataDir, { bridgeClient = null } = {}) {
  ensureDir(dataDir);
  const storeFile = path.join(dataDir, "scheduler.json");
  let timer = null;
  let timerRunning = false;
  let dueCallback = null;

  function loadTasks() {
    const raw = readJson(storeFile, { tasks: [] });
    return Array.isArray(raw?.tasks) ? raw.tasks : [];
  }

  function saveTasks(tasks) {
    writeJsonAtomic(storeFile, { tasks, updatedAt: Date.now() });
    return tasks;
  }

  function computeNextDueAtMs(tasks = loadTasks()) {
    let min = 0;
    for (const t of tasks) {
      if (t.status !== "pending") continue;
      const due = Number(t.dueAt) || 0;
      if (due > 0 && (min === 0 || due < min)) min = due;
    }
    return min;
  }

  function clearScheduledTimer() {
    if (timer) {
      clearTimeout(timer);
      timer = null;
    }
  }

  function rescheduleTimer(tasks = loadTasks()) {
    clearScheduledTimer();
    if (!timerRunning) return;
    const nextDue = computeNextDueAtMs(tasks);
    if (nextDue <= 0) return;

    const rawDelay = Math.max(50, nextDue - Date.now());
    const waitMs = Math.min(rawDelay, MAX_SLEEP_SLICE_MS);
    timer = setTimeout(async () => {
      timer = null;
      if (!timerRunning) return;
      try {
        const res = await tick(Date.now());
        if (res.dueTasks.length > 0 && typeof dueCallback === "function") {
          for (const task of res.dueTasks) {
            await dueCallback(task);
          }
        }
      } catch {} finally {
        if (timerRunning) {
          rescheduleTimer();
        }
      }
    }, waitMs);
    timer.unref?.();
  }

  async function syncNativeAlarm(tasks = loadTasks()) {
    if (!bridgeClient) return { ok: false, skipped: true };
    const nextDueAtMs = computeNextDueAtMs(tasks);
    try {
      return await bridgeClient.call("scheduler.sync", { nextDueAtMs });
    } catch (err) {
      return { ok: false, error: err?.message || "bridge_unreachable" };
    }
  }

  function listTasks({ includeCompleted = false } = {}) {
    return loadTasks()
      .filter((t) => includeCompleted || t.status === "pending")
      .sort((a, b) => (a.dueAt || 0) - (b.dueAt || 0));
  }

  async function scheduleTask({
    id = null,
    title,
    instruction,
    sessionId = null,
    dueAt = null,
    delayMs = 0,
    repeatMs = 0,
    policy = "run_once_if_missed",
    nowMs = Date.now()
  } = {}) {
    const targetDueAt = dueAt !== null && dueAt !== undefined
      ? Number(dueAt)
      : nowMs + Math.max(1000, Number(delayMs) || 60_000);
    const normPolicy = policy === "skip_if_missed" ? "skip_if_missed" : "run_once_if_missed";
    const rawRepeat = Number(repeatMs) || 0;
    const normRepeat = rawRepeat > 0 ? Math.max(MIN_REPEAT_MS, rawRepeat) : 0;
    const task = {
      id: id || `sch_${crypto.randomUUID().slice(0, 10)}`,
      title: String(title || "定时跟进").trim().slice(0, 120) || "定时跟进",
      instruction: String(instruction || title || "").trim().slice(0, 1000),
      sessionId: sessionId ? String(sessionId) : null,
      dueAt: targetDueAt,
      repeatMs: normRepeat,
      policy: normPolicy,
      status: "pending",
      createdAt: nowMs,
      lastRunAt: 0,
      runCount: 0
    };
    const tasks = loadTasks().filter((t) => t.id !== task.id);
    tasks.push(task);
    saveTasks(tasks);
    rescheduleTimer(tasks);
    await syncNativeAlarm(tasks);
    return task;
  }

  async function cancelTask(id) {
    const tasks = loadTasks();
    const idx = tasks.findIndex((t) => t.id === id);
    if (idx < 0) return null;
    tasks[idx] = { ...tasks[idx], status: "cancelled", updatedAt: Date.now() };
    saveTasks(tasks);
    rescheduleTimer(tasks);
    await syncNativeAlarm(tasks);
    return tasks[idx];
  }

  function advanceTask(task, nowMs, { missedRecovery = false } = {}) {
    if (missedRecovery && task.policy === "skip_if_missed") {
      if (task.repeatMs > 0) {
        const diff = Math.max(0, nowMs - task.dueAt);
        const steps = Math.floor(diff / task.repeatMs) + 1;
        return {
          due: false,
          nextTask: { ...task, dueAt: task.dueAt + steps * task.repeatMs }
        };
      }
      return {
        due: false,
        nextTask: { ...task, status: "skipped", lastMissedAt: nowMs }
      };
    }

    const updated = {
      ...task,
      lastRunAt: nowMs,
      runCount: (Number(task.runCount) || 0) + 1
    };
    if (task.repeatMs > 0) {
      updated.dueAt = nowMs + task.repeatMs;
    } else {
      updated.status = "completed";
    }
    return { due: true, nextTask: updated };
  }

  async function recoverMissed(nowMs = Date.now()) {
    const tasks = loadTasks();
    const dueTasks = [];
    const skippedTasks = [];
    const nextTasks = tasks.map((task) => {
      if (task.status !== "pending" || Number(task.dueAt) > nowMs) return task;
      const res = advanceTask(task, nowMs, { missedRecovery: true });
      if (res.due) dueTasks.push(res.nextTask);
      else skippedTasks.push(res.nextTask);
      return res.nextTask;
    });
    if (dueTasks.length > 0 || skippedTasks.length > 0) {
      saveTasks(nextTasks);
      rescheduleTimer(nextTasks);
      await syncNativeAlarm(nextTasks);
    }
    return {
      dueTasks,
      skippedTasks,
      nextDueAtMs: computeNextDueAtMs(nextTasks)
    };
  }

  async function tick(nowMs = Date.now()) {
    const tasks = loadTasks();
    const dueTasks = [];
    const nextTasks = tasks.map((task) => {
      if (task.status !== "pending" || Number(task.dueAt) > nowMs) return task;
      const res = advanceTask(task, nowMs, { missedRecovery: false });
      if (res.due) dueTasks.push(res.nextTask);
      return res.nextTask;
    });
    if (dueTasks.length > 0) {
      saveTasks(nextTasks);
      rescheduleTimer(nextTasks);
      await syncNativeAlarm(nextTasks);
    }
    return {
      dueTasks,
      nextDueAtMs: computeNextDueAtMs(nextTasks)
    };
  }

  function startTimer(onDue, _intervalMs = 15_000) {
    dueCallback = typeof onDue === "function" ? onDue : null;
    timerRunning = true;
    rescheduleTimer();
  }

  function stopTimer() {
    timerRunning = false;
    dueCallback = null;
    clearScheduledTimer();
  }

  function hasActiveTimer() {
    return Boolean(timer);
  }

  return {
    listTasks,
    scheduleTask,
    cancelTask,
    recoverMissed,
    tick,
    computeNextDueAtMs,
    syncNativeAlarm,
    startTimer,
    stopTimer,
    hasActiveTimer
  };
}
