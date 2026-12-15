@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSProcessInfo
import platform.Vision.VNChiralityRight
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * How a device's build decides to run Vision, and how Vision's results are read, from what
 * Vision gave for the portrait fixtures on Apple silicon, whose Vision runs the same requests
 * and models as an iPhone's: the simulator's Vision runs them without their models' engine, so
 * its results can't stand in.
 */
class VisionReadingTest {
    /** Each face's landmarks are the person's own sides, and its nose is where it is. */
    @Test
    fun facesAreReadAsThePersonsOwnSides() {
        for ((recorded, noses) in listOf(
            CREW_FACES to PortraitFixturePlaces.CREW_NOSES,
            GLASSES_FACES to listOf(PortraitFixturePlaces.GLASSES_NOSE),
            WAVE_FACES to listOf(PortraitFixturePlaces.WAVE_NOSE),
        )) {
            val faces = recorded.map {
                assertNotNull(visionFace(it.box, it.leftPupil, it.rightPupil, it.nose, it.lips))
            }
            assertEquals(noses.size, faces.size)
            for (nose in noses) {
                val face = faces.single {
                    nose.x in it.bounds[0]..it.bounds[2] && nose.y in it.bounds[1]..it.bounds[3]
                }
                fun at(landmark: FaceLandmark) = Offset(
                    face.landmarks[landmark.ordinal * 2], face.landmarks[landmark.ordinal * 2 + 1])
                val width = face.bounds[2] - face.bounds[0]
                val height = face.bounds[3] - face.bounds[1]
                // A person facing the camera has their own left on the picture's right.
                assertTrue(at(FaceLandmark.LEFT_EYE).x > at(FaceLandmark.RIGHT_EYE).x)
                assertTrue(at(FaceLandmark.MOUTH_LEFT).x > at(FaceLandmark.MOUTH_RIGHT).x)
                val found = at(FaceLandmark.NOSE)
                assertTrue(found.y > at(FaceLandmark.LEFT_EYE).y)
                assertTrue(at(FaceLandmark.MOUTH_LEFT).y > found.y)
                assertTrue(
                    abs(found.x - nose.x) < width * 0.25f &&
                        abs(found.y - nose.y) < height * 0.25f,
                    "nose at $found, not $nose")
            }
        }
    }

    /** A hand's joints are read from the bottom left to the top left, and its side kept. */
    @Test
    fun aHandIsReadUprightWithItsSide() {
        val hand = visionHand(WAVE_JOINTS, VNChiralityRight)
        assertEquals(HandSide.RIGHT, hand.side)
        fun at(joint: HandJoint) =
            Offset(hand.joints[joint.ordinal * 2], hand.joints[joint.ordinal * 2 + 1])
        val wrist = at(HandJoint.WRIST)
        val tip = at(HandJoint.MIDDLE_TIP)
        val expected = PortraitFixturePlaces.WAVE_WRIST
        assertTrue(hypot(wrist.x - expected.x, wrist.y - expected.y) < 0.08f, "wrist $wrist")
        val expectedTip = PortraitFixturePlaces.WAVE_MIDDLE_TIP
        assertTrue(hypot(tip.x - expectedTip.x, tip.y - expectedTip.y) < 0.08f, "tip $tip")
    }

