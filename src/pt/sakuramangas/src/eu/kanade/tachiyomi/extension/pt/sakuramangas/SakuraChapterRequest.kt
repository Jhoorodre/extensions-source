package eu.kanade.tachiyomi.extension.pt.sakuramangas

import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer

// Headers and field order copied from the site's reader: it sends no X-Requested-With.
internal fun chapterApiHeaders(base: Headers.Builder, clientSignature: String, verifyKey1: String, verifyKey2: String, csrf: String): Headers = base
    .removeAll("X-Requested-With")
    .set("X-Client-Signature", clientSignature)
    .set("X-Verification-Key-1", verifyKey1)
    .set("X-Verification-Key-2", verifyKey2)
    .set("X-CSRF-Token", csrf)
    .set("Pragma", "no-cache")
    .set("Cache-Control", "no-cache")
    .build()

internal fun chapterInfoBody(chapterId: String, token: String, wire: String, proof: String, probe: String, challenge: String): RequestBody = FormBody.Builder()
    .add("chapter_id", chapterId)
    .add("token", token)
    .addHydra(wire, proof, probe, challenge)

internal fun chapterReadBody(chapterId: String, token: String, signal: String, wire: String, proof: String, probe: String, challenge: String): RequestBody = FormBody.Builder()
    .add("action", "read")
    .add("chapter_id", chapterId)
    .add("token", token)
    .add("reader_state", "")
    .add("client_signal_payload", signal)
    .addHydra(wire, proof, probe, challenge)

private fun FormBody.Builder.addHydra(wire: String, proof: String, probe: String, challenge: String): RequestBody {
    add("wire", wire)
    add("proof", proof)
    if (probe.isNotEmpty()) add("probe", probe)
    add("challenge", challenge)
    val form = Buffer().also { build().writeTo(it) }
    return form.readByteString().toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType())
}
