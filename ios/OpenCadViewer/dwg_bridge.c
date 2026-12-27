// Open Cad Viewer - DWG to DXF bridge using GNU LibreDWG (GPL-3.0-or-later)
#include <stdio.h>
#include <string.h>

#include "dwg.h"
#include "bits.h"
#include "out_dxf.h"
#include "dwg_bridge.h"

static int ocv_convert(const char *in_path, const char *out_path, int binary)
{
    Dwg_Data dwg;
    Bit_Chain dat;
    int result;

    memset(&dwg, 0, sizeof(dwg));
    memset(&dat, 0, sizeof(dat));
    dwg.opts = 0;

    int err = dwg_read_file(in_path, &dwg);
    if (err >= DWG_ERR_CRITICAL) {
        result = err;
    } else {
        dat.version = dwg.header.version;
        dat.from_version = dwg.header.from_version;
        dat.opts = dwg.opts;
        dat.fh = fopen(out_path, "wb");
        if (!dat.fh) {
            result = -2;
        } else {
            int e2 = binary ? dwg_write_dxfb(&dat, &dwg) : dwg_write_dxf(&dat, &dwg);
            fclose(dat.fh);
            result = (e2 >= DWG_ERR_CRITICAL) ? e2 : 0;
        }
    }
    dwg_free(&dwg);
    return result;
}

int ocv_dwg_to_dxf(const char *in_path, const char *out_path) { return ocv_convert(in_path, out_path, 0); }

/* Binary DXF: quicker to write and to read than text. */
int ocv_dwg_to_dxfb(const char *in_path, const char *out_path) { return ocv_convert(in_path, out_path, 1); }
