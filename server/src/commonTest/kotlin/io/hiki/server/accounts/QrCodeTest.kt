package io.hiki.server.accounts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The QR encoder of the TOTP enrolment page (ui-login.md §1, G38): byte mode, level M. */
class QrCodeTest {
    private val sample = "otpauth://totp/Hiki%20Hiki%20at%20home:jan?secret=JBSWY3DPEHPK3PXP&issuer=Hiki%20Hiki%20at%20home"

    private fun QrCode.rows(): List<String> = (0 until size).map { y -> (0 until size).joinToString("") { x -> if (isDark(x, y)) "#" else "." } }

    /**
     * The same matrix as the reference encoder libqrencode 4 (`qrencode -8 -l M -m 0 -t ASCII "<sample>"`), which also
     * chose this version and mask; the PNG of it decodes with zbar (`zbarimg`) to the sample. Checked 2026-11-16.
     */
    private val reference = listOf(
        "#######.##.#.##..#######.#..#..#..#######",
        "#.....#.###.......#....##.#..#....#.....#",
        "#.###.#..####.####......##.#..#...#.###.#",
        "#.###.#.#..#...##..#.#..####.#.#..#.###.#",
        "#.###.#..#######.....##.#.###.##..#.###.#",
        "#.....#..##.##..#..##.#.##..####..#.....#",
        "#######.#.#.#.#.#.#.#.#.#.#.#.#.#.#######",
        "........#.###..#.##...###.##.##.#........",
        "#.##.###..#..#..###..##....#.#....#..#.##",
        ".##.....#..###...#####.#....####.#.#####.",
        ".#.######.#....##...##.##.#...#.#.##.#.#.",
        "#.###..#.####.###..#...#.##...#..##.....#",
        "#.##..#..##.##.#...##.######.#.#.#...###.",
        ".#..#..##.#.###.#...#.########.#..##..##.",
        "#..#..#.###...#....#####.#..##.#.##..####",
        "..##.#.###.#...#.....#.#..##.......##...#",
        ".##...#..#.#...#....##...#...##.##..##.#.",
        "#..#.#...#.##.#.....##.##.###.####.#.###.",
        "..#.########...##.#.#.#..###.......###.#.",
        ".#...#.#.##...#.###.##.##....#..##.#..##.",
        ".#.#..#.#..#....#...#.....#.##.#..#.#.###",
        "...#....##..#..###.#.#.#.#..#####.###.###",
        "..#.###.####.#..#...#.####....#.##..#.##.",
        ".###.#.##..#.####.###..#.####.##.##.#..##",
        "#.#.###.#.#####..#......#.#.##..#..##.##.",
        ".###.#.##...###..#....#.#####.###....####",
        "....####.##...#..#.#.##.#.#...##.##..#..#",
        "#.##.#...##.###.#.#..#..#...#......###.##",
        ".#.##.##..####.#.##.###..####.##....##...",
        ".#.###..#.######..#####..####....#.#.#.##",
        "#.##..##########...#.##..#.#..#....##....",
        "....##.#.##......###..###..#.#.##..#.####",
        ".##.###..#.#.#.#.#......#.#...#########.#",
        "........#...###..#.###.#.####..##...#..##",
        "#######.####....#.#.#..##....##.#.#.##...",
        "#.....#.#.#.##.#.#.#...#.##.#.#.#...#..##",
        "#.###.#..###...##..###...##.###.#####..##",
        "#.###.#.#..#.#.###.#..#.####.##.##.##...#",
        "#.###.#.#...#.#.#..####.##....###..#...##",
        "#.....#..#.#...#....##.#...##.####..##.#.",
        "#######.##.###.#.....#...#....#.#.##...#.",
    )

    @Test
    fun matchesTheReferenceEncoder() {
        val code = QrCode.encode(sample)
        assertEquals(6, code.version)
        assertEquals(reference, code.rows())
    }

    @Test
    fun finderPatternsSitInThreeCorners() {
        val code = QrCode.encode(sample)
        val finder = listOf("#######", "#.....#", "#.###.#", "#.###.#", "#.###.#", "#.....#", "#######")
        for ((originX, originY) in listOf(0 to 0, code.size - 7 to 0, 0 to code.size - 7)) {
            val actual = (0 until 7).map { dy -> (0 until 7).joinToString("") { dx -> if (code.isDark(originX + dx, originY + dy)) "#" else "." } }
            assertEquals(finder, actual, "finder at $originX,$originY")
        }
    }

    @Test
    fun picksTheSmallestVersionThatFits() {
        assertEquals(1, QrCode.encode("a".repeat(14)).version)
        assertEquals(2, QrCode.encode("a".repeat(15)).version)
        assertEquals(40, QrCode.encode("a".repeat(2331)).version)
        assertFailsWith<IllegalArgumentException> { QrCode.encode("a".repeat(2332)) }
    }

    @Test
    fun svgIsOurOwnMarkup() {
        val svg = QrCode.encode(sample).toSvg()
        assertTrue(svg.startsWith("<svg viewBox=\"0 0 "), svg.take(60))
        assertTrue(Regex("""d="(M\d+ \d+h\d+v1h-\d+z)+"""").containsMatchIn(svg))
        assertTrue("<script" !in svg)
    }
}
