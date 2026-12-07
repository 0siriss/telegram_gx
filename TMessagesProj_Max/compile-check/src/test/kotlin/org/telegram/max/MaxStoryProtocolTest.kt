package org.telegram.max

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaxStoryProtocolTest {
    @Test fun publicationPayloadMatchesKomet() {
        val upload = MaxStoryProtocol.videoUpload()
        assertEquals(0, upload.getInt("uploaderType")); assertEquals(3, upload.getInt("type")); assertEquals(1, upload.getInt("count"))
        val row = MaxStoryProtocol.publishVideo(123, "token", 2, 4500).getJSONArray("stories").getJSONObject(0)
        assertEquals(123L, row.getLong("cid")); assertEquals(2, row.getInt("settings")); assertEquals(86400000L, row.getLong("expiration"))
        val media = row.getJSONObject("media")
        assertEquals("VIDEO", media.getString("_type")); assertEquals(2, media.getInt("videoType")); assertEquals(4500L, media.getLong("duration"))
        assertFalse(MaxStoryProtocol.publishVideo(1,"t").getJSONArray("stories").getJSONObject(0).getJSONObject("media").has("duration"))
        val photo = MaxStoryProtocol.publishPhoto(1,"p").getJSONArray("stories").getJSONObject(0).getJSONObject("media")
        assertEquals("PHOTO", photo.getString("_type")); assertEquals("p", photo.getString("photoToken"))
    }

    @Test fun cdnTokenPrefersFirstValidObject() {
        val info = JSONObject().put("token", "fallback")
        assertEquals("cdn", MaxStoryProtocol.videoToken(JSONArray("[null,42,{}, {\"token\":false},{\"token\":\" \"},{\"token\":\"cdn\"},{\"token\":\"later\"}]"), info))
        assertEquals("fallback", MaxStoryProtocol.videoToken(JSONArray(), info))
        assertNull(MaxStoryProtocol.videoToken(null, JSONObject().put("token", 23)))
        assertEquals("cdn", MaxStoryProtocol.videoToken("[{\"token\":\"cdn\"}]", "fallback"))
        assertEquals("object", MaxStoryProtocol.videoToken("{\"token\":\"object\"}", "fallback"))
        assertEquals("fallback", MaxStoryProtocol.videoToken("broken", "fallback"))
    }

    @Test fun cancellationAndCommitAreTerminal() {
        val cancelled = MaxStoryPublishAttempt()
        assertTrue(cancelled.tryCancel()); assertTrue(cancelled.isCancelled); assertFalse(cancelled.tryCommit()); assertFalse(cancelled.tryCancel())
        val committed = MaxStoryPublishAttempt()
        assertTrue(committed.tryCommit()); assertTrue(committed.isCommitted); assertFalse(committed.tryCancel()); assertFalse(committed.tryCommit())
    }

    @Test fun cancellationRaceHasExactlyOneWinner() {
        repeat(100) {
            val attempt = MaxStoryPublishAttempt()
            val start = java.util.concurrent.CountDownLatch(1)
            val cancel = Thread { start.await(); attempt.tryCancel() }
            val commit = Thread { start.await(); attempt.tryCommit() }
            cancel.start(); commit.start(); start.countDown(); cancel.join(); commit.join()
            assertTrue(attempt.isCancelled xor attempt.isCommitted)
        }
    }

    @Test fun resumeMatchesKometStrictLaterNotLastRule() {
        val ids = listOf(10L,20L,30L,40L)
        assertEquals(1, MaxStoryProtocol.resumeIndex(ids,1,null))
        assertEquals(2, MaxStoryProtocol.resumeIndex(ids,1,30))
        assertEquals(1, MaxStoryProtocol.resumeIndex(ids,1,40))
        assertEquals(1, MaxStoryProtocol.resumeIndex(ids,1,10))
        assertEquals(0, MaxStoryProtocol.resumeIndex(ids,4,null))
    }

    @Test fun typedOwnerAndProgressRoundTrip() {
        val user = MaxStoryOwner(7,0); val channel = MaxStoryOwner(7,2)
        assertNotEquals(user, channel)
        val map = hashMapOf(user to "u", channel to "c")
        assertEquals("u",map[MaxStoryOwner(7,0)]); assertEquals("c",map[MaxStoryOwner(7,2)])
        val progress = MaxStoryProgress(null,setOf(10,20))
        assertEquals(progress,MaxStoryProgress.parse(progress.toJson(user)))
    }

    @Test fun readDedupUsesTypedOwnerAndClearingPositionKeepsAcknowledgements() {
        MaxStoriesStore.clear()
        try {
            val user = MaxStoryOwner(7,0); val channel = MaxStoryOwner(7,2)
            assertTrue(MaxStoriesStore.markRead(user,10))
            assertFalse(MaxStoriesStore.markRead(MaxStoryOwner(7,0),10))
            assertTrue(MaxStoriesStore.markRead(channel,10))
            MaxStoriesStore.setLastViewed(user,10)
            MaxStoriesStore.setLastViewed(user,null)
            assertNull(MaxStoriesStore.progress[user]!!.lastStoryId)
            assertEquals(setOf(10L),MaxStoriesStore.progress[user]!!.readIds)
            assertFalse(MaxStoriesStore.markRead(user,10))
        } finally { MaxStoriesStore.clear() }
    }

    @Test fun restoreExpiryAndSerializers() {
        val now = 1800000000000L; val owner = MaxStoryOwner(7,0)
        val preview = MaxStoryPreview(owner,now-1000,3,1,now+1000)
        assertTrue(preview.isRestorable(now)); assertEquals(now+1000,MaxStoryPreview.parse(preview.toJson())!!.lastStoryExpirationTime)
        assertFalse(MaxStoryPreview(owner,now-86400001,3,0).isRestorable(now))
        assertFalse(MaxStoryPreview(owner,now-1000,3,0,now-1).isRestorable(now))
        val story = MaxStory(10,owner,now-1000,true,"https://video",null,3000,5000)
        assertTrue(story.isRestorable(now)); assertFalse(story.isRestorable(now+5000))
        assertEquals(story.toJson().toString(),MaxStory.parse(story.toJson())!!.toJson().toString())
    }

    @Test fun restoreDropsExpiredAndForeignOwnerRowsWithoutOverwritingLiveStories() {
        MaxStoriesStore.clear()
        try {
            val now = 1800000000000L
            val user = MaxStoryOwner(7,0); val channel = MaxStoryOwner(7,2)
            val live = MaxStory(10,user,now-1000,false,"live",null,0)
            val stale = MaxStory(11,user,now-86400001,false,"stale",null,0)
            val foreign = MaxStory(12,channel,now-1000,false,"foreign",null,0)
            val previews = JSONArray().put(MaxStoryPreview(user,now-1000,3,0).toJson())
                .put(MaxStoryPreview(channel,now-86400001,1,0).toJson())
            val peers = JSONArray().put(JSONObject().put("owner",user.toJson())
                .put("stories",JSONArray().put(live.toJson()).put(stale.toJson()).put(foreign.toJson())))
            val progress = JSONArray().put(MaxStoryProgress(null,setOf(10,11,12)).toJson(user))
            MaxStoriesStore.restore(previews,peers,progress,now)
            assertEquals(listOf(10L),MaxStoriesStore.stories[user]!!.map { it.id })
            assertFalse(MaxStoriesStore.stories.containsKey(channel))
            assertEquals(setOf(10L),MaxStoriesStore.progress[user]!!.readIds)
            assertNull(MaxStoriesStore.progress[user]!!.lastStoryId)
            val network = MaxStory(20,user,now-1,false,"network",null,0)
            MaxStoriesStore.stories[user] = listOf(network)
            MaxStoriesStore.restore(previews,peers,progress,now)
            assertEquals(20L,MaxStoriesStore.stories[user]!!.single().id)
        } finally { MaxStoriesStore.clear() }
    }
}
