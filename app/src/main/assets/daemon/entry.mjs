import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createDaemonServer } from "./core/server.mjs";

export { createDaemonServer };

function isExecutedDirectly() {
  if (process.env.JARVIS_DAEMON_AUTOSTART === "1") return true;
  const entryArg = process.argv[1];
  if (!entryArg) return false;
  try {
    return fs.realpathSync(fileURLToPath(import.meta.url)) === fs.realpathSync(path.resolve(entryArg));
  } catch {
    return import.meta.url === pathToFileURL(path.resolve(entryArg)).href;
  }
}

if (isExecutedDirectly()) {
  process.on("uncaughtException", (err) => {
    console.error("[jarvis-daemon] uncaughtException:", err);
    process.exit(1);
  });
  process.on("unhandledRejection", (err) => {
    console.error("[jarvis-daemon] unhandledRejection:", err);
    process.exit(1);
  });
  console.log(`[jarvis-daemon] starting pid=${process.pid} argv=${JSON.stringify(process.argv)}`);
  const daemon = createDaemonServer();
  daemon.start()
    .then(({ host, port }) => {
      console.log(`[jarvis-daemon] listening on http://${host}:${port} pid=${process.pid}`);
    })
    .catch((err) => {
      console.error("[jarvis-daemon] startup failed:", err);
      process.exit(1);
    });
  const shutdown = () => {
    daemon.stop().finally(() => process.exit(0));
  };
  process.on("SIGTERM", shutdown);
  process.on("SIGINT", shutdown);
}
