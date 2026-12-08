import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { createDaemonServer } from "../../main/assets/daemon/entry.mjs";
import { buildEdgeSsml, CURATED_EDGE_VOICES, generateSecMsGecV2, synthesizeEdgeTts } from "../../main/assets/daemon/core/edge-tts.mjs";
import { parseSherpaOutput, sanitizeTextForSpeech } from "../../main/assets/daemon/core/voice-service.mjs";

function makeFakeWav(pcmBytes = 4000) {
  const buf = Buffer.alloc(44 + pcmBytes, 1);
  buf.write("RIFF", 0, "ascii");
  buf.writeUInt32LE(36 + pcmBytes, 4);
  buf.write("WAVEfmt ", 8, "ascii");
  buf.writeUInt32LE(16, 16);
  buf.writeUInt16LE(1, 20);
  buf.writeUInt16LE(1, 22);
  buf.writeUInt32LE(16000, 24);
  buf.writeUInt32LE(32000, 28);
  buf.writeUInt16LE(2, 32);
  buf.writeUInt16LE(16, 34);
  buf.write("data", 36, "ascii");
  buf.writeUInt32LE(pcmBytes, 40);
  return buf;
}

test("Edge Neural TTS V2 token format and SSML builder", () => {
  const t1 = generateSecMsGecV2(1764696000);
  const t2 = generateSecMsGecV2(1764696015);
  assert.match(t1, /^[0-9A-F]{16}-[0-9A-F]{64}$/);
  assert.equal(t1, t2); // same 5-minute window
  assert.ok(CURATED_EDGE_VOICES.some((v) => v.id === "zh-CN-XiaoyiNeural"));

  const ssml = buildEdgeSsml({ text: "主人 & <Jarvis>", voice: "zh-CN-XiaoyiNeural", rate: 1.25, pitch: -4 });
  assert.ok(ssml.includes("rate='+25%'"));
  assert.ok(ssml.includes("pitch='-4Hz'"));
  assert.ok(ssml.includes("主人 &amp; &lt;Jarvis&gt;"));
});

test("synthesizeEdgeTts distinguishes ws text Buffer (isBinary=false) from binary audio frames", async () => {
  const { EventEmitter } = await import("node:events");
  class FakeWs extends EventEmitter {
    constructor() {
      super();
      this.sent = 0;
      setTimeout(() => this.emit("open"), 5);
    }
    send() {
      this.sent += 1;
      if (this.sent === 2) {
        const audioPayload = Buffer.alloc(64, 0xab);
        const header = Buffer.from("Path:audio\r\n");
        const frame = Buffer.alloc(2 + header.length + audioPayload.length);
        frame.writeUInt16BE(header.length, 0);
        header.copy(frame, 2);
        audioPayload.copy(frame, 2 + header.length);
        setTimeout(() => {
          // ws v8 delivers both binary and text frames as Buffer instances differentiated by isBinary
          this.emit("message", Buffer.from("X-RequestId:1\r\nPath:turn.start\r\n\r\n"), false);
          this.emit("message", frame, true);
          this.emit("message", Buffer.from("X-RequestId:1\r\nPath:turn.end\r\n\r\n"), false);
        }, 5);
      }
    }
    close() {}
  }

  const out = await synthesizeEdgeTts({ text: "测试区分文本帧", timeoutMs: 2000, WebSocketImpl: FakeWs });
  assert.equal(out.buffer.length, 64);
  assert.equal(out.mimeType, "audio/mpeg");
});

