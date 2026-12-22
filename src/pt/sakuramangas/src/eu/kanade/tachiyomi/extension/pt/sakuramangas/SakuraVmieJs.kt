package eu.kanade.tachiyomi.extension.pt.sakuramangas

internal const val SORA_PATH = "/__sakura_sora__"

// Runs inside the bridge page, next to bootWorker and tsukiOpen. Tested by tests/js/vmie_bridge_test.mjs.
// Workers in the VMIE format expose no functions: they are driven as real Web Workers.
internal const val VMIE_JS = """
function isLegacyWorker(src) {
  return /(?:let|var|,)\s*([A-Za-z0-9_$]+)=([A-Za-z0-9_$]+)\(([A-Za-z0-9_$]+)(?:,undefined,0x0)?\);\3=null;/.test(src);
}

async function vmieCall(workerUrl, label, op, request) {
  const toHex = (bytes) => Array.from(bytes, (x) => x.toString(16).padStart(2, "0")).join("");
  const sessionKey = await crypto.subtle.generateKey({ name: "HMAC", hash: "SHA-256", length: 256 }, false, ["sign", "verify"]);
  const requestId = toHex(crypto.getRandomValues(new Uint8Array(16)));
  const environmentProbe = crypto.getRandomValues(new Uint8Array(32)).buffer;
  const expiresAt = Date.now() + 5000;
  const worker = new Worker(workerUrl, { name: label });
  const channel = new MessageChannel();
  let timer;
  try {
    const result = await new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error(label + "_timeout")), 8000);
      worker.onerror = (e) => reject(new Error((e && e.message) || label + "_worker_error"));
      channel.port1.onmessage = async (ev) => {
        const msg = ev.data || {};
        try {
          if (msg.operation === "ready") {
            const body = JSON.stringify(request);
            const input = new TextEncoder().encode(JSON.stringify([label, 1, op, requestId, 1, expiresAt, body]));
            const mac = toHex(new Uint8Array(await crypto.subtle.sign("HMAC", sessionKey, input)));
            channel.port1.postMessage({ version: 1, operation: op, requestId, sequence: 1, expiresAt, body, mac });
          } else if (msg.operation === "result") {
            resolve(JSON.parse(msg.body));
          }
        } catch (e) {
          reject(e);
        }
      };
      worker.postMessage({ version: 1, operation: "connect", requestId, expiresAt, sessionKey, environmentProbe }, [channel.port2]);
    });
    if (!result.ok) throw new Error(label + "_refused: " + result.error);
    return result.result;
  } finally {
    clearTimeout(timer);
    channel.port1.close();
    worker.terminate();
  }
}

function loadHydra(src, workerUrl, fileName, userAgent, challenge, algorithm) {
  if (isLegacyWorker(src)) {
    return { prove: async () => ({ proof: await bootWorker(src, fileName, userAgent).prove(challenge, userAgent, algorithm), probe: "" }) };
  }
  return {
    prove: async () => {
      const answer = String(await vmieCall(workerUrl, "sakura-hydra", "prove", { challenge, userAgent }));
      const dot = answer.indexOf(".");
      return dot < 0 ? { proof: answer, probe: "" } : { proof: answer.slice(0, dot), probe: answer.slice(dot + 1) };
    },
  };
}

function loadKaguya(src, workerUrl, fileName, userAgent, challenge) {
  if (isLegacyWorker(src)) return bootWorker(src, fileName, userAgent);
  const run = (action, data, key, mode) =>
    vmieCall(workerUrl, "sakura-kaguya", "transform", { action, data, key, mode: mode || 0, challenge });
  return {
    encryptInner: (plain, key, mode) => run("encrypt", plain, key, mode),
    decryptInner: (inner, key, mode) => run("decrypt", inner, key, mode),
  };
}

// `S1.` is opened by the Kotlin code, which intercepts this request; nothing leaves the device.
async function openOuter(value, key, mode, challenge) {
  if (!String(value).startsWith("S1.")) return tsukiOpen(value, key, mode, challenge);
  const query = Object.entries({ d: value, k: key, m: mode, c: challenge })
    .map(([name, v]) => name + "=" + encodeURIComponent(v))
    .join("&");
  const response = await fetch("/__sakura_sora__?" + query);
  return response.ok ? response.text() : null;
}
"""
