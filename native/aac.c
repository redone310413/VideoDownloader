/* Decodes a run of AAC frames in one call. A damaged frame becomes silence, so timing never shifts. */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "neaacdec.h"
#define F(name) Java_app_videodownloader_Aac_##name

/* asc: decoder settings from the MP4. sizes: length of each frame inside data. The first `skip`
   frames only warm the decoder up. info receives rate, channels, samples per frame.
   Returns samples per channel written to out, or a negative number. out may be null (only info). */
JNIEXPORT jint JNICALL F(decode)(JNIEnv *e, jobject o, jbyteArray asc, jbyteArray data, jintArray sizes, jint skip, jint perFrame, jint channels, jshortArray out, jintArray info) {
    jsize an = (*e)->GetArrayLength(e, asc), dn = (*e)->GetArrayLength(e, data), n = (*e)->GetArrayLength(e, sizes);
    jsize room = out ? (*e)->GetArrayLength(e, out) : 0;
    unsigned char *a = malloc(an), *d = malloc(dn + 16);
    jint *z = malloc(sizeof(jint) * (n + 1));
    short *silence = calloc(perFrame * channels + 1, sizeof(short));
    int result = -1;
    NeAACDecHandle h = NeAACDecOpen();
    if (a && d && z && silence && h) {
        (*e)->GetByteArrayRegion(e, asc, 0, an, (jbyte *) a);
        (*e)->GetByteArrayRegion(e, data, 0, dn, (jbyte *) d);
        memset(d + dn, 0, 16);
        (*e)->GetIntArrayRegion(e, sizes, 0, n, z);
        NeAACDecConfigurationPtr c = NeAACDecGetCurrentConfiguration(h);
        c->outputFormat = FAAD_FMT_16BIT;
        c->downMatrix = 1;
        NeAACDecSetConfiguration(h, c);
        unsigned long rate = 0; unsigned char ch = 0;
        if (NeAACDecInit2(h, a, an, &rate, &ch) >= 0) {
            long at = 0; int written = 0; jint i3[3] = {0, 0, 0};
            result = 0;
            for (int i = 0; i < n && at + z[i] <= dn; at += z[i], i++) {
                NeAACDecFrameInfo f;
                short *pcm = NeAACDecDecode(h, &f, d + at, z[i]);
                int ok = pcm && f.error == 0 && f.samples > 0 && f.channels > 0;
                if (ok) { i3[0] = (jint) f.samplerate; i3[1] = f.channels; i3[2] = (jint) (f.samples / f.channels); }
                if (!out || i < skip) continue;
                if (written + perFrame * channels > room) { result = -3; break; }
                if (ok && f.channels == channels && f.samples == (unsigned long) (perFrame * channels))
                    (*e)->SetShortArrayRegion(e, out, written, f.samples, pcm);
                else (*e)->SetShortArrayRegion(e, out, written, perFrame * channels, silence);
                written += perFrame * channels;
            }
            if (info) (*e)->SetIntArrayRegion(e, info, 0, 3, i3);
            if (result == 0) result = written / (channels ? channels : 1);
        } else result = -2;
    }
    if (h) NeAACDecClose(h);
    free(a); free(d); free(z); free(silence);
    return result;
}
