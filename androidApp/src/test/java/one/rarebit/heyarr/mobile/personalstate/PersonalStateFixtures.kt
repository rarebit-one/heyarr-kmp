package one.rarebit.heyarr.mobile.personalstate

import one.rarebit.spaces.core.net.HttpResponse
import one.rarebit.spaces.core.net.HttpTransport
import one.rarebit.spaces.core.net.JsonScan
import one.rarebit.voidwhichbinds.custody.android.DeviceEncKey
import one.rarebit.voidwhichbinds.custody.android.SpaceCrypto
import java.util.Base64

/**
 * A deterministic in-memory stand-in for heyarr-core's personal-state routes, used
 * to drive [SpaceSession] end-to-end in a pure-JVM test. It re-derives the
 * content-addressed change id on `POST /changes` exactly as the node does and
 * refuses a mismatch — so a test that stores a minted change proves the id is the
 * one the node would accept, not just internally consistent.
 */
internal class FakeServer(val base: String = "https://node.test") : HttpTransport {
    private class Space(val kind: String) {
        val keys = LinkedHashMap<String, ByteArray>() // recipient -> wrapped
        val keyEpochs = HashMap<String, Int>() // recipient -> the epoch its copy seals
        var keyEpoch = 0
        val history = ArrayList<Pair<Int, ByteArray>>() // (epoch, sealed_prev), oldest first
        val keysQueue = ArrayDeque<String>() // /keys bodies to serve first (fetches that raced a rotation)
        val changes = ArrayList<EncryptedChange>()
        var snapshot: EncryptedSnapshot? = null
    }

