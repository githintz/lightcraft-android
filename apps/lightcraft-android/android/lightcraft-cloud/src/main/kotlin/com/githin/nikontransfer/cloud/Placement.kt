package com.githin.nikontransfer.cloud

/** One account as placement sees it. As LightCraft's `crates/cloud/src/placement.rs`. */
data class PlacementAccount(
    val id: String,
    val provider: String,
    val freeBytes: Long,
    val capacityBytes: Long,
    val speed: SpeedClass,
    val reliability: Double,
    val priority: Double,
    val acceptsUploads: Boolean,
    val maxFileSize: Long?,
)

data class PlacementRequest(val size: Long, val level: Availability, val copies: Int = 1)

data class Weights(
    val space: Double = 1.0,
    val speed: Double = 0.5,
    val reliability: Double = 0.5,
    val priority: Double = 0.3,
    val overkill: Double = 0.6,
)

sealed class PlacementError(message: String) : Exception(message) {
    class NoAccounts : PlacementError("No connected account accepts uploads. Connect an account first.")
    class TooLarge : PlacementError("This file is larger than any account allows.")
    class NoSpace : PlacementError("No account has enough free space for this file.")
    class TooSlow(val requested: Availability, val suggest: Availability) :
        PlacementError("No account is fast enough for “${requested.label}”; “${suggest.label}” would work.")
    class NotEnoughProviders : PlacementError("Not enough different providers to store the requested number of copies.")
}

object Placement {
    const val MAX_COPIES = 8
    /** Share of an account's quota a library may use when the user set no cap. */
    const val DEFAULT_CAP_SHARE = 0.9

    /** Bytes still usable on an account: the provider's free space, within the library's cap. */
    fun usableFree(quotaTotal: Long?, quotaUsed: Long, cap: Long?, usedByLibrary: Long): Long {
        val providerLeft = quotaTotal?.let { maxOf(0, it - quotaUsed) }
        val c = cap ?: quotaTotal?.let { (it * DEFAULT_CAP_SHARE).toLong() }
        val capLeft = c?.let { maxOf(0, it - usedByLibrary) }
        return when {
            providerLeft != null && capLeft != null -> minOf(providerLeft, capLeft)
            capLeft != null -> capLeft
            else -> 0
        }
    }

    private fun unit(x: Double) = if (x.isNaN()) 0.0 else x.coerceIn(0.0, 1.0)

    private fun eligible(a: PlacementAccount, size: Long, level: Availability) =
        a.acceptsUploads && a.freeBytes >= size && (a.maxFileSize == null || size <= a.maxFileSize) && a.speed.rank >= level.minSpeed.rank

    fun score(a: PlacementAccount, req: PlacementRequest, w: Weights): Double {
        val rank = a.speed.rank.toDouble()
        val ideal = req.level.idealSpeed.rank.toDouble()
        val freeAfter = maxOf(0, a.freeBytes - req.size)
        val freeRatio = if (a.capacityBytes > 0) unit(freeAfter.toDouble() / a.capacityBytes) else 0.0
        val speedFit = if (rank >= ideal) 1.0 else rank / ideal
        val overkill = maxOf(0.0, rank - ideal) / 3.0
        val s = w.space * freeRatio + w.speed * speedFit + w.reliability * unit(a.reliability) + w.priority * unit(a.priority) - w.overkill * overkill
        return if (s.isFinite()) s else -Double.MAX_VALUE
    }

    /**
     * The account(s) to store a blob on: copies on different providers, best score first, or
     * highest [rank] first when given (Shutterkeep's split modes; [score] breaks ties).
     */
    fun choose(accounts: List<PlacementAccount>, req: PlacementRequest, w: Weights = Weights(), rank: ((PlacementAccount) -> Double)? = null): List<PlacementAccount> {
        val copies = req.copies.coerceIn(1, MAX_COPIES)
        val open = accounts.filter { it.acceptsUploads }
        if (open.isEmpty()) throw PlacementError.NoAccounts()
        val ranked = open.filter { eligible(it, req.size, req.level) }.map { it to score(it, req, w) }
        if (ranked.isEmpty()) {
            if (open.all { it.maxFileSize != null && req.size > it.maxFileSize }) throw PlacementError.TooLarge()
            if (open.none { it.freeBytes >= req.size }) throw PlacementError.NoSpace()
            var level = req.level.slower()
            while (level != null) {
                val l = level
                if (open.any { eligible(it, req.size, l) }) throw PlacementError.TooSlow(req.level, l)
                level = l.slower()
            }
            throw PlacementError.NoSpace()
        }
        val sorted = ranked.sortedWith { (x, sx), (y, sy) ->
            (if (rank != null) rank(y).compareTo(rank(x)) else 0).takeIf { it != 0 } ?: sy.compareTo(sx).takeIf { it != 0 } ?: x.id.compareTo(y.id)
        }
        val chosen = ArrayList<PlacementAccount>(copies)
        for ((a, _) in sorted) {
            if (chosen.size == copies) break
            if (copies > 1 && chosen.any { it.provider == a.provider }) continue
            chosen += a
        }
        if (chosen.size < copies) throw PlacementError.NotEnoughProviders()
        return chosen
    }
}
