@file:OptIn(StorageManagerApi::class)

package ai.storyteller.lightcraft.shutterkeep

import android.content.Context
import com.githin.nikontransfer.cloud.AccountSecret
import com.githin.nikontransfer.cloud.LinkAnswers
import com.githin.nikontransfer.cloud.LinkInvite
import com.githin.nikontransfer.cloud.LinkSecret
import com.githin.nikontransfer.cloud.Links
import com.githin.nikontransfer.cloud.Provider
import com.githin.nikontransfer.cloud.StorageManagerApi
import com.githin.nikontransfer.cloud.Vault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

/** Shutterkeep's side of linking LightCraft, as far as LightCraft sees it. */
object TestShutterkeep {
    private fun <T : Any> wait(what: String, get: () -> T?): T {
        val until = System.currentTimeMillis() + 60_000
        while (true) {
            get()?.let { return it }
            if (System.currentTimeMillis() > until) throw AssertionError("timed out: $what (${Linking.stage.value})")
            Thread.sleep(50)
        }
    }

    /** Link LightCraft to [library] with a code answered on its first account; the library with that link. */
    fun link(context: Context, library: Vault, providers: (AccountSecret) -> Provider?, keepWaiting: Boolean = true): Vault {
        val account = library.accounts.first()
        val at = providers(account)!!
        val claim = LinkAnswers.newKeyPair()
        val id = Links.create("", 0).id
        val text = LinkInvite.issue(id, library, account, null, claim, System.currentTimeMillis() + 600_000).encode()

        val question = Linking.question(context, text).getOrThrow()
        assertEquals(library.accounts.map { it.label }, question.invite.accounts)
        Linking.every = 100
        Linking.begin(context, question.invite, keepWaiting)
        val answer = wait("LightCraft's answer") { (LinkAnswers.read(at, id, claim) as? LinkAnswers.Answers.One)?.answer }
        val number = LinkAnswers.ask(at, id, claim, answer)
        assertEquals("both show the same number", number, wait("the number") { (Linking.stage.value as? Linking.Stage.Number)?.number })
        assertFalse("nothing before it is tapped", at.list(Links.PREFIX).any { it.name.value.endsWith("$id.enc") })

        val linked = library.withLink(LinkSecret(id, answer.label, answer.key, System.currentTimeMillis()))
        val files = Links.sealAll(linked)
        for (a in library.accounts) providers(a)?.let { Links.publish(it, files) }
        wait("LightCraft linked") { Linking.stage.value as? Linking.Stage.Linked }
        Linking.close(context)
        return linked
    }
}
