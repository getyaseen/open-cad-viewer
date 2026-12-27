// Open Cad Viewer - DWG to DXF bridge using GNU LibreDWG (GPL-3.0-or-later)
#include <jni.h>
#include <stdio.h>
#include <string.h>

#include "dwg.h"
#include "bits.h"
#include "out_dxf.h"

/*
 * Reads a DWG file and writes it out as a DXF of the same version: binary (quick to write and to read,
 * no numbers turned into text and back) or ASCII.
 * Returns 0 on success, a LibreDWG error code (>= 128) on a critical read/write
 * error, or -2 if the output file could not be created.
 * Runs inside the separate ":dwg" process so a crash can't take the app down.
 */
JNIEXPORT jint JNICALL
Java_com_juraijlabs_opencadviewer_DwgNative_convert(JNIEnv *env, jclass clazz,
                                                    jstring jin, jstring jout, jboolean binary)
{
    const char *in = (*env)->GetStringUTFChars(env, jin, NULL);
    const char *out = (*env)->GetStringUTFChars(env, jout, NULL);
    Dwg_Data dwg;
    Bit_Chain dat;
    int result;

    memset(&dwg, 0, sizeof(dwg));
    memset(&dat, 0, sizeof(dat));
    dwg.opts = 0;

    int err = dwg_read_file(in, &dwg);
    if (err >= DWG_ERR_CRITICAL) {
        result = err;
    } else {
        dat.version = dwg.header.version;
        dat.from_version = dwg.header.from_version;
        dat.opts = dwg.opts;
        dat.fh = fopen(out, "wb");
        if (!dat.fh) {
            result = -2;
        } else {
            int e2 = binary ? dwg_write_dxfb(&dat, &dwg) : dwg_write_dxf(&dat, &dwg);
            fclose(dat.fh);
            result = (e2 >= DWG_ERR_CRITICAL) ? e2 : 0;
        }
    }
    dwg_free(&dwg);

    (*env)->ReleaseStringUTFChars(env, jin, in);
    (*env)->ReleaseStringUTFChars(env, jout, out);
    return result;
}
