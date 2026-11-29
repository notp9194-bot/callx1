package com.callx.benchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ══════════════════════════════════════════════════════════════════════
 *  AttachSheetBenchmark — chat input-bar attach sheet (open + Recents grid)
 *  ─────────────────────────────────────────────────────────────────────
 *  Trace sections emitted by the app (feature-chat):
 *    AttachSheet#open           tap -> sheet.show() on the main thread (the number users feel)
 *    AttachSheet#bind           AttachSheetRecentMediaBinder.bind()
 *    AttachSheet#paintCached    grid painted from RecentMediaCache (0 MediaStore queries)
 *    AttachSheet#paintFresh     grid painted from a fresh MediaStore page
 *    AttachSheet#layoutUpdate   coalesced Layouter pass (should be ~1 per frame, not 5+)
 *    AttachSheet#prewarmInflate / #prebuildDialog   idle-time pool work (NOT on the tap path)
 *
 *  Compare two runs (before/after) with macrobenchmark/scripts/compare_results.js.
 *
 *  USAGE:
 *    ./gradlew :macrobenchmark:connectedBenchmarkAndroidTest \
 *      -Pandroid.testInstrumentationRunnerArguments.class=\
 *      com.callx.benchmark.AttachSheetBenchmark
 *
 *  Needs: a logged-in debug/benchmark build, at least one existing chat, and some photos on the device.
 * ══════════════════════════════════════════════════════════════════════
 */
@RunWith(AndroidJUnit4::class)
class AttachSheetBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    private val sheetTraces = listOf(
        TraceSectionMetric("AttachSheet#open"),
        TraceSectionMetric("AttachSheet#bind"),
        TraceSectionMetric("AttachSheet#paintCached"),
        TraceSectionMetric("AttachSheet#paintFresh"),
        TraceSectionMetric("AttachSheet#layoutUpdate"),
    )

    /** Tap attach -> sheet visible, repeated on a warm chat (pool already built, cache warm). */
    @Test
    fun openSheetWarm() = benchmarkRule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = listOf(FrameTimingMetric()) + sheetTraces,
        compilationMode = CompilationMode.Partial(),
        startupMode = StartupMode.WARM,
        iterations = 8,
        setupBlock = { grantMedia(); pressHome(); startActivityAndWait(); openFirstChat() ?: return@measureRepeated },
    ) {
        if (!tapAttach()) return@measureRepeated
        device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "recents_grid")), 5_000L)
        Thread.sleep(400)           // let the first paint + paging cascade land inside the measured window
        device.pressBack()          // dismiss: next iteration re-opens a freshly prebuilt dialog
        Thread.sleep(300)
    }

    /** Open once, then fling the Recents grid up/down (cell bind + Glide + canvas cell draw). */
    @Test
    fun recentsGridScroll() = benchmarkRule.measureRepeated(
        packageName = TARGET_PACKAGE,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = CompilationMode.Partial(),
        startupMode = StartupMode.WARM,
        iterations = 5,
        setupBlock = {
            grantMedia(); pressHome(); startActivityAndWait()
            if (openFirstChat() != null && tapAttach()) {
                device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "recents_grid")), 5_000L)
                Thread.sleep(600)
            }
        },
    ) {
        val grid = device.findObject(By.res(TARGET_PACKAGE, "recents_grid")) ?: return@measureRepeated
        grid.setGestureMargin(device.displayWidth / 10)
        repeat(3) {
            grid.fling(Direction.DOWN)
            Thread.sleep(250)
            grid.fling(Direction.UP)
            Thread.sleep(250)
        }
    }

    // ── helpers ──────────────────────────────────────────────────────
    private fun MacrobenchmarkScope.grantMedia() {
        for (p in listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_EXTERNAL_STORAGE",
        )) device.executeShellCommand("pm grant $TARGET_PACKAGE $p")
    }

    /** Opens the first chat row; null if the chat list never shows. */
    private fun MacrobenchmarkScope.openFirstChat(): Unit? {
        if (!device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "rv_chats")), 8_000L)) return null
        val row = device.findObject(By.res(TARGET_PACKAGE, "rv_chats"))?.children?.firstOrNull() ?: return null
        row.click()
        if (!device.wait(Until.hasObject(By.res(TARGET_PACKAGE, "chat_icon_bar")), 8_000L)) return null
        Thread.sleep(1_500)         // idle prewarm (sheet inflate + dialog + recents cache) finishes here
        return Unit
    }

    /**
     * The attach glyph is canvas-drawn inside ChatIconBarView (no child view / a11y node). With the
     * schedule slot hidden the bar is [attach][camera][mic/send], each slot as wide as the bar is tall,
     * so attach is the left-most square.
     */
    private fun MacrobenchmarkScope.tapAttach(): Boolean {
        val bar = device.findObject(By.res(TARGET_PACKAGE, "chat_icon_bar")) ?: return false
        val b = bar.visibleBounds
        device.click(b.left + b.height() / 2, b.centerY())
        return true
    }
}
