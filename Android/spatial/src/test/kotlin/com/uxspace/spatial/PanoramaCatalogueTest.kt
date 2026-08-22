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
    fun `frame shape decides packing only where no picture takes that shape`() {
        // The shape used to be trusted as though every frame were
        // equirectangular — 2:1 for one eye — so anything narrower read as
        // stacked, and a four-by-three film came out as over-under 3D.
        assertEquals(
            "a four-by-three film is not 3D",
            NativeGlasses.PANO_MONO,
            PanoramaCatalogue.detectLayout("a.mp4", 1440, 1080),
        )
        assertEquals(
            "nor is a scope film",
            NativeGlasses.PANO_MONO,
            PanoramaCatalogue.detectLayout("a.mp4", 3840, 1608),
        )
        // Taller than square is a shape nothing is shot in; stacking two
        // pictures is how it happens.
        assertEquals(
            NativeGlasses.PANO_OVER_UNDER,
            PanoramaCatalogue.detectLayout("a.mp4", 3840, 4320),
        )
        // Wider than the widest cinema format, likewise.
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
    fun `unknown coverage falls back to a screen`() {
        // A screen is what most video is, and a sphere is the expensive mistake:
        // it takes one frame and wraps it round the entire room. So a panorama
        // has to be shown rather than merely not ruled out.
        assertEquals(
            NativeGlasses.PANO_FLAT,
            PanoramaCatalogue.detectProjection("clip.mp4", NativeGlasses.PANO_MONO, 0, 0),
        )
    }

    @Test
    fun `a panorama has to show itself, and an ordinary film is a screen`() {
        val mono = NativeGlasses.PANO_MONO
        // One eye of a full sphere is 2:1 almost exactly; nothing else is.
        assertEquals(
            NativeGlasses.PANO_EQUIRECT_360,
            PanoramaCatalogue.detectProjection("a.mp4", mono, 3840, 1920),
        )
        // Ordinary films cluster at 1.78 and 2.39 and land on a screen.
        assertEquals(
            NativeGlasses.PANO_FLAT,
            PanoramaCatalogue.detectProjection("a.mp4", mono, 1920, 1080),
        )
        assertEquals(
            NativeGlasses.PANO_FLAT,
            PanoramaCatalogue.detectProjection("a.mp4", mono, 3840, 1608),
        )
        // A square frame is VR180 only when it also carries two eyes: nobody
        // shoots a monoscopic hemisphere, but square flat video exists.
        assertEquals(
            NativeGlasses.PANO_EQUIRECT_180,
            PanoramaCatalogue.detectProjection(
                "a.mp4", NativeGlasses.PANO_SIDE_BY_SIDE, 7680, 3840,
            ),
        )
        assertEquals(
            NativeGlasses.PANO_FLAT,
            PanoramaCatalogue.detectProjection("a.mp4", mono, 1080, 1080),
        )
        // And a name that says so is believed over any of it.
        assertEquals(
            NativeGlasses.PANO_EQUIRECT_360,
            PanoramaCatalogue.detectProjection("beach_360.mp4", mono, 1920, 1080),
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