    /**
     * The simulator is told apart when camera-compose is compiled, so a device's build, whose
     * [inSimulator] is false, reports each request its iOS has as supported.
     */
    @Test
    fun aDevicesBuildRunsEachRequestItsIosHas() {
        assertEquals(
            NSProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] != null, inSimulator)
        for (request in listOf(FACE_REQUEST, HAND_REQUEST, MATTE_REQUEST)) {
            assertEquals(
                Capability.Supported(Unit), visionAvailability(request, simulator = false), request)
            assertEquals(Capability.Unsupported, visionAvailability(request, simulator = true))
        }
        assertEquals(
            Capability.Unsupported, visionAvailability("VNNoSuchRequest", simulator = false))
    }

    /** A face's landmark regions, as Vision gives them. */
    private class RecordedFace(
        /** Left, bottom, width and height, fractions of the picture from its bottom left. */
        val box: FloatArray,
        /** The pupil on the picture's left: the person's right. */
        val leftPupil: FloatArray,
        /** The pupil on the picture's right: the person's left. */
        val rightPupil: FloatArray,
        /** The nose's outline. */
        val nose: FloatArray,
        /** The lips' outline. */
        val lips: FloatArray,
    )

    private companion object {
        /** What Vision found in [PortraitFixtureImages.CREW]. */
        val CREW_FACES = listOf(
            RecordedFace(
                box = floatArrayOf(
                    0.4521f, 0.6442f, 0.1035f, 0.1458f),
                leftPupil = floatArrayOf(
                    0.3187f, 0.7333f),
                rightPupil = floatArrayOf(
                    0.7003f, 0.7416f),
                nose = floatArrayOf(
                    0.5013f, 0.6872f, 0.3996f, 0.5709f, 0.3958f, 0.4699f, 0.4472f, 0.4737f,
                    0.4975f, 0.4667f, 0.5518f, 0.4748f, 0.6051f, 0.4731f, 0.6019f, 0.5722f),
                lips = floatArrayOf(
                    0.3725f, 0.3256f, 0.4117f, 0.3509f, 0.4548f, 0.3654f, 0.4943f, 0.3584f,
                    0.5336f, 0.3676f, 0.5787f, 0.3552f, 0.6228f, 0.3331f, 0.6616f, 0.3046f,
                    0.6073f, 0.2863f, 0.5497f, 0.2782f, 0.4948f, 0.2755f, 0.4435f, 0.2744f,
                    0.3897f, 0.2787f, 0.3404f, 0.2927f),
            ),
            RecordedFace(
                box = floatArrayOf(
                    0.7745f, 0.6507f, 0.1061f, 0.1496f),
                leftPupil = floatArrayOf(
                    0.2893f, 0.7105f),
                rightPupil = floatArrayOf(
                    0.6788f, 0.7455f),
                nose = floatArrayOf(
                    0.4973f, 0.6494f, 0.3971f, 0.5373f, 0.3982f, 0.4448f, 0.4546f, 0.4420f,
                    0.5099f, 0.4310f, 0.5616f, 0.4475f, 0.6150f, 0.4580f, 0.6051f, 0.5491f),
                lips = floatArrayOf(
                    0.3859f, 0.3269f, 0.4277f, 0.3412f, 0.4703f, 0.3506f, 0.5072f, 0.3451f,
                    0.5440f, 0.3539f, 0.5836f, 0.3500f, 0.6249f, 0.3401f, 0.6629f, 0.3252f,
                    0.6194f, 0.2905f, 0.5671f, 0.2668f, 0.5132f, 0.2569f, 0.4543f, 0.2602f,
                    0.3966f, 0.2779f, 0.3476f, 0.3076f),
            ),
            RecordedFace(
                box = floatArrayOf(
                    0.1340f, 0.6391f, 0.1063f, 0.1498f),
                leftPupil = floatArrayOf(
                    0.3348f, 0.7396f),
                rightPupil = floatArrayOf(
                    0.7101f, 0.7053f),
                nose = floatArrayOf(
                    0.5446f, 0.6631f, 0.4363f, 0.5445f, 0.4284f, 0.4508f, 0.4790f, 0.4475f,
                    0.5267f, 0.4334f, 0.5642f, 0.4383f, 0.6018f, 0.4361f, 0.6078f, 0.5271f),
                lips = floatArrayOf(
                    0.3971f, 0.3129f, 0.4393f, 0.3249f, 0.4815f, 0.3320f, 0.5131f, 0.3227f,
                    0.5452f, 0.3265f, 0.5773f, 0.3173f, 0.6078f, 0.3004f, 0.6328f, 0.2802f,
                    0.5936f, 0.2661f, 0.5495f, 0.2612f, 0.5076f, 0.2617f, 0.4573f, 0.2677f,
                    0.4058f, 0.2791f, 0.3571f, 0.2960f),
            ),
        )

        /** What Vision found in [PortraitFixtureImages.GLASSES]. */
        val GLASSES_FACES = listOf(
            RecordedFace(
                box = floatArrayOf(
                    0.2811f, 0.3781f, 0.4820f, 0.3856f),
                leftPupil = floatArrayOf(
                    0.2773f, 0.7103f),
                rightPupil = floatArrayOf(
                    0.6656f, 0.7381f),
                nose = floatArrayOf(
                    0.4624f, 0.6602f, 0.3769f, 0.5576f, 0.3751f, 0.4693f, 0.4301f, 0.4582f,
                    0.4835f, 0.4426f, 0.5395f, 0.4678f, 0.5980f, 0.4870f, 0.5829f, 0.5729f),
                lips = floatArrayOf(
                    0.3698f, 0.3488f, 0.4182f, 0.3488f, 0.4639f, 0.3478f, 0.5027f, 0.3438f,
                    0.5400f, 0.3534f, 0.5914f, 0.3614f, 0.6459f, 0.3700f, 0.7029f, 0.3796f,
                    0.6489f, 0.3266f, 0.5813f, 0.2883f, 0.5077f, 0.2707f, 0.4382f, 0.2757f,
                    0.3736f, 0.3044f, 0.3202f, 0.3473f),
            ),
        )

        /** What Vision found in [PortraitFixtureImages.WAVE]. */
        val WAVE_FACES = listOf(
            RecordedFace(
                box = floatArrayOf(
                    0.4757f, 0.4049f, 0.2061f, 0.2748f),
                leftPupil = floatArrayOf(
                    0.2792f, 0.6903f),
                rightPupil = floatArrayOf(
                    0.6750f, 0.7403f),
                nose = floatArrayOf(
                    0.4914f, 0.6614f, 0.4044f, 0.5478f, 0.4094f, 0.4603f, 0.4633f, 0.4642f,
                    0.5161f, 0.4586f, 0.5655f, 0.4760f, 0.6166f, 0.4861f, 0.6014f, 0.5711f),
                lips = floatArrayOf(
                    0.3634f, 0.3469f, 0.4206f, 0.3671f, 0.4787f, 0.3778f, 0.5239f, 0.3761f,
                    0.5688f, 0.3873f, 0.6278f, 0.3890f, 0.6890f, 0.3828f, 0.7451f, 0.3682f,
                    0.6985f, 0.2981f, 0.6278f, 0.2487f, 0.5453f, 0.2268f, 0.4585f, 0.2268f,
                    0.3760f, 0.2605f, 0.3134f, 0.3189f),
            ),
        )

        /** The joints of the hand Vision found in [PortraitFixtureImages.WAVE]: a right hand. */
        val WAVE_JOINTS = floatArrayOf(
            0.2830f, 0.6267f, 0.3081f, 0.6688f, 0.3155f, 0.7252f, 0.3186f, 0.7729f, 0.3308f,
            0.8187f, 0.2714f, 0.7858f, 0.2690f, 0.8291f, 0.2702f, 0.8631f, 0.2698f, 0.9042f,
            0.2507f, 0.7811f, 0.2445f, 0.8300f, 0.2432f, 0.8726f, 0.2420f, 0.9153f, 0.2346f,
            0.7672f, 0.2280f, 0.8141f, 0.2265f, 0.8543f, 0.2255f, 0.8969f, 0.2186f, 0.7441f,
            0.2101f, 0.7797f, 0.2098f, 0.8106f, 0.2083f, 0.8487f)
    }
}
