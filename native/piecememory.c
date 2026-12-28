/*
 * piecememory - copies a finished piece out of the torrent library. The library says where
 * the piece is in memory, and Java has no supported way to read from an address.
 */
#include <jni.h>
#include <stdint.h>

JNIEXPORT void JNICALL Java_io_github_dannymarcode_torrentcast_torrent_PieceMemory_copy(
    JNIEnv *env, jclass type, jlong address, jbyteArray into) {
    (void) type;
    (*env)->SetByteArrayRegion(env, into, 0, (*env)->GetArrayLength(env, into), (const jbyte *) (intptr_t) address);
}
