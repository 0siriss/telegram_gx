package org.telegram.max

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxChatPermissionsTest {
    private fun chat(type: String = "CHAT", options: String = "{}") = MaxChat.parse(JSONObject(
        """{"id":42,"type":"$type","owner":1,"adminParticipants":{"2":{"alias":"Admin"}},"options":$options}"""
    ))!!

    @Test fun rolesAreParsed() {
        val chat = chat()
        assertTrue(chat.isAdmin(1))
        assertTrue(chat.isAdmin(2))
        assertFalse(chat.isAdmin(3))
        assertFalse(chat.isAdmin(0))
    }

    @Test fun channelSubscribersCannotManageMembersOrInfo() {
        val chat = chat("CHANNEL")
        assertFalse(chat.canAddMembers(3))
        assertFalse(chat.canEditInfo(3))
        assertTrue(chat.canAddMembers(2))
        assertTrue(chat.canEditInfo(1))
    }

    @Test fun memberInvitationRespectsRestriction() {
        assertTrue(chat().canAddMembers(3))
        val restricted = chat(options = """{"ONLY_ADMIN_CAN_ADD_MEMBER":true}""")
        assertFalse(restricted.canAddMembers(3))
        assertTrue(restricted.canAddMembers(2))
        assertTrue(restricted.canAddMembers(1))
    }

    @Test fun ownerOnlyInfoRestrictionAlsoAppliesToAdmins() {
        val restricted = chat(options = """{"ONLY_OWNER_CAN_CHANGE_ICON_TITLE":true}""")
        assertFalse(restricted.canEditInfo(3))
        assertFalse(restricted.canEditInfo(2))
        assertTrue(restricted.canEditInfo(1))
    }

    @Test fun disabledFlagsDoNotGrantPermissions() {
        val chat = chat(options = """{"ALL_CAN_PIN_MESSAGE":false,"DISABLE_FORWARD":true}""")
        assertFalse("ALL_CAN_PIN_MESSAGE" in chat.options)
        assertTrue("DISABLE_FORWARD" in chat.options)
    }

    @Test fun noAccountCannotManageGroups() {
        assertFalse(chat().canAddMembers(0))
        assertFalse(chat().canEditInfo(0))
    }

    @Test fun participantCountsAndOwnerSurviveParsing() {
        val chat = MaxChat.parse(JSONObject("""{"id":42,"type":"CHANNEL","owner":7,"participantsCount":1500,"adminParticipants":{}}"""))!!
        assertEquals(1500, chat.participantsCount)
        assertEquals(7L, chat.ownerId)
        assertTrue(chat.adminIds.isEmpty())
        assertTrue(chat.isChannel)
    }
}
