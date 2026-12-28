package io.github.dannymarcode.torrentcast.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The last things that happened, to make problem reports useful. With a [file] it
 * also survives the app being closed or crashing, which is when it matters most.
 */
class ActivityLog(private val file: File? = null) {
    private val lines = ArrayDeque<String>()

    init {
        runCatching { file?.takeIf { it.exists() }?.readLines()?.takeLast(LIMIT)?.let(lines::addAll) }
    }

    @Synchronized fun add(text: String) {
        lines.addLast(SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) + " " + text)
        runCatching {
            if (lines.size > LIMIT + 50) {
                while (lines.size > LIMIT) lines.removeFirst()
                file?.writeText(lines.joinToString("\n", postfix = "\n"))
            } else {
                file?.appendText(lines.last() + "\n")
            }
        }
    }

    private companion object {
        const val LIMIT = 250
    }

    @Synchronized override fun toString() = lines.joinToString("\n")
}
