# Open Cad Viewer

An Android app for opening AutoCAD **DWG** and **DXF** drawings on your phone: view, measure, mark up and make simple edits.

Designed by **MUHAMMED JURAIJ** · Juraij Labs

## Features (v1.0)

- **Open** DWG (via GNU LibreDWG) and ASCII DXF, from the file picker or straight from WhatsApp, Gmail and file managers
- **View**: pinch zoom, pan, double-tap zoom, fit to screen, dark/light background, layers on/off
- Draws lines, arcs, circles, polylines (with curved segments), blocks (nested, arrays, mirrored), dimensions, text, MTEXT, ellipses, splines, solid fills and leaders
- **Measure**: distance (with ΔX, ΔY, angle), area and perimeter (shows m² for mm/cm/ft drawings), point X,Y. Snaps to ends, corners and centres
- **Markup**: freehand pen and notes, in red on a `MARKUP` layer
- **Edit**: select, move, copy, delete, draw line/circle/text, undo
- **Save** as DXF (same AutoCAD version as the original; everything the app doesn't understand is kept untouched)
- **Share** the current view as PNG or PDF

Not in v1 yet: paper-space layouts, pattern hatches, MULTILEADER, 3D meshes, saving back to DWG.

## Building

The APK is built by GitHub Actions: **Actions → Build APK → Run workflow**. When it finishes, download `OpenCadViewer-apk` from the run page.

The workflow cross-compiles a pinned recent LibreDWG commit (needed for AutoCAD 2007–2009 files) for `arm64-v8a` and `armeabi-v7a` (`scripts/build-libredwg.sh`) and caches it, so later builds are faster.

## Licence

This app links GNU LibreDWG, so the whole app is licensed under the **GNU General Public License v3.0 or later**. The full licence text is at https://www.gnu.org/licenses/gpl-3.0.txt. Anyone who receives the app may get its source code from this repository.
