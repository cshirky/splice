# Splice

Android app for removing material from inside an image, such as an ad between two
parts of a screenshotted web page. It cuts out a horizontal or vertical band and
joins the two remaining parts. It also trims edges.

## Use

- **Open** an image, or share a screenshot to Splice from the gallery or the
  screenshot preview. "Open with" and "Edit with" also work.
- **Trim edges**: drag the four edges or corners inward, then tap **Apply**.
- **Cut rows ↕**: drag the two red lines so they surround the unwanted strip. Drag
  inside the strip to move both lines together. **Apply** removes the strip and
  joins the top and bottom parts.
- **Cut columns ↔**: works the same way, for a vertical strip.
- After **Apply** the result is shown without an overlay. Tap a mode button to
  start the next edit.
- Pinch to zoom and drag to pan. Double-tap to zoom in, and double-tap again to fit
  the whole image. Zooming keeps the cut lines and the joined result in place, so
  you can work your way down a long screenshot.
- **Undo** steps back through your edits.
- **Save** writes a new file to `Pictures/Splice/` and never overwrites the
  original. **Share** saves the image and then opens the share sheet.

PNG sources are saved as PNG. JPEG sources are saved as JPEG at quality 95.

## Build

Requires JDK 17 and an Android SDK with platform 35. `local.properties` points to
the SDK.

```
JAVA_HOME=~/Android/jdk-17 ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app has no dependencies beyond the Kotlin standard library. It supports
Android 10 (API 29) and later.

## Code

- `EditorView.kt`: zoom and pan, the trim and cut handles, and drawing. Very tall
  images are drawn in tiles to stay under the GPU's texture limits.
- `ImageOps.kt`: the crop, remove-rows and remove-columns bitmap operations.
- `MainActivity.kt`: opening, undo, saving to MediaStore, and sharing.
