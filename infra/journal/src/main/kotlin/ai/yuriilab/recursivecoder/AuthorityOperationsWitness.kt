package ai.yuriilab.recursivecoder

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import java.util.HexFormat

/**
 * Standalone qualification protocol. No runtime registration, no SSH
 * administration, and no authority to execute or acknowledge an effect.
 * The witness operator must independently collect the physical images while
 * publishers are excluded. A signed record is not proof of that exclusion.
 */
internal enum class AuthorityOperationsPhase(val wireValue: String) {
    ACTIVE("ACTIVE"), FROZEN("FROZEN"), PREPARED("PREPARED"), CUTOVER("CUTOVER"),
    VERIFIED("VERIFIED"), QUARANTINED("QUARANTINED"), RETIRED("RETIRED");

    companion object {
        fun decode(value: String) = entries.singleOrNull { it.wireValue == value }
    }
}

internal enum class AuthorityOperationsDenial(val code: String) {
    INVALID_RECORD("WITNESS_INVALID_RECORD"),
    STALE_CAS("WITNESS_STALE_CAS"),
    INVALID_TRANSITION("WITNESS_INVALID_TRANSITION"),
    CREDENTIAL_REUSE("WITNESS_CREDENTIAL_REUSE"),
    KEY_REUSE("WITNESS_KEY_REUSE"),
    IMAGE_MISMATCH("WITNESS_IMAGE_MISMATCH"),
    HISTORY_AUTHENTICATION("WITNESS_HISTORY_AUTHENTICATION"),
    CAPACITY("WITNESS_CAPACITY"),
    CORRUPT_LOG("WITNESS_CORRUPT_LOG"),
    UNSAFE_STORAGE("WITNESS_UNSAFE_STORAGE"),
    STORAGE_UNAVAILABLE("WITNESS_STORAGE_UNAVAILABLE"),
    STORAGE_BUSY("WITNESS_STORAGE_BUSY"),
    SIGNER_MISMATCH("WITNESS_SIGNER_MISMATCH"),
    PUBLICATION_UNCERTAIN("WITNESS_PUBLICATION_UNCERTAIN")
}

internal class AuthorityOperationsDenied(val denial: AuthorityOperationsDenial) :
    IllegalStateException(denial.code)

private fun demand(code: AuthorityOperationsDenial, condition: Boolean) {
    if (!condition) throw AuthorityOperationsDenied(code)
}

private inline fun <T> guarded(code: AuthorityOperationsDenial, action: () -> T): T = try {
    action()
} catch (failure: AuthorityOperationsDenied) {
    throw failure
} catch (_: Exception) {
    throw AuthorityOperationsDenied(code)
}

private const val WITNESS_DOMAIN = "recursive-coder/authority-operations-witness/v1"
private const val WITNESS_SIGNATURE = "Ed25519"
private const val WITNESS_KEY_PAIR_PROBE = "recursive-coder/authority-witness-key-pair-probe/v1"
// A second descriptor for a POSIX-locked inode in the same JVM can release
// its lock on close. Serialize all witness opens in this JVM as well.
private val witnessJvmMonitor = Any()

internal data class AuthorityCredentialIds(
    val sshClient: String, val sshHost: String, val transport: String, val history: String
) {
    fun values() = listOf(sshClient, sshHost, transport, history)
}

internal data class AuthoritySegmentPin(val credentialId: String, val length: Int, val sha256: String) {
    fun token() = "$credentialId:$length:$sha256"
}

internal data class AuthorityOperationsRecord(
    val generation: Long,
    val predecessor: String,
    val phase: AuthorityOperationsPhase,
    val credentials: AuthorityCredentialIds,
    val markerSha256: String,
    val segments: List<AuthoritySegmentPin>,
    val rootVersion: Long,
    val rootSha256: String,
    val historyKeyProof: String,
    val evidenceSha256: String
) {
    fun canonical(register: EffectAuthorityRegister): String = listOf(
        WITNESS_DOMAIN, AuthorityWire.identity(register),
        generation.toString(), predecessor, phase.wireValue, credentials.values().joinToString(","),
        markerSha256, segments.joinToString(",") { it.token() }, rootVersion.toString(),
        rootSha256, historyKeyProof, evidenceSha256
    ).joinToString("\n")

    fun digest(register: EffectAuthorityRegister) =
        AuthorityWire.hash(canonical(register).toByteArray(Charsets.US_ASCII))
}

