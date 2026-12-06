package org.telegram.max

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Visible video slots for the SFU producerCommand channel. */
internal object MaxCallSfuLayout {
    const val MAX_SLOTS = 4
    private val videoSdpAttribute = Regex(
        """^(a=msid:\S+ |a=ssrc:\d+ msid:\S+ |a=ssrc:\d+ label:)max-video(?=\r?$)""",
        RegexOption.MULTILINE,
    )

    fun labelOutgoingVideo(sdp: String, participantId: Long, screen: Boolean): String =
        videoSdpAttribute.replace(sdp) {
            val source = if (screen) "sSCREEN" else "sCAMERA"
            "${it.groupValues[1]}u$participantId:$source"
        }

    fun encode(sequence: Int, tracks: List<String>): ByteArray {
        require(sequence > 0)
        require(tracks.size <= MAX_SLOTS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeByte(0) // update-display-layout
            output.writeByte(0)
            if (sequence < 128) output.writeByte(sequence)
            else {
                output.writeByte(0xce)
                output.writeInt(sequence)
            }
            output.writeByte(0xc3) // replace the previous layout
            if (tracks.isEmpty()) output.writeByte(0xc0)
            else {
                output.writeByte(0x90 or (tracks.size * 2))
                for (track in tracks) {
                    val key = track.toByteArray(Charsets.UTF_8)
                    require(key.size < 32)
                    output.writeByte(0xa0 or key.size)
                    output.write(key)
                    output.writeByte(0)
                    output.writeByte(0xc0)
                    output.writeByte(0xcd)
                    output.writeShort(if (tracks.size == 1) 640 else 320)
                    output.writeByte(0xcd)
                    output.writeShort(if (tracks.size == 1) 360 else 180)
                    output.writeByte(0)
                }
            }
            output.writeByte(0xc0)
        }
        return bytes.toByteArray()
    }
}
