package io.github.dannymarcode.torrentcast.core

import java.nio.ByteBuffer

/** A piece of fragmented MP4. The TV needs [header] once and then [media] for every segment. */
class Fragment(val header: ByteArray, val media: ByteArray) {
    companion object {
        /** MP4 files are a row of boxes: a four byte length, a four letter name, then the contents. */
        fun split(file: ByteArray): Fragment? {
            var at = 0
            while (at + 8 <= file.size) {
                val length = ByteBuffer.wrap(file, at, 4).int
                val name = String(file, at + 4, 4, Charsets.US_ASCII)
                if (name == "moof") return Fragment(file.copyOfRange(0, at), file.copyOfRange(at, file.size))
                if (length < 8) return null
                at += length
            }
            return null
        }
    }
}