internal data class AuthoritySegmentImage(val primary: ByteArray, val mirror: ByteArray)
internal data class AuthorityHistoryImage(val marker: ByteArray, val segments: List<AuthoritySegmentImage>)

internal object AuthorityOperationsHistory {
    private const val SEGMENT = "recursive-coder/authority-history-segment/v1"
    private const val KEY_PROOF = "recursive-coder/authority-history-key-proof/v1"
    private const val MAX_SEGMENTS = 128
    private val sha256 = Regex("[0-9a-f]{64}")
    internal fun isDigest(value: String) = sha256.matches(value)

    private fun headerValue(register: EffectAuthorityRegister, predecessor: AuthoritySegmentPin,
                            rootSha256: String, credentialId: String): String =
        listOf(AuthorityWire.identity(register), predecessor.token(), rootSha256, credentialId).joinToString("\n")

    // New segment creation must be offline, exclusive, forced and independently
    // inventoried. This only produces the exact authenticated header bytes.
    fun successorHeader(register: EffectAuthorityRegister, predecessor: AuthoritySegmentPin,
                        rootSha256: String, credentialId: String, key: ByteArray): ByteArray =
        AuthorityWire.pack(key, SEGMENT, headerValue(register, predecessor, rootSha256, credentialId)) +
            byteArrayOf(10)

    private fun lines(bytes: ByteArray): List<String> {
        demand(AuthorityOperationsDenial.CAPACITY, bytes.size <= AuthorityWire.LIMIT)
        demand(AuthorityOperationsDenial.IMAGE_MISMATCH, bytes.isNotEmpty() && bytes.all { it.toInt() in 0..127 })
        val lines = bytes.toString(Charsets.US_ASCII).split('\n')
        demand(AuthorityOperationsDenial.IMAGE_MISMATCH, lines.last().isEmpty() && lines.size >= 2)
        return lines.dropLast(1)
    }

    // A retired key is not a second write credential. Its exact old bytes
    // must already be pinned by the independently authenticated witness.
    private fun sealedPayload(line: String): String {
        val fields = line.split('.')
        demand(AuthorityOperationsDenial.HISTORY_AUTHENTICATION, fields.size == 2 && isDigest(fields[1]))
        val bytes = guarded(AuthorityOperationsDenial.HISTORY_AUTHENTICATION) { Base64.getDecoder().decode(fields[0]) }
        demand(
            AuthorityOperationsDenial.HISTORY_AUTHENTICATION,
            Base64.getEncoder().encodeToString(bytes) == fields[0] && bytes.all { it.toInt() in 0..127 }
        )
        return bytes.toString(Charsets.US_ASCII)
    }

    data class Measurement(val marker: String, val pins: List<AuthoritySegmentPin>,
                           val version: Long, val root: String, val keyProof: String)