    private val spaces = LinkedHashMap<String, Space>()

    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val path = url.removePrefix(base)
        return when {
            path == "/api/v1/spaces" -> ok(
                "{\"spaces\":[" + spaces.entries.joinToString(",") { (id, sp) ->
                    "{\"id\":${q(id)},\"kind\":${q(sp.kind)},\"created_at\":\"2026-09-05T00:00:00Z\"}"
                } + "]}",
            )

            path.endsWith("/keys") -> {
                val sp = spaces[spaceId(path)] ?: return notFound()
                keysGets++
                sp.keysQueue.removeFirstOrNull()?.let { return ok(it) }
                ok(keysBody(spaceId(path), sp))
            }

            path.endsWith("/key-history") -> {
                val sp = spaces[spaceId(path)] ?: return notFound()
                ok(
                    "{\"space_id\":${q(spaceId(path))},\"entries\":[" +
                        sp.history.joinToString(",") { (e, sealed) ->
                            "{\"epoch\":$e,\"sealed_prev\":${q(b64(sealed))},\"created_at\":\"2026-10-08T00:00:00Z\"}"
                        } + "]}",
                )
            }

            path.endsWith("/changes") -> {
                val sp = spaces[spaceId(path)] ?: return notFound()
                ok(
                    "{\"space_id\":${q(spaceId(path))},\"changes\":[" +
                        sp.changes.joinToString(",") { it.encode() } + "]}",
                )
            }

            path.endsWith("/snapshot") -> {
                val snap = spaces[spaceId(path)]?.snapshot ?: return notFound()
                ok(
                    "{\"space_id\":${q(snap.spaceId)},\"snapshot_id\":${q(snap.snapshotId)},\"frontier\":[" +
                        snap.frontier.joinToString(",") { q(it) } + "],\"ciphertext\":${q(b64(snap.ciphertext))}}",
                )
            }

            else -> notFound()
        }
    }

    override fun post(url: String, body: String?, contentType: String?, headers: Map<String, String>): HttpResponse {
        val path = url.removePrefix(base)
        val b = body ?: return HttpResponse(400, "")
        return when {
            path == "/api/v1/spaces" -> {
                val id = JsonScan.stringField(b, "id") ?: return HttpResponse(400, "")
                val kind = JsonScan.stringField(b, "kind") ?: ""
                val sp = Space(kind)
                for (w in JsonScan.objectsOf(b, listOf("wrapped_keys"))) {
                    val r = JsonScan.stringField(w, "recipient") ?: continue
                    sp.keys[r] = Base64.getDecoder().decode(JsonScan.stringField(w, "wrapped"))
                }
                spaces[id] = sp
                HttpResponse(201, "{\"id\":${q(id)},\"kind\":${q(kind)},\"created_at\":\"2026-09-05T00:00:00Z\"}")
            }

            path.endsWith("/changes") -> {
                val sp = spaces[spaceId(path)] ?: return notFound()
                val ch = EncryptedChange.parse(b)
                // The node re-derives the id and refuses a mismatch (Invariant 1).
                if (!ch.validate() || ch.spaceId != spaceId(path)) {
                    return HttpResponse(400, "{\"detail\":\"change id does not match its content\"}")
                }
                if (sp.changes.none { it.changeId == ch.changeId }) sp.changes.add(ch)
                HttpResponse(201, "{\"change_id\":${q(ch.changeId)}}")
            }

            else -> notFound()
        }
    }

    /** How many `GET /keys` the fake has answered (a re-open is one more). */
    var keysGets = 0
        private set

    private fun keysBody(id: String, sp: Space): String =
        "{\"space_id\":${q(id)},\"key_epoch\":${sp.keyEpoch},\"wrapped_keys\":[" +
            sp.keys.entries.joinToString(",") { (r, w) ->
                "{\"recipient\":${q(r)},\"wrapped\":${q(b64(w))},\"epoch\":${sp.keyEpochs[r] ?: 0}," +
                    "\"created_at\":\"2026-09-05T00:00:00Z\"}"
            } + "]}"

    /** The wrapped copy a space holds for [recipient] (test helper). */
    fun wrapped(spaceId: String, recipient: String): ByteArray = spaces.getValue(spaceId).keys.getValue(recipient)

    /**
     * A rotation landing on the node (ADR-0103, `POST /spaces/{id}/rotate`): the space moves to
     * the next epoch, [sealedPrev] is stored as its history row, and every copy is replaced by
     * [wrapped] (a revoked recipient is simply absent). Returns the new epoch.
     */
    fun rotate(spaceId: String, wrapped: Map<String, ByteArray>, sealedPrev: ByteArray): Int {
        val sp = spaces.getValue(spaceId)
        sp.keyEpoch++
        sp.history.add(sp.keyEpoch to sealedPrev)
        sp.keys.clear()
        sp.keyEpochs.clear()
        for ((r, w) in wrapped) {
            sp.keys[r] = w
            sp.keyEpochs[r] = sp.keyEpoch
        }
        return sp.keyEpoch
    }

    /** Drop a space's key-history rows (an incomplete chain). */
    fun dropHistory(spaceId: String) = spaces.getValue(spaceId).history.clear()

    /** The `/keys` body the space serves right now — to replay later with [serveKeysOnce]. */
    fun keysSnapshot(spaceId: String): String = keysBody(spaceId, spaces.getValue(spaceId))

    /** Serve [body] for the next [times] `GET /keys`: key fetches that raced a rotation. */
    fun serveKeysOnce(spaceId: String, body: String, times: Int = 1) {
        repeat(times) { spaces.getValue(spaceId).keysQueue.addLast(body) }
    }

    /** How many spaces the node holds. */
    fun spaceCount(): Int = spaces.size

    /** The recipient ids a space is wrapped for (test assertion helper). */
    fun recipients(spaceId: String): Set<String> = spaces[spaceId]?.keys?.keys?.toSet() ?: emptySet()

    /**
     * Store [snap] as the space's latest snapshot, as `POST /snapshots` would. Like the node, the fake
     * checks only the content-addressed id — it cannot decrypt, so it cannot see a relabel.
     */
    fun putSnapshot(snap: EncryptedSnapshot) {
        require(snap.validate()) { "snapshot id does not match its content" }
        spaces.getValue(snap.spaceId).snapshot = snap
    }

    /** Drop every change the space holds, as compaction under a snapshot would. */
    fun compact(spaceId: String) {
        spaces.getValue(spaceId).changes.clear()
    }

    fun changes(spaceId: String): List<EncryptedChange> = spaces[spaceId]?.changes?.toList() ?: emptyList()

    fun changeCount(spaceId: String): Int = spaces[spaceId]?.changes?.size ?: 0

    private fun spaceId(path: String): String = path.removePrefix("/api/v1/spaces/").substringBefore('/')

    private fun ok(body: String) = HttpResponse(200, body)
    private fun notFound() = HttpResponse(404, "{\"detail\":\"not found\"}")
    private fun q(s: String) = PsJson.goJsonString(s)
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
}

