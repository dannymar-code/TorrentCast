package io.github.dannymarcode.torrentcast.torrent

/** See native/piecememory.c. */
internal object PieceMemory {
    init {
        System.loadLibrary("piecememory")
    }

    /** Fills [into] with what is at [address]. */
    @JvmStatic external fun copy(address: Long, into: ByteArray)
}
