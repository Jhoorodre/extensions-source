package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.net.Uri
import android.util.Log
import android.webkit.WebResourceResponse
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.toJsonString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import kotlin.time.Duration.Companion.seconds

private const val BRIDGE_NAME = "sakuraBridge"
private const val BRIDGE_TAG = "SakuraWorkerBridge"
private const val BRIDGE_PATH = "/__sakura_bridge__"

internal class SakuraWorkerBridge(
    private val baseUrl: String,
    private val client: OkHttpClient,
) {
    private val noRedirectClient by lazy { client.newBuilder().followRedirects(false).build() }
    suspend fun solveHydra(
        hydraSrc: String,
        hydraUrl: String,
        hydraFile: String,
        challenge: String,
        algorithm: String,
        userAgent: String,
    ): HydraProof? {
        val html = buildHydraHtml(
            hydraSrc = hydraSrc,
            hydraUrl = hydraUrl,
            hydraFile = hydraFile,
            challenge = challenge,
            algorithm = algorithm,
            userAgent = userAgent,
            kaguyaSrc = null,
            kaguyaUrl = null,
            kaguyaFile = null,
            signalJson = null,
            signalKey = null,
        )
        val raw = runBridgeHtml(html, userAgent, mapOf(hydraUrl to hydraSrc)) ?: return null
        val res = runCatching { raw.parseAs<HydraBridgeResultDto>() }.getOrNull()
        if (res == null || !res.ok || res.proof.isNullOrEmpty()) {
            Log.w(BRIDGE_TAG, "solveHydra failed: raw=${raw.take(240)}")
            return null
        }
        return HydraProof(res.proof, res.probe.orEmpty())
    }

    suspend fun prepareChapterRead(
        hydraSrc: String,
        hydraUrl: String,
        hydraFile: String,
        kaguyaSrc: String,
        kaguyaUrl: String,
        kaguyaFile: String,
        challenge: String,
        algorithm: String,
        signalJson: String,
        signalKey: String,
        userAgent: String,
    ): PreparedRead? {
        val html = buildHydraHtml(
            hydraSrc = hydraSrc,
            hydraUrl = hydraUrl,
            hydraFile = hydraFile,
            challenge = challenge,
            algorithm = algorithm,
            userAgent = userAgent,
            kaguyaSrc = kaguyaSrc,
            kaguyaUrl = kaguyaUrl,
            kaguyaFile = kaguyaFile,
            signalJson = signalJson,
            signalKey = signalKey,
        )
        val raw = runBridgeHtml(html, userAgent, mapOf(hydraUrl to hydraSrc, kaguyaUrl to kaguyaSrc)) ?: return null
        val res = runCatching { raw.parseAs<HydraBridgeResultDto>() }.getOrNull()
        if (res == null || !res.ok || res.proof.isNullOrEmpty() || res.signalInner.isNullOrEmpty()) {
            Log.w(BRIDGE_TAG, "prepareChapterRead failed: raw=${raw.take(240)}")
            return null
        }
        return PreparedRead(res.proof, res.probe.orEmpty(), res.signalInner)
    }

    suspend fun openChapterManifest(
        kaguyaSrc: String,
        kaguyaUrl: String,
        kaguyaFile: String,
        y1: String,
        subtoken: String,
        challenge: String,
        encryptedImageKey: String,
        encryptedUrls: String,
        userAgent: String,
    ): String? {
        val html = buildManifestHtml(
            kaguyaSrc = kaguyaSrc,
            kaguyaUrl = kaguyaUrl,
            kaguyaFile = kaguyaFile,
            y1 = y1,
            subtoken = subtoken,
            challenge = challenge,
            encryptedImageKey = encryptedImageKey,
            encryptedUrls = encryptedUrls,
            userAgent = userAgent,
        )
        val raw = runBridgeHtml(html, userAgent, mapOf(kaguyaUrl to kaguyaSrc)) ?: return null
        val res = runCatching { raw.parseAs<ManifestBridgeResultDto>() }.getOrNull()
        if (res == null || !res.ok || res.manifestJson.isNullOrEmpty()) {
            Log.w(BRIDGE_TAG, "openChapterManifest failed: raw=${raw.take(240)}")
            return null
        }
        return res.manifestJson
    }

    suspend fun openCaptchaChallenge(
        kaguyaSrc: String,
        kaguyaUrl: String,
        kaguyaFile: String,
        y1: String,
        subtoken: String,
        challenge: String,
        encryptedPayloadKey: String,
        encryptedPayload: String,
        userAgent: String,
    ): String? = openChapterManifest(
        kaguyaSrc = kaguyaSrc,
        kaguyaUrl = kaguyaUrl,
        kaguyaFile = kaguyaFile,
        y1 = y1,
        subtoken = subtoken,
        challenge = challenge,
        encryptedImageKey = encryptedPayloadKey,
        encryptedUrls = encryptedPayload,
        userAgent = userAgent,
    )

    suspend fun sealCaptchaVerify(
        kaguyaSrc: String,
        kaguyaUrl: String,
        challenge: String,
        kaguyaFile: String,
        captchaJson: String,
        captchaKeyB64: String,
        signalJson: String,
        signalKey: String,
        userAgent: String,
    ): Pair<String, String>? {
        val html = buildCaptchaSealHtml(
            kaguyaSrc = kaguyaSrc,
            kaguyaUrl = kaguyaUrl,
            challenge = challenge,
            kaguyaFile = kaguyaFile,
            captchaJson = captchaJson,
            captchaKeyB64 = captchaKeyB64,
            signalJson = signalJson,
            signalKey = signalKey,
            userAgent = userAgent,
        )
        val raw = runBridgeHtml(html, userAgent, mapOf(kaguyaUrl to kaguyaSrc)) ?: return null
        val res = runCatching { raw.parseAs<CaptchaSealBridgeResultDto>() }.getOrNull()
        if (res == null || !res.ok || res.captchaInner.isNullOrEmpty() || res.signalInner.isNullOrEmpty()) {
            Log.w(BRIDGE_TAG, "sealCaptchaVerify failed: raw=${raw.take(240)}")
            return null
        }
        return res.captchaInner to res.signalInner
    }

    // `scripts` are the workers already downloaded: the page's `new Worker` gets them from memory.
    private suspend fun runBridgeHtml(html: String, userAgent: String, scripts: Map<String, String>): String? {
        val scriptsByPath = scripts.mapKeys { it.key.toHttpUrl().encodedPath }
        val bridgeUrl = "$baseUrl$BRIDGE_PATH"
        val baseHost = baseUrl.toHttpUrl().host
        return runCatching {
            // Before any WebView load: the app's WebViews share one renderer
            SakuraWebViewPatch.await()
            runWebView<String>(timeout = 30.seconds) {
                if (userAgent.isNotBlank()) {
                    this.userAgent = userAgent
                }
                interceptRequest { req ->
                    val path = req.url.path.orEmpty()
                    when {
                        // loadData may surface here as a data: URL, which must load untouched.
                        req.url.scheme?.startsWith("http") != true -> null
                        req.url.host == baseHost && path == BRIDGE_PATH -> WebResourceResponse(
                            "text/html",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            html.byteInputStream(),
                        )
                        req.url.host == baseHost && path == SORA_PATH -> soraResponse(req.url)
                        req.url.host == baseHost && path in scriptsByPath -> WebResourceResponse(
                            "application/javascript",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            scriptsByPath.getValue(path).byteInputStream(),
                        )
                        req.url.host == baseHost && path.startsWith("/dist/sakura/") -> proxyRequest(req, noRedirectClient) {
                            header("Accept", "*/*")
                            header("Sec-Fetch-Dest", "worker")
                            header("Sec-Fetch-Mode", "same-origin")
                            header("Sec-Fetch-Site", "same-origin")
                        }
                        else -> WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            200,
                            "OK",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                }
                webMessageBridge(BRIDGE_NAME, setOf(baseUrl)) { message ->
                    resolve(message)
                }
                // Suwayomi does not intercept the first navigation of loadUrl, so the page is handed over here.
                loadData(bridgeUrl, html)
            }
        }.onFailure { t ->
            Log.w(BRIDGE_TAG, "runBridgeHtml failed: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrNull()
    }

    private fun soraResponse(url: Uri): WebResourceResponse {
        val plain = soraOpen(
            url.getQueryParameter("d").orEmpty(),
            url.getQueryParameter("k").orEmpty(),
            url.getQueryParameter("m")?.toIntOrNull() ?: 0,
            url.getQueryParameter("c").orEmpty(),
        )
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            if (plain == null) 404 else 200,
            if (plain == null) "Not Found" else "OK",
            mapOf("Cache-Control" to "no-store"),
            plain.orEmpty().byteInputStream(),
        )
    }

    private fun String?.toSafeJsJson(): String = toJsonString().replace("</", "<\\/")

    private fun buildHydraHtml(
        hydraSrc: String,
        hydraUrl: String,
        hydraFile: String,
        challenge: String,
        algorithm: String,
        userAgent: String,
        kaguyaSrc: String?,
        kaguyaUrl: String?,
        kaguyaFile: String?,
        signalJson: String?,
        signalKey: String?,
    ): String = """
        <!DOCTYPE html><html><head><link rel="icon" href="data:,"></head><body><script>
        $WORKER_BOOT_JS
        $VMIE_JS
        (async () => {
          try {
            const ua = ${userAgent.toSafeJsJson()};
            const challenge = ${challenge.toSafeJsJson()};
            const hydra = loadHydra(${hydraSrc.toSafeJsJson()}, ${hydraUrl.toSafeJsJson()}, ${hydraFile.toSafeJsJson()}, ua, challenge, ${algorithm.toSafeJsJson()});
            const { proof, probe } = await hydra.prove();
            let signalInner = null;
            const kSrc = ${kaguyaSrc.toSafeJsJson()};
            if (kSrc) {
              const kaguya = loadKaguya(kSrc, ${kaguyaUrl.toSafeJsJson()}, ${kaguyaFile.toSafeJsJson()}, ua, challenge);
              signalInner = await kaguya.encryptInner(${signalJson.toSafeJsJson()}, ${signalKey.toSafeJsJson()}, 0);
            }
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: true, proof, probe, signalInner }));
          } catch (e) {
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: false, error: String(e && e.message || e) + (e && e.stack ? " | " + String(e.stack).slice(0, 180) : "") }));
          }
        })();
        </script></body></html>
    """.trimIndent()

    private fun buildManifestHtml(
        kaguyaSrc: String,
        kaguyaUrl: String,
        kaguyaFile: String,
        y1: String,
        subtoken: String,
        challenge: String,
        encryptedImageKey: String,
        encryptedUrls: String,
        userAgent: String,
    ): String = """
        <!DOCTYPE html><html><head><link rel="icon" href="data:,"></head><body><script>
        $WORKER_BOOT_JS
        $VMIE_JS
        $TSUKI_OPEN_JS
        $YGGDRASIL_DECIPHER_JS
        (async () => {
          try {
            const ua = ${userAgent.toSafeJsJson()};
            const challenge = ${challenge.toSafeJsJson()};
            const ephemKey = await decipherYggdrasil(${y1.toSafeJsJson()}, ${subtoken.toSafeJsJson()}, ${baseUrl.toSafeJsJson()});
            const kaguya = loadKaguya(${kaguyaSrc.toSafeJsJson()}, ${kaguyaUrl.toSafeJsJson()}, ${kaguyaFile.toSafeJsJson()}, ua, challenge);
            const innerImg = await openOuter(${encryptedImageKey.toSafeJsJson()}, ephemKey, 1, challenge);
            if (innerImg === null) throw new Error("outer_img_failed");
            const imgKey = await kaguya.decryptInner(innerImg, ephemKey, 1);
            const innerUrls = await openOuter(${encryptedUrls.toSafeJsJson()}, imgKey, 0, challenge);
            if (innerUrls === null) throw new Error("outer_urls_failed");
            const manifestLatin1 = await kaguya.decryptInner(innerUrls, imgKey, 0);
            const bytes = new Uint8Array(manifestLatin1.length);
            for (let i = 0; i < manifestLatin1.length; i++) bytes[i] = manifestLatin1.charCodeAt(i) & 0xff;
            const manifestJson = new TextDecoder("utf-8").decode(bytes);
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: true, manifestJson }));
          } catch (e) {
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: false, error: String(e && e.message || e) + (e && e.stack ? " | " + String(e.stack).slice(0, 180) : "") }));
          }
        })();
        </script></body></html>
    """.trimIndent()

    private fun buildCaptchaSealHtml(
        kaguyaSrc: String,
        kaguyaUrl: String,
        challenge: String,
        kaguyaFile: String,
        captchaJson: String,
        captchaKeyB64: String,
        signalJson: String,
        signalKey: String,
        userAgent: String,
    ): String = """
        <!DOCTYPE html><html><head><link rel="icon" href="data:,"></head><body><script>
        $WORKER_BOOT_JS
        $VMIE_JS
        (async () => {
          try {
            const ua = ${userAgent.toSafeJsJson()};
            const kaguya = loadKaguya(${kaguyaSrc.toSafeJsJson()}, ${kaguyaUrl.toSafeJsJson()}, ${kaguyaFile.toSafeJsJson()}, ua, ${challenge.toSafeJsJson()});
            const capKey = atob(${captchaKeyB64.toSafeJsJson()});
            const captchaInner = await kaguya.encryptInner(${captchaJson.toSafeJsJson()}, capKey, 0);
            const signalInner = await kaguya.encryptInner(${signalJson.toSafeJsJson()}, ${signalKey.toSafeJsJson()}, 0);
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: true, captchaInner, signalInner }));
          } catch (e) {
            window.$BRIDGE_NAME.postMessage(JSON.stringify({ ok: false, error: String(e && e.message || e) + (e && e.stack ? " | " + String(e.stack).slice(0, 180) : "") }));
          }
        })();
        </script></body></html>
    """.trimIndent()
}

internal class HydraProof(val proof: String, val probe: String)

internal class PreparedRead(val proof: String, val probe: String, val signalInner: String)

private const val WORKER_BOOT_JS = """
function bootWorker(src, fileName, userAgent) {
  const anchorRe = /(?:let|var|,)\s*([A-Za-z0-9_${'$'}]+)=([A-Za-z0-9_${'$'}]+)\(([A-Za-z0-9_${'$'}]+)(?:,undefined,0x0)?\);\3=null;/g;
  const matches = [...src.matchAll(anchorRe)];
  if (!matches.length) throw new Error("w_anchor_missing");
  const last = matches[matches.length - 1];
  const prev = matches.length >= 2 ? matches[matches.length - 2] : null;
  const clVar = last[1];
  const wVar = last[3];
  const uProbe = prev
    ? "globalThis.__u0=(function(){const __f=" + prev[1] + "(0);for(let __k=0;__k<32;__k++){const __v=__f[__k];if(__v&&typeof __v==='object'&&Array.isArray(__v))return Array.from(__v);}return [];})();"
    : "globalThis.__u0=[];";
  const frameProbe =
    ";globalThis.__frames=[];for(let __i=0;__i<" + wVar + ".length;__i++){const __f=" + clVar + "(__i);let __ca=[];for(let __k=0;__k<32;__k++){const __v=__f[__k];if(__v&&typeof __v==='object'&&Array.isArray(__v)){__ca=Array.from(__v);break;}}globalThis.__frames.push({i:__i,p1:__f[0x20]||0,p2:__f[0x21]||0,Ca:__ca});}" +
    uProbe +
    "(function(){const __u=globalThis.__u0||[];const __prefix=__u.find(s=>typeof s==='string'&&s.startsWith('/dist/sakura/')&&s.endsWith('/'))||'/dist/sakura/workers/__hydra/capitulo/';const __search=__u.find(s=>typeof s==='string'&&s.startsWith('?transport='))||'?transport=3';const __wname=__u.find(s=>s==='sakura-kaguya'||s==='sakura-hydra')||(__prefix.includes('kaguya')?'sakura-kaguya':'sakura-hydra');name=globalThis.name=__wname;location=globalThis.location=new URL('https://sakuramangas.org'+__prefix+" + JSON.stringify(fileName) + "+__search);})();" +
    wVar + "=null;";

  const orig = last[0];
  const patched = src.slice(0, last.index) + orig.replace(";" + wVar + "=null;", frameProbe) + src.slice(last.index + orig.length);

  function FakeEventTarget() {}
  FakeEventTarget.prototype.addEventListener = function () {};
  FakeEventTarget.prototype.removeEventListener = function () {};
  FakeEventTarget.prototype.dispatchEvent = function () { return true; };
  function FakeDedicatedWorkerGlobalScope() {}
  Object.setPrototypeOf(FakeDedicatedWorkerGlobalScope.prototype, FakeEventTarget.prototype);
  FakeDedicatedWorkerGlobalScope.prototype.postMessage = function () {};
  FakeDedicatedWorkerGlobalScope.prototype.close = function () {};
  FakeDedicatedWorkerGlobalScope.prototype.importScripts = function () {};
  function FakeMessagePort() {}
  Object.setPrototypeOf(FakeMessagePort.prototype, FakeEventTarget.prototype);
  FakeMessagePort.prototype.postMessage = function () {};
  FakeMessagePort.prototype.start = function () {};
  function FakeMessageEvent(type, init) {
    this.type = type || "message";
    this._data = init && init.data;
    this._ports = (init && init.ports) || [];
  }
  Object.defineProperty(FakeMessageEvent.prototype, "data", { get() { return this._data; }, configurable: true });
  Object.defineProperty(FakeMessageEvent.prototype, "ports", { get() { return this._ports || []; }, configurable: true });
  function FakeWorker() {}
  Object.setPrototypeOf(FakeWorker.prototype, FakeEventTarget.prototype);
  FakeWorker.prototype.postMessage = function () {};
  FakeWorker.prototype.terminate = function () {};
  function FakeMessageChannel() { this.port1 = new FakeMessagePort(); this.port2 = new FakeMessagePort(); }

  const realGlobal = typeof window !== "undefined" ? window : globalThis;
  const realCrypto = realGlobal.crypto;
  const realSubtle = realCrypto && realCrypto.subtle;
  const safeSubtle = realSubtle ? {
    digest: (...a) => realSubtle.digest(...a),
    importKey: (...a) => realSubtle.importKey(...a),
    sign: (...a) => realSubtle.sign(...a),
    verify: (...a) => realSubtle.verify(...a),
    encrypt: (...a) => realSubtle.encrypt(...a),
    decrypt: (...a) => realSubtle.decrypt(...a),
    deriveBits: (...a) => realSubtle.deriveBits(...a),
    deriveKey: (...a) => realSubtle.deriveKey(...a),
  } : undefined;
  const safeCrypto = realCrypto ? {
    subtle: safeSubtle,
    getRandomValues: (a) => realCrypto.getRandomValues(a),
  } : undefined;
  const safePerf = realGlobal.performance
    ? { now: () => realGlobal.performance.now() }
    : { now: () => Date.now() };
  const fnAtob = (s) => realGlobal.atob(s);
  const fnBtoa = (s) => realGlobal.btoa(s);
  const fnSetTimeout = (...a) => realGlobal.setTimeout(...a);
  const fnClearTimeout = (id) => realGlobal.clearTimeout(id);
  const fnSetInterval = (...a) => realGlobal.setInterval(...a);
  const fnClearInterval = (id) => realGlobal.clearInterval(id);
  const fnQueueMicrotask = (fn) => realGlobal.queueMicrotask(fn);
  const fnFetch = (...a) => realGlobal.fetch(...a);

  const sb = Object.create(FakeDedicatedWorkerGlobalScope.prototype);
  const fnAddEL = (...a) => sb.addEventListener(...a);
  const fnRemEL = (...a) => sb.removeEventListener(...a);
  const fnDispE = (...a) => sb.dispatchEvent(...a);
  const fnPostMsg = (...a) => sb.postMessage(...a);
  const fnClose = (...a) => sb.close(...a);
  const fnImport = (...a) => sb.importScripts(...a);
  const initLocation = new URL("https://sakuramangas.org/");
  const initNavigator = { userAgent };

  Object.assign(sb, {
    Object, Function, Array, Map, Set, WeakMap, WeakSet, Proxy, Reflect, Promise,
    Error, TypeError, RangeError, Number, String, Boolean, RegExp, Math, JSON, Date,
    Uint8Array, Uint16Array, Uint32Array, Int32Array, ArrayBuffer, DataView,
    URL, TextEncoder, TextDecoder, parseInt, parseFloat, isNaN, isFinite,
    encodeURIComponent, decodeURIComponent, console,
    crypto: safeCrypto,
    CryptoKey: realGlobal.CryptoKey,
    performance: safePerf,
    atob: fnAtob,
    btoa: fnBtoa,
    setTimeout: fnSetTimeout,
    clearTimeout: fnClearTimeout,
    setInterval: fnSetInterval,
    clearInterval: fnClearInterval,
    queueMicrotask: fnQueueMicrotask,
    fetch: fnFetch,
    navigator: initNavigator,
    location: initLocation,
    name: "",
    Worker: FakeWorker,
    MessageChannel: FakeMessageChannel,
    EventTarget: FakeEventTarget,
    DedicatedWorkerGlobalScope: FakeDedicatedWorkerGlobalScope,
    MessagePort: FakeMessagePort,
    MessageEvent: FakeMessageEvent,
    __fns: Object.create(null),
  });
  sb.self = sb;
  sb.globalThis = sb;

  const origDP = Object.defineProperty;
  Object.defineProperty = function (obj, prop, desc) {
    if (typeof obj === "function" && prop === "name" && desc && typeof desc.value === "string") {
      sb.__fns[desc.value] = obj;
    }
    return origDP.call(Object, obj, prop, desc);
  };
  try {
    const runner = new Function(
      "globalThis", "self", "window", "document", "location", "name", "navigator",
      "crypto", "performance", "atob", "btoa",
      "setTimeout", "clearTimeout", "setInterval", "clearInterval", "queueMicrotask", "fetch",
      "addEventListener", "removeEventListener", "dispatchEvent", "postMessage", "close", "importScripts",
      "EventTarget", "DedicatedWorkerGlobalScope", "MessagePort", "MessageEvent", "MessageChannel", "Worker",
      patched
    );
    runner.call(
      sb,
      sb, sb, undefined, undefined, initLocation, "", initNavigator,
      safeCrypto, safePerf, fnAtob, fnBtoa,
      fnSetTimeout, fnClearTimeout, fnSetInterval, fnClearInterval, fnQueueMicrotask, fnFetch,
      fnAddEL, fnRemEL, fnDispE, fnPostMsg, fnClose, fnImport,
      FakeEventTarget, FakeDedicatedWorkerGlobalScope, FakeMessagePort, FakeMessageEvent, FakeMessageChannel, FakeWorker
    );
  } finally {
    Object.defineProperty = origDP;
  }

  const lastStr = (arr) => {
    for (let i = arr.length - 1; i >= 0; i--) if (typeof arr[i] === "string") return arr[i];
    return null;
  };
  const frames = sb.__frames || [];
  const proveFrame = frames.find((f) => f.Ca.includes("hydra-proof-v2\n"));
  if (proveFrame) {
    const fn = sb.__fns[lastStr(proveFrame.Ca)];
    return { prove: (ch, ua, alg) => fn(ch, ua, alg) };
  }
  const decFrame = frames.find((f) => f.Ca.includes("kaguya_payload_too_large"));
  const encFrame = frames.find((f) => f.p1 === 3 && f.Ca.includes("charCodeAt") && f.Ca.includes("fill") && !f.Ca.includes("kaguya_payload_too_large"));
  if (decFrame && encFrame) {
    const encFn = sb.__fns[lastStr(encFrame.Ca)];
    const decFn = sb.__fns[lastStr(decFrame.Ca)];
    return {
      encryptInner: (plain, key, mode) => encFn(plain, key, mode || 0),
      decryptInner: (inner, key, mode) => decFn(inner, key, mode || 0),
    };
  }
  throw new Error("unknown_worker_kind");
}
"""

private const val TSUKI_OPEN_JS = """
function tsukiOpen(encoded, key, mode, rawChallenge) {
  if (typeof encoded !== "string" || !encoded.startsWith("T1.")) return null;
  let b64 = encoded.slice(3).replace(/-/g, "+").replace(/_/g, "/");
  while (b64.length % 4) b64 += "=";
  const bin = atob(b64);
  if (bin.length < 20) return null;
  const raw = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) raw[i] = bin.charCodeAt(i);
  const n = raw.length - 20;

  const rotl32 = (x, r) => ((x << r) | (x >>> (32 - r))) >>> 0;
  const mix32 = (h) => {
    h = (h ^ (h >>> 16)) >>> 0;
    h = Math.imul(h, 2246822507) >>> 0;
    h = (h ^ (h >>> 13)) >>> 0;
    h = Math.imul(h, 3266489909) >>> 0;
    return (h ^ (h >>> 16)) >>> 0;
  };
  const nextU32 = (s) => {
    const r = Math.imul(rotl32(Math.imul(s[1], 5) >>> 0, 7), 9) >>> 0;
    const t = (s[1] << 9) >>> 0;
    s[2] = (s[2] ^ s[0]) >>> 0;
    s[3] = (s[3] ^ s[1]) >>> 0;
    s[1] = (s[1] ^ s[2]) >>> 0;
    s[0] = (s[0] ^ s[3]) >>> 0;
    s[2] = (s[2] ^ t) >>> 0;
    s[3] = rotl32(s[3], 11);
    return r;
  };
  const acc = new Uint32Array([2166136261, 2654435769, 2246822507, 3266489909]);
  const absorbByte = (b) => {
    b &= 255;
    acc[0] = Math.imul(acc[0] ^ b, 16777619) >>> 0;
    acc[1] = Math.imul(acc[1] ^ b, 2654435761) >>> 0;
    acc[2] = Math.imul(acc[2] ^ b, 2246822519) >>> 0;
    acc[3] = Math.imul(acc[3] ^ b, 3266489917) >>> 0;
  };
  const absorbStr = (s) => {
    for (let i = 0; i < s.length; i++) absorbByte(s.charCodeAt(i));
    absorbByte(0);
  };
  absorbStr("sakura-tsuki-v1");
  absorbByte(mode === 1 ? 1 : 0);
  absorbByte(0);
  absorbStr(rawChallenge || "");
  absorbStr(key);
  for (let i = 0; i < 12; i++) absorbByte(raw[i]);

  const st = new Uint32Array([
    mix32((acc[0] ^ rotl32(acc[3], 13)) >>> 0),
    mix32((acc[1] ^ rotl32(acc[0], 17)) >>> 0),
    mix32((acc[2] ^ rotl32(acc[1], 5)) >>> 0),
    mix32((acc[3] ^ rotl32(acc[2], 23)) >>> 0),
  ]);
  if ((st[0] | st[1] | st[2] | st[3]) === 0) st[0] = 2654435769;

  const sb = new Uint8Array(256);
  for (let i = 0; i < 256; i++) sb[i] = i;
  for (let i = 255; i > 0; i--) {
    const j = nextU32(st) % (i + 1);
    const tmp = sb[i]; sb[i] = sb[j]; sb[j] = tmp;
  }
  const inv = new Uint8Array(256);
  for (let i = 0; i < 256; i++) inv[sb[i]] = i;

  let chain = nextU32(st) & 255;
  let tagA = nextU32(st);
  let tagB = (nextU32(st) | 1) >>> 0;
  let w = 0;
  let out = "";
  for (let i = 0; i < n; i++) {
    const lane = i & 3;
    if (lane === 0) w = nextU32(st);
    const c = raw[12 + i];
    out += String.fromCharCode(inv[((c - chain) & 255) ^ ((w >>> (lane << 3)) & 255)]);
    chain = c;
    tagA = Math.imul(tagA ^ c, 16777619) >>> 0;
    tagB = Math.imul((tagB + c) >>> 0, 2654435761) >>> 0;
  }
  const f = mix32((tagA ^ n ^ rotl32(tagB, 16)) >>> 0);
  const s = mix32((tagB ^ f ^ (Math.imul(n, 2246822507) >>> 0)) >>> 0);
  const o = 12 + n;
  const ok =
    raw[o] === (f & 255) && raw[o + 1] === ((f >>> 8) & 255) && raw[o + 2] === ((f >>> 16) & 255) && raw[o + 3] === (f >>> 24) &&
    raw[o + 4] === (s & 255) && raw[o + 5] === ((s >>> 8) & 255) && raw[o + 6] === ((s >>> 16) & 255) && raw[o + 7] === (s >>> 24);
  return ok ? out : null;
}
"""

private const val YGGDRASIL_DECIPHER_JS = """
async function decipherYggdrasil(y1, subtoken, baseUrl) {
  const paths = [
    "/dist/sakura/workers/__yggdrasil/yggdrasil-nw.js?transport=5",
    "/dist/sakura/__yggdrasil/yggdrasil-nw.js?transport=5",
  ];
  let lastErr = null;
  for (const p of paths) {
    try {
      return await decipherYggdrasilAt(y1, subtoken, baseUrl + p);
    } catch (e) {
      lastErr = e;
    }
  }
  throw lastErr || new Error("ygg_all_paths_failed");
}

async function decipherYggdrasilAt(y1, subtoken, workerUrl) {
  const VERSION = 5;
  const sessionKey = await crypto.subtle.generateKey({ name: "HMAC", hash: "SHA-256", length: 256 }, false, ["sign", "verify"]);
  const coord = new Worker(workerUrl, { name: "sakura-yggdrasil" });
  const channel = new MessageChannel();
  const rnd = new Uint8Array(16);
  crypto.getRandomValues(rnd);
  const requestId = Array.from(rnd, (b) => b.toString(16).padStart(2, "0")).join("");
  const probe = new Uint8Array(32);
  crypto.getRandomValues(probe);
  const expiresAt = Date.now() + 15000;

  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("ygg_connect_timeout")), 10000);
      coord.onerror = (err) => { clearTimeout(timer); reject(new Error(err.message || "ygg_worker_error")); };
      channel.port1.onmessage = (ev) => {
        if (ev.data && ev.data.operation === "ready") {
          clearTimeout(timer);
          resolve();
        }
      };
      coord.postMessage(
        { version: VERSION, operation: "connect", requestId, expiresAt, sessionKey, environmentProbe: probe.buffer },
        [channel.port2]
      );
    });

    const body = JSON.stringify({ data: y1, key: subtoken });
    const macInput = new TextEncoder().encode(JSON.stringify(["sakura-yggdrasil", VERSION, "decipher", requestId, 1, expiresAt, body]));
    const macBuf = new Uint8Array(await crypto.subtle.sign("HMAC", sessionKey, macInput));
    const mac = Array.from(macBuf, (b) => b.toString(16).padStart(2, "0")).join("");

    const resultBody = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error("ygg_decipher_timeout")), 15000);
      channel.port1.onmessage = (ev) => {
        if (ev.data && ev.data.operation === "result") {
          clearTimeout(timer);
          resolve(ev.data.body);
        }
      };
      channel.port1.postMessage({ version: VERSION, operation: "decipher", requestId, sequence: 1, expiresAt, body, mac });
    });

    const parsed = JSON.parse(resultBody);
    if (!parsed.ok) throw new Error(parsed.error || "ygg_decipher_failed");
    return parsed.result;
  } finally {
    channel.port1.close();
    coord.terminate();
  }
}
"""
