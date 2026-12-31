package com.bitlockerdroid.share

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Local HTML only. Set BLD_TEST_CHROME to require a particular Chrome/Chromium binary. */
class WebPortalLayoutTest {
    @get:Rule val temp = TemporaryFolder()

    private val path = "/Summer & Winter/CameraBackup20261230OriginalPhotosAndVideos/"
    private val video = "sample-video-with-a-long-descriptive-name-that-breaks-onto-lines.mp4"
    private val folder = "旅行照片 & originals"
    private val children = listOf(
        ShareNode(folder, path + folder, true, 0, 0),
        ShareNode(video, path + video, false, 132499741082L, 0),
        ShareNode("notes #1.txt", path + "notes #1.txt", false, 0, 0)
    )

    private fun listing() = WebPortalGenerator.generateDirectoryHtml(
        "ExternalDrive".repeat(5), path, children, true,
        totalBytes = 1L shl 40, freeBytes = 1L shl 39, fsType = "NTFS"
    )

    @Test fun oneListingServesBothLayouts() {
        val page = listing()
        assertEquals(1, Regex("<table ").findAll(page).count())
        assertEquals(children.size, Regex("<tr class=\"file-row").findAll(page).count())
        assertEquals(2, Regex(" download>").findAll(page).count())
        assertTrue(page.contains("href=\"/Summer%20%26%20Winter/\""))
        assertTrue(page.contains("href=\"${WebPortalGenerator.formatItemUrl(path, folder, true)}\""))
        assertTrue(page.contains("notes%20%231.txt"))
        assertTrue(page.contains("123.4 GB"))
        assertTrue(page.contains("旅行照片 &amp; originals"))
    }

    @Test fun offlineBrowserReflowAndInteractions() {
        val browser = System.getenv("BLD_TEST_CHROME")?.also {
            require(File(it).isFile) { "BLD_TEST_CHROME must point to a browser executable" }
        } ?: listOfNotNull(
            "/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser",
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            System.getenv("ProgramFiles")?.let { "$it/Google/Chrome/Application/chrome.exe" },
            System.getenv("LOCALAPPDATA")?.let { "$it/Google/Chrome/Application/chrome.exe" }
        ).firstOrNull { File(it).isFile }
        assumeTrue("Install Chrome or set BLD_TEST_CHROME for layout tests", browser != null)

        val empty = WebPortalGenerator.generateDirectoryHtml("Drive", "/", emptyList(), false)
        val harness = checkNotNull(javaClass.getResource("/portal-layout.html")).readText()
        val page = temp.newFile("portal.html")
        fun encode(html: String) = Base64.getEncoder().encodeToString(html.toByteArray())
        page.writeText(harness.replace("LISTING_BASE64", encode(listing())).replace("EMPTY_BASE64", encode(empty)))
        val output = temp.newFile("output.html")
        val errors = temp.newFile("stderr.txt")
        val process = ProcessBuilder(
            requireNotNull(browser), "--headless", "--disable-gpu", "--disable-background-networking",
            "--no-first-run", "--user-data-dir=${temp.newFolder("profile")}", "--dump-dom", page.toURI().toString()
        ).redirectOutput(output).redirectError(errors).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor()
            fail("Chrome timed out")
        }
        assertEquals(errors.readText().takeLast(500), 0, process.exitValue())
        val result = Regex("<pre id=\"result\">(.*?)</pre>", RegexOption.DOT_MATCHES_ALL)
            .find(output.readText())?.groupValues?.get(1)
        assertEquals("Layout checks: $result", "PASS", result)
    }
}
