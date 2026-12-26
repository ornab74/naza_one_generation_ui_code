package com.qroadscan.nazacam

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class EvidenceMeta(
    val id: String,
    val camera: String,
    val role: String,
    val session: String,
    val started: String,
    val ended: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,
    val rotation: Int,
)

internal data class SealedClip(val sequence: Long, val sha256: String, val plainBytes: Long)

private fun ByteArray.hexDigest(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") {
        "%02x".format(it.toInt() and 255)
    }

private fun ByteArray.hexValue(): String =
    joinToString("") { "%02x".format(it.toInt() and 255) }

private fun bytes(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)
private fun b64(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
private fun unb64(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)

/**
 * A signed append-only local ledger and chunk-authenticated encrypted MP4 envelope.
 * Keystore keys are installation-specific, never exported. The EC public key is
 * exported with evidence. Keep a separately trusted fingerprint/head to detect
 * complete local rollback or a substituted signing identity.
 */
internal class EvidenceVault(context: Context, private val recordingRoot: File) {
    companion object {
        private const val SIGN_ALIAS = "naza_evidence_ec_p256_v1"
        private const val WRAP_ALIAS = "naza_evidence_wrap_aes256_v1"
        private const val DOMAIN = "NAZA-EVIDENCE-v1"
        private const val MAGIC = 0x4e435a31
        private const val CHUNK = 256 * 1024
        private const val MAX_ENTRY = 64 * 1024
        private const val GENESIS = "0000000000000000000000000000000000000000000000000000000000000000"
    }

    private data class Entry(val sequence: Long, val hash: String, val payload: JSONArray)

    private val directory = File(context.filesDir, "evidence-ledger-v1").apply {
        check(isDirectory || mkdirs()) { "Cannot create evidence ledger" }
    }
    private val staging = File(context.filesDir, "evidence-sealing-v1").apply {
        check(isDirectory || mkdirs()) { "Cannot create encryption staging directory" }
    }
    private val anchor = context.getSharedPreferences("naza_evidence_anchor_v1", Context.MODE_PRIVATE)
    private val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val random = SecureRandom()
    private val privateKey: PrivateKey
    private val publicKey: PublicKey
    private val wrappingKey: SecretKey
    private var sequence = 0L
    private var head = GENESIS
    private val seals = HashMap<String, Entry>()
    private val deleted = HashSet<String>()

    init {
        val existing = directory.listFiles()?.any { it.name.endsWith(".json") } == true ||
            recordingRoot.listFiles()?.any { it.name.endsWith(".ncz") } == true ||
            anchor.getLong("sequence", 0) != 0L
        if (!ks.containsAlias(SIGN_ALIAS)) {
            check(!existing) { "Evidence signing key missing; preserve existing data" }
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(
                        SIGN_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                    ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setUserAuthenticationRequired(false).build(),
                )
                generateKeyPair()
            }
        }
        if (!ks.containsAlias(WRAP_ALIAS)) {
            check(!existing) { "Footage encryption key missing; preserve existing data" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .setUserAuthenticationRequired(false).build(),
                )
                generateKey()
            }
        }
        privateKey = ks.getKey(SIGN_ALIAS, null) as PrivateKey
        publicKey = ks.getCertificate(SIGN_ALIAS).publicKey
        wrappingKey = ks.getKey(WRAP_ALIAS, null) as SecretKey
        loadChain()
        // Staging ciphertext is never a committed recording. Raw failed seals
        // are retained separately by the caller instead of silently discarded.
        staging.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    fun fingerprint(): String = publicKey.encoded.hexDigest()

    private fun entryFile(number: Long): File =
        File(directory, number.toString().padStart(20, '0') + ".json")

    private fun entryFiles(): List<File> =
        (directory.listFiles() ?: error("Evidence directory unreadable"))
            .filter { it.isFile && it.name.endsWith(".json") }.sortedBy { it.name }

    private fun readEntry(file: File): Entry {
        check(file.length() in 1L..MAX_ENTRY.toLong()) { "Invalid evidence entry size" }
        val envelope = JSONObject(file.readText(Charsets.UTF_8))
        val payloadBytes = unb64(envelope.getString("payload"))
        val signature = unb64(envelope.getString("signature"))
        val hash = payloadBytes.hexDigest()
        check(hash == envelope.getString("sha256")) { "Evidence digest mismatch" }
        check(Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(payloadBytes)
            verify(signature)
        }) { "Evidence signature invalid" }
        val payload = JSONArray(String(payloadBytes, Charsets.UTF_8))
        check(payload.length() == 18 && payload.getString(0) == DOMAIN) { "Unknown evidence format" }
        val number = payload.getLong(1)
        check(number > 0 && file.name == entryFile(number).name) { "Evidence entry identity mismatch" }
        return Entry(number, hash, payload)
    }

    @Synchronized
    private fun loadChain() {
        val files = entryFiles()
        val expectedAnchor = anchor.getLong("sequence", 0L)
        val expectedHash = anchor.getString("hash", GENESIS)
        check(expectedAnchor >= 0 && expectedAnchor <= files.size.toLong()) {
            "Evidence ledger truncated"
        }
        var previous = GENESIS
        var next = 1L
        val rebuilt = HashMap<String, Entry>()
        val removals = HashSet<String>()
        for (file in files) {
            val entry = readEntry(file)
            val p = entry.payload
            check(entry.sequence == next && p.getString(2) == previous) { "Evidence chain broken" }
            val id = p.getString(4)
            when (p.getString(3)) {
                "seal" -> check(rebuilt.put(id, entry) == null) { "Duplicate recording identity" }
                "delete-authorized" -> {
                    check(rebuilt.containsKey(id)) { "Deletion without a seal" }
                    removals.add(id)
                }
                else -> error("Unknown evidence event")
            }
            if (next == expectedAnchor) check(entry.hash == expectedHash) {
                "Evidence checkpoint mismatch"
            }
            previous = entry.hash
            next++
        }
        sequence = next - 1
        head = previous
        seals.clear()
        seals.putAll(rebuilt)
        deleted.clear()
        deleted.addAll(removals)
        if (sequence > expectedAnchor) {
            check(anchor.edit().putLong("sequence", sequence).putString("hash", head).commit()) {
                "Unable to persist evidence checkpoint"
            }
        }
    }

    private fun payload(
        number: Long, previous: String, event: String, meta: EvidenceMeta,
        clip: SealedClip, reason: String,
    ): JSONArray = JSONArray().put(DOMAIN).put(number).put(previous).put(event)
        .put(meta.id).put(meta.camera).put(meta.role).put(meta.session)
        .put(meta.started).put(meta.ended).put(meta.width).put(meta.height)
        .put(meta.fps).put(meta.codec).put(meta.rotation).put(clip.plainBytes)
        .put(clip.sha256).put(reason)

    @Synchronized
    private fun append(event: String, meta: EvidenceMeta, clip: SealedClip, reason: String): Entry {
        if (sequence > 0) check(readEntry(entryFile(sequence)).hash == head) {
            "Evidence ledger head changed"
        }
        val number = Math.addExact(sequence, 1L)
        val p = payload(number, head, event, meta, clip, reason)
        val canonical = bytes(p.toString())
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(canonical)
            sign()
        }
        val hash = canonical.hexDigest()
        val data = bytes(JSONObject().put("payload", b64(canonical))
            .put("sha256", hash).put("signature", b64(signed)).toString())
        check(data.size <= MAX_ENTRY)
        val file = entryFile(number)
        check(!file.exists()) { "Evidence ledger entry already exists" }
        val temp = File(directory, file.name + ".tmp")
        FileOutputStream(temp).use {
            it.write(data)
            it.fd.sync()
        }
        check(temp.renameTo(file)) { "Unable to commit evidence entry" }
        val result = readEntry(file)
        sequence = number
        head = hash
        if (event == "seal") seals[meta.id] = result else deleted.add(meta.id)
        check(anchor.edit().putLong("sequence", sequence).putString("hash", head).commit()) {
            "Unable to persist evidence checkpoint"
        }
        return result
    }

    private fun nonce(): ByteArray = ByteArray(12).also(random::nextBytes)
    private fun aad(id: String, chunk: Long): ByteArray = bytes("NAZA-CHUNK-v1|$id|$chunk")
    private fun wrapAad(id: String): ByteArray = bytes("NAZA-WRAP-v1|$id")

    private fun encrypt(raw: File, destination: File, id: String): SealedClip {
        check(raw.isFile && raw.length() > 0L && !destination.exists()) { "Invalid seal input" }
        val key = ByteArray(32).also(random::nextBytes)
        val buffer = ByteArray(CHUNK)
        val temp = File(staging, "$id.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var chunk = 0L
        try {
            val wrap = Cipher.getInstance("AES/GCM/NoPadding")
            wrap.init(Cipher.ENCRYPT_MODE, wrappingKey)
            wrap.updateAAD(wrapAad(id))
            val wrapped = wrap.doFinal(key)
            check(wrap.iv.size == 12 && wrapped.size == 48)
            val dataKey = SecretKeySpec(key, "AES")
            FileInputStream(raw).buffered().use { input ->
                FileOutputStream(temp).use { file ->
                    val output = DataOutputStream(BufferedOutputStream(file))
                    output.writeInt(MAGIC)
                    output.write(wrap.iv)
                    output.write(wrapped)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        val iv = nonce()
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, dataKey, GCMParameterSpec(128, iv))
                        cipher.updateAAD(aad(id, chunk++))
                        val encrypted = cipher.doFinal(buffer, 0, count)
                        output.writeInt(count)
                        output.write(iv)
                        output.write(encrypted)
                        digest.update(buffer, 0, count)
                        total += count
                    }
                    output.flush()
                    file.fd.sync()
                }
            }
            check(total == raw.length()) { "Source changed while sealing" }
            check(temp.renameTo(destination)) { "Cannot commit encrypted recording" }
            return SealedClip(0, digest.digest().hexValue(), total)
        } finally {
            key.fill(0)
            buffer.fill(0)
            if (temp.exists()) temp.delete()
        }
    }

    fun seal(raw: File, destination: File, meta: EvidenceMeta): SealedClip {
        synchronized(this) {
            check(!seals.containsKey(meta.id)) { "Recording already sealed" }
        }
        val result = encrypt(raw, destination, meta.id)
        val entry = append("seal", meta, result, "")
        return result.copy(sequence = entry.sequence)
    }

    private fun requireSeal(meta: EvidenceMeta, clip: SealedClip): Entry {
        val entry = seals[meta.id] ?: error("Evidence seal missing")
        check(entry.sequence == clip.sequence &&
            entry.payload.toString() ==
            payload(clip.sequence, entry.payload.getString(2), "seal", meta, clip, "").toString()) {
            "Evidence metadata differs from signed seal"
        }
        return entry
    }

    private fun decrypt(source: File, meta: EvidenceMeta, clip: SealedClip, output: OutputStream?) {
        check(source.isFile && clip.plainBytes > 0L) { "Encrypted recording missing" }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var chunk = 0L
        DataInputStream(BufferedInputStream(FileInputStream(source))).use { input ->
            check(input.readInt() == MAGIC) { "Unknown encrypted recording format" }
            val wrapIv = ByteArray(12).also(input::readFully)
            val wrapped = ByteArray(48).also(input::readFully)
            val wrap = Cipher.getInstance("AES/GCM/NoPadding")
            wrap.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, wrapIv))
            wrap.updateAAD(wrapAad(meta.id))
            val key = wrap.doFinal(wrapped)
            try {
                val dataKey = SecretKeySpec(key, "AES")
                while (total < clip.plainBytes) {
                    val count = input.readInt()
                    check(count in 1..CHUNK && count.toLong() <= clip.plainBytes - total) {
                        "Invalid encrypted chunk length"
                    }
                    val iv = ByteArray(12).also(input::readFully)
                    val encrypted = ByteArray(count + 16).also(input::readFully)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, iv))
                    cipher.updateAAD(aad(meta.id, chunk++))
                    val plain = cipher.doFinal(encrypted)
                    try {
                        digest.update(plain)
                        output?.write(plain)
                        total += plain.size
                    } finally {
                        plain.fill(0)
                    }
                }
                check(input.read() == -1 && total == clip.plainBytes) { "Encrypted recording length changed" }
                check(digest.digest().hexValue() == clip.sha256) { "Video SHA-256 mismatch" }
            } finally {
                key.fill(0)
            }
        }
    }

    @Synchronized
    fun verify(source: File, meta: EvidenceMeta, clip: SealedClip, output: OutputStream? = null) {
        loadChain()
        requireSeal(meta, clip)
        decrypt(source, meta, clip, output)
    }

    @Synchronized
    fun authorizeDeletion(meta: EvidenceMeta, clip: SealedClip, reason: String) {
        requireSeal(meta, clip)
        if (meta.id !in deleted) append("delete-authorized", meta, clip, reason)
    }

    @Synchronized
    fun bundle(video: File, destination: File, meta: EvidenceMeta, clip: SealedClip) {
        loadChain()
        requireSeal(meta, clip)
        FileOutputStream(destination).use { file ->
            ZipOutputStream(BufferedOutputStream(file)).use { zip ->
                zip.setLevel(0)
                fun item(name: String, data: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
                item("public-key.der", publicKey.encoded)
                item("checkpoint.json", bytes(JSONObject().put("sequence", sequence)
                    .put("sha256", head).put("publicKeySha256", fingerprint())
                    .put("recordingId", meta.id).toString(2)))
                item("README.txt", bytes(
                    "Naza Cam evidence. Verify signatures, chain and MP4 SHA-256. " +
                        "Trust the public-key fingerprint and latest checkpoint separately. " +
                        "Device clock is not a trusted timestamp. The ledger contains camera IDs " +
                        "and timestamps of other segments, including authorized loop deletions. " +
                        "This exported MP4 is not encrypted; store it securely.\n",
                ))
                for (entry in entryFiles()) {
                    zip.putNextEntry(ZipEntry("ledger/" + entry.name))
                    entry.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry("video/" + meta.id + ".mp4"))
                // Decrypt and authenticate directly into the ZIP, no plaintext staging copy.
                decrypt(video, meta, clip, zip)
                zip.closeEntry()
            }
        }
    }
}