/**
 * A confidentiality-preserving-shaped but non-cryptographic [SpaceCrypto] for logic
 * tests: a space key is random bytes; a wrap is `keyTag ‖ spaceKey` recoverable only
 * with the matching seed; a change is `keyPrefix ‖ plaintext` so two keys give
 * different bytes and the plaintext is not the whole ciphertext. It exercises the
 * fold/heads/wire paths without depending on real X25519 (that is voidbind-client's
 * own KAT-proven job).
 */
internal class IdentityCrypto : SpaceCrypto {
    private var counter = 0
    override fun newSpaceKey(): ByteArray = ByteArray(32) { (it + (++counter)).toByte() }
    override fun seal(spaceKey: ByteArray, recipientPub: ByteArray): ByteArray = recipientPub + spaceKey
    override fun unwrap(wrapped: ByteArray, recipientSeed: ByteArray): ByteArray {
        val tag = wrapped.copyOfRange(0, recipientSeed.size)
        require(tag.contentEquals(pubOf(recipientSeed))) { "wrong recipient" }
        return wrapped.copyOfRange(recipientSeed.size, wrapped.size)
    }
    override fun encryptChange(spaceKey: ByteArray, plaintext: ByteArray): ByteArray =
        spaceKey.copyOfRange(0, 4) + plaintext
    override fun decryptChange(spaceKey: ByteArray, blob: ByteArray): ByteArray {
        require(blob.copyOfRange(0, 4).contentEquals(spaceKey.copyOfRange(0, 4))) { "wrong key" }
        return blob.copyOfRange(4, blob.size)
    }

    /** A history row in the fake: `sealing[0..4) ‖ 0xC4 ‖ key`, so it never opens as a change. */
    override fun openSpaceKey(sealing: ByteArray, sealed: ByteArray): ByteArray {
        require(sealed.size == 37 && sealed[4] == CHAIN_TAG) { "not a sealed key" }
        require(sealed.copyOfRange(0, 4).contentEquals(sealing.copyOfRange(0, 4))) { "wrong sealing key" }
        return sealed.copyOfRange(5, sealed.size)
    }

    companion object {
        private const val CHAIN_TAG: Byte = 0xC4.toByte()

        /** The fake's history row: [key] sealed under [sealing] (the inverse of [openSpaceKey]). */
        fun sealSpaceKey(sealing: ByteArray, key: ByteArray): ByteArray =
            sealing.copyOfRange(0, 4) + byteArrayOf(CHAIN_TAG) + key

        /** In the fake, a device's "public key" is its seed (identity); the real crypto derives it via X25519. */
        fun pubOf(seed: ByteArray): ByteArray = seed
    }
}

/** A test device key whose "public key" equals its seed (see [IdentityCrypto]). */
internal class FakeDeviceKey(private val id: Int) : DeviceEncKey {
    private val bytes = ByteArray(32) { (id * 31 + it).toByte() }
    override fun publicKey(): ByteArray = bytes
    override fun seed(): ByteArray = bytes
}
