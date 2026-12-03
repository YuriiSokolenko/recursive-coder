package ai.yuriilab.recursivecoder

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Tag("integration")
class AuthorityOperationsWitnessIntegrationTest {
    @TempDir
    lateinit var directory: Path

    private fun hash(c: Char) = c.toString().repeat(64)
    private val register = EffectAuthorityRegister("host", "session", "register", hash('a'))
    private val oldKey = ByteArray(32) { 9 }
    private val newKey = ByteArray(32) { 10 }
    private val oldIds = AuthorityCredentialIds(hash('1'), hash('2'), hash('3'), hash('4'))
    private val newIds = AuthorityCredentialIds(hash('5'), hash('6'), hash('7'), hash('8'))
    private val genesis = EffectAuthorityRoot(1, null, EffectAuthorityEvidence(
        register, 1, hash('b'), hash('c'), hash('d'), 0, hash('e'), null, EffectAuthorityState.GENESIS
    ))
    private val nextRoot = EffectAuthorityRoot(2, EffectAuthorityPolicy.digest(genesis),
        genesis.evidence.copy(sequence = 2, checkpointSha256 = hash('9'), headMacSha256 = hash('0'),
            operation = EffectIdentity("session", "op", 1, EffectKind.TRUSTED_WRITE, hash('f')),
            state = EffectAuthorityState.START_BARRIER_COMMITTED))

    private val marker = AuthorityWire.pack(oldKey, AuthorityWire.PROVISION,
        AuthorityWire.identity(register)) + byteArrayOf(10)
    private fun append(bytes: ByteArray, root: EffectAuthorityRoot, key: ByteArray) =
        bytes + AuthorityWire.pack(key, AuthorityWire.RECORD, checkNotNull(AuthorityWire.encode(root))) +
            byteArrayOf(10)
    private fun image(vararg segments: ByteArray) = AuthorityHistoryImage(marker,
        segments.map { AuthoritySegmentImage(it, it.copyOf()) })
    private val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private fun witness(create: Boolean = true, enforce: Boolean = false,
                        signing: KeyPair = pair, verifying: KeyPair = pair,
                        fault: (AuthorityWitnessFaultPoint) -> Unit = {}): AuthorityOperationsWitness {
        val log = directory.resolve("witness")
        val mutex = directory.resolve("mutex")
        if (create) {
            Files.createFile(log)
            Files.createFile(mutex)
        }
        return if (enforce) AuthorityOperationsWitness(register, log, mutex, signing.private, verifying.public)
        else AuthorityOperationsWitness(
            register, log, mutex, signing.private, verifying.public, requireAppendOnly = false, fault = fault
        )
    }

    private fun denied(code: AuthorityOperationsDenial, action: () -> Unit) {
        assertEquals(code, assertFailsWith<AuthorityOperationsDenied> { action() }.denial)
    }

    private fun advance(w: AuthorityOperationsWitness, previous: AuthorityOperationsRecord?,
                        phase: AuthorityOperationsPhase, ids: AuthorityCredentialIds, image: AuthorityHistoryImage,
                        key: ByteArray) = w.advance(previous?.digest(register), phase, ids, hash('f'), image, key)

