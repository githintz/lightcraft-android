package com.githin.nikontransfer.cloud

/**
 * The copies of the library's vault that its accounts hold, and which one the phone uses.
 *
 * Shutterkeep manages the library's storage: when it adds or removes an account it writes its
 * vault to every account, with the ids of the accounts it removed in `removed`. LightCraft, until
 * it reads the vault from the accounts, writes its own older copy to every account at each backup.
 * So the phone takes the copy most accounts hold, and keeps from its own copy what that one lacks
 * (an account it doesn't list and that neither copy removed; the removed ids).
 */
object VaultCopies {
    /** The sealed vault on [provider]; null when it holds none. Throws [CloudException] when it can't be read. */
    fun read(provider: Provider): ByteArray? {
        val listed = provider.list(ObjectName.VAULT.value).firstOrNull { it.name == ObjectName.VAULT } ?: return null
        return provider.get(listed.remote, Vault.MAX_VAULT.toLong())
    }

    /**
     * The vault to use: [from], the copy the accounts hold, merged with the phone's. [asIs]: the
     * merge is [from] itself (use its bytes); otherwise seal [vault] again (with [paramsOf] `from`).
     */
    class Choice(val vault: Vault, val from: ByteArray, val asIs: Boolean)

    /**
     * What to use instead of [current] (sealed as [mine]), given the copies [held] by the library's
     * accounts (one for each account that holds one), or null to keep [current]:
     * - the copy most accounts hold, when more of them hold it than hold [mine] and no other copy
     *   is held by as many;
     * - not [seen], the copy the phone last merged its own with (so it isn't merged again at every
     *   run while the accounts still hold it);
     * - that opens with [passphrase], is the same library and isn't an older copy ([Vault.newerThan]);
     * - merged with [current]: the copy's accounts, labels, credentials and order, then [current]'s
     *   accounts it doesn't list unless either copy removed them, and the removed ids of both.
     */
    fun choose(held: Collection<ByteArray>, mine: ByteArray, current: Vault, passphrase: String, seen: ByteArray? = null): Choice? {
        val top = majority(held, mine) ?: return null
        if (seen != null && top.contentEquals(seen)) return null
        val theirs = try {
            Vault.open(top, passphrase)
        } catch (e: CloudException.NeedsUpdate) {
            throw e // a newer app changed the library: this one must stop, not carry on with its own copy
        } catch (e: CloudException) {
            return null // another passphrase (changed elsewhere), or damaged: keep the phone's
        }
        if (!theirs.sameLibrary(current)) return null
        if (current.newerThan(theirs)) return null // an old copy, however many accounts hold it
        val merged = merge(theirs, current)
        return Choice(merged, top, merged.sameAs(theirs))
    }

    /**
     * The copy most of [held] are (one for each account that holds one), when more accounts hold
     * it than hold [mine] and no other copy is held by as many; else null (keep [mine]).
     */
    fun majority(held: Collection<ByteArray>, mine: ByteArray): ByteArray? {
        val counts = held.groupBy { it.toList() }.map { (_, same) -> same.first() to same.size }.sortedByDescending { it.second }
        val (top, n) = counts.firstOrNull() ?: return null
        if (counts.getOrNull(1)?.second == n) return null // as many hold another copy: no telling which is newer
        if (top.contentEquals(mine) || n <= held.count { it.contentEquals(mine) }) return null
        return top
    }

    /** [theirs] (the accounts' copy) with what [mine] adds: its accounts neither removed, and its removed ids. */
    fun merge(theirs: Vault, mine: Vault): Vault {
        val m = theirs.mergedWith(mine)
        val keep = theirs.accounts.associateBy { it.id }
        // mergedWith lets the other copy's credentials win: here the accounts' copy is the newer one
        return Vault(m.dataKey, m.accounts.map { keep[it.id] ?: it }, m.removed, m.links, m.requires, m.more, m.rev)
    }

    /** The key-derivation settings [sealed] was made with, when they are ones the phone accepts. */
    fun paramsOf(sealed: ByteArray): VaultParams =
        runCatching { Vault.params(sealed).also { it.check() } }.getOrDefault(VaultParams.DEFAULT)
}
