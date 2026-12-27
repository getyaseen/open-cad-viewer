#ifndef OCV_DWG_BRIDGE_H
#define OCV_DWG_BRIDGE_H

/* Converts a DWG file to an ASCII DXF of the same AutoCAD version using GNU LibreDWG.
   Returns 0 on success, a LibreDWG error code (>= 128) on failure,
   or -2 if the output file can't be created. */
int ocv_dwg_to_dxf(const char *in_path, const char *out_path);

/* Same, but writes binary DXF (quicker to write and to read). */
int ocv_dwg_to_dxfb(const char *in_path, const char *out_path);

#endif
