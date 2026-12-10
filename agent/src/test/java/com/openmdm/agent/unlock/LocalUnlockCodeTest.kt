package com.openmdm.agent.unlock

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class LocalUnlockCodeTest {

    // Same vector as apps/server/src/lib/__tests__/local-unlock.test.ts
    // (derived there from master "test-master-secret" + "mdm-device-123").
    private val key = Base64.getDecoder().decode("uUZV1ThZLB++fHXYIB3fo5pSLhPvYN+kgqvElMzY8ow=")

    @Test
    fun `matches the server's code vector`() {
        assertThat(LocalUnlockCode.code(key, "ABCD2345")).isEqualTo("94017787")
        assertThat(LocalUnlockCode.code(key, "ZZZZ9999")).isEqualTo("54235829")
    }

    @Test
    fun `key id matches the server's`() {
        assertThat(LocalUnlockCode.keyId(key)).isEqualTo("6e5305ceba14")
    }

    @Test
    fun `verify accepts the code with spaces and rejects anything else`() {
        assertThat(LocalUnlockCode.verify(key, "ABCD2345", "9401 7787")).isTrue()
        assertThat(LocalUnlockCode.verify(key, "ABCD2345", "94017788")).isFalse()
        assertThat(LocalUnlockCode.verify(key, "ABCD2345", "9401778")).isFalse()
        // A code is bound to its challenge.
        assertThat(LocalUnlockCode.verify(key, "ZZZZ9999", "94017787")).isFalse()
    }

    @Test
    fun `challenges use only the unambiguous alphabet`() {
        val random = SecureRandom()
        repeat(200) {
            val c = LocalUnlockCode.newChallenge(random)
            assertThat(c).hasLength(LocalUnlockCode.CHALLENGE_LENGTH)
            assertThat(c.all { it in LocalUnlockCode.CHALLENGE_ALPHABET }).isTrue()
        }
        assertThat(LocalUnlockCode.CHALLENGE_ALPHABET).doesNotContainMatch("[01IO]")
    }

    @Test
    fun `formats the challenge the way the portal expects`() {
        assertThat(LocalUnlockCode.formatChallenge("ABCD2345")).isEqualTo("ABCD-2345")
    }
}