test("Speech sanitizer strips markdown, code blocks and URLs", () => {
  const raw = "## 标题\n**你好喵**，请看 [文档](https://example.com/a?b=1) 和 `code()`\n```js\nconsole.log(1);\n```\n正文结束！";
  const cleaned = sanitizeTextForSpeech(raw);
  assert.ok(!cleaned.includes("##"));
  assert.ok(!cleaned.includes("**"));
  assert.ok(!cleaned.includes("https://"));
  assert.ok(!cleaned.includes("console.log"));
  assert.ok(cleaned.includes("标题"));
  assert.ok(cleaned.includes("你好喵"));
  assert.ok(cleaned.includes("文档"));
  assert.ok(cleaned.includes("正文结束！"));

  assert.equal(parseSherpaOutput('log line\n{"lang":"zh","text":" 今天天气真好 "}\n'), "今天天气真好");
});

test("Voice HTTP endpoints: status, speak cache/providers, secrets masking, transcribe offline & OpenAI", async (t) => {
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), "jarvis-voice-test-"));
  let edgeCalls = 0;
  const fakeMp3 = Buffer.concat([Buffer.from("fff364c4", "hex"), Buffer.alloc(128, 7)]);

  const openAiCalls = [];
  const fetchMock = async (url, init = {}) => {
    const u = String(url);
    if (u.endsWith("/audio/speech")) {
      openAiCalls.push({ url: u, headers: init.headers, body: JSON.parse(init.body) });
      return new Response(fakeMp3, { status: 200, headers: { "content-type": "audio/mpeg" } });
    }
    if (u.endsWith("/audio/transcriptions")) {
      openAiCalls.push({ url: u, headers: init.headers, hasForm: Boolean(init.body) });
      return new Response(JSON.stringify({ text: "云端识别结果喵" }), { status: 200 });
    }
    throw new Error(`unexpected_fetch:${u}`);
  };

  const execMock = (_cmd, args, _opts, cb) => {
    cb(null, `init ok\n{"text":"离线模型听清了喵"}\n`, "");
  };

  const daemon = createDaemonServer({
    port: 0,
    host: "127.0.0.1",
    daemonToken: "voice-token-1234567890",
    dataDir,
    heartbeatMs: 0,
    voiceOptions: {
      fetchImpl: fetchMock,
      execFileImpl: execMock,
      edgeTtsImpl: async ({ text, voice }) => {
        edgeCalls += 1;
        return { buffer: fakeMp3, mimeType: "audio/mpeg", voice };
      }
    }
  });
  const { port } = await daemon.start();
  t.after(async () => {
    await daemon.stop();
    fs.rmSync(dataDir, { recursive: true, force: true });
  });

  const base = `http://127.0.0.1:${port}`;
  const auth = { Authorization: "Bearer voice-token-1234567890" };

  // 1. /api/voice/status default state
  const stRes = await fetch(`${base}/api/voice/status`, { headers: auth });
  assert.equal(stRes.status, 200);
  const stJson = await stRes.json();
  assert.equal(stJson.ok, true);
  assert.equal(stJson.offlineAsr.ready, false);
  assert.equal(stJson.settings.ttsVoice, "zh-CN-XiaoyiNeural");

  // 2. Settings + secret masking
  const putRes = await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({
      voiceAutoSpeak: true,
      voiceAutoSend: true,
      ttsRate: 1.15,
      ttsPitch: 5,
      sttApiKey: "sk-stt-secret-9876",
      ttsApiKey: "sk-tts-secret-5432"
    })
  });
  assert.equal(putRes.status, 200);
  const putJson = await putRes.json();
  assert.equal(putJson.settings.voiceAutoSpeak, true);
  assert.equal(putJson.settings.ttsRate, 1.15);
  assert.equal(putJson.settings.ttsPitch, 5);
  assert.equal(putJson.settings.maskedSttApiKey, "sk-s****9876");
  assert.equal(putJson.settings.maskedTtsApiKey, "sk-t****5432");
  assert.equal(daemon.authStore.getSecrets().sttApiKey, "sk-stt-secret-9876");

  // 3. TTS Edge + LRU cache hit + empty guard
  const emptySpeak = await fetch(`${base}/api/voice/speak`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ text: "   " })
  });
  assert.equal(emptySpeak.status, 400);

  const sp1 = await fetch(`${base}/api/voice/speak`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ text: "**测试** 朗读内容" })
  });
  assert.equal(sp1.status, 200);
  const sp1Json = await sp1.json();
  assert.equal(sp1Json.provider, "edge");
  assert.equal(sp1Json.text, "测试 朗读内容");
  assert.ok(sp1Json.audioBase64.length > 20);
  assert.equal(edgeCalls, 1);

  const sp2 = await fetch(`${base}/api/voice/speak`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ text: "**测试** 朗读内容", raw: true })
  });
  assert.equal(sp2.status, 200);
  assert.equal(edgeCalls, 1); // cached!
  assert.equal((await sp2.arrayBuffer()).byteLength, fakeMp3.length);

  // 4. OpenAI & system TTS providers
  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ ttsProvider: "openai", ttsBaseUrl: "https://mock.tts/v1", ttsModel: "cosyvoice" })
  });
  const spOpenAi = await fetch(`${base}/api/voice/speak`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ text: "云端音色测试" })
  });
  assert.equal(spOpenAi.status, 200);
  assert.equal((await spOpenAi.json()).provider, "openai");
  assert.equal(openAiCalls[0].headers.Authorization, "Bearer sk-tts-secret-5432");

  const spSys = await fetch(`${base}/api/voice/speak`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ text: "系统朗读", provider: "system" })
  });
  assert.equal((await spSys.json()).useNativeTts, true);

  // 5. STT missing guard, OpenAI transcription, and offline Sherpa-ONNX transcription
  const shortWavRes = await fetch(`${base}/api/voice/transcribe`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "audio/wav" },
    body: Buffer.alloc(16)
  });
  assert.equal(shortWavRes.status, 400);

  const wav = makeFakeWav(4000);
  const noCfgRes = await fetch(`${base}/api/voice/transcribe`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "audio/wav" },
    body: wav
  });
  const noCfgJson = await noCfgRes.json();
  assert.equal(noCfgJson.ok, false);
  assert.equal(noCfgJson.error, "stt_not_configured");

  await fetch(`${base}/api/settings`, {
    method: "PUT",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ sttBaseUrl: "https://mock.stt/v1" })
  });
  const oaiTrRes = await fetch(`${base}/api/voice/transcribe`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "audio/wav" },
    body: wav
  });
  const oaiTrJson = await oaiTrRes.json();
  assert.equal(oaiTrJson.ok, true);
  assert.equal(oaiTrJson.provider, "openai");
  assert.equal(oaiTrJson.text, "云端识别结果喵");

  // Stage offline sherpa files and verify auto mode prefers offline
  const binDir = path.join(dataDir, "voice", "sherpa-bin", "bin");
  const modelDir = path.join(dataDir, "voice", "models", "paraformer-zh-small");
  fs.mkdirSync(binDir, { recursive: true });
  fs.mkdirSync(modelDir, { recursive: true });
  fs.writeFileSync(path.join(binDir, "sherpa-onnx-offline"), "#!/bin/sh\n");
  fs.writeFileSync(path.join(modelDir, "tokens.txt"), Buffer.alloc(2048, 65));
  fs.writeFileSync(path.join(modelDir, "model.int8.onnx"), Buffer.alloc(11 * 1024 * 1024, 1));

  const offTrRes = await fetch(`${base}/api/voice/transcribe`, {
    method: "POST",
    headers: { ...auth, "Content-Type": "application/json" },
    body: JSON.stringify({ audioBase64: wav.toString("base64") })
  });
  const offTrJson = await offTrRes.json();
  assert.equal(offTrJson.ok, true);
  assert.equal(offTrJson.provider, "offline");
  assert.equal(offTrJson.text, "离线模型听清了喵");

  const stReadyJson = await (await fetch(`${base}/api/voice/status`, { headers: auth })).json();
  assert.equal(stReadyJson.offlineAsr.ready, true);
});
