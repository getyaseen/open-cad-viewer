#!/usr/bin/env python3
"""Small fixes to the pinned LibreDWG sources (run after checkout, before building).

1. Binary DXF: block references to anonymous blocks (*U, *D, *X - dynamic blocks, hatches, dimensions)
   got the bare block-record name "*U" instead of the real block name ("*U25"), so they pointed at no
   block. The text DXF writer already uses the BLOCK entity's name for these; do the same here.
"""
import sys, pathlib

src = pathlib.Path(sys.argv[1]) / "src" / "out_dxfb.c"
s = src.read_text()
MARK = "/* ocv: anonymous block names */"
if MARK in s:
    print("LibreDWG already patched")
    sys.exit(0)
old = """          VALUE_T (ref->obj->tio.object->tio.table->name, dxf)                \\
        else                                                                  \\
          VALUE_TEXT (dxf == 8 ? "0" : "", dxf)                               \\
      }                                                                       \\
  }"""
new = """          {                                                                   \\
            """ + MARK + """                                             \\
            BITCODE_T _ocv_nm = ref->obj->tio.object->tio.table->name;        \\
            if (ref->obj->fixedtype == DWG_TYPE_BLOCK_HEADER && _ocv_nm)      \\
              {                                                               \\
                char *_ocv_t = dxfb_T_to_text (dat, _ocv_nm);                 \\
                if (_ocv_t && _ocv_t[0] == '*')                               \\
                  {                                                           \\
                    Dwg_Object *_ocv_bl = dwg_ref_object (                    \\
                        (Dwg_Data *)dwg,                                      \\
                        ref->obj->tio.object->tio.BLOCK_HEADER->block_entity);\\
                    if (_ocv_bl && _ocv_bl->fixedtype == DWG_TYPE_BLOCK       \\
                        && _ocv_bl->tio.entity->tio.BLOCK->name)              \\
                      _ocv_nm = _ocv_bl->tio.entity->tio.BLOCK->name;         \\
                  }                                                           \\
                if (_ocv_t)                                                   \\
                  bit_free_T_utf8 (_ocv_t, ref->obj->tio.object->tio.table->name); \\
              }                                                               \\
            VALUE_T (_ocv_nm, dxf)                                            \\
          }                                                                   \\
        else                                                                  \\
          VALUE_TEXT (dxf == 8 ? "0" : "", dxf)                               \\
      }                                                                       \\
  }"""
if old not in s:
    sys.exit("patch-libredwg: expected code not found in out_dxfb.c")
s = s.replace(old, new, 1)
# dxfb_T_to_text is defined further down; declare it before the macros use it
decl = "static char *dxfb_T_to_text (const Bit_Chain *restrict dat,"
if decl not in s.split("#define VALUE_HANDLE_NAME")[0]:
    sys.exit("patch-libredwg: dxfb_T_to_text declaration not found")
src.write_text(s)
print("LibreDWG patched: binary DXF anonymous block names")
