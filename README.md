# Open Cad Viewer

An Android app for opening AutoCAD **DWG** and **DXF** drawings on your phone: view, measure, mark up and make simple edits.

Designed by **MUHAMMED JURAIJ** · Juraij Labs

## Features (v1.4)

Android and iPhone/iPad share one engine (`core/`), so both apps behave the same.

- **Open** DWG (via GNU LibreDWG) and ASCII DXF, from the file picker or straight from WhatsApp, Gmail and file managers
- **View**: pinch zoom, pan, double-tap zoom, fit to screen, full screen, dark/light background, layers on/off
- Draws lines, arcs, circles, polylines (with curved segments), blocks (nested, arrays, mirrored), dimensions, text, MTEXT, ellipses, splines, leaders, solid and patterned hatches, wipeouts, transparency and dashed/dotted line types
- **Layouts**: opens on the layout the drawing was saved on (like AutoCAD and DWG FastView); viewports show the model at their scale; measuring inside a viewport gives model units
- **Find text** anywhere in the drawing
- **Magnifier**: press and hold in measure/draw tools to place points exactly
- **Measure**: distance, area and perimeter, angle, radius/diameter/arc length, object length (and area of closed shapes), X,Y. Results stay on the drawing; a results list can be copied; choice of units and decimals
- **Markup**: pen, notes, rectangles, revision clouds, arrows with notes, in a chosen colour on a `MARKUP` layer
- **Draw**: line, circle, text, aligned dimensions (on a `DIMENSIONS` layer)
- **Edit**: select, move, copy, rotate, scale, change colour, delete, undo and redo
- **Save** as DXF (same AutoCAD version as the original; everything the app doesn't understand is kept untouched)
- **Share** the view as PNG, or as PDF with paper size (A4–A1, Letter), orientation, colour or black and white, whole drawing or current view

## Building

The APK is built by GitHub Actions: **Actions → Build APK → Run workflow**. When it finishes, download `OpenCadViewer-apk` from the run page.

The workflow cross-compiles a pinned recent LibreDWG commit (needed for AutoCAD 2007–2009 files) for `arm64-v8a` and `armeabi-v7a` (`scripts/build-libredwg.sh`) and caches it, so later builds are faster.

## iPhone

The iPhone app (`ios/`) has the same features. The drawing engine in `core/` is shared Kotlin: Android compiles it directly, and the iPhone build turns it into `OcvCore.framework` with Kotlin Multiplatform. The screens are native Swift (UIKit), and DWG files go through the same LibreDWG commit.

Build: **Actions → iPhone build (TestFlight) → Run workflow**. It needs these repository secrets (the same as Go Salah's): `ASC_KEY_ID`, `ASC_ISSUER_ID`, `ASC_KEY_P8`, `APPLE_TEAM_ID`, and an app record for `com.juraijlabs.opencadviewer` in App Store Connect.

## Play Store release

When the repository secret `ANDROID_KEY_PASSPHRASE` is set, each run also builds a signed release APK and AAB (artifact `OpenCadViewer-release-N`). The upload key is stored encrypted in `ci/android-key.enc`.

## Licence

This app links GNU LibreDWG, so the whole app is licensed under the **GNU General Public License v3.0 or later**. The full licence text is at https://www.gnu.org/licenses/gpl-3.0.txt. Anyone who receives the app may get its source code from this repository.
