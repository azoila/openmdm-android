package com.openmdm.agent.service

import com.google.common.truth.Truth.assertThat
import com.openmdm.agent.service.PendingInstalls.Claim
import org.junit.Test

class PendingInstallsTest {

    private var clock = 0L
    private val pending = PendingInstalls(resultTimeoutMs = 1000, now = { clock })

    private fun claim(id: String, url: String = "u", sha: String? = "abc") =
        pending.claim("com.app", id, url, sha)

    private fun Claim.abandoned() = (this as Claim.Started).abandoned

    @Test
    fun `first command starts the install`() {
        assertThat(claim("a").abandoned()).isEmpty()
    }

    @Test
    fun `same APK joins and both commands get the result`() {
        claim("a")

        assertThat(claim("b", url = "other", sha = "ABC")).isEqualTo(Claim.Joined)

        assertThat(pending.release("com.app")).containsExactly("a", "b").inOrder()
        assertThat(pending.release("com.app")).isEmpty()
    }

    @Test
    fun `a redelivered command isn't counted twice`() {
        claim("a")

        assertThat(claim("a")).isEqualTo(Claim.Joined)

        assertThat(pending.release("com.app")).containsExactly("a")
    }

    @Test
    fun `without a hash the url decides whether it's the same APK`() {
        claim("a", url = "u1", sha = null)

        assertThat(claim("b", url = "u1", sha = "abc")).isEqualTo(Claim.Joined)
        assertThat(claim("c", url = "u2", sha = null)).isEqualTo(Claim.Conflict)
    }

    @Test
    fun `a different APK conflicts and doesn't join`() {
        claim("a")

        assertThat(claim("b", sha = "def")).isEqualTo(Claim.Conflict)

        assertThat(pending.release("com.app")).containsExactly("a")
    }

    @Test
    fun `a slow download never expires`() {
        claim("a")
        clock = 1_000_000

        assertThat(claim("b")).isEqualTo(Claim.Joined)
    }

    @Test
    fun `a lost broadcast expires after the timeout and hands over the old commands`() {
        claim("a")
        claim("b")
        pending.markCommitted("com.app")
        clock = 999
        assertThat(claim("c")).isEqualTo(Claim.Joined)

        clock = 1000

        assertThat(claim("d").abandoned()).isEqualTo(listOf("a", "b", "c"))
        assertThat(pending.release("com.app")).containsExactly("d")
    }

    @Test
    fun `an expired command redelivered isn't failed as abandoned`() {
        claim("a")
        pending.markCommitted("com.app")
        clock = 1000

        assertThat(claim("a").abandoned()).isEmpty()
    }

    @Test
    fun `an expired entry frees the package for a different APK`() {
        claim("a")
        pending.markCommitted("com.app")
        clock = 1000

        assertThat(claim("b", sha = "def").abandoned()).isEqualTo(listOf("a"))
    }

    @Test
    fun `a result that beats markCommitted leaves nothing behind`() {
        claim("a")
        pending.release("com.app")

        pending.markCommitted("com.app")

        assertThat(claim("b").abandoned()).isEmpty()
    }

    @Test
    fun `a target at or below the installed version is already satisfied`() {
        assertThat(targetAlreadyInstalled(124, 124)).isTrue()
        assertThat(targetAlreadyInstalled(125, 124)).isTrue()
        assertThat(targetAlreadyInstalled(123, 124)).isFalse()
    }

    @Test
    fun `an unknown version never skips the install`() {
        assertThat(targetAlreadyInstalled(null, 124)).isFalse()
        assertThat(targetAlreadyInstalled(124, null)).isFalse()
    }

    @Test
    fun `a late result from an abandoned install frees nothing`() {
        val old = claim("a") as Claim.Started
        pending.markCommitted("com.app")
        clock += 1000
        val current = claim("b", sha = "def") as Claim.Started
        assertThat(current.abandoned).containsExactly("a")

        assertThat(pending.release("com.app", old.installId)).isEmpty()
        assertThat(claim("c", sha = "xyz")).isEqualTo(Claim.Conflict)
        assertThat(pending.release("com.app", current.installId)).containsExactly("b")
    }

    @Test
    fun `every install gets its own id, even when the same command takes over`() {
        val first = claim("a") as Claim.Started
        pending.markCommitted("com.app")
        clock += 1000
        val second = claim("a") as Claim.Started
        assertThat(second.installId).isNotEqualTo(first.installId)
        assertThat(pending.release("com.app", first.installId)).isEmpty()
        assertThat(pending.release("com.app", second.installId)).containsExactly("a")
    }
}