    @Test
    fun rotationSealsOldBytesAndContinuesExactRootChainWithoutOldKey() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val original = append(marker, genesis, oldKey)
        val published = advance(w, enrolled, AuthorityOperationsPhase.ACTIVE, oldIds, image(original), oldKey)
        val frozen = advance(w, published, AuthorityOperationsPhase.FROZEN, oldIds, image(original), oldKey)
        val prepared = advance(w, frozen, AuthorityOperationsPhase.PREPARED, newIds, image(original), oldKey)
        val header = AuthorityOperationsHistory.successorHeader(register, prepared.segments.last(),
            prepared.rootSha256, newIds.history, newKey)
        denied(AuthorityOperationsDenial.HISTORY_AUTHENTICATION) {
            advance(w, prepared, AuthorityOperationsPhase.CUTOVER, newIds, image(original, header), oldKey)
        }
        val relabeledOldKey = AuthorityOperationsHistory.successorHeader(register, prepared.segments.last(),
            prepared.rootSha256, newIds.history, oldKey)
        denied(AuthorityOperationsDenial.KEY_REUSE) {
            advance(w, prepared, AuthorityOperationsPhase.CUTOVER, newIds, image(original, relabeledOldKey), oldKey)
        }
        val cutover = advance(w, prepared, AuthorityOperationsPhase.CUTOVER, newIds, image(original, header), newKey)
        val verified = advance(w, cutover, AuthorityOperationsPhase.VERIFIED, newIds, image(original, header), newKey)
        assertEquals(published.rootSha256, verified.rootSha256)
        assertEquals(published.segments.single(), verified.segments.first())
        val extended = append(header, nextRoot, newKey)
        denied(AuthorityOperationsDenial.IMAGE_MISMATCH) {
            advance(w, verified, AuthorityOperationsPhase.ACTIVE, newIds, image(marker, extended), newKey)
        }
        denied(AuthorityOperationsDenial.HISTORY_AUTHENTICATION) {
            advance(w, verified, AuthorityOperationsPhase.ACTIVE, newIds, image(original, extended), oldKey)
        }
        val latest = advance(w, verified, AuthorityOperationsPhase.ACTIVE, newIds, image(original, extended), newKey)
        assertEquals(EffectAuthorityPolicy.digest(nextRoot), latest.rootSha256)
        assertEquals(latest, w.read())
        denied(AuthorityOperationsDenial.STALE_CAS) {
            advance(w, verified, AuthorityOperationsPhase.ACTIVE, newIds, image(original, extended), newKey)
        }
        assertEquals(latest, w.read())
    }

    @Test
    fun coherentRollbackDivergenceResetAndQuarantineNeverReopen() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val original = append(marker, genesis, oldKey)
        val published = advance(w, enrolled, AuthorityOperationsPhase.ACTIVE, oldIds, image(original), oldKey)
        val before = Files.readAllBytes(directory.resolve("witness"))
        denied(AuthorityOperationsDenial.IMAGE_MISMATCH) {
            advance(w, published, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        }
        denied(AuthorityOperationsDenial.IMAGE_MISMATCH) {
            advance(
                w, published, AuthorityOperationsPhase.FROZEN, oldIds,
                AuthorityHistoryImage(marker, listOf(AuthoritySegmentImage(original, marker))), oldKey
            )
        }
        denied(AuthorityOperationsDenial.STALE_CAS) {
            advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        }
        assertContentEquals(before, Files.readAllBytes(directory.resolve("witness")))
        val quarantined = w.advance(published.digest(register), AuthorityOperationsPhase.QUARANTINED, oldIds, hash('f'))
        denied(AuthorityOperationsDenial.INVALID_TRANSITION) {
            advance(w, quarantined, AuthorityOperationsPhase.FROZEN, oldIds, image(original), oldKey)
        }
        val retired = w.advance(quarantined.digest(register), AuthorityOperationsPhase.RETIRED, oldIds, hash('f'))
        denied(AuthorityOperationsDenial.INVALID_TRANSITION) {
            advance(w, retired, AuthorityOperationsPhase.FROZEN, oldIds, image(original), oldKey)
        }
        assertEquals(retired, w.read())
    }

    @Test
    fun transportOnlyCutoverAndInterruptedPhasesRejectPublicationForPhaseReason() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val frozen = advance(w, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        val rotated = oldIds.copy(transport = hash('5'))
        val prepared = advance(w, frozen, AuthorityOperationsPhase.PREPARED, rotated, image(marker), oldKey)
        val original = append(marker, genesis, oldKey)
        // This image and key are otherwise valid, including the next root.
        // Only the PREPARED phase makes publication illegal.
        denied(AuthorityOperationsDenial.INVALID_TRANSITION) {
            advance(w, prepared, AuthorityOperationsPhase.ACTIVE, rotated, image(original), oldKey)
        }
        val restarted = witness(create = false)
        assertEquals(prepared, restarted.read())
        val cutover = advance(restarted, prepared, AuthorityOperationsPhase.CUTOVER, rotated, image(marker), oldKey)
        assertEquals(enrolled.segments, cutover.segments)
        assertEquals(cutover, witness(create = false).read())
        val verified = advance(restarted, cutover, AuthorityOperationsPhase.VERIFIED, rotated, image(marker), oldKey)
        val published = advance(restarted, verified, AuthorityOperationsPhase.ACTIVE, rotated, image(original), oldKey)
        val frozenAgain = advance(
            restarted, published, AuthorityOperationsPhase.FROZEN, rotated, image(original), oldKey
        )
        denied(AuthorityOperationsDenial.CREDENTIAL_REUSE) {
            advance(restarted, frozenAgain, AuthorityOperationsPhase.PREPARED, oldIds, image(original), oldKey)
        }
        val preparedAgain = advance(restarted, frozenAgain, AuthorityOperationsPhase.PREPARED,
            rotated.copy(transport = hash('6')), image(original), oldKey)
        val recovered = witness(create = false)
        val quarantined = recovered.advance(preparedAgain.digest(register), AuthorityOperationsPhase.QUARANTINED,
            preparedAgain.credentials, hash('f'))
        denied(AuthorityOperationsDenial.INVALID_TRANSITION) {
            advance(recovered, quarantined, AuthorityOperationsPhase.CUTOVER,
                quarantined.credentials, image(original), oldKey)
        }
        val retired = recovered.advance(quarantined.digest(register), AuthorityOperationsPhase.RETIRED,
            quarantined.credentials, hash('f'))
        assertEquals(retired, witness(create = false).read())
    }

    @Test
    fun nonAdjacentHistoryKeyReuseIsRejected() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val frozen = advance(w, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        val prepared = advance(w, frozen, AuthorityOperationsPhase.PREPARED, newIds, image(marker), oldKey)
        val header = AuthorityOperationsHistory.successorHeader(register, prepared.segments.last(),
            prepared.rootSha256, newIds.history, newKey)
        val cutover = advance(w, prepared, AuthorityOperationsPhase.CUTOVER, newIds, image(marker, header), newKey)
        val verified = advance(w, cutover, AuthorityOperationsPhase.VERIFIED, newIds, image(marker, header), newKey)
        val secondFreeze = advance(w, verified, AuthorityOperationsPhase.FROZEN, newIds, image(marker, header), newKey)
        val thirdIds = newIds.copy(history = hash('9'))
        val secondPrepare = advance(w, secondFreeze, AuthorityOperationsPhase.PREPARED,
            thirdIds, image(marker, header), newKey)
        val reused = AuthorityOperationsHistory.successorHeader(register, secondPrepare.segments.last(),
            secondPrepare.rootSha256, thirdIds.history, oldKey)
        denied(AuthorityOperationsDenial.KEY_REUSE) {
            advance(w, secondPrepare, AuthorityOperationsPhase.CUTOVER, thirdIds, image(marker, header, reused), oldKey)
        }
        assertEquals(secondPrepare, w.read())
    }

    @Test
    fun defaultAppendOnlyGuardAndMismatchedSignerRejectWithoutMutation() {
        val guarded = witness(enforce = true)
        denied(AuthorityOperationsDenial.UNSAFE_STORAGE) {
            advance(guarded, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        }
        val mismatch = witness(create = false, signing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        denied(AuthorityOperationsDenial.SIGNER_MISMATCH) {
            advance(mismatch, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        }
        assertEquals(0L, Files.size(directory.resolve("witness")))
    }

    @Test
    fun mismatchedVerifierOnExistingLogIsConfigurationErrorNotCorruption() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val log = directory.resolve("witness")
        val before = Files.readAllBytes(log)
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val mismatch = witness(create = false, verifying = other)
        denied(AuthorityOperationsDenial.SIGNER_MISMATCH) { mismatch.read() }
        denied(AuthorityOperationsDenial.SIGNER_MISMATCH) {
            advance(mismatch, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        }
        assertContentEquals(before, Files.readAllBytes(log))
        assertEquals(enrolled, w.read())
    }

    @Test
    fun failedPublicationAfterWriteBeforeForceNeverReturnsAcknowledgement() =
        assertUncertainPublication(AuthorityWitnessFaultPoint.AFTER_WRITE_BEFORE_FORCE)

    @Test
    fun failedPublicationAfterLockReleaseNeverReturnsAcknowledgement() =
        assertUncertainPublication(AuthorityWitnessFaultPoint.AFTER_LOCK_RELEASE)

    private fun assertUncertainPublication(point: AuthorityWitnessFaultPoint) {
        // Each test gets an independent temporary register. Do not perform
        // another publication after the ambiguous outcome.
        val w = witness()
        val previous = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val log = directory.resolve("witness")
        val history = append(marker, genesis, oldKey)
        val before = Files.readAllBytes(log)
        var injected = false
        val failing = witness(create = false, fault = {
            if (it == point) {
                injected = true
                throw IOException("fixture publication fault")
            }
        })
        denied(AuthorityOperationsDenial.PUBLICATION_UNCERTAIN) {
            advance(failing, previous, AuthorityOperationsPhase.ACTIVE, oldIds, image(history), oldKey)
        }
        assertTrue(injected)
        val after = Files.readAllBytes(log)
        assertTrue(after.size > before.size)
        assertContentEquals(before, after.copyOf(before.size))
        // Readback may observe the record; the invocation still failed.
        // Before force this proves visibility only, not physical durability.
        val latest = checkNotNull(witness(create = false).read())
        assertEquals(previous.generation + 1, latest.generation)
        assertEquals(previous.digest(register), latest.predecessor)
        assertEquals(EffectAuthorityPolicy.digest(genesis), latest.rootSha256)
        assertContentEquals(after, Files.readAllBytes(log))
        // A separate, explicit operator decision quarantines the register.
        val quarantined = w.advance(
            latest.digest(register), AuthorityOperationsPhase.QUARANTINED, oldIds, hash('f')
        )
        assertEquals(AuthorityOperationsPhase.QUARANTINED, quarantined.phase)
        denied(AuthorityOperationsDenial.INVALID_TRANSITION) {
            advance(w, quarantined, AuthorityOperationsPhase.FROZEN, oldIds, image(history), oldKey)
        }
        assertEquals(quarantined, witness(create = false).read())
    }

    @Test
    fun overlappingLockAndUnavailableStorageAreDistinctFromCorruptLog() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val log = directory.resolve("witness")
        val before = Files.readAllBytes(log)
        FileChannel.open(directory.resolve("mutex"), WRITE).use { channel ->
            channel.lock().use {
                denied(AuthorityOperationsDenial.STORAGE_BUSY) { w.read() }
                denied(AuthorityOperationsDenial.STORAGE_BUSY) {
                    advance(w, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
                }
            }
        }
        // On Linux a regular file used as a parent causes ENOTDIR, not
        // NoSuchFileException. The real storage boundary must redact it.
        val unavailable = AuthorityOperationsWitness(
            register, log.resolve("not-a-directory"), directory.resolve("mutex"),
            pair.private, pair.public, requireAppendOnly = false
        )
        denied(AuthorityOperationsDenial.STORAGE_UNAVAILABLE) { unavailable.read() }
        denied(AuthorityOperationsDenial.STORAGE_UNAVAILABLE) {
            advance(unavailable, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        }
        assertContentEquals(before, Files.readAllBytes(log))
        assertEquals(enrolled, w.read())
    }

    @Test
    fun malformedRecordInputsAreRejectedWithoutChangingHistory() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val expected = enrolled.digest(register)
        val log = directory.resolve("witness")
        val before = Files.readAllBytes(log)
        val phase = AuthorityOperationsPhase.FROZEN
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, phase, oldIds.copy(sshClient = "invalid"), hash('f'), image(marker), oldKey)
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, phase, oldIds.copy(sshClient = oldIds.sshHost), hash('f'), image(marker), oldKey)
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, phase, oldIds, "invalid", image(marker), oldKey)
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, phase, oldIds, hash('f'), activeHistoryKey = oldKey)
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, phase, oldIds, hash('f'), image(marker))
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, AuthorityOperationsPhase.QUARANTINED, oldIds, hash('f'), image(marker))
        }
        denied(AuthorityOperationsDenial.INVALID_RECORD) {
            w.advance(expected, AuthorityOperationsPhase.RETIRED, oldIds, hash('f'), activeHistoryKey = oldKey)
        }
        assertContentEquals(before, Files.readAllBytes(log))
        assertEquals(enrolled, w.read())
    }

    @Test
    fun boundedHistoryAndWitnessRejectExhaustionBeforeMutation() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        // Synthetic predecessor for the pure segment count check; no fake
        // signed witness record is installed on disk.
        val maxPins = enrolled.copy(segments = List(128) { enrolled.segments.single() })
        denied(AuthorityOperationsDenial.CAPACITY) {
            AuthorityOperationsHistory.measure(register, maxPins, oldIds.history, oldKey, image(marker), true)
        }
        val tooLarge = ByteArray(16 * 1024 * 1024 + 1)
        denied(AuthorityOperationsDenial.CAPACITY) {
            AuthorityOperationsHistory.measure(register, enrolled, oldIds.history, oldKey,
                AuthorityHistoryImage(marker, listOf(AuthoritySegmentImage(tooLarge, tooLarge))), false)
        }
        val twoPins = enrolled.copy(segments = List(2) { enrolled.segments.single() })
        val half = ByteArray(8 * 1024 * 1024 + 1)
        denied(AuthorityOperationsDenial.CAPACITY) {
            AuthorityOperationsHistory.measure(register, twoPins, oldIds.history, oldKey,
                AuthorityHistoryImage(marker, List(2) { AuthoritySegmentImage(half, half) }), false)
        }
        val log = directory.resolve("witness")
        FileChannel.open(log, WRITE).use { channel ->
            channel.position(16L * 1024 * 1024)
            channel.write(java.nio.ByteBuffer.wrap(byteArrayOf(0)))
        }
        denied(AuthorityOperationsDenial.CAPACITY) { w.read() }
        denied(AuthorityOperationsDenial.CAPACITY) {
            advance(w, enrolled, AuthorityOperationsPhase.FROZEN, oldIds, image(marker), oldKey)
        }
        assertEquals(16L * 1024 * 1024 + 1L, Files.size(log))
    }

    @Test
    fun competingWitnessProcessesAndTornSignedLogFailClosed() {
        val w = witness()
        val enrolled = advance(w, null, AuthorityOperationsPhase.ACTIVE, oldIds, image(marker), oldKey)
        val original = append(marker, genesis, oldKey)
        Files.write(directory.resolve("fixture-private"), pair.private.encoded)
        Files.write(directory.resolve("fixture-public"), pair.public.encoded)
        Files.write(directory.resolve("fixture-marker"), marker)
        Files.write(directory.resolve("fixture-history"), original)
        val children = mutableListOf<Process>()
        try {
            // Hold the OS lock until both child processes are ready to enter
            // the real witness. Neither can complete while we hold it.
            FileChannel.open(directory.resolve("mutex"), WRITE).use { channel ->
                channel.lock().use {
                    for (index in 0..1) {
                        children.add(ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-cp", checkNotNull(System.getProperty("recursivecoder.fork.classpath")),
                            AuthorityWitnessProcessFixture::class.java.name,
                            directory.toString(), enrolled.digest(register), index.toString()
                        ).redirectError(ProcessBuilder.Redirect.DISCARD).start())
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                    while ((0..1).any { !Files.exists(directory.resolve("ready-$it")) }) {
                        check(System.nanoTime() < deadline)
                        Thread.sleep(10)
                    }
                    for (child in children) assertTrue(!child.waitFor(200, TimeUnit.MILLISECONDS))
                }
            }
            val results = children.map {
                assertTrue(it.waitFor(20, TimeUnit.SECONDS))
                assertEquals(0, it.exitValue())
                it.inputStream.bufferedReader().use { reader -> reader.readText().trim() }
            }
            assertEquals(listOf("COMMITTED", "WITNESS_STALE_CAS"), results.sorted())
        } finally { children.forEach { it.destroyForcibly() } }
        val latest = checkNotNull(w.read())
        assertEquals(1L, latest.rootVersion)
        assertEquals(EffectAuthorityPolicy.digest(genesis), latest.rootSha256)
        val path = directory.resolve("witness")
        val bytes = Files.readAllBytes(path)
        Files.write(path, bytes.copyOf(bytes.size - 1))
        denied(AuthorityOperationsDenial.CORRUPT_LOG) { w.read() }
        denied(AuthorityOperationsDenial.CORRUPT_LOG) {
            w.advance(null, AuthorityOperationsPhase.RETIRED, oldIds, hash('f'))
        }
        assertEquals(bytes.size - 1L, Files.size(path))
    }
}

