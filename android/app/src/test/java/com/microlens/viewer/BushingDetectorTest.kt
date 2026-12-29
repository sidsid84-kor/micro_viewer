package com.microlens.viewer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the detector on images in captures/ in the project root: the close-up
 * snapshots saved by the PC viewer (capture_*.png) and far views grabbed from
 * the phone's HDMI screen (sample_far*.png, sample_wide.png). That folder is not in the
 * repository, so the tests are skipped when the images are missing.
 *
 * Extra images can be passed with -Pimages=path1;path2 to print what the
 * detector finds in them.
 */
class BushingDetectorTest {

    private val detector = BushingDetector()

    private class Gray(val pixels: ByteArray, val width: Int, val height: Int)

    /**
     * Decode an image file to grayscale. Android unit tests compile against
     * android.jar, which has no javax.imageio, but they run on a desktop JVM
     * that does. So the decoder is reached through reflection.
     */
    private fun load(file: File): Gray {
        val image = Class.forName("javax.imageio.ImageIO")
            .getMethod("read", File::class.java).invoke(null, file)
        val type = image.javaClass
        val width = type.getMethod("getWidth").invoke(image) as Int
        val height = type.getMethod("getHeight").invoke(image) as Int
        val rgb = type.getMethod(
            "getRGB", Int::class.java, Int::class.java, Int::class.java, Int::class.java,
            IntArray::class.java, Int::class.java, Int::class.java,
        ).invoke(image, 0, 0, width, height, null, 0, width) as IntArray

        // Same weights as OpenCV's BGR2GRAY, so results are comparable with the PC version.
        val pixels = ByteArray(width * height)
        for (i in rgb.indices) {
            val r = (rgb[i] shr 16) and 0xFF
            val g = (rgb[i] shr 8) and 0xFF
            val b = rgb[i] and 0xFF
            pixels[i] = ((299 * r + 587 * g + 114 * b + 500) / 1000).toByte()
        }
        return Gray(pixels, width, height)
    }

    private fun samples(prefix: String): List<File> {
        val files = File("../../captures")
            .listFiles { f -> f.name.startsWith(prefix) && f.extension == "png" }
        return files.orEmpty().sortedBy { it.name }
    }

    /** Whole bushing seen from straight above: sample_far.png, and the same with the bore painted out. */
    private fun farViews() = samples("sample_far")

    private fun run(name: String, gray: Gray): List<Bushing> {
        repeat(5) { detector.detect(gray.pixels, gray.width, gray.height) } // warm up the JIT
        val start = System.nanoTime()
        var bushings = emptyList<Bushing>()
        repeat(10) { bushings = detector.detect(gray.pixels, gray.width, gray.height) }
        val ms = (System.nanoTime() - start) / 1e7
        println("== %s  %.1f ms  %d bushing(s)".format(name, ms, bushings.size))
        for (b in bushings) {
            fun d(c: Circle) = "c=(%.1f,%.1f) %.1fpx q=%.2f".format(c.cx, c.cy, 2 * c.r, c.quality)
            println(
                "   face %s | ring %s | face %.1f ring %.1f um/px".format(
                    d(b.face), d(b.ring), b.mmPerPx * 1000, b.ringMmPerPx * 1000,
                )
            )
        }
        return bushings
    }

    @Test
    fun findsTheBushingInAFarView() {
        val files = farViews()
        assumeTrue("no far views to test with", files.isNotEmpty())
        for (file in files) {
            val bushings = run(file.name, load(file))
            assertEquals(file.name, 1, bushings.size)
            assertEquals(file.name, 135.3f, bushings[0].face.r, 1.5f)
            assertEquals(file.name, 263f, bushings[0].ring.r, 2f)
        }
    }

    @Test
    fun reportsNothingWhenTheRingIsOutOfTheFrame() {
        // The close-up captures show the face but not the outline of the ring.
        val files = samples("capture_")
        assumeTrue("no captures to test with", files.isNotEmpty())
        for (file in files) assertTrue(file.name, run(file.name, load(file)).isEmpty())
    }

    @Test
    fun reportsOnlyWholeBushingsSeenFromAbove() {
        // A frame with many bushings. Most are seen at an angle, and the one at the
        // bottom is cut off by the edge of the frame. Only one is left.
        val files = samples("sample_wide")
        assumeTrue("no wide view to test with", files.isNotEmpty())
        val bushing = run(files.first().name, load(files.first())).single()
        assertEquals(622.6f, bushing.face.cx, 2f)
        assertEquals(52.5f, bushing.face.r, 1.5f)
        assertEquals(98f, bushing.ring.r, 2f)
    }

    @Test
    fun trackingGivesTheSameResultAsAFullSearch() {
        val files = farViews()
        assumeTrue("no far views to test with", files.isNotEmpty())
        val gray = load(files.first())
        // The first run searches the whole frame, the second only confirms what was found.
        val searched = detector.detect(gray.pixels, gray.width, gray.height).single()
        val tracked = detector.detect(gray.pixels, gray.width, gray.height).single()
        assertEquals("tracked", detector.lastRun)
        assertEquals(searched.face.cx, tracked.face.cx, 0.5f)
        assertEquals(searched.face.cy, tracked.face.cy, 0.5f)
        assertEquals(searched.face.r, tracked.face.r, 0.5f)
        assertEquals(searched.ring.r, tracked.ring.r, 0.5f)

        // When the bushing is gone, tracking must not keep reporting it.
        val blank = ByteArray(gray.pixels.size) { 15 }
        assertTrue(detector.detect(blank, gray.width, gray.height).isEmpty())
    }

    @Test
    fun findsNothingInAnEmptyFrame() {
        val gray = Gray(ByteArray(1920 * 1080) { 15 }, 1920, 1080)
        assertTrue(run("blank", gray).isEmpty())
    }

    @Test
    fun printsExtraImages() {
        val extra = System.getProperty("images").orEmpty().split(';').filter { it.isNotBlank() }
        assumeTrue("no extra images given", extra.isNotEmpty())
        for (path in extra) run(File(path).name, load(File(path)))
    }
}
