package dev.freenerf.app.net

import org.junit.Assert.assertEquals
import org.junit.Test

class SshPathTest {
    @Test
    fun usesRemoteHomeWhenNoWorkspacePathIsConfigured() {
        assertEquals(
            "/home/terika",
            resolveSftpPath("/home/terika", "/home/terika", ""),
        )
    }

    @Test
    fun expandsHomeAndRelativeRemoteWorkspacePaths() {
        assertEquals(
            "/home/terika/projects",
            resolveSftpPath("/home/terika", "/home/terika", "~/projects"),
        )
        assertEquals(
            "/home/terika/projects",
            resolveSftpPath("/home/terika", "/home/terika", "projects"),
        )
    }

    @Test
    fun leavesAbsoluteRemoteWorkspacePathsUnchanged() {
        assertEquals(
            "/data/projects",
            resolveSftpPath("/home/terika", "/home/terika", "/data/projects"),
        )
    }
}
