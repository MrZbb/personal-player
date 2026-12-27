package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    private val dav =
        Source(id = "a", name = "test", host = "localhost", share = "dav", kind = SourceKind.DAV)

    private fun file(v: String) = Entry("a", "yingliu-$v-arm64.apk", size = 8192)

    private val current = PackageIdentity("app.yingliu.player", "1.2.0", 15, setOf("signer"))
    private val next = current.copy(version = "1.2.1", code = 16)

    @Test
    fun choosesLatestByVersionInSelectedDirectoryOnly() {
        val files = listOf(file("1.2.1"), file("1.10.0"), file("1.9.99"), file("1.2.0"))
        assertEquals("1.10.0", nextUpdate(dav, files, "1.2.0")?.name)
        assertNull(nextUpdate(dav, files, "1.10.0"))
        assertNull(nextUpdate(dav, files, "1.10"))
        val sub = dav.copy(root = "sub")
        assertNull(nextUpdate(sub, files, "1.0.0"))
        assertEquals(
            "1.10.0",
            nextUpdate(sub, files.map { it.copy(path = "sub/" + it.path) }, "1.9.99")?.name,
        )
    }

    @Test
    fun ignoresAmbiguousNamesFoldersAndInvalidSizes() {
        val valid = file("2.0.0")
        val files =
            listOf(
                file("2.00.1"),
                file("2.0.2-beta"),
                file("2.0"),
                file("10000.0.1"),
                valid.copy(size = 0),
                valid.copy(size = 201L * 1024 * 1024),
                valid.copy(folder = true),
                valid.copy(hidden = true),
                valid.copy(source = "other"),
                valid.copy(path = "folder/" + valid.path),
                valid.copy(path = "yingliu-2.0.0-x86.apk"),
                valid.copy(path = valid.path + ".tmp"),
            )
        assertNull(nextUpdate(dav, files, "1.2.0"))
        assertNull(nextUpdate(dav.copy(kind = SourceKind.EMBY), listOf(valid), "1.2.0"))
    }

    @Test
    fun onlyInstallsNewerVersionsOfTheSameSignedApp() {
        assertTrue(acceptsUpdate(current, next, next.version))
        for (bad in
            listOf(
                next.copy(id = "other"),
                next.copy(code = 15),
                next.copy(version = "1.2.2"),
                next.copy(signers = setOf("other")),
                next.copy(signers = emptySet()),
                next.copy(signers = setOf("signer", "other")),
            )) {
            assertFalse(acceptsUpdate(current, bad, next.version))
        }
        assertFalse(acceptsUpdate(current, next.copy(version = "1.1.9"), "1.1.9"))
        assertFalse(
            acceptsUpdate(
                current.copy(signers = emptySet()),
                next.copy(signers = emptySet()),
                next.version,
            )
        )
    }
}
