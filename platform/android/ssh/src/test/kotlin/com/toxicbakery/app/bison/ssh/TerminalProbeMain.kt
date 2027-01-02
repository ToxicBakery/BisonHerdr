package com.toxicbakery.app.bison.ssh

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Raw PTY input probe executed inside a real Herdr pane during [RealHerdrKeyTests].
 *
 * Writes the terminal mode sequence for the requested mode (`keypad`, `raw`, or `kitty`), prints `PROBE_READY`, and
 * records every byte read from standard input as `<monotonicNanos> <hex>\n` to the target log file.
 *
 * The `keypad` mode writes `smkx` (`ESC [ ? 1 h` + `ESC =`) to put the pane into DECCKM application cursor mode and
 * application keypad mode, which is the terminal state that curses `keypad(True)` sets.
 */
object TerminalProbeMain {

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            System.err.println("usage: TerminalProbeMain <keypad|raw|kitty> <log-file>")
            return
        }
        val mode = args[0]
        val logFile = File(args[1])
        logFile.parentFile?.mkdirs()

        val setupSequence = when (mode) {
            // DECCKM (?1h) + DECKPAM (=) + bracketed paste (?2004h), matching curses keypad mode.
            "keypad" -> "\u001b[?1h\u001b=\u001b[?2004h"
            // Bracketed paste (?2004h) in normal cursor mode.
            "raw" -> "\u001b[?2004h"
            // Kitty keyboard protocol flag 1 (disambiguate escape codes).
            "kitty" -> "\u001b[>1u"
            else -> ""
        }

        val stdout = System.out
        if (setupSequence.isNotEmpty()) {
            stdout.write(setupSequence.toByteArray(Charsets.UTF_8))
        }
        stdout.write("PROBE_READY\r\n".toByteArray(Charsets.UTF_8))
        stdout.flush()

        BufferedOutputStream(FileOutputStream(logFile, true)).use { logOut ->
            logOut.flush()
            val stdin = System.`in`
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = stdin.read(buf)
                if (read < 0) break
                if (read == 0) continue
                val nanos = System.nanoTime()
                val line = buildString(read * 2 + 24) {
                    append(nanos)
                    append(' ')
                    for (i in 0 until read) {
                        val b = buf[i].toInt() and 0xFF
                        append(HEX_CHARS[b ushr 4])
                        append(HEX_CHARS[b and 0x0F])
                    }
                    append('\n')
                }
                logOut.write(line.toByteArray(Charsets.UTF_8))
                logOut.flush()
            }
        }
    }
}