    fun measure(register: EffectAuthorityRegister, previous: AuthorityOperationsRecord?,
                activeCredential: String, key: ByteArray, image: AuthorityHistoryImage,
                newSegment: Boolean): Measurement = guarded(AuthorityOperationsDenial.IMAGE_MISMATCH) {
        demand(AuthorityOperationsDenial.HISTORY_AUTHENTICATION, key.size == 32 && isDigest(activeCredential))
        val activeKey = key.copyOf()
        val keyProof = AuthorityWire.hash(AuthorityWire.pack(activeKey, KEY_PROOF, AuthorityWire.identity(register)))
        val priorPins = previous?.segments.orEmpty()
        val count = if (previous == null) 1 else priorPins.size + if (newSegment) 1 else 0
        demand(AuthorityOperationsDenial.CAPACITY, count in 1..MAX_SEGMENTS)
        demand(AuthorityOperationsDenial.IMAGE_MISMATCH, image.segments.size == count)
        demand(AuthorityOperationsDenial.CAPACITY, image.marker.size <= AuthorityWire.LIMIT &&
            image.segments.sumOf { it.primary.size.toLong() } <= AuthorityWire.LIMIT &&
            image.segments.sumOf { it.mirror.size.toLong() } <= AuthorityWire.LIMIT)
        val marker = image.marker.copyOf()
        val markerDigest = AuthorityWire.hash(marker)
        if (previous != null) demand(AuthorityOperationsDenial.IMAGE_MISMATCH, previous.markerSha256 == markerDigest)
        val roots = mutableListOf<EffectAuthorityRoot>()
        val pins = mutableListOf<AuthoritySegmentPin>()
        for ((index, pair) in image.segments.withIndex()) {
            val bytes = pair.primary.copyOf()
            demand(AuthorityOperationsDenial.IMAGE_MISMATCH, bytes.contentEquals(pair.mirror.copyOf()))
            val parts = lines(bytes)
            val active = index == count - 1
            val prior = priorPins.getOrNull(index)
            val credential = if (active) activeCredential else checkNotNull(prior).credentialId
            val pin = AuthoritySegmentPin(credential, bytes.size, AuthorityWire.hash(bytes))
            if (prior != null) {
                demand(
                    AuthorityOperationsDenial.IMAGE_MISMATCH,
                    prior.credentialId == credential && bytes.size >= prior.length
                )
                demand(
                    AuthorityOperationsDenial.IMAGE_MISMATCH,
                    AuthorityWire.hash(bytes.copyOf(prior.length)) == prior.sha256
                )
                if (!active) demand(AuthorityOperationsDenial.IMAGE_MISMATCH, pin == prior)
            }
            val headerDomain = if (index == 0) AuthorityWire.PROVISION else SEGMENT
            val header = if (index == 0) AuthorityWire.identity(register) else headerValue(
                register, pins.last(), roots.lastOrNull()?.let { checkNotNull(EffectAuthorityPolicy.digest(it)) }
                    ?: AuthorityWire.ABSENT, credential)
            fun payload(line: String, domain: String): String {
                if (!active) return sealedPayload(line)
                val packet = line.toByteArray(Charsets.US_ASCII)
                val value = AuthorityWire.unpack(activeKey, domain, packet)
                    ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.HISTORY_AUTHENTICATION)
                demand(AuthorityOperationsDenial.HISTORY_AUTHENTICATION,
                    AuthorityWire.pack(activeKey, domain, value).contentEquals(packet))
                return value
            }
            demand(AuthorityOperationsDenial.IMAGE_MISMATCH, payload(parts.first(), headerDomain) == header)
            if (index == 0) {
                demand(
                    AuthorityOperationsDenial.IMAGE_MISMATCH,
                    marker.contentEquals((parts.first() + "\n").toByteArray(Charsets.US_ASCII))
                )
            }
            for (line in parts.drop(1)) {
                roots.add(AuthorityWire.decode(payload(line, AuthorityWire.RECORD))
                    ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.IMAGE_MISMATCH))
            }
            // Each individual segment is bounded; cap the aggregate too.
            demand(
                AuthorityOperationsDenial.CAPACITY,
                pins.sumOf { it.length.toLong() } + bytes.size <= AuthorityWire.LIMIT
            )
            pins.add(pin)
        }
        demand(AuthorityOperationsDenial.IMAGE_MISMATCH, roots.isEmpty() || AuthorityWire.validHistory(roots, register))
        Measurement(markerDigest, pins.toList(), roots.size.toLong(),
            roots.lastOrNull()?.let { checkNotNull(EffectAuthorityPolicy.digest(it)) } ?: AuthorityWire.ABSENT,
            keyProof)
    }
}

/** Internal qualification-only fault points; no command-line exposure. */
internal enum class AuthorityWitnessFaultPoint {
    AFTER_WRITE_BEFORE_FORCE, AFTER_LOCK_RELEASE
}

/**
 * Signed, exact-CAS, append-only witness log for an independently administered
 * qualification host. Existing files are supplied by the operator; no creation
 * or repair is offered. An independently retained enrollment inventory and
 * physical append-only enforcement are prerequisites, not attested here.
 *
 * The signer is operator-owned; the caller must not be an agent or authority
 * service principal. This is not a remote service or production admission gate.
 */
