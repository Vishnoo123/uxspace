package com.uxspace.spatial

import com.uxspace.glasses.NativeGlasses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frame-packing detection.
 *
 * The consequence of getting this wrong is not subtle — a stereo file read as
 * monoscopic maps both eye images onto the sphere at once, so the viewer looks
 * at one eye's picture stretched over the top half of the world and the other
 * over the bottom — but it is invisible until someone puts the glasses on.
 *
 * The constants referenced here are `const val`, so the compiler inlines them
 * and nothing loads the native library.
 */
class PanoramaCatalogueTest {

    @Test
    fun `file name markers win over the frame shape`() {
        // 2:1 is the monoscopic shape; the name says otherwise and must be believed,
        // because it is the only thing the author actually declared.
        assertEquals(
            NativeGlasses.PANO_OVER_UNDER,
            PanoramaCatalogue.detectLayout("dive_TB.mp4", 3840, 1920),
        )
        assertEquals(
            NativeGlasses.PANO_SIDE_BY_SIDE,
            PanoramaCatalogue.detectLayout("dive_SBS.mp4", 3840, 1920),
        )
    }

    @Test
    fun `marker matching ignores case and separator`() {
        listOf("clip_ou.mkv", "clip-OU.mkv", "clip.top-bottom.mp4", "Clip_3DV.mp4").forEach {
            assertEquals(it, NativeGlasses.PANO_OVER_UNDER, PanoramaCatalogue.detectLayout(it, 0, 0))
        }
        listOf("clip_lr.mkv", "clip-SBS.mkv", "clip.side-by-side.mp4", "Clip_3DH.mp4").forEach {
            assertEquals(it, NativeGlasses.PANO_SIDE_BY_SIDE, PanoramaCatalogue.detectLayout(it, 0, 0))
        }
    }

    @Test
    fun `frame shape decides when the name says nothing`() {
        // An equirectangular image is 360 degrees across and 180 down, so one
        // eye's worth is 2:1. Stacking two makes it square; placing them side by
        // side makes it 4:1.
        assertEquals(NativeGlasses.PANO_MONO, PanoramaCatalogue.detectLayout("a.mp4", 3840, 1920))
        assertEquals(
            NativeGlasses.PANO_OVER_UNDER,
            PanoramaCatalogue.detectLayout("a.mp4", 3840, 3840),
        )
        assertEquals(
            NativeGlasses.PANO_SIDE_BY_SIDE,
            PanoramaCatalogue.detectLayout("a.mp4", 7680, 1920),
        )
    }

    @Test
    fun `unknown dimensions fall back to monoscopic`() {
        // Remote sources are not measured before playback, so nothing is known
        // beyond the name. Monoscopic is the safe guess: a 2D file shown as 3D is
        // unwatchable, whereas a 3D file shown as 2D still shows a picture.
        assertEquals(NativeGlasses.PANO_MONO, PanoramaCatalogue.detectLayout("clip.mp4", 0, 0))
        assertEquals(NativeGlasses.PANO_MONO, PanoramaCatalogue.detectLayout("clip.mp4", -1, -1))
    }

    @Test
    fun `vr180 is recognised by name`() {
        listOf("dive_vr180.mp4", "Clip-180.mp4", "trip_180x180_tb.mkv").forEach {
            assertEquals(
                it,
                NativeGlasses.PANO_EQUIRECT_180,
                PanoramaCatalogue.detectProjection(it, NativeGlasses.PANO_MONO, 0, 0),
            )
        }
    }

    @Test
    fun `coverage follows one eye's shape, not the frame's`() {
        // A full sphere is 2:1 per eye and a hemisphere is square, so the test
        // has to divide the frame by its packing first. Reading the frame whole
        // makes over-under 360 look like a hemisphere and vice versa.
        assertEquals(
            "over-under 360",
            NativeGlasses.PANO_EQUIRECT_360,
            PanoramaCatalogue.detectProjection("a.mp4", NativeGlasses.PANO_OVER_UNDER, 3840, 3840),
        )
        assertEquals(
            "over-under VR180",
            NativeGlasses.PANO_EQUIRECT_180,
            PanoramaCatalogue.detectProjection("a.mp4", NativeGlasses.PANO_OVER_UNDER, 3840, 7680),
        )
        assertEquals(
            "side-by-side VR180",
            NativeGlasses.PANO_EQUIRECT_180,
            PanoramaCatalogue.detectProjection(
                "a.mp4", NativeGlasses.PANO_SIDE_BY_SIDE, 7680, 3840,
            ),
        )
        assertEquals(
            "monoscopic 360",
            NativeGlasses.PANO_EQUIRECT_360,
            PanoramaCatalogue.detectProjection("a.mp4", NativeGlasses.PANO_MONO, 3840, 1920),
        )
    }

    @Test
    fun `unknown coverage falls back to the whole sphere`() {
        // 360 is the commoner format and the kinder mistake: half the footage is
        // still in front of you, where a sphere played as a hemisphere would
        // hide most of it.
        assertEquals(
            NativeGlasses.PANO_EQUIRECT_360,
            PanoramaCatalogue.detectProjection("clip.mp4", NativeGlasses.PANO_MONO, 0, 0),
        )
    }

    @Test
    fun `projection labels name every constant`() {
        assertEquals("360°", PanoramaCatalogue.projectionLabel(NativeGlasses.PANO_EQUIRECT_360))
        assertEquals("180°", PanoramaCatalogue.projectionLabel(NativeGlasses.PANO_EQUIRECT_180))
    }

    @Test
    fun `layout labels name every constant`() {
        assertEquals("2D", PanoramaCatalogue.layoutLabel(NativeGlasses.PANO_MONO))
        assertEquals("3D over-under", PanoramaCatalogue.layoutLabel(NativeGlasses.PANO_OVER_UNDER))
        assertEquals(
            "3D side-by-side",
            PanoramaCatalogue.layoutLabel(NativeGlasses.PANO_SIDE_BY_SIDE),
        )
    }

    @Test
    fun `the demo clip is one the guess gets wrong`() {
        // congo.mp4 is 1920x1080 top-and-bottom stereo. Its 1.78:1 frame reads as
        // monoscopic by shape and its name carries no marker, so the catalogue
        // states the packing outright rather than deriving it — and ExoPlayer
        // corrects it from the file's own st3d box once playback starts.
        assertEquals(
            NativeGlasses.PANO_MONO,
            PanoramaCatalogue.detectLayout("congo.mp4", 1920, 1080),
        )
        assertTrue(PanoramaCatalogue.DEMO_CONGO_URL.endsWith("congo.mp4"))
    }
}
