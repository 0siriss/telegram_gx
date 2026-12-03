package org.telegram.max

import org.junit.Assert.*
import org.junit.Test

class MaxSecurityPayloadsTest {
    @Test fun setupWithRecovery() {
        val payload = MaxSecurityPayloads.commit("track", " secret ", "hint", false, true, false, false)
        assertEquals("[0,3,4]", payload.getJSONArray("expectedCapabilities").toString())
        assertEquals(" secret ", payload.getString("password"))
    }

    @Test fun setupWithoutEmail() {
        val payload = MaxSecurityPayloads.commit("track", "secret", null, false, false, false, false)
        assertEquals("[0]", payload.getJSONArray("expectedCapabilities").toString())
        assertFalse(payload.has("hint"))
    }

    @Test fun changingDoesNotReplaceEmail() {
        val payload = MaxSecurityPayloads.commit("track", "new", "hint", true, false, false, false)
        assertEquals("[1,3]", payload.getJSONArray("expectedCapabilities").toString())
    }

    @Test fun removalDoesNotSendPassword() {
        val payload = MaxSecurityPayloads.commit("track", null, null, true, false, true, false)
        assertEquals("[5]", payload.getJSONArray("expectedCapabilities").toString())
        assertTrue(payload.getBoolean("remove2fa"))
        assertFalse(payload.has("password"))
    }

    @Test fun emailOnlyDoesNotSendPasswordOrHint() {
        val payload = MaxSecurityPayloads.commit("track", null, null, true, true, false, true)
        assertEquals("[4]", payload.getJSONArray("expectedCapabilities").toString())
        assertFalse(payload.has("password"))
        assertFalse(payload.has("hint"))
    }

    @Test(expected = IllegalArgumentException::class) fun emptyPasswordRejected() {
        MaxSecurityPayloads.commit("track", "", null, false, false, false, false)
    }

    @Test(expected = IllegalArgumentException::class) fun incompatibleActionsRejected() {
        MaxSecurityPayloads.commit("track", null, null, true, false, true, true)
    }
}