internal class AuthorityOperationsWitness(
    private val register: EffectAuthorityRegister,
    private val log: Path,
    private val mutex: Path,
    private val signer: PrivateKey,
    private val verifier: PublicKey,
    private val requireAppendOnly: Boolean = true,
    private val fault: (AuthorityWitnessFaultPoint) -> Unit = {}
) {
    init {
        demand(
            AuthorityOperationsDenial.INVALID_RECORD,
            listOf(register.hostId, register.sessionId, register.registerId)
                .all(ToolAuthorizationPolicy::validHostIdentifier) &&
                AuthorityOperationsHistory.isDigest(register.epoch)
        )
    }

    // Distinguish an inconsistent key configuration from a damaged log.
    // The probe cannot be interpreted as a signed witness record.
    private fun verifyKeyPair() = guarded(AuthorityOperationsDenial.SIGNER_MISMATCH) {
        val probe = (WITNESS_KEY_PAIR_PROBE + "\n" + AuthorityWire.identity(register))
            .toByteArray(Charsets.US_ASCII)
        val proof = Signature.getInstance(WITNESS_SIGNATURE).apply {
            initSign(signer)
            update(probe)
        }.sign()
        val matches = Signature.getInstance(WITNESS_SIGNATURE).apply {
            initVerify(verifier)
            update(probe)
        }.verify(proof)
        demand(AuthorityOperationsDenial.SIGNER_MISMATCH, matches)
    }

    private fun fileKey(path: Path): Any {
        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: java.nio.file.NoSuchFileException) {
            throw AuthorityOperationsDenied(AuthorityOperationsDenial.UNSAFE_STORAGE)
        }
        demand(AuthorityOperationsDenial.UNSAFE_STORAGE, attributes.isRegularFile && attributes.fileKey() != null)
        return checkNotNull(attributes.fileKey())
    }

    // Protected parent directories are a deployment prerequisite. Recheck
    // the path identity around each open and use; never reopen the mutex.
    private fun verifyStorage(logKey: Any, mutexKey: Any) {
        demand(AuthorityOperationsDenial.UNSAFE_STORAGE,
            fileKey(log) == logKey && fileKey(mutex) == mutexKey && logKey != mutexKey)
        if (requireAppendOnly) {
            demand(AuthorityOperationsDenial.UNSAFE_STORAGE, AuthorityWire.appendOnly(log))
            demand(AuthorityOperationsDenial.UNSAFE_STORAGE, fileKey(log) == logKey && fileKey(mutex) == mutexKey)
        }
    }

    private fun parse(text: String): AuthorityOperationsRecord {
        val f = text.split('\n')
        require(f.size == 12 && f[1] == AuthorityWire.identity(register))
        val c = f[5].split(',')
        require(c.size == 4)
        val pins = f[7].split(',').map {
            val p = it.split(':')
            require(p.size == 3)
            AuthoritySegmentPin(p[0], p[1].toInt(), p[2])
        }
        val record = AuthorityOperationsRecord(f[2].toLong(), f[3], checkNotNull(AuthorityOperationsPhase.decode(f[4])),
            AuthorityCredentialIds(c[0], c[1], c[2], c[3]), f[6], pins, f[8].toLong(), f[9], f[10], f[11])
        require(record.canonical(register) == text)
        require(record.credentials.values().all(AuthorityOperationsHistory::isDigest) &&
            record.credentials.values().distinct().size == 4 &&
            AuthorityOperationsHistory.isDigest(record.markerSha256) &&
            AuthorityOperationsHistory.isDigest(record.evidenceSha256) &&
            AuthorityOperationsHistory.isDigest(record.historyKeyProof) &&
            record.segments.all { it.length in 1..AuthorityWire.LIMIT &&
                AuthorityOperationsHistory.isDigest(it.credentialId) &&
                AuthorityOperationsHistory.isDigest(it.sha256) } &&
            record.rootVersion >= 0L &&
            (if (record.rootVersion == 0L) record.rootSha256 == AuthorityWire.ABSENT
             else AuthorityOperationsHistory.isDigest(record.rootSha256)))
        return record
    }

    private fun decode(line: String): AuthorityOperationsRecord {
        val f = line.split('.')
        require(f.size == 2)
        val bytes = Base64.getDecoder().decode(f[0])
        require(Base64.getEncoder().encodeToString(bytes) == f[0])
        val signature = HexFormat.of().parseHex(f[1])
        require(HexFormat.of().formatHex(signature) == f[1])
        require(Signature.getInstance(WITNESS_SIGNATURE).apply {
            initVerify(verifier)
            update(bytes)
        }.verify(signature))
        val record = parse(bytes.toString(Charsets.US_ASCII))
        require(bytes.contentEquals(record.canonical(register).toByteArray(Charsets.US_ASCII)))
        return record
    }

    private fun readRecords(channel: FileChannel): List<AuthorityOperationsRecord> {
        val length = channel.size()
        demand(AuthorityOperationsDenial.CAPACITY, length <= AuthorityWire.LIMIT)
        val buffer = ByteBuffer.allocate(length.toInt())
        channel.position(0L)
        while (buffer.hasRemaining()) {
            demand(AuthorityOperationsDenial.CORRUPT_LOG, channel.read(buffer) >= 0)
        }
        demand(AuthorityOperationsDenial.CORRUPT_LOG, channel.size() == length)
        val bytes = buffer.array()
        if (bytes.isEmpty()) return emptyList()
        try {
            val lines = bytes.toString(Charsets.US_ASCII).split('\n')
            require(lines.last().isEmpty())
            val records = mutableListOf<AuthorityOperationsRecord>()
            for (line in lines.dropLast(1)) {
                val record = decode(line)
                checkTransition(records, record)
                records.add(record)
            }
            return records
        } catch (_: Exception) {
            // A signed but invalid historic transition is also corrupt history.
            throw AuthorityOperationsDenied(AuthorityOperationsDenial.CORRUPT_LOG)
        }
    }

    private fun checkTransition(records: List<AuthorityOperationsRecord>, next: AuthorityOperationsRecord) {
        val old = records.lastOrNull()
        demand(AuthorityOperationsDenial.INVALID_TRANSITION, next.generation == records.size.toLong() + 1L &&
            next.predecessor == (old?.digest(register) ?: AuthorityWire.ABSENT))
        if (old == null) {
            demand(
                AuthorityOperationsDenial.INVALID_TRANSITION,
                next.phase == AuthorityOperationsPhase.ACTIVE && next.rootVersion == 0L &&
                    next.segments.size == 1 && next.segments.single().credentialId == next.credentials.history
            )
            return
        }
        demand(AuthorityOperationsDenial.INVALID_TRANSITION, old.phase != AuthorityOperationsPhase.RETIRED)
        demand(AuthorityOperationsDenial.INVALID_TRANSITION, next.markerSha256 == old.markerSha256)
        val sameHistory = next.segments == old.segments && next.rootVersion == old.rootVersion &&
            next.rootSha256 == old.rootSha256
        when (next.phase) {
            AuthorityOperationsPhase.ACTIVE -> {
                demand(
                    AuthorityOperationsDenial.INVALID_TRANSITION,
                    old.phase in setOf(AuthorityOperationsPhase.ACTIVE, AuthorityOperationsPhase.VERIFIED)
                )
                demand(
                    AuthorityOperationsDenial.INVALID_TRANSITION,
                    next.rootVersion == old.rootVersion + 1L && next.rootSha256 != old.rootSha256
                )
                demand(AuthorityOperationsDenial.INVALID_TRANSITION, next.segments.size == old.segments.size &&
                    next.segments.dropLast(1) == old.segments.dropLast(1) &&
                    next.segments.last().credentialId == old.segments.last().credentialId &&
                    next.segments.last().length > old.segments.last().length)
            }
            AuthorityOperationsPhase.FROZEN -> demand(
                AuthorityOperationsDenial.INVALID_TRANSITION,
                old.phase in setOf(AuthorityOperationsPhase.ACTIVE, AuthorityOperationsPhase.VERIFIED) && sameHistory
            )
            AuthorityOperationsPhase.PREPARED -> {
                demand(
                    AuthorityOperationsDenial.INVALID_TRANSITION,
                    old.phase == AuthorityOperationsPhase.FROZEN && sameHistory && next.credentials != old.credentials
                )
                val used = records.flatMap { it.credentials.values() }.toSet()
                for ((before, after) in old.credentials.values().zip(next.credentials.values())) {
                    demand(AuthorityOperationsDenial.CREDENTIAL_REUSE, before == after || after !in used)
                }
            }
            AuthorityOperationsPhase.CUTOVER -> {
                demand(AuthorityOperationsDenial.INVALID_TRANSITION, old.phase == AuthorityOperationsPhase.PREPARED)
                val historyChanged = old.credentials.history != old.segments.last().credentialId
                if (historyChanged) {
                    demand(
                        AuthorityOperationsDenial.INVALID_TRANSITION,
                        next.rootVersion == old.rootVersion && next.rootSha256 == old.rootSha256 &&
                            next.segments.size == old.segments.size + 1 &&
                            next.segments.dropLast(1) == old.segments &&
                            next.segments.last().credentialId == old.credentials.history
                    )
                } else demand(AuthorityOperationsDenial.INVALID_TRANSITION, sameHistory)
            }
            AuthorityOperationsPhase.VERIFIED -> demand(
                AuthorityOperationsDenial.INVALID_TRANSITION,
                old.phase == AuthorityOperationsPhase.CUTOVER && sameHistory
            )
            AuthorityOperationsPhase.QUARANTINED -> demand(
                AuthorityOperationsDenial.INVALID_TRANSITION,
                old.phase != AuthorityOperationsPhase.QUARANTINED && sameHistory
            )
            AuthorityOperationsPhase.RETIRED -> demand(AuthorityOperationsDenial.INVALID_TRANSITION, sameHistory)
        }
        if (next.phase != AuthorityOperationsPhase.PREPARED) {
            demand(AuthorityOperationsDenial.INVALID_TRANSITION, next.credentials == old.credentials)
        }
        val rotated = next.phase == AuthorityOperationsPhase.CUTOVER &&
            old.segments.last().credentialId != next.segments.last().credentialId
        if (rotated) {
            demand(AuthorityOperationsDenial.KEY_REUSE, records.none { it.historyKeyProof == next.historyKeyProof })
        } else {
            demand(AuthorityOperationsDenial.HISTORY_AUTHENTICATION, next.historyKeyProof == old.historyKeyProof)
        }
    }

    private fun <T> locked(action: (FileChannel, Any, Any) -> T): T =
        synchronized(witnessJvmMonitor) {
            verifyKeyPair()
            guarded(AuthorityOperationsDenial.STORAGE_UNAVAILABLE) {
                val mutexKey = fileKey(mutex)
                val logKey = fileKey(log)
                demand(AuthorityOperationsDenial.UNSAFE_STORAGE, mutexKey != logKey)
                FileChannel.open(mutex, WRITE, NOFOLLOW_LINKS).use { lockChannel ->
                    val lock = try {
                        lockChannel.lock()
                    } catch (_: OverlappingFileLockException) {
                        // No retry in this JVM; distinct OS processes block in lock().
                        throw AuthorityOperationsDenied(AuthorityOperationsDenial.STORAGE_BUSY)
                    }
                    lock.use {
                        verifyStorage(logKey, mutexKey)
                        FileChannel.open(log, READ, NOFOLLOW_LINKS).use { readChannel ->
                            verifyStorage(logKey, mutexKey)
                            action(readChannel, logKey, mutexKey)
                        }
                    }
                }
            }
        }

    @Synchronized
    fun read(): AuthorityOperationsRecord? = locked { channel, logKey, mutexKey ->
        val latest = readRecords(channel).lastOrNull()
        verifyStorage(logKey, mutexKey)
        latest
    }

    /**
     * Exact expected witness digest, no automatic retry. A failed append or
     * missing response is not a durable acknowledgement. Terminal decisions
     * preserve the last authenticated commitment even if current storage is lost.
     */
    @Synchronized
    fun advance(expected: String?, phase: AuthorityOperationsPhase, credentials: AuthorityCredentialIds,
                evidenceSha256: String, image: AuthorityHistoryImage? = null,
                activeHistoryKey: ByteArray? = null): AuthorityOperationsRecord {
        var mutationPossible = false
        try {
            val committed = locked { readChannel, logKey, mutexKey ->
                val records = readRecords(readChannel)
                verifyStorage(logKey, mutexKey)
                val old = records.lastOrNull()
                demand(AuthorityOperationsDenial.STALE_CAS, expected == old?.digest(register))
                demand(
                    AuthorityOperationsDenial.INVALID_RECORD,
                    credentials.values().all(AuthorityOperationsHistory::isDigest) &&
                        credentials.values().distinct().size == 4 && AuthorityOperationsHistory.isDigest(evidenceSha256)
                )
                val terminal = phase in setOf(AuthorityOperationsPhase.QUARANTINED, AuthorityOperationsPhase.RETIRED)
                val measurement = if (terminal) {
                    demand(AuthorityOperationsDenial.INVALID_RECORD, image == null && activeHistoryKey == null)
                    val prior = old ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.INVALID_TRANSITION)
                    AuthorityOperationsHistory.Measurement(prior.markerSha256, prior.segments, prior.rootVersion,
                        prior.rootSha256, prior.historyKeyProof)
                } else {
                    val newSegment = phase == AuthorityOperationsPhase.CUTOVER &&
                        old?.segments?.last()?.credentialId != credentials.history
                    val active = if (phase == AuthorityOperationsPhase.PREPARED)
                        (old ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.INVALID_TRANSITION))
                            .segments.last().credentialId else credentials.history
                    val key = activeHistoryKey
                        ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.INVALID_RECORD)
                    val history = image
                        ?: throw AuthorityOperationsDenied(AuthorityOperationsDenial.INVALID_RECORD)
                    AuthorityOperationsHistory.measure(register, old, active, key, history, newSegment)
                }
                val next = AuthorityOperationsRecord(records.size.toLong() + 1L, expected ?: AuthorityWire.ABSENT,
                    phase, credentials, measurement.marker, measurement.pins, measurement.version, measurement.root,
                    measurement.keyProof, evidenceSha256)
                val canonical = next.canonical(register)
                guarded(AuthorityOperationsDenial.INVALID_RECORD) { parse(canonical) }
                checkTransition(records, next)
                val bytes = canonical.toByteArray(Charsets.US_ASCII)
                val line = guarded(AuthorityOperationsDenial.SIGNER_MISMATCH) {
                    val signature = Signature.getInstance(WITNESS_SIGNATURE).apply {
                        initSign(signer)
                        update(bytes)
                    }.sign()
                    val encoded = Base64.getEncoder().encodeToString(bytes) + "." + HexFormat.of().formatHex(signature)
                    // A mismatched signer must fail before mutating the log.
                    demand(AuthorityOperationsDenial.SIGNER_MISMATCH, decode(encoded) == next)
                    encoded
                }
                val frame = (line + "\n").toByteArray(Charsets.US_ASCII)
                val originalSize = readChannel.size()
                demand(AuthorityOperationsDenial.CAPACITY, originalSize <= AuthorityWire.LIMIT - frame.size.toLong())
                verifyStorage(logKey, mutexKey)
                // Linux append-only requires O_APPEND; READ + APPEND is not a
                // supported FileChannel combination. Bind the second open to the
                // checked path identity while holding the dedicated mutex.
                FileChannel.open(log, WRITE, APPEND, NOFOLLOW_LINKS).use { channel ->
                    verifyStorage(logKey, mutexKey)
                    demand(AuthorityOperationsDenial.UNSAFE_STORAGE, channel.size() == originalSize)
                    try {
                        mutationPossible = true
                        val buffer = ByteBuffer.wrap(frame)
                        while (buffer.hasRemaining()) channel.write(buffer)
                        fault(AuthorityWitnessFaultPoint.AFTER_WRITE_BEFORE_FORCE)
                        channel.force(true)
                        verifyStorage(logKey, mutexKey)
                        demand(AuthorityOperationsDenial.UNSAFE_STORAGE, channel.size() == originalSize + frame.size)
                    } catch (_: Exception) {
                        // A mutation may have occurred; no refusal/acknowledgement.
                        throw AuthorityOperationsDenied(AuthorityOperationsDenial.PUBLICATION_UNCERTAIN)
                    }
                }
                next
            }
            fault(AuthorityWitnessFaultPoint.AFTER_LOCK_RELEASE)
            return committed
        } catch (failure: Exception) {
            if (mutationPossible) throw AuthorityOperationsDenied(AuthorityOperationsDenial.PUBLICATION_UNCERTAIN)
            throw failure
        }
    }
}