/** Separate OS process exercising the actual witness lock and exact CAS. */
object AuthorityWitnessProcessFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = Path.of(args[0])
        val factory = KeyFactory.getInstance("Ed25519")
        val privateKey = factory.generatePrivate(
            PKCS8EncodedKeySpec(Files.readAllBytes(directory.resolve("fixture-private")))
        )
        val publicKey = factory.generatePublic(
            X509EncodedKeySpec(Files.readAllBytes(directory.resolve("fixture-public")))
        )
        val register = EffectAuthorityRegister("host", "session", "register", "a".repeat(64))
        val ids = AuthorityCredentialIds("1".repeat(64), "2".repeat(64), "3".repeat(64), "4".repeat(64))
        val marker = Files.readAllBytes(directory.resolve("fixture-marker"))
        val bytes = Files.readAllBytes(directory.resolve("fixture-history"))
        val witness = AuthorityOperationsWitness(register, directory.resolve("witness"),
            directory.resolve("mutex"), privateKey, publicKey, requireAppendOnly = false)
        Files.createFile(directory.resolve("ready-" + args[2]))
        try {
            witness.advance(args[1], AuthorityOperationsPhase.ACTIVE, ids, "f".repeat(64),
                AuthorityHistoryImage(marker, listOf(AuthoritySegmentImage(bytes, bytes.copyOf()))),
                ByteArray(32) { 9 }
            )
            println("COMMITTED")
        } catch (denied: AuthorityOperationsDenied) {
            println(denied.denial.code)
        }
    }
}

@Tag("unit")
class AuthorityOperationsVocabularyUnitTest {
    @Test
    fun phaseWireValuesRemainStableAndUnknownValuesAreRejected() {
        assertEquals(listOf("ACTIVE", "FROZEN", "PREPARED", "CUTOVER", "VERIFIED", "QUARANTINED", "RETIRED"),
            AuthorityOperationsPhase.entries.map { it.wireValue })
        assertEquals(null, AuthorityOperationsPhase.decode("active"))
        assertEquals(listOf("WITNESS_INVALID_RECORD", "WITNESS_STALE_CAS", "WITNESS_INVALID_TRANSITION",
            "WITNESS_CREDENTIAL_REUSE", "WITNESS_KEY_REUSE", "WITNESS_IMAGE_MISMATCH",
            "WITNESS_HISTORY_AUTHENTICATION", "WITNESS_CAPACITY", "WITNESS_CORRUPT_LOG",
            "WITNESS_UNSAFE_STORAGE", "WITNESS_STORAGE_UNAVAILABLE", "WITNESS_STORAGE_BUSY",
            "WITNESS_SIGNER_MISMATCH", "WITNESS_PUBLICATION_UNCERTAIN"),
            AuthorityOperationsDenial.entries.map { it.code })
    }
}
