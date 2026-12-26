/* Thin bridge between NativeMp3.kt and LAME. */
#include <jni.h>
#include <stdlib.h>
#include "lame.h"
#define F(name) Java_app_videodownloader_NativeMp3_##name

JNIEXPORT jlong JNICALL F(open)(JNIEnv *e, jobject o, jint rate, jint ch, jint kbps) {
    lame_t g = lame_init();
    if (!g) return 0;
    lame_set_in_samplerate(g, rate); lame_set_out_samplerate(g, rate);
    lame_set_num_channels(g, ch); lame_set_mode(g, ch == 1 ? MONO : JOINT_STEREO);
    lame_set_VBR(g, vbr_off); lame_set_brate(g, kbps); lame_set_quality(g, 5);
    lame_set_bWriteVbrTag(g, 0); lame_set_write_id3tag_automatic(g, 0);
    lame_set_disable_reservoir(g, 1); /* pieces are encoded separately and joined */
    if (lame_init_params(g) < 0) { lame_close(g); return 0; }
    return (jlong) (intptr_t) g;
}

JNIEXPORT jint JNICALL F(encode)(JNIEnv *e, jobject o, jlong h, jshortArray pcm, jint frames, jint ch, jbyteArray out) {
    lame_t g = (lame_t) (intptr_t) h;
    jsize room = (*e)->GetArrayLength(e, out);
    if ((*e)->GetArrayLength(e, pcm) < frames * ch) return -10;
    short *in = malloc(sizeof(short) * frames * ch);
    unsigned char *to = malloc(room);
    int n = -11;
    if (in && to) {
        (*e)->GetShortArrayRegion(e, pcm, 0, frames * ch, in);
        n = ch == 1 ? lame_encode_buffer(g, in, in, frames, to, room) : lame_encode_buffer_interleaved(g, in, frames, to, room);
        if (n > 0) (*e)->SetByteArrayRegion(e, out, 0, n, (jbyte *) to);
    }
    free(in); free(to);
    return n;
}

JNIEXPORT jint JNICALL F(flush)(JNIEnv *e, jobject o, jlong h, jbyteArray out) {
    unsigned char to[16384];
    if ((*e)->GetArrayLength(e, out) < (jsize) sizeof to) return -10;
    int n = lame_encode_flush((lame_t) (intptr_t) h, to, sizeof to);
    if (n > 0) (*e)->SetByteArrayRegion(e, out, 0, n, (jbyte *) to);
    return n;
}

JNIEXPORT void JNICALL F(close)(JNIEnv *e, jobject o, jlong h) { lame_close((lame_t) (intptr_t) h); }
