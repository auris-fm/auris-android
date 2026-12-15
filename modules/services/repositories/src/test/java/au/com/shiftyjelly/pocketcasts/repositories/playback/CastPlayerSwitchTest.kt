package au.com.shiftyjelly.pocketcasts.repositories.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastPlayerSwitchTest {

    @Test
    fun `switches a local player to Cast when connected`() {
        assertTrue(castPlayerSwitchRequired(isCastConnected = true, isCastPlayer = false, isBoundToCurrentSession = false))
    }

    @Test
    fun `keeps a Cast player bound to the current session`() {
        assertFalse(castPlayerSwitchRequired(isCastConnected = true, isCastPlayer = true, isBoundToCurrentSession = true))
    }

    @Test
    fun `replaces a Cast player from a previous session`() {
        assertTrue(castPlayerSwitchRequired(isCastConnected = true, isCastPlayer = true, isBoundToCurrentSession = false))
    }

    @Test
    fun `switches a Cast player to local when disconnected`() {
        assertTrue(castPlayerSwitchRequired(isCastConnected = false, isCastPlayer = true, isBoundToCurrentSession = false))
    }

    @Test
    fun `keeps a local player when disconnected`() {
        assertFalse(castPlayerSwitchRequired(isCastConnected = false, isCastPlayer = false, isBoundToCurrentSession = false))
    }
}
<<<<<<< HEAD

class CastPlayerSignedUrlErrorTest {

    @Test
    fun `a cause whose message carries the signed URL never reaches the visible error`() {
        val cause = java.io.IOException("GET https://gateway.example/file?token=SECRET-TOKEN failed")
        val visible = CastPlayer.cloudLoadErrorMessage(cause)

        assertTrue(
            "the visible error must not carry the cause message (it can contain the signed URL): $visible",
            !visible.contains("http") && !visible.contains("SECRET-TOKEN"),
        )
        assertTrue(
            "the visible error must still name the cause class",
            visible.contains("IOException"),
        )
    }

    @Test
    fun `the log detail is URL-scrubbed`() {
        val scrubbed = CastPlayer.scrubCredential("GET https://gateway.example/file?token=SECRET-TOKEN failed")
        assertTrue(!scrubbed!!.contains("SECRET-TOKEN") && scrubbed.contains("<url>"))
        org.junit.Assert.assertNull(CastPlayer.scrubCredential(null))
    }
}
=======
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
